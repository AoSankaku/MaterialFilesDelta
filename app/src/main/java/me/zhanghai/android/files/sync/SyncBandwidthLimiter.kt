/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.InterruptedIOException
import me.zhanghai.android.files.provider.common.NetworkTransferControl

/** One shared, monotonic budget for downloads and uploads, including DAV's asynchronous pump. */
internal class SyncBandwidthLimiter(
    private val limitMbps: () -> Int,
    private val cancelled: () -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val sleepNanos: (Long) -> Unit = { Thread.sleep(it / 1_000_000, (it % 1_000_000).toInt()) }
) : NetworkTransferControl {
    private val lock = Any()
    private var nextNanos = 0L
    private var previousLimit = -1

    override fun checkCancelled() = cancelled()

    override fun acquire(bytes: Int) {
        require(bytes >= 0)
        checkCancelled()
        if (bytes == 0) return
        val deadline = synchronized(lock) {
            val limit = limitMbps()
            require(limit in 0..10000)
            val now = nanoTime()
            if (limit != previousLimit) {
                previousLimit = limit
                nextNanos = now
            }
            if (limit == 0) return
            // Mbps is decimal megabits, not MiB/s. Avoid granting burst credit after idle time.
            nextNanos = maxOf(nextNanos, now) + (bytes.toLong() * 8000 + limit - 1) / limit
            nextNanos
        }
        while (true) {
            checkCancelled()
            val remaining = deadline - nanoTime()
            if (remaining <= 0) return
            try {
                sleepNanos(remaining.coerceAtMost(100_000_000))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException().apply { initCause(e) }
            }
        }
    }
}
