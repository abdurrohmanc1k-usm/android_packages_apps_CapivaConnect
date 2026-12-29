// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.screen

import android.content.Context
import android.content.Intent
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.device.Device
import org.lineageos.capivaconnect.plugin.PacketHandler
import org.lineageos.capivaconnect.plugin.Plugin
import org.lineageos.capivaconnect.plugin.mousepad.MousePadPlugin
import org.lineageos.capivaconnect.protocol.Packet
import org.lineageos.capivaconnect.protocol.PacketTypes

/** A phone's request to see this computer's screen (`kdeconnect.elo.screen.request {start}`). */
data class ScreenRequest(val deviceId: String, val deviceName: String, val maxSize: Int, val bitrate: Int, val fps: Int) {
    fun putInto(intent: Intent): Intent =
        intent
            .putExtra(EXTRA_DEVICE, deviceId)
            .putExtra(EXTRA_NAME, deviceName)
            .putExtra(EXTRA_MAX_SIZE, maxSize)
            .putExtra(EXTRA_BITRATE, bitrate)
            .putExtra(EXTRA_FPS, fps)

    companion object {
        private const val EXTRA_DEVICE = "device"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_MAX_SIZE = "max_size"
        private const val EXTRA_BITRATE = "bitrate"
        private const val EXTRA_FPS = "fps"

        private const val DEFAULT_MAX_SIZE = 1600
        private const val DEFAULT_BITRATE = 6_000_000
        private const val DEFAULT_FPS = 30

        fun parse(device: Device, packet: Packet): ScreenRequest =
            ScreenRequest(
                deviceId = device.id,
                deviceName = device.name,
                maxSize = packet.int("maxSize")?.coerceIn(320, 4096) ?: DEFAULT_MAX_SIZE,
                bitrate = packet.int("bitrate")?.coerceIn(500_000, 40_000_000) ?: DEFAULT_BITRATE,
                fps = packet.int("fps")?.coerceIn(5, 60) ?: DEFAULT_FPS,
            )

        fun from(intent: Intent?): ScreenRequest? {
            val deviceId = intent?.getStringExtra(EXTRA_DEVICE) ?: return null
            return ScreenRequest(
                deviceId = deviceId,
                deviceName = intent.getStringExtra(EXTRA_NAME).orEmpty(),
                maxSize = intent.getIntExtra(EXTRA_MAX_SIZE, DEFAULT_MAX_SIZE),
                bitrate = intent.getIntExtra(EXTRA_BITRATE, DEFAULT_BITRATE),
                fps = intent.getIntExtra(EXTRA_FPS, DEFAULT_FPS),
            )
        }
    }
}

/**
 * This computer's screen on a phone: the reverse of the phone app's screen mirroring
 * (`kdeconnect.elo.screen.*` with the roles swapped, protocol/README.md of the phone app). Only for
 * a phone with Remote control on, only while the person's user is in front and unlocked, one phone
 * at a time. The person agrees each time ([ScreenConsentActivity]) unless they chose to remember
 * that phone. [ScreenShareService] captures and streams; `screen.input` goes through the phone's
 * virtual mouse and keyboard ([MousePadPlugin.runOnSession]).
 */
class ScreenSharePlugin(private val context: Context) : Plugin() {
    override val key = "screen"
    override val outgoingTypes = setOf(PacketTypes.ELO_SCREEN)
    override val handlers =
        mapOf(
            PacketTypes.ELO_SCREEN_REQUEST to PacketHandler { device, packet, _ -> onRequest(device, packet) },
            PacketTypes.ELO_SCREEN_INPUT to PacketHandler { device, packet, _ -> onInput(device, packet) },
        )

    private val mousepad: MousePadPlugin
        get() = Connect.plugins.get<MousePadPlugin>()

    /** The phone whose consent dialog is open. */
    @Volatile private var askingFor: String? = null

    /** `screen.request`: the first of these flags the packet sets picks what happens. */
    private val requests: Map<String, (Device, Packet) -> Unit> =
        mapOf(
            "stop" to { device, _ -> stopAsking(device.id); stopFor(device.id, REASON_STOPPED) },
            "sync" to { device, _ -> ScreenShareService.requestKeyFrame(device.id) },
            "start" to { device, packet -> start(ScreenRequest.parse(device, packet)) },
        )

    override fun onDisconnected(device: Device) {
        stopAsking(device.id)
        ScreenShareService.stopFor(device.id, reason = null)
    }

    /** The phone left before the person answered: the dialog goes away as a no. */
    private fun stopAsking(deviceId: String) {
        if (askingFor == deviceId) ScreenConsentActivity.cancelFor(deviceId)
    }

    override fun onStop(context: Context) {
        ScreenShareService.stopAll()
    }

    fun stopFor(deviceId: String, reason: String) = ScreenShareService.stopFor(deviceId, reason)

    /** The person answered the consent dialog (or it timed out, which is a no). */
    fun onConsent(request: ScreenRequest, isAllowed: Boolean, isRemembered: Boolean) {
        askingFor = null
        if (!isAllowed) return sendStopped(request.deviceId, REASON_DENIED)
        if (isRemembered) Connect.registry.setScreenRemembered(request.deviceId, true)
        launch(request)
    }

    fun sendStopped(deviceId: String, reason: String) {
        Connect.registry.find(deviceId)?.send(
            Packet.create(PacketTypes.ELO_SCREEN) {
                put("streaming", false)
                put("reason", reason)
            }
        )
    }

    private fun onRequest(device: Device, packet: Packet) {
        requests.entries.firstOrNull { (flag, _) -> packet.bool(flag) == true }?.value?.invoke(device, packet)
    }

    private fun start(request: ScreenRequest) {
        val refusal = refusalFor(request.deviceId) ?: REASON_BUSY.takeIf { isBusyFor(request.deviceId) }
        if (refusal != null) return sendStopped(request.deviceId, refusal)
        if (Connect.registry.isScreenRemembered(request.deviceId)) return launch(request)
        // The phone asked again while its dialog is open: the dialog already answers for it.
        if (askingFor == request.deviceId) return
        askingFor = request.deviceId
        context.startActivity(ScreenConsentActivity.intent(context, request))
    }

    /** Checked again after the dialog: the screen may have locked while it was open. */
    private fun launch(request: ScreenRequest) {
        val refusal = refusalFor(request.deviceId)
        if (refusal != null) return sendStopped(request.deviceId, refusal)
        ScreenShareService.start(context, request)
    }

    private fun refusalFor(deviceId: String): String? = mousepad.refusalFor(deviceId)?.wire

    /** Another phone is watching or being asked about. The same phone asking again restarts its view. */
    private fun isBusyFor(deviceId: String): Boolean = listOfNotNull(ScreenShareService.activeDevice, askingFor).any { it != deviceId }

    private fun onInput(device: Device, packet: Packet) {
        val display = ScreenShareService.shownDisplayFor(device.id) ?: return
        if (mousepad.refusalFor(device.id) != null) return
        mousepad.runOnSession(device) { session -> ScreenInput.apply(session, display, packet) }
    }

    companion object {
        const val REASON_DENIED = "denied"
        const val REASON_BUSY = "busy"
        const val REASON_STOPPED = "stopped"
    }
}
