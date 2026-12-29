// SPDX-License-Identifier: GPL-3.0-or-later
package org.lineageos.capivaconnect.plugin.screen

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.IMediaProjectionManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.ServiceManager
import android.util.Log
import android.view.Display
import kotlin.math.roundToInt
import org.lineageos.capivaconnect.Connect
import org.lineageos.capivaconnect.R
import org.lineageos.capivaconnect.core.NotificationChannels
import org.lineageos.capivaconnect.core.runQuietly
import org.lineageos.capivaconnect.link.OutgoingPayload
import org.lineageos.capivaconnect.link.PayloadListener
import org.lineageos.capivaconnect.plugin.mousepad.InputRefusal
import org.lineageos.capivaconnect.plugin.mousepad.MousePadPlugin
import org.lineageos.capivaconnect.protocol.Packet
import org.lineageos.capivaconnect.protocol.PacketTypes
import org.lineageos.capivaconnect.stream.H264Encoder
import org.lineageos.capivaconnect.stream.StreamPipe

/**
 * One phone watching this computer's screen. A media projection of the main display (made here
 * with MANAGE_MEDIA_PROJECTION after the person agreed, so the status bar's screen sharing chip,
 * its Stop and the privacy indicator come with it) feeds a virtual display into the H.264 encoder,
 * whose stream goes to the phone as a `-1` payload, on its own TLS socket. A foreground service of
 * type `mediaProjection`, as the projection requires, with a notification that has Stop.
 *
 * It ends when the phone sends `stop` or goes away, the person taps Stop (here or on the chip),
 * Remote control of that phone is turned off, or this computer locks or switches user; the phone is
 * told why (`screen {streaming: false, reason}`). Everything runs on the main thread.
 */
class ScreenShareService : Service() {
    private class Session(
        val request: ScreenRequest,
        val projection: MediaProjection,
        val encoder: H264Encoder,
        val display: VirtualDisplay,
        val pipe: StreamPipe,
    )

    private val main = Handler(Looper.getMainLooper())
    private var session: Session? = null
    private val lockWatch = object : Runnable {
        override fun run() {
            if (!Connect.plugins.get<MousePadPlugin>().isSessionOpen()) return finish(InputRefusal.LOCKED.wire)
            main.postDelayed(this, LOCK_CHECK_MS)
        }
    }

    private val commands: Map<String, (Intent) -> Unit> =
        mapOf(
            ACTION_START to { intent -> ScreenRequest.from(intent)?.let(::begin) ?: finish(reason = null) },
            ACTION_STOP to { _ -> finish(ScreenSharePlugin.REASON_STOPPED) },
        )

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // The projection needs this foreground service type running before it starts.
        startForeground(NOTIFICATION_ID, buildNotification(ScreenRequest.from(intent)), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        intent?.let { commands[it.action]?.invoke(it) } ?: finish(reason = null)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        tearDown(ScreenSharePlugin.REASON_STOPPED)
        instance = null
        super.onDestroy()
    }

    private fun begin(request: ScreenRequest) {
        tearDown(reason = null)
        runCatching { open(request) }
            .onFailure {
                Log.e(TAG, "screen for ${request.deviceName} not started", it)
                finish(ScreenSharePlugin.REASON_STOPPED)
            }
    }

