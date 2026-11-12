/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive.archiver

import android.os.Build
import androidx.preference.PreferenceManager
import java.io.IOException
import java.nio.ByteBuffer
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
import java8.nio.file.Path
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.common.DelegateForceableSeekableByteChannel
import me.zhanghai.android.files.provider.common.DelegateInputStream
import me.zhanghai.android.files.provider.common.DelegateNonForceableSeekableByteChannel
import me.zhanghai.android.files.provider.common.ForceableChannel
import me.zhanghai.android.files.provider.common.PosixFileMode
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.root.isRunningAsRoot
import me.zhanghai.android.files.provider.root.rootContext
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import java.io.Closeable
import java.io.InputStream
import java.io.InterruptedIOException
import java.nio.charset.Charset

object ArchiveReader {
    @Throws(IOException::class)
    fun readEntries(
        file: Path,
        passwords: List<String>,
        rootPath: Path,
        openChannel: (Path) -> SeekableByteChannel = { it.newByteChannel() },
        passwordRequiredPath: Path = rootPath,
        fileNameCharset: Charset? = null,
        zipHeaderCharset: Charset? = null
    ): Pair<Map<Path, ReadArchive.Entry>, Map<Path, List<Path>>> {
        val entries = mutableMapOf<Path, ReadArchive.Entry>()
        val rawEntries = readEntries(
            file, passwords, openChannel, passwordRequiredPath,
            fileNameCharset ?: archiveFileNameCharset, zipHeaderCharset
        )
        for (entry in rawEntries) {
            validateSymbolicLinkTarget(entry)
            var path = rootPath.resolve(entry.name)
            // Normalize an absolute path to prevent path traversal attack.
            if (!path.isAbsolute) {
                // TODO: Will this actually happen?
                throw AssertionError("Path must be absolute: $path")
            }
            if (path.nameCount > 0) {
                path = path.normalize()
                if (!path.startsWith(rootPath)) {
                    throw IOException("Archive entry escapes archive root")
                }
                if (path.nameCount == 0) {
                    // Don't allow a path to become the root path only after normalization.
                    continue
                }
            } else {
                if (!entry.isDirectory) {
                    // Ignore a root path that's not a directory
                    continue
                }
            }
            entries.getOrPut(path) { entry }
        }
        entries.getOrPut(rootPath) { createDirectoryEntry("") }
        val tree = mutableMapOf<Path, MutableList<Path>>()
        tree[rootPath] = mutableListOf()
        val paths = entries.keys.toList()
        for (path in paths) {
            var path = path
            while (true) {
                val parentPath = path.parent ?: break
                val entry = entries[path]!!
                if (entry.isDirectory) {
                    tree.getOrPut(path) { mutableListOf() }
                }
                tree.getOrPut(parentPath) { mutableListOf() }.add(path)
                if (entries[parentPath]?.isSymbolicLink == true) {
                    throw IOException(
                        "Archive entry $path is nested beneath symbolic link $parentPath"
                    )
                }
                if (entries.containsKey(parentPath)) {
                    break
                }
                if (entries.size >= ArchiveLimits.MAX_INDEXED_PATH_COUNT) {
                    throw IOException("Archive contains too many indexed paths")
                }
                entries[parentPath] = createDirectoryEntry(parentPath.toString())
                path = parentPath
            }
        }
        return entries to tree
    }

    private fun createDirectoryEntry(name: String): ReadArchive.Entry {
        require(!name.endsWith("/")) { "name $name should not end with a slash" }
        return ReadArchive.Entry(
            name, false, null, null, null, PosixFileType.DIRECTORY, 0, null, null,
            PosixFileMode.DIRECTORY_DEFAULT, null
        )
    }

    @Throws(IOException::class)
    private fun readEntries(
        file: Path,
        passwords: List<String>,
        openChannel: (Path) -> SeekableByteChannel,
        passwordRequiredPath: Path,
        charset: Charset,
        zipHeaderCharset: Charset?
    ): List<ReadArchive.Entry> {
        if (isIncompleteZip { openChannel(file) }) {
            return IncompleteZipArchive.readEntries(openChannel(file).newInputStream(), charset)
        }
        val (archive, closeable) = openArchive(
            file, passwords, openChannel, passwordRequiredPath, charset, zipHeaderCharset
        )
        return closeable.use {
            val entries = ArrayList<ReadArchive.Entry>()
            val budget = ArchiveMetadataBudget()
            while (true) {
                val entry = archive.readEntry(charset) ?: break
                budget.accept(entry.name, entry.declaredSize)
                entries += entry
            }
            entries
        }
    }

