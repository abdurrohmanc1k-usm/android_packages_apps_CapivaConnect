// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.hotspot

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import org.lineageos.capivaconnect.core.HotspotCredentials

/**
 * Joins a phone's hotspot and forgets it afterwards, as the platform app it is (NETWORK_SETTINGS:
 * `addNetwork`, `connect` and `forget` without asking). The network is metered. Which phone and
 * which saved network are kept in preferences, so a restart in the middle still forgets it.
 */
class WifiJoiner(context: Context) {
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The phone whose hotspot this computer joined, until it is forgotten. */
    val joinedPhone: String?
        get() = prefs.getString(KEY_PHONE, null)

    private val joinedNetwork: Int
        get() = prefs.getInt(KEY_NETWORK, WifiConfiguration.INVALID_NETWORK_ID)

    /** Joins [network]; [onResult] says whether the connection started (on the main thread). */
    fun join(phoneId: String, network: HotspotCredentials, onResult: (Boolean) -> Unit) {
        leave()
        turnWifiOn()
        @Suppress("DEPRECATION")
        val networkId = wifi.addNetwork(buildConfig(network))
        if (networkId < 0) return onResult(false)
        prefs.edit().putString(KEY_PHONE, phoneId).putInt(KEY_NETWORK, networkId).putBoolean(KEY_CONNECTED, false).apply()
        wifi.connect(
            networkId,
            object : WifiManager.ActionListener {
                override fun onSuccess() = onResult(true)

                override fun onFailure(reason: Int) {
                    leave()
                    onResult(false)
                }
            },
        )
    }

    /** Forgets the joined hotspot, if any: Wi-Fi goes back to the saved networks. */
    fun leave() {
        val networkId = joinedNetwork
        prefs.edit().clear().apply()
        if (networkId >= 0) wifi.forget(networkId, null)
    }

    fun leaveIfJoinedTo(phoneId: String) {
        if (joinedPhone == phoneId) leave()
    }

    /**
     * After a network change: notes when Wi-Fi is on the hotspot, and forgets it once Wi-Fi left it
     * (hotspot off, out of range, another network). Before the first connection nothing is forgotten
     * unless [isStarting] (a restart found an attempt that never finished). True when it forgot it.
     */
    fun forgetIfLeft(isStarting: Boolean = false): Boolean {
        val networkId = joinedNetwork
        if (networkId < 0) return false
        @Suppress("DEPRECATION")
        val current = wifi.connectionInfo?.networkId
        if (current == networkId) {
            prefs.edit().putBoolean(KEY_CONNECTED, true).apply()
            return false
        }
        if (!isStarting && !prefs.getBoolean(KEY_CONNECTED, false)) return false
        leave()
        return true
    }

    @Suppress("DEPRECATION")
    private fun turnWifiOn() {
        if (!wifi.isWifiEnabled) wifi.setWifiEnabled(true)
    }

    private fun buildConfig(network: HotspotCredentials): WifiConfiguration =
        WifiConfiguration().apply {
            SSID = quoted(network.ssid)
            setSecurityParams(SECURITY_TYPES[network.security] ?: WifiConfiguration.SECURITY_TYPE_PSK)
            network.password.takeIf { network.security != HotspotCredentials.SECURITY_OPEN }?.let { preSharedKey = quoted(it) }
            // A phone's mobile data: apps hold back big downloads.
            meteredOverride = WifiConfiguration.METERED_OVERRIDE_METERED
        }

    private fun quoted(text: String): String = "\"$text\""

    private companion object {
        const val PREFS = "hotspot_joined"
        const val KEY_PHONE = "phone"
        const val KEY_NETWORK = "network"
        const val KEY_CONNECTED = "connected"

        val SECURITY_TYPES =
            mapOf(
                HotspotCredentials.SECURITY_WPA2 to WifiConfiguration.SECURITY_TYPE_PSK,
                HotspotCredentials.SECURITY_WPA3 to WifiConfiguration.SECURITY_TYPE_SAE,
                HotspotCredentials.SECURITY_OPEN to WifiConfiguration.SECURITY_TYPE_OPEN,
            )
    }
}
