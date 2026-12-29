// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.screen

import android.graphics.PointF
import android.view.KeyEvent
import org.lineageos.capivaconnect.plugin.mousepad.RemoteInputSession
import org.lineageos.capivaconnect.protocol.Packet

/** The display a viewer sees, in pixels: `x, y` from 0 to 1 become a point on it. */
data class ShownDisplay(val id: Int, val width: Int, val height: Int) {
    fun pointOf(packet: Packet): PointF? {
        val x = packet.fraction("x") ?: return null
        val y = packet.fraction("y") ?: return null
        return PointF(x * (width - 1), y * (height - 1))
    }
}

/**
 * `kdeconnect.elo.screen.input` on this computer: one strategy per `action`, all through the phone's
 * virtual mouse and keyboard. A packet with `text` and no action types it.
 */
object ScreenInput {
    private fun interface Action {
        fun apply(session: RemoteInputSession, display: ShownDisplay, packet: Packet)
    }

    private val actions: Map<String, Action> =
        mapOf(
            "down" to Action { session, display, packet -> display.pointOf(packet)?.let { session.pointAt(display.id, it); session.pressPrimary() } },
            "move" to Action { session, display, packet -> display.pointOf(packet)?.let { session.dragTo(display.id, it) } },
            "up" to Action { session, display, packet -> display.pointOf(packet)?.let { session.pointAt(display.id, it) }; session.releasePrimary() },
            "rightclick" to Action { session, display, packet -> display.pointOf(packet)?.let { session.pointAt(display.id, it); session.clickSecondary() } },
            "scroll" to Action { session, display, packet ->
                display.pointOf(packet)?.let { session.pointAt(display.id, it) }
                session.scrollBy(packet.number("dx"), packet.number("dy"))
            },
            "back" to Action { session, _, _ -> session.tapSystemKey(KeyEvent.KEYCODE_BACK) },
            "home" to Action { session, _, _ -> session.tapSystemKey(KeyEvent.KEYCODE_HOME) },
            "recents" to Action { session, _, _ -> session.tapSystemKey(KeyEvent.KEYCODE_APP_SWITCH) },
            "key" to Action { session, _, packet -> packet.string("key")?.let(NAMED_KEYS::get)?.let(session::tapKey) },
            TEXT to Action { session, _, packet -> packet.string("text")?.let(session::typeText) },
        )

    /** The keys `action: "key"` names (protocol/README.md of the phone app). */
    private val NAMED_KEYS =
        mapOf(
            "backspace" to KeyEvent.KEYCODE_DEL,
            "enter" to KeyEvent.KEYCODE_ENTER,
            "tab" to KeyEvent.KEYCODE_TAB,
            "escape" to KeyEvent.KEYCODE_ESCAPE,
            "left" to KeyEvent.KEYCODE_DPAD_LEFT,
            "right" to KeyEvent.KEYCODE_DPAD_RIGHT,
            "up" to KeyEvent.KEYCODE_DPAD_UP,
            "down" to KeyEvent.KEYCODE_DPAD_DOWN,
        )

    private const val TEXT = "text"

    fun apply(session: RemoteInputSession, display: ShownDisplay, packet: Packet) {
        val name = packet.string("action") ?: TEXT.takeIf { packet.has(TEXT) } ?: return
        actions[name]?.apply(session, display, packet)
    }
}

private fun Packet.number(key: String): Float = (body.opt(key) as? Number)?.toFloat() ?: 0f

private fun Packet.fraction(key: String): Float? = (body.opt(key) as? Number)?.toFloat()?.coerceIn(0f, 1f)
