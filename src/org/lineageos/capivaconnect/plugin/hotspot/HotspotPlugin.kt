// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.hotspot

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.core.HotspotCredentials
import org.lineageos.capivaconnect.device.Device
import org.lineageos.capivaconnect.device.DeviceSnapshot
import org.lineageos.capivaconnect.hub.BatteryStatus
import org.lineageos.capivaconnect.hub.SignalStatus
import org.lineageos.capivaconnect.plugin.PacketHandler
import org.lineageos.capivaconnect.plugin.Plugin
import org.lineageos.capivaconnect.plugin.battery.BatteryPlugin
import org.lineageos.capivaconnect.plugin.connectivity.ConnectivityPlugin
import org.lineageos.capivaconnect.protocol.Packet
import org.lineageos.capivaconnect.protocol.PacketTypes

/**
 * Instant hotspot: when this computer has had no internet for 15 s, it offers to connect through a
 * phone that has the switch on (off by default, per phone), with the phone's battery and signal.
 * Connect asks a phone in reach for its hotspot (`kdeconnect.elo.hotspot.request {start}`); the phone
 * answers with name and password (`kdeconnect.elo.hotspot {state: "ready"}`), kept in its pairing
 * record. A phone out of reach (no network in common) is joined with the hotspot it sent last time,
 * once the person turns it on. While joined, a notification has Disconnect; the network is forgotten
 * on Disconnect, when Wi-Fi leaves it, when the phone says its hotspot went off, or when the switch
 * goes off. Phones cannot turn their hotspot on for an app (see the phone app's protocol/README.md).
 */
class HotspotPlugin(private val context: Context) : Plugin() {
    override val key = "hotspot"
    override val outgoingTypes = setOf(PacketTypes.ELO_HOTSPOT_REQUEST)
    override val handlers = mapOf(PacketTypes.ELO_HOTSPOT to PacketHandler { device, packet, _ -> onHotspot(device, packet) })

    private val notifier = HotspotNotifier(context)
    private val joiner by lazy { WifiJoiner(context) }
    private val watch by lazy { InternetWatch(context, ::onInternet, ::onNetworkChanged) }
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var isOffline = false

    /** The phone asked after Connect, until it answers. */
    @Volatile private var askedPhone: String? = null

    /** Battery and signal as last seen, kept after the phone leaves: the offer shows them. */
    private val lastBattery = ConcurrentHashMap<String, BatteryStatus>()
    private val lastSignal = ConcurrentHashMap<String, SignalStatus>()
    private var collectors: List<Job> = emptyList()

    /** What the phone's answer (`state`) does. */
    private val answers: Map<String, (Device, Packet) -> Unit> =
        mapOf(
            STATE_READY to { device, packet -> HotspotCredentials.from(packet.body)?.let { onReady(device, it) } },
            STATE_WAITING to { device, _ -> notifyIfAsked(device) { notifier.showTurnOn(device.name) } },
            STATE_UNAVAILABLE to { device, _ -> notifyIfAsked(device) { notifier.showNotSetUp(device.name) } },
            STATE_OFF to { device, _ -> onPhoneHotspotOff(device) },
        )

    override fun onStart(context: Context) {
        main.post {
            joiner.forgetIfLeft(isStarting = true)
            watch.start()
        }
        collectors = listOf(remember(Connect.plugins.get<BatteryPlugin>().remote.state, lastBattery), remember(Connect.plugins.get<ConnectivityPlugin>().signals.state, lastSignal))
    }

    override fun onStop(context: Context) {
        collectors.forEach { it.cancel() }
        main.post {
            watch.stop()
            notifier.cancel()
        }
    }

    override fun onConnected(device: Device) = refreshOffer()

    override fun onDisconnected(device: Device) {
        if (askedPhone == device.id) askedPhone = null
        refreshOffer()
    }

    /** The phone's switch in the settings. Off forgets its hotspot and leaves it if joined. */
    fun setAllowed(phoneId: String, isAllowed: Boolean) {
        Connect.registry.setHotspotAllowed(phoneId, isAllowed)
        if (!isAllowed) main.post { leave(phoneId) }
        refreshOffer()
    }

