// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.core

import org.json.JSONObject
import org.lineageos.capivaconnect.protocol.stringOf

/**
 * A phone's hotspot as the phone sent it (`kdeconnect.elo.hotspot {state: "ready"}`): kept in that
 * phone's pairing record so this computer can join it later even when the phone is out of reach.
 * [security] is the wire name: `wpa2`, `wpa3` or `open`.
 */
data class HotspotCredentials(val ssid: String, val password: String, val security: String) {
    fun toJson(): JSONObject = JSONObject().put("ssid", ssid).put("password", password).put("security", security)

    companion object {
        const val SECURITY_WPA2 = "wpa2"
        const val SECURITY_WPA3 = "wpa3"
        const val SECURITY_OPEN = "open"
        private val SECURITIES = setOf(SECURITY_WPA2, SECURITY_WPA3, SECURITY_OPEN)
        private const val MAX_SSID_BYTES = 32

        /** Null when the name is missing or too long, or a secured network has no password. */
        fun from(json: JSONObject?): HotspotCredentials? {
            if (json == null) return null
            val ssid = json.stringOf("ssid")?.takeIf { it.isNotEmpty() && it.toByteArray().size <= MAX_SSID_BYTES } ?: return null
            val security = json.stringOf("security")?.takeIf { it in SECURITIES } ?: SECURITY_WPA2
            val password = json.stringOf("password").orEmpty()
            if (security != SECURITY_OPEN && password.length < MIN_PASSWORD) return null
            return HotspotCredentials(ssid, password, security)
        }

        private const val MIN_PASSWORD = 8
    }
}
