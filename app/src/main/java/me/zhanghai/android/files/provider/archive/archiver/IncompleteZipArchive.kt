/*
 * Copyright (c) 2026 Material Files contributors.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.os.Build
import java.io.Closeable
import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileType

/** Reads complete local-file records from a ZIP whose central directory has not arrived yet. */
internal object IncompleteZipArchive {
    private const val LOCAL_FILE_HEADER_SIGNATURE = 0x04034b50
    private const val CENTRAL_DIRECTORY_FILE_HEADER_SIGNATURE = 0x02014b50
    private const val END_OF_CENTRAL_DIRECTORY_SIGNATURE = 0x06054b50
    private const val ZIP64_END_OF_CENTRAL_DIRECTORY_LOCATOR_SIGNATURE = 0x07064b50
    private const val ZIP64_END_OF_CENTRAL_DIRECTORY_SIGNATURE = 0x06064b50
    private const val END_OF_CENTRAL_DIRECTORY_FIXED_SIZE = 22
    private const val ZIP64_END_OF_CENTRAL_DIRECTORY_LOCATOR_SIZE = 20
    private const val ZIP64_END_OF_CENTRAL_DIRECTORY_FIXED_SIZE = 56
    private const val MAX_ZIP_COMMENT_SIZE = 65_535
    private const val MAX_END_RECORD_SEARCH_SIZE =
        END_OF_CENTRAL_DIRECTORY_FIXED_SIZE + MAX_ZIP_COMMENT_SIZE

    /** Checks for a local ZIP header without a complete end record. */
    @Throws(IOException::class)
    fun isIncomplete(channel: SeekableByteChannel): Boolean {
        val originalPosition = channel.position()
        var failure: Throwable? = null
        try {
            channel.position(0)
            val size = channel.size()
            if (size < 4) return false

            val signature = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            if (!readFully(channel, signature)) return false
            signature.flip()
            if (signature.int != LOCAL_FILE_HEADER_SIGNATURE) return false

            val tailSize = minOf(size, MAX_END_RECORD_SEARCH_SIZE.toLong()).toInt()
            if (tailSize < END_OF_CENTRAL_DIRECTORY_FIXED_SIZE) return true
            channel.position(size - tailSize)
            val tail = ByteBuffer.allocate(tailSize)
            if (!readFully(channel, tail)) return true
            val bytes = tail.array()
            for (offset in bytes.size - END_OF_CENTRAL_DIRECTORY_FIXED_SIZE downTo 0) {
                if (readUInt32(bytes, offset) != END_OF_CENTRAL_DIRECTORY_SIGNATURE.toLong()) {
                    continue
                }
                val commentSize = readUInt16(bytes, offset + 20)
                if (offset + END_OF_CENTRAL_DIRECTORY_FIXED_SIZE + commentSize <= bytes.size) {
                    val eocdPosition = size - tailSize + offset
                    if (isCompleteEndRecord(channel, bytes, offset, eocdPosition)) return false
                }
            }
            return true
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            try {
                channel.position(originalPosition)
            } catch (restoreException: Throwable) {
                if (failure == null) {
                    throw restoreException
                }
                failure.addSuppressed(restoreException)
            }
        }
    }

    private fun isCompleteEndRecord(
        channel: SeekableByteChannel,
        endRecord: ByteArray,
        endRecordOffset: Int,
        absolutePosition: Long
    ): Boolean {
        val centralDirectorySize = readUInt32(endRecord, endRecordOffset + 12)
        val centralDirectoryOffset = readUInt32(endRecord, endRecordOffset + 16)
        if (centralDirectoryOffset <= absolutePosition &&
            centralDirectorySize == absolutePosition - centralDirectoryOffset
        ) {
            val entryCount = readUInt16(endRecord, endRecordOffset + 10)
            if (entryCount == 0) return centralDirectorySize == 0L
            if (centralDirectorySize >= 4 &&
                hasSignatureAt(channel, centralDirectoryOffset,
                    CENTRAL_DIRECTORY_FILE_HEADER_SIGNATURE)
            ) {
                return true
            }
        }
        return isCompleteZip64EndRecord(channel, absolutePosition)
    }

