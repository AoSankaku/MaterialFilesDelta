/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.system.OsConstants
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import me.zhanghai.android.libarchive.ArchiveException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class WriteArchiveBufferTest {
    @Test
    fun writeByteArrayFully_handlesShortWritesAndHonorsOffset() {
        val source = byteArrayOf(10, 11, 12, 13, 14, 15, 16)
        val destination = ByteArrayOutputStream()

        writeByteArrayFully(source, 2, 3) { buffer ->
            val bytes = ByteArray(minOf(2, buffer.remaining()))
            buffer.get(bytes)
            destination.write(bytes)
        }

        assertArrayEquals(byteArrayOf(12, 13, 14), destination.toByteArray())
    }

    @Test
    fun writeByteBufferFully_failsWhenWriteMakesNoProgress() {
        val buffer = ByteBuffer.wrap(byteArrayOf(1))

        assertThrows(IOException::class.java) {
            writeByteBufferFully(buffer) { /* Simulate a zero-byte write. */ }
        }
    }

    @Test
    fun writeByteBufferFully_stopsWhenThreadIsInterrupted() {
        val buffer = ByteBuffer.wrap(byteArrayOf(1))
        Thread.currentThread().interrupt()

        try {
            assertThrows(InterruptedIOException::class.java) {
                writeByteBufferFully(buffer) { it.get() }
            }
            assertEquals(0, buffer.position())
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun archiveInterruptedWriteIsUnwrappedForJobCancellation() {
        val interrupted = InterruptedIOException("cancelled")
        val exception = ArchiveException(OsConstants.EINTR, "archive write", interrupted)

        assertSame(interrupted, exception.toWriteIOException())
    }

    @Test
    fun archiveNonInterruptedWriteRemainsAnIOException() {
        val exception = ArchiveException(OsConstants.EINTR + 1, "write failed")

        assertSame(exception, exception.toWriteIOException())
    }
}