    @Throws(IOException::class)
    internal fun newInputStream(
        file: Path,
        passwords: List<String>,
        entry: ReadArchive.Entry,
        maxExpandedSize: Long = ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE,
        expansionBudget: ArchiveExpansionBudget = ArchiveExpansionBudget(),
        openChannel: (Path) -> SeekableByteChannel = { it.newByteChannel() },
        passwordRequiredPath: Path = file.createArchiveRootPath(),
        fileNameCharset: Charset? = null,
        zipHeaderCharset: Charset? = null
    ): InputStream? {
        require(maxExpandedSize in 0..ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE)
        val charset = fileNameCharset ?: archiveFileNameCharset
        if (isIncompleteZip { openChannel(file) }) {
            return IncompleteZipArchive.newInputStream(
                openChannel(file).newInputStream(), charset, entry.name, maxExpandedSize,
                expansionBudget
            )
        }
        val (archive, closeable) = openArchive(
            file, passwords, openChannel, passwordRequiredPath, charset, zipHeaderCharset
        )
        var successful = false
        return try {
            val budget = ArchiveMetadataBudget()
            while (true) {
                val currentEntry = archive.readEntry(charset) ?: break
                budget.accept(currentEntry.name, currentEntry.declaredSize)
                if (currentEntry.name != entry.name) {
                    continue
                }
                val inputStream = archive.newDataInputStream()
                val limitedInputStream = ExpandedSizeLimitedInputStream(
                    inputStream, maxExpandedSize, expansionBudget
                )
                val closeableInputStream = CloseableInputStream(limitedInputStream, closeable)
                successful = true
                return closeableInputStream
            }
            null
        } finally {
            if (!successful) {
                closeable.close()
            }
        }
    }

    private fun isIncompleteZip(openChannel: () -> SeekableByteChannel): Boolean {
        val channel = try {
            openChannel()
        } catch (e: InterruptedIOException) {
            throw e
        } catch (_: IOException) {
            // Stream-only providers continue to use the existing archive reader.
            return false
        }
        return channel.use(IncompleteZipArchive::isIncomplete)
    }

    private fun validateSymbolicLinkTarget(entry: ReadArchive.Entry) {
        if (!entry.isSymbolicLink) return
        val target = entry.symbolicLinkTarget
            ?: throw IOException("Archive symbolic link ${entry.name} has no target")
        if (target.isEmpty() || target.startsWith('/') || target.split('/').any { it == ".." }) {
            throw IOException("Archive symbolic link ${entry.name} has an unsafe target")
        }
    }

    @Throws(IOException::class)
    private fun openArchive(
        file: Path,
        passwords: List<String>,
        openChannel: (Path) -> SeekableByteChannel,
        passwordRequiredPath: Path,
        fileNameCharset: Charset,
        zipHeaderCharset: Charset?
    ): Pair<ArchiveSession, ArchiveCloseable> {
        val volumes = RarArchiveVolumes.resolve(file)
        if (volumes.size > 1) {
            val archive = ReadArchive(volumes, passwords, openChannel)
            val session = LibarchiveSession(archive)
            return session to ArchiveCloseable(session)
        }
        var channelToClose = try {
            CacheSizeSeekableByteChannel(openChannel(file))
        } catch (e: ArchivePasswordRequiredException) {
            // The containing archive may require a password to read this archive file.
            throw e
        } catch (e: InterruptedIOException) {
            throw e
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
        if (channelToClose != null) {
            var successful = false
            try {
                val initialChannel = channelToClose
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    initialChannel.isSevenZArchive()
                ) {
                    val sevenZArchive = try {
                        SevenZArchiveReader(file, initialChannel, passwords, passwordRequiredPath)
                    } catch (e: ArchivePasswordRequiredException) {
                        throw e
                    } catch (e: InterruptedIOException) {
                        throw e
                    } catch (_: IOException) {
                        initialChannel.close()
                        channelToClose = null
                        channelToClose = openSeekableChannel { openChannel(file) }
                        null
                    }
                    if (sevenZArchive != null && sevenZArchive.hasEncryptedEntries) {
                        val session = SevenZSession(sevenZArchive)
                        channelToClose = null
                        successful = true
                        return session to ArchiveCloseable(session)
                    }
                    if (sevenZArchive != null) {
                        sevenZArchive.close()
                        channelToClose = null
                    }
                    if (channelToClose == null) {
                        channelToClose = openSeekableChannel { openChannel(file) }
                    }
                }
                val archiveChannel = channelToClose
                if (archiveChannel != null) {
                    val archive = ReadArchive(archiveChannel, passwords, zipHeaderCharset)
                    val session = LibarchiveSession(archive)
                    successful = true
                    return session to ArchiveCloseable(session, archiveChannel)
                }
            } finally {
                if (!successful) {
                    channelToClose?.close()
                }
            }
        }
        val inputStream = file.newInputStream()
        var successful = false
        try {
            val archive = ReadArchive(inputStream, passwords, zipHeaderCharset)
            val session = LibarchiveSession(archive)
            successful = true
            return session to ArchiveCloseable(session, inputStream)
        } finally {
            if (!successful) {
                inputStream.close()
            }
        }
    }

