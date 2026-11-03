/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.os.Build
import androidx.annotation.RequiresApi
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.Path
import me.zhanghai.android.files.compat.toJavaSeekableByteChannel
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod

@RequiresApi(Build.VERSION_CODES.O)
internal class SevenZArchiveReader @Throws(IOException::class) constructor(
    private val file: Path,
    channel: SeekableByteChannel,
    private val passwords: List<String>,
    private val passwordRequiredPath: Path = file.createArchiveRootPath()
) : java.io.Closeable {
    private val archive: SevenZFile
    private val entries: Iterator<SevenZArchiveEntry>
    private var currentEntry: SevenZArchiveEntry? = null
    private var currentEntryEncrypted = false

    val hasEncryptedEntries: Boolean
    val isCurrentEntryEncrypted: Boolean
        get() = currentEntryEncrypted

    init {
        val builder = SevenZFile.builder()
            .setSeekableByteChannel(channel.toJavaSeekableByteChannel())
            .setMaxMemoryLimitKiB(MAX_MEMORY_LIMIT_KIB)
        passwords.lastOrNull()?.let { builder.setPassword(it) }
        try {
            val openedArchive = builder.get()
            try {
                // Commons fills contentMethods when advancing the decoder, not in getEntries().
                // Advance without reading payloads so solid archives are not decompressed here.
                val metadata = buildList {
                    while (true) {
                        add(openedArchive.nextEntry ?: break)
                    }
                }
                hasEncryptedEntries = metadata.any { it.isEncrypted() }
                entries = metadata.iterator()
                archive = openedArchive
            } catch (e: Throwable) {
                try {
                    openedArchive.close()
                } catch (closeException: IOException) {
                    e.addSuppressed(closeException)
                }
                throw e
            }
        } catch (e: PasswordRequiredException) {
            throw e.toPasswordRequiredException()
        }
    }

    @Throws(IOException::class)
    fun readEntry(): SevenZArchiveEntry? {
        // Listing metadata must not decode and discard every preceding file's contents.
        val entry = if (entries.hasNext()) entries.next() else null
        currentEntry = entry
        currentEntryEncrypted = entry?.isEncrypted() == true
        if (currentEntryEncrypted && passwords.isEmpty()) {
            throw ArchivePasswordRequiredException(passwordRequiredPath, PASSWORD_REQUIRED_REASON)
        }
        return entry
    }

    @Throws(IOException::class)
    fun newDataInputStream(): InputStream {
        val entry = currentEntry ?: throw IOException("There is no current 7z entry")
        return try {
            val inputStream = archive.getInputStream(entry)
            if (currentEntryEncrypted) {
                PasswordAwareInputStream(inputStream)
            } else {
                inputStream
            }
        } catch (e: PasswordRequiredException) {
            throw e.toPasswordRequiredException()
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: IOException) {
            if (!currentEntryEncrypted) throw e
            throw ArchivePasswordRequiredException(passwordRequiredPath, e.message).also {
                it.initCause(e)
            }
        }
    }

    @Throws(IOException::class)
    override fun close() = archive.close()

    private fun SevenZArchiveEntry.isEncrypted(): Boolean =
        hasStream() && contentMethods?.any { it.method == SevenZMethod.AES256SHA256 } == true

    private fun PasswordRequiredException.toPasswordRequiredException() =
        ArchivePasswordRequiredException(passwordRequiredPath, message).also { it.initCause(this) }

    private inner class PasswordAwareInputStream(inputStream: InputStream) :
        InputStream() {
        private val delegate = inputStream

        override fun read(): Int = withPasswordPrompt { delegate.read() }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            withPasswordPrompt { delegate.read(buffer, offset, length) }

        override fun skip(count: Long): Long = withPasswordPrompt { delegate.skip(count) }

        override fun close() = delegate.close()

        private inline fun <T> withPasswordPrompt(block: () -> T): T =
            try {
                block()
            } catch (e: InterruptedIOException) {
                throw e
            } catch (e: PasswordRequiredException) {
                throw e.toPasswordRequiredException()
            } catch (e: IOException) {
                throw ArchivePasswordRequiredException(passwordRequiredPath, e.message).also {
                    it.initCause(e)
                }
            }
    }

    companion object {
        const val SIGNATURE_SIZE = 6
        private const val MAX_MEMORY_LIMIT_KIB = 128 * 1024
        private const val PASSWORD_REQUIRED_REASON = "Passphrase required for this entry"

        fun matches(bytes: ByteArray, length: Int): Boolean =
            length >= SIGNATURE_SIZE && SevenZFile.matches(bytes, length)
    }
}
