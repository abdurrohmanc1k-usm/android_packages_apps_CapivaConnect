// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.hotspot

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import org.lineageos.capivaconnect.core.runQuietly

/**
 * Whether this computer has internet: a default network the system validated. Losing it is reported
 * after [OFFLINE_AFTER_MS], so a Wi-Fi roam or a reconnect does not pop an offer; getting it back is
 * reported at once. [onNetworkChanged] runs on every change of the default network (main thread).
 */
class InternetWatch(
    context: Context,
    private val onInternet: (hasInternet: Boolean) -> Unit,
    private val onNetworkChanged: () -> Unit,
) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var hasInternet = true
    private val reportOffline =
        Runnable {
            hasInternet = false
            onInternet(false)
        }

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                update(capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            }

            override fun onLost(network: Network) = update(false)
        }

    fun start() {
        hasInternet = true
        main.postDelayed(reportOffline, OFFLINE_AFTER_MS)
        connectivity.registerDefaultNetworkCallback(callback, main)
    }

    fun stop() {
        main.removeCallbacks(reportOffline)
        runQuietly { connectivity.unregisterNetworkCallback(callback) }
    }

    private fun update(isValidated: Boolean) {
        onNetworkChanged()
        main.removeCallbacks(reportOffline)
        if (!isValidated) {
            main.postDelayed(reportOffline, OFFLINE_AFTER_MS)
            return
        }
        if (hasInternet) return
        hasInternet = true
        onInternet(true)
    }

    private companion object {
        const val OFFLINE_AFTER_MS = 15_000L
    }
}
