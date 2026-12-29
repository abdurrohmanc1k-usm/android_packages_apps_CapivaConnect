// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.screen

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ScreenShare
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.R
import org.lineageos.capivaconnect.ui.CapivaConnectTheme

/**
 * Asks the person whether a phone may see (and control) this screen, every time unless they tick
 * "Remember this phone". No answer within a minute, Back or a tap outside count as no.
 */
class ScreenConsentActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private var request: ScreenRequest? = null
    private val timeout = Runnable { answer(isAllowed = false, isRemembered = false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val asked = ScreenRequest.from(intent) ?: return finish()
        request = asked
        current = this
        main.postDelayed(timeout, TIMEOUT_MS)
        setContent { CapivaConnectTheme { ConsentDialog(asked.deviceName, ::answer) } }
    }

    override fun onDestroy() {
        answer(isAllowed = false, isRemembered = false)
        if (current === this) current = null
        super.onDestroy()
    }

    /** Answers once: the first answer wins, the rest (timeout, closing) do nothing. */
    private fun answer(isAllowed: Boolean, isRemembered: Boolean) {
        val asked = request ?: return
        request = null
        main.removeCallbacks(timeout)
        Connect.plugins.get<ScreenSharePlugin>().onConsent(asked, isAllowed, isRemembered)
        finish()
    }

    companion object {
        private const val TIMEOUT_MS = 60_000L

        @Volatile private var current: ScreenConsentActivity? = null

        /** Closes the open dialog of [deviceId] as a no. */
        fun cancelFor(deviceId: String) {
            Handler(Looper.getMainLooper()).post {
                current?.takeIf { it.request?.deviceId == deviceId }?.answer(isAllowed = false, isRemembered = false)
            }
        }

        fun intent(context: Context, request: ScreenRequest): Intent =
            request.putInto(Intent(context, ScreenConsentActivity::class.java)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

@Composable
private fun ConsentDialog(phone: String, onAnswer: (isAllowed: Boolean, isRemembered: Boolean) -> Unit) {
    var isRemembered by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = { onAnswer(false, false) },
        icon = { Icon(Icons.AutoMirrored.Filled.ScreenShare, contentDescription = null) },
        title = { Text(stringResource(R.string.screen_consent_title, phone)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.screen_consent_text))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = isRemembered, onCheckedChange = { isRemembered = it })
                    Text(stringResource(R.string.screen_consent_remember))
                }
            }
        },
        confirmButton = { TextButton(onClick = { onAnswer(true, isRemembered) }) { Text(stringResource(R.string.screen_consent_allow)) } },
        dismissButton = { TextButton(onClick = { onAnswer(false, false) }) { Text(stringResource(R.string.screen_consent_deny)) } },
    )
}
