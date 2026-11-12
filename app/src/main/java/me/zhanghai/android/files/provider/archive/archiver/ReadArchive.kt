/*
 * Copyright (c) 2023 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.system.OsConstants
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.time.Instant
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.PosixGroup
import me.zhanghai.android.files.provider.common.PosixUser
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException

class ReadArchive : Closeable {
    private val archive = Archive.readNew()
    private var callbackInputs: MultiVolumeInputs? = null
    private var currentEntryName: String? = null
    private var currentEntrySize: Long? = null
    private var currentEntryBytesRead = 0L
    private var currentEntryDataComplete = false
    private var currentEntryGeneration = 0L

    @Throws(ArchiveException::class)
    constructor(
        inputStream: InputStream,
        passwords: List<String>,
        zipHeaderCharset: Charset? = null
    ) {
        var successful = false
        try {
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            archive.setZipHeaderCharset(zipHeaderCharset)
            Archive.readSetCallbackData(archive, null)
            val buffer = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
            Archive.readSetReadCallback<Any?>(archive) { _, _ ->
                buffer.clear()
                val bytesRead = try {
                    inputStream.read(buffer.array())
                } catch (e: IOException) {
                    throw e.toArchiveException("InputStream.read")
                }
                if (bytesRead != -1) {
                    buffer.limit(bytesRead)
                    buffer
                } else {
                    null
                }
            }
            Archive.readSetSkipCallback<Any?>(archive) { _, _, request ->
                try {
                    inputStream.skip(request)
                } catch (e: IOException) {
                    throw e.toArchiveException("InputStream.skip")
                }
            }
            for (password in passwords) {
                Archive.readAddPassphrase(archive, password.toByteArray())
            }
            Archive.readOpen1(archive)
            successful = true
        } finally {
            if (!successful) {
                close()
            }
        }
    }

    @Throws(ArchiveException::class)
    constructor(
        channel: SeekableByteChannel,
        passwords: List<String>,
        zipHeaderCharset: Charset? = null
    ) {
        var successful = false
        try {
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            archive.setZipHeaderCharset(zipHeaderCharset)
            Archive.readSetCallbackData(archive, null)
            val buffer = ByteBuffer.allocateDirect(DEFAULT_BUFFER_SIZE)
            Archive.readSetReadCallback<Any?>(archive) { _, _ ->
                buffer.clear()
                val bytesRead = try {
                    channel.read(buffer)
                } catch (e: IOException) {
                    throw e.toArchiveException("SeekableByteChannel.read")
                }
                if (bytesRead != -1) {
                    buffer.flip()
                    buffer
                } else {
                    null
                }
            }
            Archive.readSetSkipCallback<Any?>(archive) { _, _, request ->
                try {
                    channel.position(channel.position() + request)
                } catch (e: IOException) {
                    throw e.toArchiveException("SeekableByteChannel.position")
                }
                request
            }
            Archive.readSetSeekCallback<Any?>(archive) { _, _, offset, whence ->
                val newPosition: Long
                try {
                    newPosition = when (whence) {
                        OsConstants.SEEK_SET -> offset
                        OsConstants.SEEK_CUR -> channel.position() + offset
                        OsConstants.SEEK_END -> channel.size() + offset
                        else -> throw ArchiveException(
                            Archive.ERRNO_FATAL,
                            "Unknown whence $whence"
                        )
                    }
                    channel.position(newPosition)
                } catch (e: IOException) {
                    throw e.toArchiveException("SeekableByteChannel.position")
                }
                newPosition
            }
            for (password in passwords) {
                Archive.readAddPassphrase(archive, password.toByteArray())
            }
            Archive.readOpen1(archive)
            successful = true
        } finally {
            if (!successful) {
                close()
            }
        }
    }

    @Throws(ArchiveException::class)
    constructor(
        volumes: List<java8.nio.file.Path>,
        passwords: List<String>,
        openChannel: (java8.nio.file.Path) -> SeekableByteChannel = { it.newByteChannel() }
    ) {
        var successful = false
        try {
            require(volumes.isNotEmpty())
            val inputs = MultiVolumeInputs(volumes, openChannel)
            callbackInputs = inputs
            Archive.setCharset(archive, StandardCharsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            // Other format bidders may seek across volumes while detecting the format,
            // which cannot be rewound on stream-only providers.
            Archive.readSupportFormatRar(archive)
            Archive.readSupportFormatRar5(archive)
            val volumeInputs = volumes.map { inputs.newVolumeInput(it) }
            Archive.readSetCallbackData(archive, volumeInputs.first())
            volumeInputs.drop(1).forEach { Archive.readAppendCallbackData(archive, it) }
            Archive.readSetOpenCallback<VolumeInput>(archive) { _, input ->
                input.open()
            }
            Archive.readSetReadCallback<VolumeInput>(archive) { _, input ->
                input.read()
            }
            Archive.readSetSkipCallback<VolumeInput>(archive) { _, input, request ->
                input.skip(request)
            }
            if (inputs.allVolumesSeekable) {
                Archive.readSetSeekCallback<VolumeInput>(archive) { _, input, offset, whence ->
                    input.seek(offset, whence)
                }
            }
            Archive.readSetCloseCallback<VolumeInput>(archive) { _, input ->
                input.close()
            }
            Archive.readSetSwitchCallback<VolumeInput>(archive) { _, previous, next ->
                previous.close()
                next.open()
            }
            for (password in passwords) {
                Archive.readAddPassphrase(archive, password.toByteArray())
            }
            Archive.readOpen1(archive)
            successful = true
        } finally {
            if (!successful) {
                close()
            }
        }
    }

    private fun IOException.toArchiveException(message: String): ArchiveException =
        when (this) {
            is InterruptedIOException -> ArchiveException(OsConstants.EINTR, message, this)
            else -> ArchiveException(Archive.ERRNO_FATAL, message, this)
        }

    private fun Long.setZipHeaderCharset(fileNameCharset: Charset?) {
        if (fileNameCharset == null || fileNameCharset == StandardCharsets.UTF_8) return
        val charsetName = if (fileNameCharset.name().equals("windows-31j", ignoreCase = true)) {
            "CP932"
        } else {
            fileNameCharset.name()
        }
        Archive.readSetFormatOption(
            this, "zip".toByteArray(StandardCharsets.UTF_8),
            "hdrcharset".toByteArray(StandardCharsets.UTF_8),
            charsetName.toByteArray(StandardCharsets.UTF_8)
        )
    }

    @Throws(ArchiveException::class)
    fun readEntry(charset: Charset): Entry? {
        val entry = Archive.readNextHeader(archive)
        if (entry == 0L) {
            currentEntryGeneration++
            currentEntryName = null
            currentEntrySize = null
            currentEntryBytesRead = 0
            currentEntryDataComplete = true
            return null
        }
        val name =
            getEntryString(ArchiveEntry.pathnameUtf8(entry), ArchiveEntry.pathname(entry), charset)
                ?: throw ArchiveException(
                    Archive.ERRNO_FATAL, "pathname == null && pathnameUtf8 == null"
                )
        val isEncrypted = ArchiveEntry.isEncrypted(entry)
        val stat = ArchiveEntry.stat(entry)
        val lastModifiedTime = if (ArchiveEntry.mtimeIsSet(entry)) {
            FileTime.from(
                Instant.ofEpochSecond(stat.stMtim.tvSec, stat.stMtim.tvNsec)
            )
        } else {
            null
        }
        val lastAccessTime = if (ArchiveEntry.atimeIsSet(entry)) {
            FileTime.from(
                Instant.ofEpochSecond(stat.stAtim.tvSec, stat.stAtim.tvNsec)
            )
        } else {
            null
        }
        val creationTime = if (ArchiveEntry.birthtimeIsSet(entry)) {
            FileTime.from(
                Instant.ofEpochSecond(
                    ArchiveEntry.birthtime(entry), ArchiveEntry.birthtimeNsec(entry)
                )
            )
        } else {
            null
        }
        val type = PosixFileType.fromMode(stat.stMode)
        val size = stat.stSize
        val declaredSize = size.takeIf { ArchiveEntry.sizeIsSet(entry) && it >= 0 }
        if (declaredSize != null && declaredSize > ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE) {
            throw ArchiveException(
                Archive.ERRNO_FATAL, "Archive entry exceeds the maximum expanded size"
            )
        }
        // TODO: There's no way to know if UID/GID is unset or root.
        val owner = PosixUser(
            stat.stUid, getEntryString(
                ArchiveEntry.unameUtf8(entry), ArchiveEntry.uname(entry), charset
            )?.toByteString()
        )
        val group = PosixGroup(
            stat.stGid, getEntryString(
                ArchiveEntry.gnameUtf8(entry), ArchiveEntry.gname(entry), charset
            )?.toByteString()
        )
        val mode = PosixFileMode.fromInt(stat.stMode)
        val symbolicLinkTarget =
            getEntryString(ArchiveEntry.symlinkUtf8(entry), ArchiveEntry.symlink(entry), charset)
        return Entry(
            name, isEncrypted, lastModifiedTime, lastAccessTime, creationTime, type, size, owner,
            group, mode, symbolicLinkTarget, declaredSize
        ).also {
            currentEntryGeneration++
            currentEntryName = name
            currentEntrySize = declaredSize
            currentEntryBytesRead = 0
            currentEntryDataComplete = false
        }
    }

    private fun getEntryString(stringUtf8: String?, string: ByteArray?, charset: Charset): String? =
        stringUtf8 ?: string?.toString(charset)

    @Throws(ArchiveException::class)
    fun newDataInputStream(): InputStream = DataInputStream(currentEntryGeneration)

    @Throws(IOException::class)
    private fun readCurrentEntryData(buffer: ByteBuffer, generation: Long): Int {
        if (generation != currentEntryGeneration) {
            throw IOException("Archive entry stream is no longer current")
        }
        if (currentEntryDataComplete) return 0
        val initialPosition = buffer.position()
        val originalLimit = buffer.limit()
        val remainingLimit = ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE - currentEntryBytesRead
        if (remainingLimit <= 0) {
            val probe = ByteBuffer.allocateDirect(1)
            Archive.readData(archive, probe)
            if (probe.position() > 0) {
                throw IOException("Archive entry exceeds the maximum expanded size")
            }
            currentEntryDataComplete = true
            return 0
        }
        val allowedReadSize = minOf(buffer.remaining().toLong(), remainingLimit).toInt()
        buffer.limit(initialPosition + allowedReadSize)
        try {
            Archive.readData(archive, buffer)
        } finally {
            buffer.limit(originalLimit)
        }
        val bytesReadThisTime = (buffer.position() - initialPosition).toLong()
        val expectedSize = currentEntrySize
        if (expectedSize != null) {
            val remainingSize = expectedSize - currentEntryBytesRead
            if (bytesReadThisTime > remainingSize) {
                throw IOException("Archive entry $currentEntryName exceeds its declared size")
            }
            if (bytesReadThisTime == 0L && remainingSize > 0) {
                throw EOFException(
                    "Unexpected end of archive entry $currentEntryName: " +
                        "expected $expectedSize bytes, got $currentEntryBytesRead"
                )
            }
        }
        currentEntryBytesRead += bytesReadThisTime
        if (bytesReadThisTime == 0L) currentEntryDataComplete = true
        return bytesReadThisTime.toInt()
    }

    @Throws(ArchiveException::class)
    override fun close() {
        try {
            Archive.readFree(archive)
        } finally {
            callbackInputs?.close()
            callbackInputs = null
        }
    }

    class Entry(
        val name: String,
        val isEncrypted: Boolean,
        val lastModifiedTime: FileTime?,
        val lastAccessTime: FileTime?,
        val creationTime: FileTime?,
        val type: PosixFileType,
        val size: Long,
        val owner: PosixUser?,
        val group: PosixGroup?,
        val mode: Set<PosixFileModeBit>,
        val symbolicLinkTarget: String?,
        val declaredSize: Long? = size.takeIf { it >= 0 }
    ) {
        val isDirectory: Boolean
            get() = type == PosixFileType.DIRECTORY

        val isSymbolicLink: Boolean
            get() = type == PosixFileType.SYMBOLIC_LINK
    }

    private inner class DataInputStream(private val generation: Long) : InputStream() {
        private val oneByteBuffer = ByteBuffer.allocateDirect(1)

        @Throws(IOException::class)
        override fun read(): Int {
            oneByteBuffer.clear()
            if (read(oneByteBuffer) <= 0) return -1
            oneByteBuffer.flip()
            return oneByteBuffer.get().toUByte().toInt()
        }

        @Throws(IOException::class)
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val buffer = ByteBuffer.wrap(b, off, len).slice()
            if (len == 0) return 0
            return read(buffer).takeIf { it > 0 } ?: -1
        }

        @Throws(IOException::class)
        private fun read(buffer: ByteBuffer): Int {
            return readCurrentEntryData(buffer, generation)
        }
    }

    private inner class MultiVolumeInputs(
        private val paths: List<java8.nio.file.Path>,
        private val openChannel: (java8.nio.file.Path) -> SeekableByteChannel
    ) : Closeable {
        val allVolumesSeekable: Boolean = probeSeekableChannels()
        private val volumeInputs = mutableListOf<VolumeInput>()

        fun newVolumeInput(path: java8.nio.file.Path): VolumeInput =
            VolumeInput(path, allVolumesSeekable, openChannel).also { volumeInputs += it }

        private fun probeSeekableChannels(): Boolean {
            for (path in paths) {
                if (!isSeekable(path)) return false
            }
            return true
        }

        private fun isSeekable(path: java8.nio.file.Path): Boolean {
            var channel: SeekableByteChannel? = null
            var result = true
            try {
                val openedChannel = openChannel(path)
                channel = openedChannel
                val position = openedChannel.position()
                openedChannel.position(position)
                openedChannel.size()
            } catch (e: InterruptedIOException) {
                throw e
            } catch (_: Exception) {
                result = false
            } finally {
                try {
                    channel?.close()
                } catch (e: InterruptedIOException) {
                    throw e
                } catch (_: IOException) {
                    // A provider that cannot close a probe is handled through streams.
                    result = false
                }
            }
            return result
        }

        override fun close() {
            var exception: ArchiveException? = null
            for (input in volumeInputs) {
                try {
                    input.close()
                } catch (e: ArchiveException) {
                    if (exception == null) {
                        exception = e
                    } else {
                        exception.addSuppressed(e)
                    }
                }
            }
            exception?.let { throw it }
        }
    }

    private inner class VolumeInput(
        private val path: java8.nio.file.Path,
        private val useChannel: Boolean,
        private val openChannel: (java8.nio.file.Path) -> SeekableByteChannel
    ) : Closeable {
        private var channel: SeekableByteChannel? = null
        private var inputStream: InputStream? = null
        private val buffer = ByteBuffer.allocateDirect(DEFAULT_BUFFER_SIZE)
        private val inputBuffer = ByteArray(DEFAULT_BUFFER_SIZE)

        fun open() {
            if (channel != null || inputStream != null) return
            try {
                if (useChannel) {
                    channel = openChannel(path)
                } else {
                    inputStream = path.newInputStream()
                }
            } catch (e: IOException) {
                throw e.toArchiveException("RAR volume open: $path")
            }
        }

        fun read(): ByteBuffer? {
            open()
            buffer.clear()
            val bytesRead = try {
                val currentChannel = channel
                if (currentChannel != null) {
                    currentChannel.read(buffer)
                } else {
                    inputStream!!.read(inputBuffer)
                }
            } catch (e: IOException) {
                throw e.toArchiveException("RAR volume read: $path")
            }
            if (bytesRead == -1) return null
            if (channel == null) buffer.put(inputBuffer, 0, bytesRead)
            buffer.flip()
            return buffer
        }

        fun skip(request: Long): Long {
            open()
            if (request <= 0) return 0
            return try {
                val currentChannel = channel
                if (currentChannel != null) {
                    val position = currentChannel.position()
                    val remaining = (currentChannel.size() - position).coerceAtLeast(0)
                    val skipped = request.coerceAtMost(remaining)
                    currentChannel.position(position + skipped)
                    skipped
                } else {
                    // InputStream.skip() may seek past EOF, hiding the volume boundary.
                    // Read and discard so we only report bytes present in this volume.
                    var remaining = request
                    while (remaining > 0) {
                        val bytesRead = inputStream!!.read(
                            inputBuffer, 0, remaining.coerceAtMost(inputBuffer.size.toLong()).toInt()
                        )
                        if (bytesRead == -1) break
                        remaining -= bytesRead
                    }
                    request - remaining
                }
            } catch (e: IOException) {
                throw e.toArchiveException("RAR volume skip: $path")
            }
        }

        fun seek(offset: Long, whence: Int): Long {
            val currentChannel = channel ?: throw ArchiveException(
                Archive.ERRNO_FATAL, "RAR volume is not seekable: $path"
            )
            return try {
                val position = when (whence) {
                    OsConstants.SEEK_SET -> offset
                    OsConstants.SEEK_CUR -> currentChannel.position() + offset
                    OsConstants.SEEK_END -> currentChannel.size() + offset
                    else -> throw ArchiveException(
                        Archive.ERRNO_FATAL, "Unknown whence $whence"
                    )
                }
                currentChannel.position(position)
                position
            } catch (e: IOException) {
                throw e.toArchiveException("RAR volume seek: $path")
            }
        }

        override fun close() {
            var exception: IOException? = null
            try {
                channel?.close()
            } catch (e: IOException) {
                exception = e
            }
            channel = null
            try {
                inputStream?.close()
            } catch (e: IOException) {
                if (exception == null) {
                    exception = e
                } else {
                    exception.addSuppressed(e)
                }
            }
            inputStream = null
            exception?.let { throw it.toArchiveException("RAR volume close: $path") }
        }
    }
}
