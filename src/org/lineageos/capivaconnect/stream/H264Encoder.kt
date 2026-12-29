// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from CapivaConnect for Android's (formerly Elo) H264Encoder by Mateus Seiboth.
package org.lineageos.capivaconnect.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import android.view.Surface
import kotlin.concurrent.thread
import org.lineageos.capivaconnect.core.runQuietly

/**
 * H.264 encoder fed through a `Surface`, tuned for a live screen: no B frames, low latency, a key
 * frame every 2 s, and the last frame repeated after 100 ms without change, so a still desktop
 * costs almost nothing and a viewer that joins late still gets a picture. MediaCodec's output is
 * Annex-B already; SPS and PPS go again in front of every key frame, and an access unit delimiter
 * after every frame, so a viewer that splits at start codes has the whole frame at once instead of
 * waiting for the next one.
 */
class H264Encoder private constructor(
    private val codec: MediaCodec,
    val inputSurface: Surface,
    private val output: StreamPipe,
) {
    @Volatile private var isRunning = true
    private var config: ByteArray? = null
    private var isWaitingForKeyFrame = false

    private fun startDraining() {
        thread(name = "CapivaConnect/H264", isDaemon = true) { drainLoop() }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (isRunning && !output.isClosed) {
                val index = codec.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US)
                if (index < 0) continue
                val buffer = codec.getOutputBuffer(index)
                val bytes = ByteArray(info.size).also { buffer?.position(info.offset); buffer?.get(it) }
                codec.releaseOutputBuffer(index, false)
                deliver(bytes, info.flags)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            }
        } catch (error: IllegalStateException) {
            Log.i(TAG, "encoder stopped: ${error.message}")
        }
    }

    private fun deliver(bytes: ByteArray, flags: Int) {
        if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
            config = bytes
            return
        }
        val isKey = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
        // After a drop, the next frames refer to what went missing: wait for the next key frame.
        if (isWaitingForKeyFrame && !isKey) return
        val block = (if (isKey) (config ?: ByteArray(0)) + bytes else bytes) + ACCESS_UNIT_DELIMITER
        isWaitingForKeyFrame = !output.offer(block, isKey)
        if (isWaitingForKeyFrame) requestKeyFrame()
    }

    fun requestKeyFrame() {
        runQuietly { codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        runQuietly { codec.signalEndOfInputStream() }
        runQuietly { codec.stop() }
        runQuietly { codec.release() }
        runQuietly { inputSurface.release() }
        output.close()
    }

    companion object {
        private const val TAG = "CapivaConnect/H264"
        private const val DEQUEUE_TIMEOUT_US = 100_000L
        private const val KEY_FRAME_INTERVAL_S = 2
        private const val REPEAT_AFTER_US = 100_000L

        /** NAL type 9, any picture type: the next frame starts here. */
        private val ACCESS_UNIT_DELIMITER = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())

        /** This computer's VA-API encoder first, the software one when it cannot take the format. */
        private val ENCODERS = listOf("c2.pc.avc.encoder", "c2.android.avc.encoder")

        /** The first encoder that takes the format, started; null when none does. */
        fun start(width: Int, height: Int, fps: Int, bitrate: Int, output: StreamPipe): H264Encoder? {
            val format = buildFormat(width, height, fps, bitrate)
            val codec = ENCODERS.firstNotNullOfOrNull { name -> configure(name, format) } ?: return null
            val encoder = H264Encoder(codec, codec.createInputSurface(), output)
            codec.start()
            encoder.startDraining()
            return encoder
        }

        private fun configure(name: String, format: MediaFormat): MediaCodec? {
            val codec = runCatching { MediaCodec.createByCodecName(name) }.getOrNull() ?: return null
            return runCatching { codec.apply { configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) } }
                .onFailure {
                    Log.w(TAG, "$name refused ${format.getInteger(MediaFormat.KEY_WIDTH)}x${format.getInteger(MediaFormat.KEY_HEIGHT)}", it)
                    runQuietly { codec.release() }
                }
                .getOrNull()
        }

        private fun buildFormat(width: Int, height: Int, fps: Int, bitrate: Int): MediaFormat =
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, KEY_FRAME_INTERVAL_S)
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, REPEAT_AFTER_US)
            }
    }
}