    private fun isCompleteZip64EndRecord(
        channel: SeekableByteChannel,
        endRecordPosition: Long
    ): Boolean {
        val locatorPosition = endRecordPosition - ZIP64_END_OF_CENTRAL_DIRECTORY_LOCATOR_SIZE
        if (locatorPosition < 0) return false
        val locator = readAt(channel, locatorPosition, ZIP64_END_OF_CENTRAL_DIRECTORY_LOCATOR_SIZE)
            ?: return false
        if (readUInt32(locator, 0) !=
            ZIP64_END_OF_CENTRAL_DIRECTORY_LOCATOR_SIGNATURE.toLong()
        ) {
            return false
        }
        val zip64EndPosition = readUInt64(locator, 8)
        if (zip64EndPosition < 0 || zip64EndPosition > locatorPosition -
            ZIP64_END_OF_CENTRAL_DIRECTORY_FIXED_SIZE
        ) {
            return false
        }
        val zip64End = readAt(
            channel, zip64EndPosition, ZIP64_END_OF_CENTRAL_DIRECTORY_FIXED_SIZE
        ) ?: return false
        if (readUInt32(zip64End, 0) !=
            ZIP64_END_OF_CENTRAL_DIRECTORY_SIGNATURE.toLong()
        ) {
            return false
        }
        val recordSize = readUInt64(zip64End, 4)
        if (recordSize < ZIP64_END_OF_CENTRAL_DIRECTORY_FIXED_SIZE - 12 ||
            recordSize != locatorPosition - zip64EndPosition - 12
        ) {
            return false
        }

        val entryCount = readUInt64(zip64End, 32)
        val centralDirectorySize = readUInt64(zip64End, 40)
        val centralDirectoryOffset = readUInt64(zip64End, 48)
        if (entryCount < 0 || centralDirectorySize < 0 || centralDirectoryOffset < 0 ||
            centralDirectoryOffset > zip64EndPosition ||
            centralDirectorySize != zip64EndPosition - centralDirectoryOffset
        ) {
            return false
        }
        if (entryCount == 0L) return centralDirectorySize == 0L
        return centralDirectorySize >= 4 && hasSignatureAt(
            channel, centralDirectoryOffset, CENTRAL_DIRECTORY_FILE_HEADER_SIGNATURE
        )
    }

    private fun hasSignatureAt(
        channel: SeekableByteChannel,
        position: Long,
        signature: Int
    ): Boolean {
        if (position < 0 || position > channel.size() - 4) return false
        val bytes = readAt(channel, position, 4) ?: return false
        return readUInt32(bytes, 0) == signature.toLong()
    }

    private fun readAt(channel: SeekableByteChannel, position: Long, size: Int): ByteArray? {
        if (position < 0 || position > channel.size() - size) return null
        channel.position(position)
        val buffer = ByteBuffer.allocate(size)
        return if (readFully(channel, buffer)) buffer.array() else null
    }

    /** Reads and validates complete entries, returning the prefix of a partial ZIP. */
    @Throws(IOException::class)
    fun readEntries(input: InputStream, charset: Charset): List<ReadArchive.Entry> {
        val source = EofTrackingInputStream(input)
        val zipInput = newZipInputStream(source, charset)
        val entries = ArrayList<ReadArchive.Entry>()
        val metadataBudget = ArchiveMetadataBudget()
        val expansionBudget = ArchiveExpansionBudget()
        zipInput.use { zip ->
            while (true) {
                checkNotInterrupted()
                val zipEntry = try {
                    zip.nextEntry
                } catch (e: IOException) {
                    if (entries.isNotEmpty() && isUnexpectedTail(e, source)) break
                    throw e
                }
                if (zipEntry == null) break

                metadataBudget.accept(zipEntry.name, zipEntry.size.takeIf { it >= 0 })
                val entryInput = newEntryInputStream(
                    zip, zipEntry, ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE, expansionBudget
                )
                val size = try {
                    drainEntry(entryInput)
                } catch (e: IOException) {
                    if (entries.isNotEmpty() &&
                        isUnexpectedTail(e, source, zipEntry, entryInput)
                    ) break
                    throw e
                } finally {
                    entryInput.close()
                }
                entries += zipEntry.toReadArchiveEntry(size)
            }
        }
        if (entries.isEmpty()) {
            throw IOException("ZIP archive contains no complete entries")
        }
        return entries
    }

