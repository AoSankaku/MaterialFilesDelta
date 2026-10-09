/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.os.Build
import androidx.annotation.RequiresApi
import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.compat.toJavaSeekableByteChannel
import me.zhanghai.android.files.provider.common.copyTo
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.LZMA2Options
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel as JavaSeekableByteChannel
import java.util.Date

@RequiresApi(Build.VERSION_CODES.O)
internal class SevenZArchiveWriter @Throws(IOException::class) constructor(
    channel: SeekableByteChannel,
    password: String?,
    compressionLevel: Int
) : Closeable {
    private val archive = SevenZOutputFile(
        FullWriteSeekableByteChannel(channel.toJavaSeekableByteChannel()), password?.toCharArray()
    )

    init {
        require(
            compressionLevel in ArchiveWriter.MIN_COMPRESSION_LEVEL..
                ArchiveWriter.MAX_COMPRESSION_LEVEL
        )
        if (compressionLevel == ArchiveWriter.MIN_COMPRESSION_LEVEL) {
            archive.setContentCompression(SevenZMethod.COPY)
        } else {
            val options = newLzma2Options(compressionLevel)
            archive.setContentMethods(
                listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, options))
            )
        }
    }

    @Throws(IOException::class)
    fun writeEntry(
        name: String,
        lastModifiedTime: Date?,
        isDirectory: Boolean,
        size: Long,
        inputStream: InputStream?,
        intervalMillis: Long,
        listener: ((Long) -> Unit)?
    ) {
        val entry = SevenZArchiveEntry().apply {
            setName(name)
            setDirectory(isDirectory)
            if (!isDirectory) {
                setSize(size)
            }
            if (lastModifiedTime != null) {
                setLastModifiedDate(lastModifiedTime)
            }
        }
        if (inputStream == null) {
            archive.putArchiveEntry(entry)
            archive.closeArchiveEntry()
            listener?.invoke(size)
        } else {
            inputStream.use { input ->
                archive.putArchiveEntry(entry)
                input.copyTo(newDataOutputStream(), intervalMillis, listener)
                archive.closeArchiveEntry()
            }
        }
    }

    @Throws(IOException::class)
    override fun close() {
        archive.close()
    }

    private fun newDataOutputStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            archive.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            archive.write(b, off, len)
        }
    }
}

internal fun newLzma2Options(compressionLevel: Int): LZMA2Options {
    require(compressionLevel in 1..ArchiveWriter.MAX_COMPRESSION_LEVEL)
    val options = LZMA2Options(compressionLevel)
    options.setDictSize(minOf(options.dictSize, MAX_DICTIONARY_SIZE))
    val niceLength = when (compressionLevel) {
        7 -> 96
        8 -> 128
        9 -> LZMA2Options.NICE_LEN_MAX
        else -> null
    }
    if (niceLength != null) {
        options.setNiceLen(niceLength)
    }
    return options
}

private class FullWriteSeekableByteChannel(
    private val channel: JavaSeekableByteChannel
) : JavaSeekableByteChannel {
    override fun read(dst: ByteBuffer): Int = channel.read(dst)

    @Throws(IOException::class)
    override fun write(src: ByteBuffer): Int {
        var bytesWritten = 0
        writeByteBufferFully(src) { buffer ->
            val written = channel.write(buffer)
            if (written <= 0) {
                throw IOException("Archive channel write made no progress: $written")
            }
            bytesWritten += written
        }
        return bytesWritten
    }

    override fun position(): Long = channel.position()

    override fun position(newPosition: Long): FullWriteSeekableByteChannel {
        channel.position(newPosition)
        return this
    }

    override fun size(): Long = channel.size()

    override fun truncate(size: Long): FullWriteSeekableByteChannel {
        channel.truncate(size)
        return this
    }

    override fun isOpen(): Boolean = channel.isOpen

    override fun close() = channel.close()
}

private const val MAX_DICTIONARY_SIZE = 8 * 1024 * 1024
