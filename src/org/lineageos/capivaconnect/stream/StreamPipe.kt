// SPDX-License-Identifier: GPL-3.0-or-later
// Adapted from CapivaConnect for Android's (formerly Elo) StreamPipe by Mateus Seiboth.
package org.lineageos.capivaconnect.stream

import android.os.SystemClock
import java.io.InputStream
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Between the encoder (which makes blocks) and the `-1` payload (which reads an `InputStream`).
 * The queue is measured in time: once its oldest block waited [maxDelayMs], a block that is not a
 * key frame is dropped, and a key frame replaces everything still waiting (it starts a new picture,
 * so nothing before it is needed). The viewer sees a short jump instead of a growing delay.
 */
class StreamPipe(private val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS) : InputStream() {
    private class Block(val bytes: ByteArray, val queuedAt: Long)

    private val queue = LinkedBlockingDeque<Block>()
    private val closed = AtomicBoolean(false)
    private var current: ByteArray? = null
    private var offset = 0

    val isClosed: Boolean
        get() = closed.get()

    /** False when the block was dropped (the queue is late and it was not a key frame). */
    fun offer(bytes: ByteArray, isKeyFrame: Boolean): Boolean {
        if (closed.get()) return false
        val now = SystemClock.elapsedRealtime()
        val isLate = queue.peekFirst()?.let { now - it.queuedAt > maxDelayMs } ?: false
        if (isLate && !isKeyFrame) return false
        if (isLate) queue.clear()
        queue.offerLast(Block(bytes, now))
        return true
    }

    override fun read(): Int {
        val buffer = ByteArray(1)
        return if (read(buffer, 0, 1) < 0) -1 else buffer[0].toInt() and 0xFF
    }

    override fun read(buffer: ByteArray, off: Int, len: Int): Int {
        val block = nextBlock() ?: return -1
        val count = minOf(len, block.size - offset)
        System.arraycopy(block, offset, buffer, off, count)
        offset += count
        if (offset >= block.size) current = null
        return count
    }

    private fun nextBlock(): ByteArray? {
        current?.let { return it }
        while (true) {
            val block = queue.pollFirst(POLL_MS, TimeUnit.MILLISECONDS)
            if (block != null) {
                current = block.bytes
                offset = 0
                return block.bytes
            }
            if (closed.get()) return null
        }
    }

    override fun close() {
        closed.set(true)
    }

    private companion object {
        const val DEFAULT_MAX_DELAY_MS = 150L
        const val POLL_MS = 200L
    }
}
