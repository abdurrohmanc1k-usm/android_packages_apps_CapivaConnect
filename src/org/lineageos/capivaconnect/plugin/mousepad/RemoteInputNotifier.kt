// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.mousepad

import android.app.Notification
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.R
import org.lineageos.capivaconnect.core.NotificationChannels
import org.lineageos.capivaconnect.core.Notifier
import org.lineageos.capivaconnect.device.Device
import org.lineageos.capivaconnect.ui.SettingsActivity

/**
 * Remote control's notifications: an ongoing one while a phone controls this computer (with a
 * Turn off button), and a request when a phone that is not allowed tries to.
 */
class RemoteInputNotifier(private val context: Context) {
    fun showControlling(device: Device) {
        val requestCode = device.id.hashCode()
        val turnOff = Notifier.broadcastIntent(context, requestCode + 1, RemoteInputActionReceiver.intent(context, device.id, isAllowed = false))
        val notification =
            Notification.Builder(context, NotificationChannels.REMOTE_INPUT)
                .setSmallIcon(R.drawable.ic_phone_link)
                .setContentTitle(context.getString(R.string.remote_input_active_title, device.name))
                .setContentText(context.getString(R.string.remote_input_active_text))
                .setContentIntent(openSettings(requestCode))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.remote_input_turn_off), turnOff).build())
                .build()
        Notifier.show(context, TAG_ACTIVE, requestCode, notification)
    }

    fun cancelControlling(deviceId: String) = Notifier.cancel(context, TAG_ACTIVE, deviceId.hashCode())

    fun showRequest(device: Device) {
        val requestCode = device.id.hashCode()
        val allow = Notifier.broadcastIntent(context, requestCode + 2, RemoteInputActionReceiver.intent(context, device.id, isAllowed = true))
        val notification =
            Notification.Builder(context, NotificationChannels.PAIRING)
                .setSmallIcon(R.drawable.ic_phone_link)
                .setContentTitle(context.getString(R.string.remote_input_request_title, device.name))
                .setContentText(context.getString(R.string.remote_input_request_text))
                .setContentIntent(openSettings(requestCode))
                .setAutoCancel(true)
                .setTimeoutAfter(REQUEST_TIMEOUT_MS)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.remote_input_allow), allow).build())
                .build()
        Notifier.show(context, TAG_REQUEST, requestCode, notification)
    }

    fun cancelRequest(deviceId: String) = Notifier.cancel(context, TAG_REQUEST, deviceId.hashCode())

    private fun openSettings(requestCode: Int) = Notifier.activityIntent(context, requestCode, Intent(context, SettingsActivity::class.java))

    private companion object {
        const val TAG_ACTIVE = "remote_input"
        const val TAG_REQUEST = "remote_input_request"
        const val REQUEST_TIMEOUT_MS = 60_000L
    }
}

/** Allow (from the request) and Turn off (while controlling): the same per-phone switch as the settings. */
class RemoteInputActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val deviceId = intent.getStringExtra(EXTRA_DEVICE) ?: return
        val isAllowed = intent.getBooleanExtra(EXTRA_ALLOWED, false)
        Handler(Looper.getMainLooper()).post { Connect.plugins.get<MousePadPlugin>().setAllowed(deviceId, isAllowed) }
    }

    companion object {
        private const val EXTRA_DEVICE = "device"
        private const val EXTRA_ALLOWED = "allowed"

        fun intent(context: Context, deviceId: String, isAllowed: Boolean): Intent =
            Intent(context, RemoteInputActionReceiver::class.java).putExtra(EXTRA_DEVICE, deviceId).putExtra(EXTRA_ALLOWED, isAllowed)
    }
}
