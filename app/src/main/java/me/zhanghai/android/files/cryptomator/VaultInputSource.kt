/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import org.deltavault.core.RemoteStore

/** Sequential adapter for the core's fixed-length source; it never retains plaintext itself. */
internal class VaultInputSource(
    private val input: InputStream,
    private val length: Long,
    private val progressIntervalMillis: Long = 0,
    private val progressListener: ((Long) -> Unit)? = null,
    private val checkpoint: (() -> Unit)? = null,
) : RemoteStore.Reader, VaultMemoryResource {
    private val closeLock = Any()
    @Volatile private var closed = false
    private var position = 0L
    private var pendingProgress = 0L
    private var lastProgressMillis = System.currentTimeMillis()
    private var complete = false

    override fun size(): Long {
        ensureOpen()
        if (length < 0) throw IOException("Input source size is unavailable")
        if (position == length) finish()
        return length
    }

    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        ensureOpen()
        RemoteStore.checkRange(this.length, position, destination, offset, length)
        if (position != this.position) throw IOException("Input source must be read sequentially")
        var used = 0
        var zeroReads = 0
        while (used < length) {
            ensureOpen()
            checkpoint?.invoke()
            val count = try {
                input.read(destination, offset + used, length - used)
            } finally {
                checkpoint?.invoke()
            }
            ensureOpen()
            if (count < 0) throw IOException("Input source ended before its declared size")
            if (count == 0) {
                if (++zeroReads > MAX_ZERO_READS) throw IOException("Input source made no progress")
                continue
            }
            zeroReads = 0
            used += count
            this.position += count
            pendingProgress += count
            val now = System.currentTimeMillis()
            if (progressListener != null && now - lastProgressMillis >= progressIntervalMillis) {
                progressListener.invoke(pendingProgress)
                pendingProgress = 0
                lastProgressMillis = now
            }
        }
        if (this.position == this.length) finish()
    }

    private fun finish() {
        if (complete) return
        ensureOpen()
        checkpoint?.invoke()
        val extra = try {
            input.read()
        } finally {
            checkpoint?.invoke()
        }
        ensureOpen()
        if (extra != -1) throw IOException("Input source exceeds its declared size")
        if (pendingProgress > 0 || length == 0L) progressListener?.invoke(pendingProgress)
        pendingProgress = 0
        complete = true
    }

    override fun close() {
        val shouldClose = synchronized(closeLock) {
            if (closed) false else {
                closed = true
                true
            }
        }
        if (!shouldClose) return
        try {
            input.close()
        } catch (_: IOException) {
            // Revocation and cleanup must continue even if a source provider fails to close.
        }
    }

    override fun revoke() = close()

    private fun ensureOpen() {
        if (closed) throw IOException("Input source is closed")
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    private companion object {
        const val MAX_ZERO_READS = 64
    }
}