    private fun SeekableByteChannel.isSevenZArchive(): Boolean {
        val originalPosition = position()
        var exception: IOException? = null
        try {
            position(0)
            val signature = ByteBuffer.allocate(SevenZArchiveReader.SIGNATURE_SIZE)
            while (signature.hasRemaining()) {
                val bytesRead = read(signature)
                if (bytesRead <= 0) break
            }
            return SevenZArchiveReader.matches(signature.array(), signature.position())
        } catch (e: IOException) {
            exception = e
            throw e
        } finally {
            try {
                position(originalPosition)
            } catch (e: IOException) {
                if (exception == null) {
                    throw e
                }
                exception.addSuppressed(e)
            }
        }
    }

    private fun openSeekableChannel(
        openChannel: () -> SeekableByteChannel
    ): SeekableByteChannel? = try {
        CacheSizeSeekableByteChannel(openChannel())
    } catch (e: InterruptedIOException) {
        throw e
    } catch (e: Exception) {
        e.printStackTrace()
        null
    }

    // size() may be called repeatedly for ZIP and 7Z, so make it cached to improve performance.
    private fun CacheSizeSeekableByteChannel(channel: SeekableByteChannel): SeekableByteChannel =
        if (channel is ForceableChannel) {
            CacheSizeForceableSeekableByteChannel(channel)
        } else {
            CacheSizeNonForceableSeekableByteChannel(channel)
        }

    private class CacheSizeNonForceableSeekableByteChannel(
        channel: SeekableByteChannel
    ) : DelegateNonForceableSeekableByteChannel(channel) {
        private val size: Long by lazy { super.size() }

        override fun size(): Long = size
    }

    private class CacheSizeForceableSeekableByteChannel(
        channel: SeekableByteChannel
    ) : DelegateForceableSeekableByteChannel(channel) {
        private val size: Long by lazy { super.size() }

        override fun size(): Long = size
    }

    internal val archiveFileNameCharset: Charset
        get() =
            if (isRunningAsRoot) {
                try {
                    val sharedPreferences =
                        PreferenceManager.getDefaultSharedPreferences(rootContext)
                    val key = rootContext.getString(R.string.pref_key_archive_file_name_encoding)
                    val defaultValue = rootContext.getString(
                        R.string.pref_default_value_archive_file_name_encoding
                    )
                    Charset.forName(sharedPreferences.getString(key, defaultValue)!!)
                } catch (e: Exception) {
                    e.printStackTrace()
                    StandardCharsets.UTF_8
                }
            } else {
                Charset.forName(Settings.ARCHIVE_FILE_NAME_ENCODING.valueCompat)
            }

    private class ArchiveCloseable(
        private val archive: ArchiveSession,
        private val closeable: Closeable? = null
    ) : Closeable {
        override fun close() {
            @Suppress("ConvertTryFinallyToUseCall")
            try {
                archive.close()
            } finally {
                closeable?.close()
            }
        }
    }

    private class CloseableInputStream(
        inputStream: InputStream,
        private val closeable: Closeable
    ) : DelegateInputStream(inputStream) {
        @Throws(IOException::class)
        override fun close() {
            var exception: IOException? = null
            try {
                super.close()
            } catch (e: IOException) {
                exception = e
            }
            try {
                closeable.close()
            } catch (e: IOException) {
                if (exception == null) {
                    exception = e
                } else {
                    exception.addSuppressed(e)
                }
            }
            exception?.let { throw it }
        }
    }

    private interface ArchiveSession : Closeable {
        fun readEntry(charset: Charset): ReadArchive.Entry?

        fun newDataInputStream(): InputStream
    }

    private class LibarchiveSession(private val archive: ReadArchive) : ArchiveSession {
        override fun readEntry(charset: Charset): ReadArchive.Entry? = archive.readEntry(charset)

        override fun newDataInputStream(): InputStream = archive.newDataInputStream()

        override fun close() = archive.close()
    }

    private class SevenZSession(private val archive: SevenZArchiveReader) : ArchiveSession {
        override fun readEntry(charset: Charset): ReadArchive.Entry? {
            val entry = archive.readEntry() ?: return null
            val isDirectory = entry.isDirectory
            val lastModifiedTime = if (entry.hasLastModifiedDate) {
                java8.nio.file.attribute.FileTime.fromMillis(entry.lastModifiedDate.time)
            } else {
                null
            }
            val lastAccessTime = if (entry.hasAccessDate) {
                java8.nio.file.attribute.FileTime.fromMillis(entry.accessDate.time)
            } else {
                null
            }
            val creationTime = if (entry.hasCreationDate) {
                java8.nio.file.attribute.FileTime.fromMillis(entry.creationDate.time)
            } else {
                null
            }
            return ReadArchive.Entry(
                entry.name, archive.isCurrentEntryEncrypted, lastModifiedTime, lastAccessTime,
                creationTime,
                if (isDirectory) PosixFileType.DIRECTORY else PosixFileType.REGULAR_FILE,
                entry.size, null, null,
                if (isDirectory) PosixFileMode.DIRECTORY_DEFAULT else PosixFileMode.FILE_DEFAULT,
                null
            )
        }

        override fun newDataInputStream(): InputStream = archive.newDataInputStream()

        override fun close() = archive.close()
    }

}