    private fun open(request: ScreenRequest) {
        val device = Connect.registry.find(request.deviceId) ?: return finish(reason = null)
        val shown = mainDisplay()
        val size = encodedSize(shown, request.maxSize)
        val pipe = StreamPipe()
        val encoder = H264Encoder.start(size.x, size.y, request.fps, request.bitrate, pipe) ?: error("no H.264 encoder takes ${size.x}x${size.y}")
        val projection = runCatching { createProjection() }.onFailure { encoder.stop() }.getOrThrow()
        // Stop on the status bar chip. A replaced session's projection stops too: only the current one ends this.
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                if (session?.projection === projection) finish(ScreenSharePlugin.REASON_STOPPED)
            }
        }, main)
        val dpi = resources.displayMetrics.densityDpi
        val display =
            projection.createVirtualDisplay(DISPLAY_NAME, size.x, size.y, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.inputSurface, null, null)
                ?: run {
                    encoder.stop()
                    projection.stop()
                    error("no virtual display")
                }
        session = Session(request, projection, encoder, display, pipe)
        activeDevice = request.deviceId
        shownDisplay = shown
        val packet =
            Packet.create(PacketTypes.ELO_SCREEN) {
                put("streaming", true)
                put("codec", "h264")
                put("width", size.x)
                put("height", size.y)
                put("displayId", shown.id)
            }
        device.sendWithPayload(packet, OutgoingPayload(-1) { pipe }, endOf(pipe))
        main.postDelayed(lockWatch, LOCK_CHECK_MS)
        Log.i(TAG, "screen ${size.x}x${size.y} to ${request.deviceName}")
    }

    /** The stream ended (the phone closed it or the network dropped): only this session's pipe counts. */
    private fun endOf(pipe: StreamPipe) =
        object : PayloadListener {
            override fun onFinished() {
                main.post { finishIfCurrent(pipe) }
            }

            override fun onFailed(error: Throwable) {
                main.post { finishIfCurrent(pipe) }
            }
        }

    private fun finishIfCurrent(pipe: StreamPipe) {
        if (session?.pipe !== pipe) return
        finish(ScreenSharePlugin.REASON_STOPPED)
    }

    /** A projection of the main display for this app, granted here: the person already agreed. */
    private fun createProjection(): MediaProjection {
        val manager = IMediaProjectionManager.Stub.asInterface(ServiceManager.getService(Context.MEDIA_PROJECTION_SERVICE))
        val token = manager.createProjection(Process.myUid(), packageName, MediaProjectionManager.TYPE_SCREEN_CAPTURE, false, Display.DEFAULT_DISPLAY)
        val data = Intent().putExtras(Bundle().apply { putBinder(MediaProjectionManager.EXTRA_MEDIA_PROJECTION, token.asBinder()) })
        return getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, data) ?: error("no media projection")
    }

    private fun mainDisplay(): ShownDisplay {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val real = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(real)
        return ShownDisplay(display.displayId, real.x, real.y)
    }

    /** The longest side at most [maxSize], both sides multiples of 8 (what the encoders take). */
    private fun encodedSize(shown: ShownDisplay, maxSize: Int): Point {
        val scale = minOf(1f, maxSize.toFloat() / maxOf(shown.width, shown.height))
        val width = ((shown.width * scale).roundToInt() / ALIGN) * ALIGN
        val height = ((shown.height * scale).roundToInt() / ALIGN) * ALIGN
        return Point(width, height)
    }

    private fun finish(reason: String?) {
        tearDown(reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Releases the session, if any, and tells the phone why when there is a reason. */
    private fun tearDown(reason: String?) {
        val ending = session ?: return
        session = null
        activeDevice = null
        shownDisplay = null
        main.removeCallbacks(lockWatch)
        runQuietly { ending.display.release() }
        ending.encoder.stop()
        runQuietly { ending.projection.stop() }
        reason?.let { Connect.plugins.get<ScreenSharePlugin>().sendStopped(ending.request.deviceId, it) }
        Log.i(TAG, "screen to ${ending.request.deviceName} ended: ${reason ?: "replaced"}")
    }

    private fun buildNotification(request: ScreenRequest?): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, ScreenShareService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val name = request?.deviceName ?: session?.request?.deviceName.orEmpty()
        return Notification.Builder(this, NotificationChannels.REMOTE_INPUT)
            .setSmallIcon(R.drawable.ic_phone_link)
            .setContentTitle(getString(R.string.screen_active_title, name))
            .setContentText(getString(R.string.screen_active_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, getString(R.string.screen_stop), stop).build())
            .build()
    }

    companion object {
        private const val TAG = "CapivaConnect/Screen"
        private const val NOTIFICATION_ID = 7301
        private const val ACTION_START = "org.lineageos.capivaconnect.action.SCREEN_START"
        private const val ACTION_STOP = "org.lineageos.capivaconnect.action.SCREEN_STOP"
        private const val DISPLAY_NAME = "CapivaConnect"
        private const val LOCK_CHECK_MS = 1_000L
        private const val ALIGN = 8

        /** The phone watching now, if any. */
        @Volatile var activeDevice: String? = null
            private set

        @Volatile private var shownDisplay: ShownDisplay? = null
        @Volatile private var instance: ScreenShareService? = null

        private val mainHandler = Handler(Looper.getMainLooper())

        fun start(context: Context, request: ScreenRequest) {
            context.startForegroundService(request.putInto(Intent(context, ScreenShareService::class.java).setAction(ACTION_START)))
        }

        /** Ends the view of [deviceId], if it is the one watching; [reason] null tells the phone nothing. */
        fun stopFor(deviceId: String, reason: String?) {
            mainHandler.post {
                if (activeDevice != deviceId) return@post
                instance?.finish(reason)
            }
        }

        fun stopAll() {
            mainHandler.post { instance?.finish(reason = null) }
        }

        fun requestKeyFrame(deviceId: String) {
            mainHandler.post { instance?.session?.takeIf { it.request.deviceId == deviceId }?.encoder?.requestKeyFrame() }
        }

        /** The display [deviceId] sees, while it is the one watching. */
        fun shownDisplayFor(deviceId: String): ShownDisplay? = shownDisplay.takeIf { activeDevice == deviceId }
    }
}
