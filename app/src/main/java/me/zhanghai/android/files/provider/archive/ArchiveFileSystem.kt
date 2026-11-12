/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive

import android.os.Parcel
import android.os.Parcelable
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.ClosedFileSystemException
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.NoSuchFileException
import java8.nio.file.NotDirectoryException
import java8.nio.file.NotLinkException
import java8.nio.file.Path
import java8.nio.file.PathMatcher
import java8.nio.file.WatchService
import java8.nio.file.attribute.UserPrincipalLookupService
import java.nio.charset.Charset
import java8.nio.charset.StandardCharsets
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.provider.archive.archiver.ArchiveExpansionBudget
import me.zhanghai.android.files.provider.archive.archiver.ArchiveReader
import me.zhanghai.android.files.provider.archive.archiver.ReadArchive
import me.zhanghai.android.files.provider.archive.archiver.ZipFileNameEncodingDetector
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.ByteStringBuilder
import me.zhanghai.android.files.provider.common.ByteStringListPathCreator
import me.zhanghai.android.files.provider.common.IsDirectoryException
import me.zhanghai.android.files.provider.common.newByteChannel
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.files.provider.root.isRunningAsRoot
import me.zhanghai.android.files.provider.root.rootContext
import me.zhanghai.android.libarchive.ArchiveException
import java.io.IOException
import java.io.InputStream

