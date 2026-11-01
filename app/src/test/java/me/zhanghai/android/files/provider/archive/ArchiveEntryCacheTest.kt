/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveEntryCacheTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun supportsRandomAccessAndDeletesItsCopyOnClose() {
        var inputClosed = false
        val cache = ArchiveEntryCache.open(temporaryFolder.root) {
            object : ByteArrayInputStream("nested archive".toByteArray()) {
                override fun close() {
                    inputClosed = true
                    super.close()
                }
            }
        }
        val channel = cache.newChannel()
        assertTrue(inputClosed)
        try {
            assertEquals(14L, channel.size())
            val suffix = ByteBuffer.allocate(7)
            channel.position(7)
            assertEquals(7, channel.read(suffix))
            assertArrayEquals("archive".toByteArray(), suffix.array())
            channel.position(0)
            val prefix = ByteBuffer.allocate(6)
            channel.read(prefix)
            assertArrayEquals("nested".toByteArray(), prefix.array())
            assertThrows(NonWritableChannelException::class.java) {
                channel.write(ByteBuffer.wrap(byteArrayOf(1)))
            }
            assertThrows(NonWritableChannelException::class.java) { channel.truncate(0) }
        } finally {
            channel.close()
            cache.close()
        }
        channel.close()
        assertFalse(channel.isOpen)
        assertTrue(temporaryFolder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun readersReuseTheCopyWithIndependentPositionsAndSurviveOwnerClose() {
        var sourceOpens = 0
        val cache = ArchiveEntryCache.open(temporaryFolder.root) {
            ++sourceOpens
            ByteArrayInputStream("archive".toByteArray())
        }
        val first = cache.newChannel()
        val second = cache.newChannel()
        try {
            first.position(3)
            assertEquals(0L, second.position())
            second.close()
            cache.newChannel().use { assertEquals(7L, it.size()) }
            assertEquals(1, sourceOpens)
            cache.close()
            assertThrows(ClosedChannelException::class.java) { cache.newChannel() }
            val buffer = ByteBuffer.allocate(4)
            assertEquals(4, first.read(buffer))
            assertArrayEquals("hive".toByteArray(), buffer.array())
        } finally {
            first.close()
            second.close()
            cache.close()
        }
        assertTrue(temporaryFolder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun failedReadsCloseTheSourceAndRemoveThePartialCopy() {
        var inputClosed = false
        val failure = IOException("expanded size limit")
        val thrown = assertThrows(IOException::class.java) {
            ArchiveEntryCache.open(temporaryFolder.root) {
                object : InputStream() {
                    override fun read(): Int = throw failure
                    override fun close() { inputClosed = true }
                }
            }
        }
        assertSame(failure, thrown)
        assertTrue(inputClosed)
        assertTrue(temporaryFolder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun failedSourceOpenRemovesTheTemporaryCopy() {
        assertThrows(IOException::class.java) {
            ArchiveEntryCache.open(temporaryFolder.root) { throw IOException("password") }
        }
        assertTrue(temporaryFolder.root.listFiles()!!.isEmpty())
    }

    @Test
    fun interruptedCopyPreservesCancellationAndCleansUp() {
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedIOException::class.java) {
                ArchiveEntryCache.open(temporaryFolder.root) {
                    ByteArrayInputStream(byteArrayOf(1))
                }
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(temporaryFolder.root.listFiles()!!.isEmpty())
        } finally {
            Thread.interrupted()
        }
    }
}
