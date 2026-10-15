/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.IOException
import java.io.InputStream

/** Limits decompressed bytes independently of archive header metadata. */
internal class ExpandedSizeLimitedInputStream(
    private val input: InputStream,
    private val maxBytes: Long = ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE,
    private val expansionBudget: ArchiveExpansionBudget? = null
) : InputStream() {
    private var bytesRead = 0L
    private val oneByteBuffer = ByteArray(1)

    init {
        require(maxBytes >= 0)
    }

    override fun read(): Int {
        val read = read(oneByteBuffer, 0, 1)
        return if (read == -1) -1 else oneByteBuffer[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (offset < 0 || length < 0 || length > buffer.size - offset) {
            throw IndexOutOfBoundsException()
        }
        if (length == 0) return 0
        val remainingBytes = maxBytes - bytesRead
        if (remainingBytes == 0L) {
            return readPastLimit("Archive entry exceeds the maximum expanded size of $maxBytes bytes")
        }
        val bytesToRead = minOf(length.toLong(), remainingBytes).toInt()
        val budgetBytes = expansionBudget?.reserve(bytesToRead) ?: bytesToRead
        if (budgetBytes == 0) {
            return readPastLimit("Archive exceeds the maximum total expanded size")
        }
        val read = try {
            input.read(buffer, offset, budgetBytes)
        } catch (e: Throwable) {
            expansionBudget?.release(budgetBytes)
            throw e
        }
        if (read > 0) {
            bytesRead += read
            expansionBudget?.release(budgetBytes - read)
        } else {
            expansionBudget?.release(budgetBytes)
        }
        return read
    }

    private fun readPastLimit(message: String): Int {
        if (input.read() == -1) return -1
        throw IOException(message)
    }

    override fun close() = input.close()
}

/** Shared cumulative decompression allowance for all streams from one archive file system. */
internal class ArchiveExpansionBudget(
    private val maxBytes: Long = ArchiveLimits.MAX_ARCHIVE_EXPANDED_SIZE
) {
    private var bytesReserved = 0L

    @Synchronized
    fun reserve(requested: Int): Int {
        val reserved = minOf(requested.toLong(), maxBytes - bytesReserved).coerceAtLeast(0).toInt()
        bytesReserved += reserved
        return reserved
    }

    @Synchronized
    fun release(bytes: Int) {
        bytesReserved -= bytes
    }
}
