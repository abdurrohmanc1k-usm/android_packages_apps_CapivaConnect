// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.mousepad

import android.app.KeyguardManager
import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.UserManager
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.device.Device
import org.lineageos.capivaconnect.plugin.PacketHandler
import org.lineageos.capivaconnect.plugin.Plugin
import org.lineageos.capivaconnect.plugin.screen.ScreenSharePlugin
import org.lineageos.capivaconnect.protocol.Packet
import org.lineageos.capivaconnect.protocol.PacketTypes

/** Why input from a phone is not taken now. [wire] goes to the phone (`keyboardstate`, `screen`). */
enum class InputRefusal(val wire: String) {
    NOT_ALLOWED("not_allowed"),
    LOCKED("locked"),
}

/**
 * The phone as this computer's touchpad and keyboard: KDE Connect's mousepad plugin
 * (`kdeconnect.mousepad.request`). Off for every phone until the person turns on that phone's
 * switch in the settings (the request notification opens them); unpairing drops the permission.
 * Input only goes in while the person's user is in front and unlocked, never into the lock screen
 * or another user's session. An ongoing notification shows while a phone is in control. The screen
 * view (`kdeconnect.elo.screen.input`) uses the same virtual mouse and keyboard, through [runOnSession].
 */
class MousePadPlugin(private val context: Context) : Plugin() {
    override val key = "mousepad"
    override val outgoingTypes = setOf(PacketTypes.MOUSEPAD_KEYBOARD_STATE, PacketTypes.MOUSEPAD_ECHO)
    override val handlers = mapOf(PacketTypes.MOUSEPAD_REQUEST to PacketHandler { device, packet, _ -> onRequest(device, packet) })

    private val notifier = RemoteInputNotifier(context)
    private val input by lazy { context.getSystemService(InputManager::class.java) }
    private val users by lazy { context.getSystemService(UserManager::class.java) }
    private val keyguard by lazy { context.getSystemService(KeyguardManager::class.java) }

    /** Creating and feeding the virtual devices happens on this thread only, in packet order. */
    private val worker by lazy { Handler(HandlerThread("CapivaConnect/RemoteInput").apply { start() }.looper) }
    private val sessions = HashMap<String, RemoteInputSession>()
    private val idleClosers = HashMap<String, Runnable>()

    /** When a session could not get its virtual mouse, per phone: the next try waits [RETRY_MS]. */
    private val failedAt = HashMap<String, Long>()

    /** Phones already asked about during this connection: the request shows once per connection. */
    private val asked = ConcurrentHashMap.newKeySet<String>()

    /** The last state each phone was told (`keyboardstate`), so it hears again only when it changes. */
    private val toldState = ConcurrentHashMap<String, String>()

    /** The gates input passes, in order; the first one closed is the refusal. */
    private val gates: List<Pair<InputRefusal, (String) -> Boolean>> =
        listOf(
            InputRefusal.NOT_ALLOWED to { deviceId -> Connect.registry.isRemoteInputAllowed(deviceId) },
            InputRefusal.LOCKED to { _ -> isSessionOpen() },
        )

    override fun onConnected(device: Device) {
        asked.remove(device.id)
        val refusal = refusalFor(device.id)
        toldState[device.id] = stateOf(refusal)
        sendKeyboardState(device, refusal)
    }

    override fun onDisconnected(device: Device) {
        asked.remove(device.id)
        toldState.remove(device.id)
        worker.post { closeSession(device.id) }
    }

    override fun onStop(context: Context) {
        worker.post { sessions.keys.toList().forEach(::closeSession) }
    }

    fun setAllowed(deviceId: String, isAllowed: Boolean) {
        Connect.registry.setRemoteInputAllowed(deviceId, isAllowed)
        notifier.cancelRequest(deviceId)
        if (!isAllowed) worker.post { closeSession(deviceId) }
        if (!isAllowed) Connect.plugins.get<ScreenSharePlugin>().stopFor(deviceId, InputRefusal.NOT_ALLOWED.wire)
        Connect.registry.find(deviceId)?.let(::reportIfChanged)
    }

