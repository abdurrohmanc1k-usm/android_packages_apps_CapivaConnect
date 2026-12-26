// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.mousepad

import android.app.KeyguardManager
import android.content.Context
import android.hardware.input.InputManager
import android.os.Handler
import android.os.HandlerThread
import android.os.UserManager
import java.util.concurrent.ConcurrentHashMap
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.device.Device
import org.lineageos.capivaconnect.plugin.PacketHandler
import org.lineageos.capivaconnect.plugin.Plugin
import org.lineageos.capivaconnect.protocol.Packet
import org.lineageos.capivaconnect.protocol.PacketTypes

/**
 * The phone as this computer's touchpad and keyboard: KDE Connect's mousepad plugin
 * (`kdeconnect.mousepad.request`). Off for every phone until the person allows that phone (its
 * switch in the settings, or Allow on the request notification); unpairing drops the permission.
 * Input only goes in while the person's user is in front and unlocked, never into the lock screen
 * or another user's session. An ongoing notification shows while a phone is in control.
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

    /** Phones already asked about during this connection: the request shows once per connection. */
    private val asked = ConcurrentHashMap.newKeySet<String>()

    override fun onConnected(device: Device) {
        asked.remove(device.id)
        sendKeyboardState(device)
    }

    override fun onDisconnected(device: Device) {
        asked.remove(device.id)
        worker.post { closeSession(device.id) }
    }

    override fun onStop(context: Context) {
        worker.post { sessions.keys.toList().forEach(::closeSession) }
    }

    fun setAllowed(deviceId: String, isAllowed: Boolean) {
        Connect.registry.setRemoteInputAllowed(deviceId, isAllowed)
        notifier.cancelRequest(deviceId)
        if (!isAllowed) worker.post { closeSession(deviceId) }
        Connect.registry.find(deviceId)?.let(::sendKeyboardState)
    }

    /** Tells the phone whether its keys and pointer are taken here (KDE Connect shows the keyboard by it). */
    private fun sendKeyboardState(device: Device) {
        device.send(Packet.create(PacketTypes.MOUSEPAD_KEYBOARD_STATE) { put("state", Connect.registry.isRemoteInputAllowed(device.id)) })
    }

    private fun onRequest(device: Device, packet: Packet) {
        if (!Connect.registry.isRemoteInputAllowed(device.id)) return askOnce(device)
        if (!isSessionOpen()) return
        worker.post { applyOn(device, packet) }
        sendEchoIfAsked(device, packet)
    }

    private fun askOnce(device: Device) {
        if (asked.add(device.id)) notifier.showRequest(device)
    }

    /** The person's user is the one in front and it is unlocked. */
    private fun isSessionOpen(): Boolean = users.isUserForeground && !keyguard.isDeviceLocked

    private fun applyOn(device: Device, packet: Packet) {
        val session = sessions.getOrPut(device.id) { openSession(device) }
        session.apply(packet)
        scheduleIdleClose(device.id)
    }

    private fun openSession(device: Device): RemoteInputSession {
        notifier.showControlling(device)
        return RemoteInputSession.create(input, device.name)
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
        const val IDLE_CLOSE_MS = 120_000L
    }
}
