/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.common

import java.io.FilterInputStream
import java.io.InputStream

/** Opt-in payload control, captured by streams/channels before asynchronous provider work. */
interface NetworkTransferControl {
    fun checkCancelled()
    fun acquire(bytes: Int)
}

object NetworkTransferContext {
    private val local = ThreadLocal<NetworkTransferControl?>()
    val current: NetworkTransferControl? get() = local.get()

    fun <T> withControl(control: NetworkTransferControl, action: () -> T): T {
        val previous = local.get()
        local.set(control)
        try {
            return action()
        } finally {
            if (previous == null) local.remove() else local.set(previous)
        }
    }

    fun wrapInput(input: InputStream): InputStream {
        val control = current ?: return input
        return object : FilterInputStream(input) {
            override fun read(): Int {
                control.checkCancelled()
                return input.read().also { if (it != -1) control.acquire(1) }
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                control.checkCancelled()
                // Bound the payload received ahead of pacing, including provider copy fallbacks.
                return input.read(buffer, offset, length.coerceAtMost(64 * 1024)).also {
                    if (it > 0) control.acquire(it)
                }
            }

            override fun skip(count: Long): Long {
                val buffer = ByteArray(8192)
                var skipped = 0L
                while (skipped < count) {
                    val read = read(buffer, 0, (count - skipped).coerceAtMost(buffer.size.toLong()).toInt())
                    if (read == -1) break
                    skipped += read
                }
                return skipped
            }
        }
    }
}
