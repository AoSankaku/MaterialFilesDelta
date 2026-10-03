/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VaultInputSourceTest {
    @Test
    fun streamsLargeInputsThroughBoundedReadsAndVerifiesEof() {
        val sourceSize = 16L * 1024 * 1024 + 37
        val input = GeneratedInputStream(sourceSize)
        val source = VaultInputSource(input, sourceSize)
        val buffer = ByteArray(64 * 1024)
        try {
            assertEquals(sourceSize, source.size())
            var position = 0L
            while (position < sourceSize) {
                val count = minOf(buffer.size.toLong(), sourceSize - position).toInt()
                source.readFully(position, buffer, 0, count)
                for (index in 0 until count step 4093) {
                    assertEquals(((position + index) % 251).toByte(), buffer[index])
                }
                assertEquals(((position + count - 1) % 251).toByte(), buffer[count - 1])
                buffer.fill(0, 0, count)
                position += count
            }
            assertTrue("reader asks the input for bounded chunks", input.maximumRequestedRead <= buffer.size)
            assertEquals(sourceSize, input.bytesRead)
        } finally {
            buffer.fill(0)
            source.close()
        }
    }

    @Test
    fun rejectsShortAndLongFixedLengthInputs() {
        val short = VaultInputSource(ByteArrayInputStream(byteArrayOf(1, 2)), 3)
        try {
            short.readFully(0, ByteArray(3), 0, 3)
            fail("short source must fail")
        } catch (_: IOException) {
        } finally {
            short.close()
        }

        val long = VaultInputSource(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 2)
        try {
            long.readFully(0, ByteArray(2), 0, 2)
            fail("long source must fail before it can be published")
        } catch (_: IOException) {
        } finally {
            long.close()
        }
    }

    @Test
    fun checksInterruptAfterSuccessfulReadAndPreservesStatus() {
        val input = object : InputStream() {
            override fun read(): Int = -1

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                buffer[offset] = 7
                Thread.currentThread().interrupt()
                return 1
            }
        }
        val source = VaultInputSource(input, 1)
        try {
            try {
                source.readFully(0, ByteArray(1), 0, 1)
                fail("a successful read followed by interruption must be rejected")
            } catch (_: InterruptedIOException) {
                assertTrue("checking interruption must preserve its status", Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
            source.close()
        }
    }

    private class GeneratedInputStream(private val size: Long) : InputStream() {
        var bytesRead = 0L
            private set
        var maximumRequestedRead = 0
            private set

        override fun read(): Int {
            if (bytesRead == size) return -1
            return ((bytesRead++ % 251).toInt())
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            maximumRequestedRead = maxOf(maximumRequestedRead, length)
            if (bytesRead == size) return -1
            val count = minOf(length.toLong(), size - bytesRead).toInt()
            for (index in 0 until count) buffer[offset + index] = ((bytesRead + index) % 251).toByte()
            bytesRead += count
            return count
        }
    }
}