    /** Opens one entry by name while validating and safely draining preceding entries. */
    @Throws(IOException::class)
    fun newInputStream(
        input: InputStream,
        charset: Charset,
        name: String,
        maxExpandedSize: Long = ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE,
        expansionBudget: ArchiveExpansionBudget = ArchiveExpansionBudget()
    ): InputStream? {
        if (maxExpandedSize !in 0..ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE) {
            val exception = IllegalArgumentException("Invalid maximum expanded size")
            try {
                input.close()
            } catch (closeException: Throwable) {
                exception.addSuppressed(closeException)
            }
            throw exception
        }
        val source = EofTrackingInputStream(input)
        val zipInput = newZipInputStream(source, charset)
        val metadataBudget = ArchiveMetadataBudget()
        var transferredOwnership = false
        var failure: Throwable? = null
        try {
            while (true) {
                checkNotInterrupted()
                val zipEntry = zipInput.nextEntry ?: return null
                metadataBudget.accept(zipEntry.name, zipEntry.size.takeIf { it >= 0 })
                val entryLimit = if (zipEntry.name == name) {
                    maxExpandedSize
                } else {
                    ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE
                }
                val entryInput = newEntryInputStream(
                    zipInput, zipEntry, entryLimit, expansionBudget
                )
                if (zipEntry.name == name) {
                    transferredOwnership = true
                    return ClosingInputStream(entryInput, zipInput)
                }
                try {
                    drainEntry(entryInput)
                } finally {
                    entryInput.close()
                }
            }
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            if (!transferredOwnership) {
                try {
                    zipInput.close()
                } catch (closeException: Throwable) {
                    if (failure == null) {
                        throw closeException
                    }
                    failure.addSuppressed(closeException)
                }
            }
        }
    }

