/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import java8.nio.channels.SeekableByteChannel
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonWritableChannelException

/** One nested archive source, shared by independently seekable readers until refresh or close. */
internal class ArchiveEntryCache private constructor(private val file: File) : Closeable {
    private var closed = false
    private var readers = 0

    @Synchronized
    fun newChannel(): SeekableByteChannel {
        if (closed) throw ClosedChannelException()
        val channel = FileInputStream(file).channel
        ++readers
        return Reader(channel)
    }

    @Synchronized
    override fun close() {
        closed = true
        if (readers == 0) file.delete()
    }

    // Filesystems are weakly cached and are not necessarily closed explicitly.
    protected fun finalize() {
        file.delete()
    }

    private inner class Reader(private val channel: FileChannel) : SeekableByteChannel {
        private var closed = false

        override fun read(dst: ByteBuffer): Int = channel.read(dst)

        override fun position(): Long = channel.position()

        override fun position(newPosition: Long): SeekableByteChannel = apply {
            channel.position(newPosition)
        }

        override fun size(): Long = channel.size()

        override fun write(src: ByteBuffer): Int = throw NonWritableChannelException()

        override fun truncate(size: Long): SeekableByteChannel = throw NonWritableChannelException()

        override fun isOpen(): Boolean = channel.isOpen

        override fun close() {
            synchronized(this@ArchiveEntryCache) {
                if (closed) return
                closed = true
                try {
                    channel.close()
                } finally {
                    --readers
                    if (this@ArchiveEntryCache.closed && readers == 0) file.delete()
                }
            }
        }
    }

    companion object {
        fun open(cacheDirectory: File, openInput: () -> InputStream): ArchiveEntryCache {
            val file = File.createTempFile("archive-entry-", ".tmp", cacheDirectory)
            var successful = false
            try {
                // The archive's input stream enforces its existing expanded-size limits.
                openInput().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            if (Thread.currentThread().isInterrupted) {
                                throw InterruptedIOException()
                            }
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
                successful = true
                return ArchiveEntryCache(file)
            } finally {
                if (!successful) file.delete()
            }
        }
    }
}