internal class ArchiveFileSystem(
    private val provider: ArchiveFileSystemProvider,
    val archiveFile: Path
) : FileSystem(), ByteStringListPathCreator, Parcelable {
    val rootDirectory = ArchivePath(this, SEPARATOR_BYTE_STRING)

    init {
        if (!rootDirectory.isAbsolute) {
            throw AssertionError("Root directory $rootDirectory must be absolute")
        }
        if (rootDirectory.nameCount != 0) {
            throw AssertionError("Root directory $rootDirectory must contain no names")
        }
    }

    val defaultDirectory: ArchivePath
        get() = rootDirectory

    private val lock = Any()

    private var isOpen = true

    private var passwords = listOf<String>()

    private var hasNameEncodingDecision = false

    private var nameEncoding: Charset? = null

    private var indexedFileNameCharset: Charset? = null

    private var expansionBudget = ArchiveExpansionBudget()

    private var isRefreshNeeded = true

    private var entries: Map<Path, ReadArchive.Entry>? = null

    private var tree: Map<Path, List<Path>>? = null

    // Keep one materialized source per volume for this nested filesystem, rather than
    // re-expanding its parent for every signature check, directory listing and file preview.
    private val archiveFileCaches = mutableMapOf<Path, ArchiveEntryCache>()

    private fun newArchiveByteChannel(source: Path): SeekableByteChannel = synchronized(lock) {
        if (!isOpen) throw ClosedFileSystemException()
        if (!source.isArchivePath) {
            source.newByteChannel()
        } else {
            val cache = archiveFileCaches.getOrPut(source) {
                val context = if (isRunningAsRoot) rootContext else application
                ArchiveEntryCache.open(context.cacheDir) { source.newInputStream() }
            }
            cache.newChannel()
        }
    }

    @Throws(IOException::class)
    fun getEntry(path: Path): ReadArchive.Entry =
        synchronized(lock) {
            ensureEntriesLocked(path)
            getEntryLocked(path)
        }

    @Throws(IOException::class)
    private fun getEntryLocked(path: Path): ReadArchive.Entry =
        synchronized(lock) {
            entries!![path] ?: throw NoSuchFileException(path.toString())
        }

    @Throws(IOException::class)
    fun newInputStream(file: Path): InputStream =
        synchronized(lock) {
            ensureEntriesLocked(file)
            val entry = getEntryLocked(file)
            if (entry.isDirectory) {
                throw IsDirectoryException(file.toString())
            }
            val inputStream = try {
                ArchiveReader.newInputStream(
                    archiveFile, passwords, entry, expansionBudget = expansionBudget,
                    openChannel = ::newArchiveByteChannel,
                    passwordRequiredPath = file,
                    fileNameCharset = indexedFileNameCharset,
                    zipHeaderCharset = nameEncoding
                )
            } catch (e: ArchiveException) {
                throw e.toFileSystemOrInterruptedIOException(file)
            } ?: throw NoSuchFileException(file.toString())
            ArchiveExceptionInputStream(inputStream, file)
        }

    @Throws(IOException::class)
    fun getDirectoryChildren(directory: Path): List<Path> =
        synchronized(lock) {
            ensureEntriesLocked(directory)
            val entry = getEntryLocked(directory)
            if (!entry.isDirectory) {
                throw NotDirectoryException(directory.toString())
            }
            tree!![directory]!!
        }

    @Throws(IOException::class)
    fun readSymbolicLink(link: Path): String =
        synchronized(lock) {
            ensureEntriesLocked(link)
            val entry = getEntryLocked(link)
            if (!entry.isSymbolicLink) {
                throw NotLinkException(link.toString())
            }
            entry.symbolicLinkTarget.orEmpty()
        }

    fun addPassword(password: String) {
        synchronized(lock) {
            if (!isOpen) {
                throw ClosedFileSystemException()
            }
            passwords += password
        }
    }

    internal fun copyPasswordsTo(target: ArchiveFileSystem) {
        val snapshot = synchronized(lock) { passwords.toList() }
        synchronized(target.lock) {
            target.passwords = (target.passwords + snapshot).distinct()
        }
    }

    internal val fileNameEncoding: Charset?
        get() = synchronized(lock) { nameEncoding }

    internal val hasFileNameEncodingDecision: Boolean
        get() = synchronized(lock) { hasNameEncodingDecision }

    internal fun resolveFileNameEncoding(charsetName: String?) {
        val charset = charsetName?.let(Charset::forName)
        synchronized(lock) {
            if (!isOpen) throw ClosedFileSystemException()
            hasNameEncodingDecision = true
            nameEncoding = charset
            clearArchiveStateLocked()
        }
    }

    internal fun copyFileNameEncodingTo(target: ArchiveFileSystem) {
        val (hasDecision, charset) = synchronized(lock) {
            hasNameEncodingDecision to nameEncoding
        }
        synchronized(target.lock) {
            if (!target.isOpen) throw ClosedFileSystemException()
            target.hasNameEncodingDecision = hasDecision
            target.nameEncoding = charset
            target.clearArchiveStateLocked()
        }
    }

    fun refresh() {
        synchronized(lock) {
            if (!isOpen) {
                throw ClosedFileSystemException()
            }
            clearArchiveStateLocked()
        }
    }

    private fun clearArchiveStateLocked() {
        isRefreshNeeded = true
        entries = null
        tree = null
        indexedFileNameCharset = null
        archiveFileCaches.values.forEach { it.close() }
        archiveFileCaches.clear()
        expansionBudget = ArchiveExpansionBudget()
    }

    @Throws(IOException::class)
    private fun ensureEntriesLocked(file: Path) {
        if (!isOpen) {
            throw ClosedFileSystemException()
        }
        if (isRefreshNeeded) {
            val charset = nameEncoding ?: ArchiveReader.archiveFileNameCharset
            val entriesAndTree = try {
                ArchiveReader.readEntries(
                    archiveFile, passwords, rootDirectory, ::newArchiveByteChannel,
                    rootDirectory, charset, nameEncoding
                )
            } catch (e: ArchiveException) {
                throw e.toFileSystemOrInterruptedIOException(file)
            }
            if (!hasNameEncodingDecision && charset ==
                StandardCharsets.UTF_8 && android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.N
            ) {
                val suggestion = ZipFileNameEncodingDetector.detect(charset) {
                    newArchiveByteChannel(archiveFile)
                }
                if (suggestion != null) {
                    throw ArchiveNameEncodingRequiredException(rootDirectory, suggestion)
                }
            }
            entries = entriesAndTree.first
            tree = entriesAndTree.second
            indexedFileNameCharset = charset
            isRefreshNeeded = false
        }
    }

    override fun provider(): FileSystemProvider = provider

    override fun close() {
        synchronized(lock) {
            if (!isOpen) {
                return
            }
            provider.removeFileSystem(this)
            isRefreshNeeded = false
            entries = null
            tree = null
            isOpen = false
            archiveFileCaches.values.forEach { it.close() }
            archiveFileCaches.clear()
        }
    }

    override fun isOpen(): Boolean = synchronized(lock) { isOpen }

    override fun isReadOnly(): Boolean = true

    override fun getSeparator(): String = SEPARATOR_STRING

    override fun getRootDirectories(): Iterable<Path> = listOf(rootDirectory)

    override fun getFileStores(): Iterable<FileStore> {
        // TODO
        throw UnsupportedOperationException()
    }

    override fun supportedFileAttributeViews(): Set<String> =
        ArchiveFileAttributeView.SUPPORTED_NAMES

    override fun getPath(first: String, vararg more: String): ArchivePath {
        val path = ByteStringBuilder(first.toByteString())
            .apply { more.forEach { append(SEPARATOR).append(it.toByteString()) } }
            .toByteString()
        return ArchivePath(this, path)
    }

    override fun getPath(first: ByteString, vararg more: ByteString): ArchivePath {
        val path = ByteStringBuilder(first)
            .apply { more.forEach { append(SEPARATOR).append(it) } }
            .toByteString()
        return ArchivePath(this, path)
    }

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher {
        throw UnsupportedOperationException()
    }

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService {
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun newWatchService(): WatchService {
        // TODO
        throw UnsupportedOperationException()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) {
            return true
        }
        if (javaClass != other?.javaClass) {
            return false
        }
        other as ArchiveFileSystem
        return archiveFile == other.archiveFile
    }

    override fun hashCode(): Int = archiveFile.hashCode()

    override fun describeContents(): Int = 0

    override fun writeToParcel(dest: Parcel, flags: Int) {
        dest.writeParcelable(archiveFile as Parcelable, flags)
    }

    companion object {
        const val SEPARATOR = '/'.code.toByte()
        private val SEPARATOR_BYTE_STRING = SEPARATOR.toByteString()
        private const val SEPARATOR_STRING = SEPARATOR.toInt().toChar().toString()

        @JvmField
        val CREATOR = object : Parcelable.Creator<ArchiveFileSystem> {
            override fun createFromParcel(source: Parcel): ArchiveFileSystem {
                val archiveFile = source.readParcelable<Parcelable>(Path::class.java.classLoader)
                    as Path
                return ArchiveFileSystemProvider.getOrNewFileSystem(archiveFile)
            }

            override fun newArray(size: Int): Array<ArchiveFileSystem?> = arrayOfNulls(size)
        }
    }
}