    /** Connect on the offer. */
    fun connect(phoneId: String) {
        val device = Connect.registry.find(phoneId) ?: return
        if (!Connect.registry.isHotspotAllowed(phoneId)) return
        if (canAsk(device)) return ask(device)
        val stored = Connect.registry.hotspotOf(phoneId) ?: return notifier.showFailed(device.name)
        join(phoneId, device.name, stored)
    }

    /** Disconnect while joined. */
    fun disconnect(phoneId: String) {
        main.post { leave(phoneId) }
        Connect.registry.find(phoneId)?.send(Packet.create(PacketTypes.ELO_HOTSPOT_REQUEST) { put("stop", true) })
    }

    private fun <T> remember(state: StateFlow<Map<String, T>>, into: MutableMap<String, T>): Job =
        Connect.scope.launch { state.collect { into.putAll(it) } }

    private fun onInternet(hasInternet: Boolean) {
        isOffline = !hasInternet
        Log.i(TAG, "internet: $hasInternet")
        refreshOffer()
    }

    private fun onNetworkChanged() {
        if (joiner.forgetIfLeft()) notifier.cancel()
    }

    /** Offers the best phone while offline and not joined; takes the offer away otherwise. */
    private fun refreshOffer() {
        main.post {
            if (joiner.joinedPhone != null || askedPhone != null) return@post
            val phone = offeredPhone().takeIf { isOffline } ?: return@post notifier.cancel()
            notifier.showOffer(phone.id, phone.name, phone.isReachable, lastBattery[phone.id], lastSignal[phone.id])
        }
    }

    /** A phone with the switch on that can be asked now, or else one whose hotspot is known. */
    private fun offeredPhone(): DeviceSnapshot? {
        val allowed = Connect.registry.snapshots.value.filter { it.isPaired && it.isHotspotAllowed }
        return allowed.firstOrNull { snapshot -> Connect.registry.find(snapshot.id)?.let(::canAsk) == true }
            ?: allowed.firstOrNull { Connect.registry.hotspotOf(it.id) != null }
    }

    private fun canAsk(device: Device): Boolean = device.isReachable && device.canReceive(PacketTypes.ELO_HOTSPOT_REQUEST)

    private fun ask(device: Device) {
        askedPhone = device.id
        notifier.showAsking(device.name)
        device.send(Packet.create(PacketTypes.ELO_HOTSPOT_REQUEST) { put("start", true) })
    }

    private fun onHotspot(device: Device, packet: Packet) {
        answers[packet.string("state")]?.invoke(device, packet)
    }

    /** Kept for next time (only with the switch on); joined now if this computer asked for it. */
    private fun onReady(device: Device, network: HotspotCredentials) {
        Connect.registry.saveHotspot(device.id, network)
        if (askedPhone != device.id) return
        askedPhone = null
        join(device.id, device.name, network)
    }

    private fun notifyIfAsked(device: Device, show: () -> Unit) {
        if (askedPhone == device.id) show()
    }

    private fun onPhoneHotspotOff(device: Device) {
        if (joiner.joinedPhone != device.id) return
        main.post { leave(device.id) }
    }

    private fun join(phoneId: String, phoneName: String, network: HotspotCredentials) {
        main.post {
            joiner.join(phoneId, network) { isStarted -> onJoinResult(phoneId, phoneName, isStarted) }
        }
    }

    private fun onJoinResult(phoneId: String, phoneName: String, isStarted: Boolean) {
        Log.i(TAG, "joining the hotspot of $phoneName: $isStarted")
        RESULTS.getValue(isStarted)(notifier, phoneId, phoneName)
    }

    private fun leave(phoneId: String) {
        if (joiner.joinedPhone != phoneId) return
        joiner.leave()
        notifier.cancel()
        refreshOffer()
    }

    private companion object {
        const val TAG = "CapivaConnect/Hotspot"
        const val STATE_READY = "ready"
        const val STATE_WAITING = "waiting"
        const val STATE_UNAVAILABLE = "unavailable"
        const val STATE_OFF = "off"

        val RESULTS: Map<Boolean, (HotspotNotifier, String, String) -> Unit> =
            mapOf(
                true to { notifier, phoneId, phoneName -> notifier.showJoined(phoneId, phoneName) },
                false to { notifier, _, phoneName -> notifier.showFailed(phoneName) },
            )
    }
}
