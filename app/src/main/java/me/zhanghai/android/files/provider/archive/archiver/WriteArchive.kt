/*
 * Copyright (c) 2023 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.system.OsConstants
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.PosixGroup
import me.zhanghai.android.files.provider.common.PosixUser
import me.zhanghai.android.files.provider.common.toInt
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer

class WriteArchive @Throws(IOException::class) constructor(
    channel: SeekableByteChannel,
    format: Int,
    filter: Int,
    password: String?,
    compressionLevel: Int
) : Closeable {
    private val archive = Archive.writeNew()

    init {
        require(
            compressionLevel in ArchiveWriter.MIN_COMPRESSION_LEVEL..
                ArchiveWriter.MAX_COMPRESSION_LEVEL
        )
        var successful = false
        var failure: IOException? = null
        try {
            Archive.writeSetBytesPerBlock(archive, DEFAULT_BUFFER_SIZE)
            Archive.writeSetBytesInLastBlock(archive, 1)
            Archive.writeSetFormat(archive, format)
            Archive.writeAddFilter(archive, filter)
            if (format == Archive.FORMAT_ZIP) {
                if (compressionLevel == ArchiveWriter.MIN_COMPRESSION_LEVEL) {
                    Archive.writeZipSetCompressionStore(archive)
                } else {
                    Archive.writeSetFormatOption(
                        archive, "zip".toByteArray(), "compression-level".toByteArray(),
                        compressionLevel.toString().toByteArray()
                    )
                }
            }
            if (filter == Archive.FILTER_XZ) {
                Archive.writeSetFilterOption(
                    archive, "xz".toByteArray(), "compression-level".toByteArray(),
                    compressionLevel.toString().toByteArray()
                )
            }
            if (password != null) {
                require(format == Archive.FORMAT_ZIP)
                Archive.writeSetPassphrase(archive, password.toByteArray())
                // Nautilus uses AES-256 encryption as well, as it uses gnome-autoar where
                // autoar_compressor_step_initialize_object() sets encryption to aes256.
                Archive.writeSetFormatOption(
                    archive, null, "encryption".toByteArray(), "aes256".toByteArray()
                )
            }
            writeArchiveCall {
                Archive.writeOpen(
                    archive, null, null, { _, _, buffer ->
                        try {
                            writeByteBufferFully(buffer) { channel.write(it) }
                        } catch (e: IOException) {
                            throw e.toArchiveException("SeekableByteChannel.write")
                        }
                    }, null
                )
            }
            successful = true
        } catch (e: IOException) {
            failure = e
            throw e
        } finally {
            if (!successful) {
                try {
                    close()
                } catch (closeException: IOException) {
                    val failure = failure
                    if (failure == null) {
                        throw closeException
                    }
                    failure.addSuppressed(closeException)
                }
            }
        }
    }

    @Throws(IOException::class)
    fun writeEntry(entry: Entry) {
        writeArchiveCall { Archive.writeHeader(archive, entry.entry) }
    }

    fun newDataOutputStream(): OutputStream = DataOutputStream()

    @Throws(IOException::class)
    override fun close() {
        writeArchiveCall { Archive.writeFree(archive) }
    }

    inner class Entry(
        name: String,
        lastModifiedTime: FileTime?,
        lastAccessTime: FileTime?,
        creationTime: FileTime?,
        type: PosixFileType,
        size: Long,
        owner: PosixUser?,
        group: PosixGroup?,
        mode: Set<PosixFileModeBit>,
        symbolicLinkTarget: String?
    ) : Closeable {
        internal val entry = ArchiveEntry.new2(archive)

        init {
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            ArchiveEntry.setPathname(entry, name.toByteArray())
            if (lastModifiedTime != null) {
                val lastModifiedTimeInstant = lastModifiedTime.toInstant()
                ArchiveEntry.setMtime(
                    entry, lastModifiedTimeInstant.epochSecond,
                    lastModifiedTimeInstant.nano.toLong()
                )
            }
            if (lastAccessTime != null) {
                val lastAccessTimeInstant = lastAccessTime.toInstant()
                ArchiveEntry.setAtime(
                    entry, lastAccessTimeInstant.epochSecond, lastAccessTimeInstant.nano.toLong()
                )
            }
            if (creationTime != null) {
                val creationTimeInstant = creationTime.toInstant()
                ArchiveEntry.setBirthtime(
                    entry, creationTimeInstant.epochSecond, creationTimeInstant.nano.toLong()
                )
            }
            ArchiveEntry.setFiletype(entry, type.mode)
            ArchiveEntry.setSize(entry, size)
            if (owner != null) {
                ArchiveEntry.setUid(entry, owner.id.toLong())
                val ownerName = owner.name
                if (ownerName != null) {
                    ArchiveEntry.setUname(entry, ownerName.toByteArray())
                }
            }
            if (group != null) {
                ArchiveEntry.setGid(entry, group.id.toLong())
                val groupName = group.name
                if (groupName != null) {
                    ArchiveEntry.setGname(entry, groupName.toByteArray())
                }
            }
            ArchiveEntry.setPerm(entry, mode.toInt())
            if (symbolicLinkTarget != null) {
                ArchiveEntry.setSymlink(entry, symbolicLinkTarget.toByteArray())
            }
        }

        override fun close() {
            ArchiveEntry.free(entry)
        }
    }

    private inner class DataOutputStream : OutputStream() {
        private val oneByteBuffer = ByteBuffer.allocateDirect(1)

        @Throws(IOException::class)
        override fun write(b: Int) {
            oneByteBuffer.clear()
            oneByteBuffer.put(b.toByte())
            oneByteBuffer.flip()
            writeByteBufferFully(oneByteBuffer) {
                writeArchiveCall { Archive.writeData(archive, it) }
            }
        }

        @Throws(IOException::class)
        override fun write(b: ByteArray, off: Int, len: Int) {
            writeByteArrayFully(b, off, len) {
                writeArchiveCall { Archive.writeData(archive, it) }
            }
        }
    }

    @Throws(IOException::class)
    private fun writeArchiveCall(call: () -> Unit) {
        try {
            call()
        } catch (e: ArchiveException) {
            throw e.toWriteIOException()
        }
    }

    private fun IOException.toArchiveException(message: String): ArchiveException =
        when (this) {
            is InterruptedIOException -> ArchiveException(OsConstants.EINTR, message, this)
            else -> ArchiveException(Archive.ERRNO_FATAL, message, this)
        }
}

internal fun ArchiveException.toWriteIOException(): IOException =
    if (code == OsConstants.EINTR) {
        val cause = cause
        if (cause is InterruptedIOException) {
            cause
        } else {
            InterruptedIOException(message).apply { initCause(cause ?: this@toWriteIOException) }
        }
    } else {
        this
    }

@Throws(IOException::class)
internal fun writeByteBufferFully(buffer: ByteBuffer, write: (ByteBuffer) -> Unit) {
    while (buffer.hasRemaining()) {
        if (Thread.interrupted()) {
            throw InterruptedIOException()
        }
        val position = buffer.position()
        write(buffer)
        if (buffer.position() <= position) {
            throw IOException("Archive write made no progress")
        }
    }
}

@Throws(IOException::class)
internal fun writeByteArrayFully(
    bytes: ByteArray,
    offset: Int,
    length: Int,
    write: (ByteBuffer) -> Unit
) {
    writeByteBufferFully(ByteBuffer.wrap(bytes, offset, length), write)
}
