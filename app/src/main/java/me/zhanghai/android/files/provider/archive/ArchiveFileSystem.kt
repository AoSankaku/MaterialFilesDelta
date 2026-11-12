/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.archive

import android.os.Parcel
import android.os.Parcelable
import java.nio.charset.Charset
import java8.nio.channels.SeekableByteChannel
import java8.nio.charset.StandardCharsets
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
import java8.nio.file.spi.FileSystemProvider
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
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

    private val lock = ReentrantLock()

    @Volatile
    private var isOpen = true

    private var passwords = listOf<String>()

    private var nameEncodingPolicy = ArchiveNameEncodingPolicy.AUTOMATIC

    private var nameEncodingRevision = 0L

    private var nameMappingRevision = 0L

    private var indexedFileNameCharset: Charset? = null

    @Volatile
    private var nameEncodingMetadataSnapshot = NameEncodingMetadataSnapshot(
        policy = nameEncodingPolicy,
        indexedCharsetName = null,
        decisionRevision = nameEncodingRevision,
        mappingRevision = nameMappingRevision
    )

    private var expansionBudget = ArchiveExpansionBudget()

    private var isRefreshNeeded = true

    private var entries: Map<Path, ReadArchive.Entry>? = null

    private var tree: Map<Path, List<Path>>? = null

    // Keep one materialized source per volume for this nested filesystem, rather than
    // re-expanding its parent for every signature check, directory listing and file preview.
    private val archiveFileCaches = mutableMapOf<Path, ArchiveEntryCache>()

    private fun newArchiveByteChannel(source: Path): SeekableByteChannel = lock.withLock {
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
        lock.withLock {
            ensureEntriesLocked(path)
            getEntryLocked(path)
        }

    @Throws(IOException::class)
    private fun getEntryLocked(path: Path): ReadArchive.Entry =
        lock.withLock {
            entries!![path] ?: throw NoSuchFileException(path.toString())
        }

    @Throws(IOException::class)
    fun newInputStream(file: Path): InputStream =
        lock.withLock {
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
                    zipHeaderCharset = nameEncodingPolicy.explicitCharset()
                )
            } catch (e: ArchiveException) {
                throw e.toFileSystemOrInterruptedIOException(file)
            } ?: throw NoSuchFileException(file.toString())
            ArchiveExceptionInputStream(inputStream, file)
        }

    @Throws(IOException::class)
    fun getDirectoryChildren(directory: Path): List<Path> =
        lock.withLock {
            ensureEntriesLocked(directory)
            val entry = getEntryLocked(directory)
            if (!entry.isDirectory) {
                throw NotDirectoryException(directory.toString())
            }
            tree!![directory]!!
        }

    @Throws(IOException::class)
    fun readSymbolicLink(link: Path): String =
        lock.withLock {
            ensureEntriesLocked(link)
            val entry = getEntryLocked(link)
            if (!entry.isSymbolicLink) {
                throw NotLinkException(link.toString())
            }
            entry.symbolicLinkTarget.orEmpty()
        }

    fun addPassword(password: String) {
        lock.withLock {
            if (!isOpen) {
                throw ClosedFileSystemException()
            }
            passwords += password
        }
    }

    internal fun copyPasswordsTo(target: ArchiveFileSystem) {
        val snapshot = lock.withLock { passwords.toList() }
        target.lock.withLock {
            target.passwords = (target.passwords + snapshot).distinct()
        }
    }

    internal val fileNameEncoding: Charset?
        get() = nameEncodingMetadataSnapshot.policy.explicitCharset()

    internal val hasFileNameEncodingDecision: Boolean
        get() = nameEncodingMetadataSnapshot.policy.hasDecision

    internal val nameEncodingState: ArchiveNameEncodingState
        get() {
            val snapshot = nameEncodingMetadataSnapshot
            return ArchiveNameEncodingState(
                policy = snapshot.policy,
                effectiveCharsetName = snapshot.indexedCharsetName
                    ?: snapshot.policy.charsetName
                    ?: ArchiveReader.archiveFileNameCharset.name(),
                revision = snapshot.decisionRevision,
                nameMappingRevision = snapshot.mappingRevision
            )
        }

    internal fun resolveFileNameEncoding(charsetName: String?) {
        applyFileNameEncodingPolicy(
            charsetName?.let(ArchiveNameEncodingPolicy::explicit)
                ?: ArchiveNameEncodingPolicy.APP_DEFAULT
        )
    }

    internal fun applyFileNameEncodingPolicy(
        policy: ArchiveNameEncodingPolicy
    ): ArchiveNameEncodingChange {
        // Validate before taking the lock or changing any state.
        policy.explicitCharset()
        return lock.withLock {
            applyFileNameEncodingPolicyLocked(policy, expectedRevision = null)!!
        }
    }

    internal fun tryApplyFileNameEncodingPolicy(
        policy: ArchiveNameEncodingPolicy,
        expectedRevision: Long
    ): ArchiveNameEncodingChange? {
        // The settings dialog is shown on Main. Never make it wait for an archive read/index.
        policy.explicitCharset()
        if (!lock.tryLock()) return null
        return try {
            applyFileNameEncodingPolicyLocked(policy, expectedRevision)
        } finally {
            lock.unlock()
        }
    }

    private fun applyFileNameEncodingPolicyLocked(
        policy: ArchiveNameEncodingPolicy,
        expectedRevision: Long?
    ): ArchiveNameEncodingChange? {
        if (!isOpen) {
            if (expectedRevision != null) return null
            throw ClosedFileSystemException()
        }
        if (expectedRevision != null && nameEncodingRevision != expectedRevision) return null
        val previousPolicy = nameEncodingPolicy
        val previousDecoding = currentNameDecodingSignatureLocked()
        nameEncodingPolicy = policy
        nameEncodingRevision++
        clearArchiveStateLocked()
        if (previousDecoding != currentNameDecodingSignatureLocked()) {
            nameMappingRevision++
        }
        publishNameEncodingMetadataLocked()
        ArchiveNameEncodingNotifications.post(rootDirectory)
        return ArchiveNameEncodingChange(
            rootDirectory, previousPolicy, policy, nameEncodingRevision, this
        )
    }

    internal fun undoFileNameEncodingChange(
        change: ArchiveNameEncodingChange,
        restoreAutomaticDetection: Boolean
    ): Boolean {
        if (!lock.tryLock()) return false
        return try {
            undoFileNameEncodingChangeLocked(change, restoreAutomaticDetection)
        } finally {
            lock.unlock()
        }
    }

    private fun undoFileNameEncodingChangeLocked(
        change: ArchiveNameEncodingChange,
        restoreAutomaticDetection: Boolean
    ): Boolean {
        if (!isOpen || nameEncodingRevision != change.appliedRevision) return false
        val previousPolicy = if (
            !restoreAutomaticDetection && change.previousPolicy == ArchiveNameEncodingPolicy.AUTOMATIC
        ) {
            ArchiveNameEncodingPolicy.APP_DEFAULT
        } else {
            change.previousPolicy
        }
        previousPolicy.explicitCharset()
        val previousDecoding = currentNameDecodingSignatureLocked()
        nameEncodingPolicy = previousPolicy
        nameEncodingRevision++
        clearArchiveStateLocked()
        if (previousDecoding != currentNameDecodingSignatureLocked()) {
            nameMappingRevision++
        }
        publishNameEncodingMetadataLocked()
        ArchiveNameEncodingNotifications.post(rootDirectory)
        return true
    }

    internal fun copyFileNameEncodingTo(target: ArchiveFileSystem) {
        val policy = lock.withLock { nameEncodingPolicy }
        target.lock.withLock {
            if (!target.isOpen) throw ClosedFileSystemException()
            target.nameEncodingPolicy = policy
            target.nameEncodingRevision++
            target.nameMappingRevision++
            target.clearArchiveStateLocked()
            target.publishNameEncodingMetadataLocked()
        }
    }

    private fun currentNameDecodingSignatureLocked(): NameDecodingSignature {
        val charset = nameEncodingPolicy.explicitCharset()
        return NameDecodingSignature(
            effectiveCharsetName = indexedFileNameCharset?.name()
                ?: charset?.name()
                ?: ArchiveReader.archiveFileNameCharset.name(),
            zipHeaderCharsetName = charset?.takeIf { it != StandardCharsets.UTF_8 }?.name()
        )
    }

    fun refresh() {
        lock.withLock {
            if (!isOpen) {
                throw ClosedFileSystemException()
            }
            clearArchiveStateLocked()
            publishNameEncodingMetadataLocked()
        }
    }

    private fun publishNameEncodingMetadataLocked() {
        nameEncodingMetadataSnapshot = NameEncodingMetadataSnapshot(
            policy = nameEncodingPolicy,
            indexedCharsetName = indexedFileNameCharset?.name(),
            decisionRevision = nameEncodingRevision,
            mappingRevision = nameMappingRevision
        )
    }

    private data class NameEncodingMetadataSnapshot(
        val policy: ArchiveNameEncodingPolicy,
        val indexedCharsetName: String?,
        val decisionRevision: Long,
        val mappingRevision: Long
    )

    private fun clearArchiveStateLocked() {
        isRefreshNeeded = true
        entries = null
        tree = null
        indexedFileNameCharset = null
        archiveFileCaches.values.forEach { it.close() }
        archiveFileCaches.clear()
        expansionBudget = ArchiveExpansionBudget()
    }

    private data class NameDecodingSignature(
        val effectiveCharsetName: String,
        val zipHeaderCharsetName: String?
    )

    @Throws(IOException::class)
    private fun ensureEntriesLocked(file: Path) {
        if (!isOpen) {
            throw ClosedFileSystemException()
        }
        if (isRefreshNeeded) {
            val charset = nameEncodingPolicy.explicitCharset() ?: ArchiveReader.archiveFileNameCharset
            val entriesAndTree = try {
                ArchiveReader.readEntries(
                    archiveFile, passwords, rootDirectory, ::newArchiveByteChannel,
                    rootDirectory, charset, nameEncodingPolicy.explicitCharset()
                )
            } catch (e: ArchiveException) {
                throw e.toFileSystemOrInterruptedIOException(file)
            }
            if (!nameEncodingPolicy.hasDecision && charset ==
                StandardCharsets.UTF_8 && android.os.Build.VERSION.SDK_INT >=
                android.os.Build.VERSION_CODES.N
            ) {
                val suggestion = ZipFileNameEncodingDetector.detect(charset) {
                    newArchiveByteChannel(archiveFile)
                }
                if (suggestion != null) {
                    throw ArchiveNameEncodingRequiredException(
                        rootDirectory, suggestion, revision = nameEncodingRevision
                    )
                }
            }
            entries = entriesAndTree.first
            tree = entriesAndTree.second
            indexedFileNameCharset = charset
            isRefreshNeeded = false
            publishNameEncodingMetadataLocked()
        }
    }

    override fun provider(): FileSystemProvider = provider

    override fun close() {
        lock.withLock {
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
            publishNameEncodingMetadataLocked()
        }
    }

    override fun isOpen(): Boolean = isOpen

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
