// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.hotspot

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.R
import org.lineageos.capivaconnect.core.NotificationChannels
import org.lineageos.capivaconnect.core.Notifier
import org.lineageos.capivaconnect.hub.BatteryStatus
import org.lineageos.capivaconnect.hub.SignalStatus

/**
 * Instant hotspot's notifications, one at a time (each replaces the last): the offer with Connect,
 * asking the phone, turn on the hotspot, not set up, connected with Disconnect, and couldn't connect.
 */
class HotspotNotifier(private val context: Context) {
    /** The offer: the phone's battery and signal when known, Connect. */
    fun showOffer(phoneId: String, phoneName: String, isReachable: Boolean, battery: BatteryStatus?, signal: SignalStatus?) {
        val details = listOfNotNull(battery?.let(::describeBattery), signal?.let(::describeSignal))
        val hint = context.getString(HINTS.getValue(isReachable))
        val text = (details + hint).joinToString(" ")
        val connect = action(R.string.hotspot_connect, HotspotActionReceiver.intent(context, phoneId, HotspotActionReceiver.ACTION_CONNECT), phoneId)
        show(context.getString(R.string.hotspot_offer_title, phoneName), text, listOf(connect))
    }

    fun showAsking(phoneName: String) = show(context.getString(R.string.hotspot_asking_title, phoneName), context.getString(R.string.hotspot_asking_text))

    fun showTurnOn(phoneName: String) = show(context.getString(R.string.hotspot_turn_on_title, phoneName), context.getString(R.string.hotspot_turn_on_text))

    fun showNotSetUp(phoneName: String) = show(context.getString(R.string.hotspot_not_set_up_title, phoneName), context.getString(R.string.hotspot_not_set_up_text))

    fun showFailed(phoneName: String) = show(context.getString(R.string.hotspot_failed_title, phoneName), context.getString(R.string.hotspot_failed_text))

    fun showJoined(phoneId: String, phoneName: String) {
        val disconnect = action(R.string.hotspot_disconnect, HotspotActionReceiver.intent(context, phoneId, HotspotActionReceiver.ACTION_DISCONNECT), phoneId)
        show(context.getString(R.string.hotspot_joined_title, phoneName), context.getString(R.string.hotspot_joined_text), listOf(disconnect), isOngoing = true)
    }

    fun cancel() = Notifier.cancel(context, TAG, ID)

    private fun describeBattery(battery: BatteryStatus): String? = battery.charge.takeIf { it >= 0 }?.let { context.getString(R.string.hotspot_battery, it) }

    private fun describeSignal(signal: SignalStatus): String =
        signal.network.takeIf { it.isNotEmpty() }?.let { context.getString(R.string.hotspot_signal_network, it, signal.level) }
            ?: context.getString(R.string.hotspot_signal, signal.level)

    private fun action(label: Int, intent: Intent, phoneId: String): Notification.Action {
        val pending = Notifier.broadcastIntent(context, phoneId.hashCode() + label, intent)
        return Notification.Action.Builder(null, context.getString(label), pending).build()
    }

    private fun show(title: String, text: String, actions: List<Notification.Action> = emptyList(), isOngoing: Boolean = false) {
        val notification =
            Notification.Builder(context, NotificationChannels.HOTSPOT)
                .setSmallIcon(R.drawable.ic_phone_link)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setOngoing(isOngoing)
                .setOnlyAlertOnce(true)
                .apply { actions.forEach { addAction(it) } }
                .build()
        Notifier.show(context, TAG, ID, notification)
    }

    private companion object {
        const val TAG = "hotspot"
        const val ID = 1

        /** In reach, the phone is asked; out of reach, the person turns its hotspot on. */
        val HINTS = mapOf(true to R.string.hotspot_offer_reachable, false to R.string.hotspot_offer_unreachable)
    }
}

/** Connect (on the offer) and Disconnect (while connected). */
class HotspotActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val phoneId = intent.getStringExtra(EXTRA_PHONE) ?: return
        val plugin = Connect.plugins.get<HotspotPlugin>()
        ACTIONS[intent.action]?.invoke(plugin, phoneId)
    }

    companion object {
        const val ACTION_CONNECT = "org.lineageos.capivaconnect.action.HOTSPOT_CONNECT"
        const val ACTION_DISCONNECT = "org.lineageos.capivaconnect.action.HOTSPOT_DISCONNECT"
        private const val EXTRA_PHONE = "phone"

        private val ACTIONS: Map<String, (HotspotPlugin, String) -> Unit> =
            mapOf(ACTION_CONNECT to HotspotPlugin::connect, ACTION_DISCONNECT to HotspotPlugin::disconnect)

        fun intent(context: Context, phoneId: String, action: String): Intent =
            Intent(context, HotspotActionReceiver::class.java).setAction(action).putExtra(EXTRA_PHONE, phoneId)
    }
}