    private fun newZipInputStream(input: InputStream, charset: Charset): ZipInputStream = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            ZipInputStream(input, charset)
        } else {
            if (charset != StandardCharsets.UTF_8) {
                throw IOException("Custom ZIP entry charsets require Android 7.0 or later")
            }
            ZipInputStream(input)
        }
    } catch (e: Throwable) {
        try {
            input.close()
        } catch (closeException: Throwable) {
            e.addSuppressed(closeException)
        }
        throw e
    }

    private fun newEntryInputStream(
        zipInput: ZipInputStream,
        entry: ZipEntry,
        maxExpandedSize: Long,
        expansionBudget: ArchiveExpansionBudget
    ): EntryInputStream = EntryInputStream(
        ExpandedSizeLimitedInputStream(
            NonClosingInputStream(zipInput), maxExpandedSize, expansionBudget
        ), entry
    )

    private fun drainEntry(input: InputStream): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var totalBytes = 0L
        while (true) {
            checkNotInterrupted()
            val bytesRead = input.read(buffer)
            if (bytesRead == -1) return totalBytes
            totalBytes += bytesRead
        }
    }

    private fun checkNotInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedIOException("Interrupted while reading ZIP archive")
        }
    }

    private fun isUnexpectedTail(
        exception: IOException,
        source: EofTrackingInputStream,
        entry: ZipEntry? = null,
        entryInput: EntryInputStream? = null
    ): Boolean {
        if (!source.eofReached) return false
        if (exception is EOFException) return true
        return exception is ZipException && entry?.method == ZipEntry.STORED &&
            entry.size >= 0 && (entryInput?.bytesRead ?: 0) < entry.size
    }

    private fun ZipEntry.toReadArchiveEntry(size: Long): ReadArchive.Entry {
        val isDirectory = this.isDirectory
        val modifiedTime = time.takeIf { it >= 0 }?.let { FileTime.from(Instant.ofEpochMilli(it)) }
        return ReadArchive.Entry(
            name, false, modifiedTime, null, null,
            if (isDirectory) PosixFileType.DIRECTORY else PosixFileType.REGULAR_FILE,
            size, null, null,
            if (isDirectory) PosixFileMode.DIRECTORY_DEFAULT else PosixFileMode.FILE_DEFAULT,
            null, size
        )
    }

    private fun readFully(channel: SeekableByteChannel, buffer: ByteBuffer): Boolean {
        var noProgressCount = 0
        while (buffer.hasRemaining()) {
            checkNotInterrupted()
            val bytesRead = channel.read(buffer)
            if (bytesRead == -1) return false
            if (bytesRead == 0) {
                if (++noProgressCount >= 16) {
                    throw IOException("Seekable ZIP channel made no read progress")
                }
                Thread.yield()
            } else {
                noProgressCount = 0
            }
        }
        return true
    }

    private fun readUInt16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun readUInt32(bytes: ByteArray, offset: Int): Long =
        readUInt16(bytes, offset).toLong() or (readUInt16(bytes, offset + 2).toLong() shl 16)

    private fun readUInt64(bytes: ByteArray, offset: Int): Long {
        val high = readUInt32(bytes, offset + 4)
        if (high > Int.MAX_VALUE) return -1
        return (high shl 32) or readUInt32(bytes, offset)
    }

    private class EofTrackingInputStream(input: InputStream) : FilterInputStream(input) {
        var eofReached = false
            private set

        override fun read(): Int {
            checkNotInterrupted()
            return super.read().also { if (it == -1) eofReached = true }
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            checkNotInterrupted()
            return super.read(buffer, offset, length).also { if (it == -1) eofReached = true }
        }
    }

    private class NonClosingInputStream(input: InputStream) : FilterInputStream(input) {
        override fun close() = Unit
    }

    /** Adds independent size and CRC checks around ZipInputStream's per-entry stream. */
    private class EntryInputStream(
        private val input: InputStream,
        private val entry: ZipEntry
    ) : InputStream() {
        private val crc = CRC32()
        private val oneByte = ByteArray(1)
        var bytesRead = 0L
            private set
        private var verified = false

        override fun read(): Int {
            val count = read(oneByte, 0, 1)
            return if (count == -1) -1 else oneByte[0].toInt() and 0xff
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (offset < 0 || length < 0 || length > buffer.size - offset) {
                throw IndexOutOfBoundsException()
            }
            if (length == 0) return 0
            checkNotInterrupted()
            val count = input.read(buffer, offset, length)
            if (count == -1) {
                verifyEntry()
            } else if (count > 0) {
                crc.update(buffer, offset, count)
                bytesRead += count
            }
            return count
        }

        private fun verifyEntry() {
            if (verified) return
            val expectedSize = entry.size
            if (expectedSize >= 0 && expectedSize != bytesRead) {
                throw ZipException("Invalid ZIP entry size")
            }
            val expectedCrc = entry.crc
            if (expectedCrc >= 0 && expectedCrc != crc.value) {
                throw ZipException("Invalid ZIP entry CRC")
            }
            verified = true
        }

        override fun close() = input.close()
    }

    /** Closes the entire ZIP stream when the returned entry stream is closed or fails. */
    private class ClosingInputStream(
        private val input: InputStream,
        private val closeable: Closeable
    ) : InputStream() {
        private var closed = false

        override fun read(): Int = readWithCloseOnError { input.read() }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            readWithCloseOnError { input.read(buffer, offset, length) }

        private inline fun readWithCloseOnError(block: () -> Int): Int {
            if (closed) throw IOException("ZIP entry stream is closed")
            return try {
                block()
            } catch (e: IOException) {
                try {
                    close()
                } catch (closeException: IOException) {
                    e.addSuppressed(closeException)
                }
                throw e
            }
        }

        override fun close() {
            if (closed) return
            closed = true
            var exception: IOException? = null
            try {
                input.close()
            } catch (e: IOException) {
                exception = e
            }
            try {
                closeable.close()
            } catch (e: IOException) {
                if (exception == null) exception = e else exception.addSuppressed(e)
            }
            exception?.let { throw it }
        }
    }
}