    /** Null when input from this phone goes in now. */
    fun refusalFor(deviceId: String): InputRefusal? = gates.firstOrNull { (_, isOpen) -> !isOpen(deviceId) }?.first

    /** The person's user is the one in front and it is unlocked. */
    fun isSessionOpen(): Boolean = users.isUserForeground && !keyguard.isDeviceLocked

    /** Runs [block] on the input thread with this phone's virtual devices, opening them if needed. */
    fun runOnSession(device: Device, block: (RemoteInputSession) -> Unit) {
        worker.post { sessionFor(device)?.let(block) }
    }

    /**
     * Tells the phone whether its keys and pointer are taken here (KDE Connect shows the keyboard by
     * it), with the reason when not, so the phone can say what to do.
     */
    private fun sendKeyboardState(device: Device, refusal: InputRefusal?) {
        device.send(
            Packet.create(PacketTypes.MOUSEPAD_KEYBOARD_STATE) {
                put("state", refusal == null)
                refusal?.let { put("reason", it.wire) }
            }
        )
    }

    private fun onRequest(device: Device, packet: Packet) {
        val refusal = reportIfChanged(device)
        if (refusal != null) return askIfNotAllowed(device, refusal)
        runOnSession(device) { session -> session.apply(packet) }
        sendEchoIfAsked(device, packet)
    }

    /**
     * Logs and tells the phone when the state of its input changes (not allowed, locked, open): a
     * phone that tried while this computer was locked hears it, and hears again once it is unlocked.
     */
    private fun reportIfChanged(device: Device): InputRefusal? {
        val refusal = refusalFor(device.id)
        val state = stateOf(refusal)
        if (toldState.put(device.id, state) == state) return refusal
        Log.i(TAG, "input from ${device.name}: $state")
        sendKeyboardState(device, refusal)
        return refusal
    }

    private fun stateOf(refusal: InputRefusal?): String = refusal?.wire ?: STATE_OPEN

    private fun askIfNotAllowed(device: Device, refusal: InputRefusal) {
        if (refusal != InputRefusal.NOT_ALLOWED) return
        if (asked.add(device.id)) notifier.showRequest(device)
    }

    private fun sessionFor(device: Device): RemoteInputSession? {
        val session = sessions[device.id] ?: openSession(device) ?: return null
        scheduleIdleClose(device.id)
        return session
    }

    /**
     * A session without its virtual mouse is not kept: the next input tries again (after
     * [RETRY_MS]), instead of every later packet going nowhere until the phone reconnects.
     */
    private fun openSession(device: Device): RemoteInputSession? {
        val now = SystemClock.elapsedRealtime()
        val lastFailure = failedAt[device.id]
        if (lastFailure != null && now - lastFailure < RETRY_MS) return null
        val session = RemoteInputSession.create(input, device.name)
        if (!session.hasMouse) {
            failedAt[device.id] = now
            session.close()
            return null
        }
        failedAt.remove(device.id)
        sessions[device.id] = session
        notifier.showControlling(device)
        return session
    }

    /** The virtual devices go away after a while without input, and the notification with them. */
    private fun scheduleIdleClose(deviceId: String) {
        idleClosers.remove(deviceId)?.let(worker::removeCallbacks)
        val closer = Runnable { closeSession(deviceId) }
        idleClosers[deviceId] = closer
        worker.postDelayed(closer, IDLE_CLOSE_MS)
    }

    private fun closeSession(deviceId: String) {
        idleClosers.remove(deviceId)?.let(worker::removeCallbacks)
        sessions.remove(deviceId)?.close()
        notifier.cancelControlling(deviceId)
    }

    private fun sendEchoIfAsked(device: Device, packet: Packet) {
        if (packet.bool("sendAck") != true) return
        device.send(Packet.create(PacketTypes.MOUSEPAD_ECHO) {
            packet.body.keys().forEach { put(it, packet.body.get(it)) }
            remove("sendAck")
            put("isAck", true)
        })
    }

    private companion object {
        const val TAG = "CapivaConnect/RemoteInput"
        const val IDLE_CLOSE_MS = 120_000L
        const val RETRY_MS = 5_000L
        const val STATE_OPEN = "open"
    }
}
