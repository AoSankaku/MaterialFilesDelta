/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.os.Parcel
import android.os.Parcelable
import java.io.IOException
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URI
import java.util.UUID
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.AccessDeniedException
import java8.nio.file.AccessMode
import java8.nio.file.CopyOption
import java8.nio.file.DirectoryStream
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.FileStore
import java8.nio.file.FileSystem
import java8.nio.file.FileSystemNotFoundException
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.NotDirectoryException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.PathMatcher
import java8.nio.file.ProviderMismatchException
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import java8.nio.file.WatchService
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileAttribute
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.attribute.FileTime
import java8.nio.file.attribute.UserPrincipalLookupService
import java8.nio.file.spi.FileSystemProvider
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.compat.readBooleanCompat
import me.zhanghai.android.files.compat.writeBooleanCompat
import me.zhanghai.android.files.compat.writeParcelableListCompat
import me.zhanghai.android.files.provider.common.AbstractBasicFileAttributes
import me.zhanghai.android.files.provider.common.AbstractPathObservable
import me.zhanghai.android.files.provider.common.BasicFileType
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.ByteStringBuilder
import me.zhanghai.android.files.provider.common.ByteStringListPath
import me.zhanghai.android.files.provider.common.ByteStringListPathCreator
import me.zhanghai.android.files.provider.common.IsDirectoryException
import me.zhanghai.android.files.provider.common.PathListDirectoryStream
import me.zhanghai.android.files.provider.common.PathObservable
import me.zhanghai.android.files.provider.common.PathObservableProvider
import me.zhanghai.android.files.provider.common.Searchable
import me.zhanghai.android.files.provider.common.UriAuthority
import me.zhanghai.android.files.provider.common.WalkFileTreeSearchable
import me.zhanghai.android.files.provider.common.toCopyOptions
import me.zhanghai.android.files.provider.common.toAccessModes
import me.zhanghai.android.files.provider.common.toByteString
import me.zhanghai.android.files.provider.common.toOpenOptions
import me.zhanghai.android.files.provider.common.create
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.FileTimeParceler
import me.zhanghai.android.files.provider.common.decodedPathByteString
import me.zhanghai.android.files.provider.document.isDocumentPath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.util.readParcelable
import me.zhanghai.android.files.util.readParcelableListCompat
import me.zhanghai.android.files.util.asFileNameOrNull
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultSession
import org.deltavault.core.VaultStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

private const val MAX_PLAINTEXT_BYTES = 16 * 1024 * 1024
private const val READ_BUFFER_BYTES = 64 * 1024

/** An ephemeral plaintext view over one authenticated Cryptomator session. */
object CryptomatorFileSystemProvider : FileSystemProvider(), PathObservableProvider, Searchable {
    private const val SCHEME = "cryptomator"
    private val mounts = ConcurrentHashMap<String, CryptomatorFileSystem>()

    override fun getScheme(): String = SCHEME

    /** Mount a decrypted view. A fresh UUID prevents paths from a prior unlock resolving later. */
    fun mount(root: Path, entry: CryptomatorSessions.Entry): Path {
        synchronized(mounts) {
            if (!entry.isUsable) throw IllegalStateException("Vault session is revoked")
            mounts.values.firstOrNull { it.entry === entry && it.isOpen }?.let { return it.rootDirectory }
            val mountId = UUID.randomUUID().toString()
            val fileSystem = CryptomatorFileSystem(this, root, mountId, entry)
            check(mounts.putIfAbsent(mountId, fileSystem) == null)
            return fileSystem.rootDirectory
        }
    }

    /** Close a mount and wipe all pending plaintext buffers before notifying observers. */
    fun unmount(entry: CryptomatorSessions.Entry) {
        val fileSystems = mounts.values.filter { it.entry === entry }
        fileSystems.forEach { it.close() }
    }

    override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem =
        throw UnsupportedOperationException("Mount a Cryptomator session directly")

    override fun newFileSystem(file: Path, env: Map<String, *>): FileSystem =
        throw UnsupportedOperationException("Mount a Cryptomator session directly")

    override fun getFileSystem(uri: URI): FileSystem = findFileSystem(uri)

    override fun getPath(uri: URI): Path {
        val fileSystem = findFileSystem(uri)
        val token = uri.decodedPathByteString?.toString()?.removePrefix("/")
            ?: throw IllegalArgumentException("URI must have an opaque path token")
        if (token.isEmpty() || token.contains('/')) throw IllegalArgumentException("Invalid path token")
        val path = fileSystem.resolvePathToken(token)
            ?: throw FileSystemNotFoundException("Path token is no longer available")
        return fileSystem.getPath(path)
    }

    private fun findFileSystem(uri: URI): CryptomatorFileSystem {
        require(uri.scheme == SCHEME) { "URI scheme must be " + SCHEME }
        val mountId = uri.rawAuthority ?: throw IllegalArgumentException("URI must have a mount UUID")
        try {
            UUID.fromString(mountId)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("URI authority must be a mount UUID", e)
        }
        return mounts[mountId] ?: throw FileSystemNotFoundException(mountId)
    }

    internal fun remove(fileSystem: CryptomatorFileSystem) {
        mounts.remove(fileSystem.mountId, fileSystem)
    }

    /** Returns the authenticated seekable stream used by encrypted preview viewers. */
    fun openVaultStream(path: Path): VaultStream {
        val cryptomatorPath = path.requireCryptomatorPath()
        val node = cryptomatorPath.fileSystem.resolveNode(cryptomatorPath)
            ?: throw IsDirectoryException(path.errorDescription())
        if (node.directory) throw IsDirectoryException(path.errorDescription())
        return cryptomatorPath.fileSystem.withStorageAccess {
            cryptomatorPath.fileSystem.entry!!.session.openStream(checkNotNull(node.cryptomator))
        }
    }

    fun openMountedReader(path: Path): RemoteStore.Reader {
        val mounted = path.requireCryptomatorPath()
        val node = mounted.fileSystem.resolveNode(mounted)
            ?: throw IsDirectoryException(path.errorDescription())
        if (node.directory) throw IsDirectoryException(path.errorDescription())
        return mounted.fileSystem.openReader(node)
    }

    /** Returns a wiping in-memory read and its strong ciphertext ETag for editor conflict checks. */
    fun readVaultFile(path: Path): VaultSession.ReadFile {
        val cryptomatorPath = path.requireCryptomatorPath()
        val node = cryptomatorPath.fileSystem.resolveNode(cryptomatorPath)
            ?: throw IsDirectoryException(path.errorDescription())
        if (node.directory) throw IsDirectoryException(path.errorDescription())
        val fileSystem = cryptomatorPath.fileSystem
        val read = fileSystem.withStorageAccess {
            fileSystem.entry!!.session.read(checkNotNull(node.cryptomator))
        }
        try {
            fileSystem.register(WipingReadResource(read))
        } catch (error: Exception) {
            read.close()
            throw error
        }
        return read
    }

    /** Replaces a file conditionally and returns the published ciphertext version. */
    fun overwriteVaultFile(path: Path, bytes: ByteArray, etag: String): String {
        val cryptomatorPath = path.requireCryptomatorPath()
        return cryptomatorPath.fileSystem.overwrite(cryptomatorPath, bytes, etag)
    }

    /** Renames an unlocked Cryptomator entry in its current directory. */
    internal fun renameVaultEntry(path: Path, newName: String) {
        val source = path.requireCryptomatorPath()
        val fileSystem = source.fileSystem
        fileSystem.ensureWritable(source)
        if (newName.asFileNameOrNull() == null || newName == "." || newName == "..") {
            throw IOException("Invalid vault entry name.")
        }
        val entry = fileSystem.entry ?: throw AccessDeniedException(source.errorDescription())
        if (entry.solidFolder != null || source.toAbsolutePath().normalize().parent == null) {
            throw AccessDeniedException(source.errorDescription())
        }
        val node = fileSystem.resolveNode(source)?.cryptomator
            ?: throw NoSuchFileException(source.errorDescription())
        try {
            fileSystem.withStorageAccess { entry.session.rename(node, newName) }
            fileSystem.ensureOpen(source)
        } catch (error: java.nio.file.FileAlreadyExistsException) {
            throw FileAlreadyExistsException(source.errorDescription()).apply { initCause(error) }
        } finally {
            if (fileSystem.isOpen) fileSystem.notifyChanged()
        }
    }

    /** Discard an uncommitted vault output stream after a failed copy or write. */
    fun abortOutputStream(stream: OutputStream) {
        (stream as? ChannelOutputStream)?.abort()
    }

    /** Copies with bounded memory, closes the input, and publishes only complete ciphertext. */
    fun copyFrom(
        file: Path,
        input: InputStream,
        size: Long,
        replaceExisting: Boolean,
        progressIntervalMillis: Long,
        progressListener: ((Long) -> Unit)?,
        lastModifiedMillis: Long? = null
    ) {
        val path = file.requireCryptomatorPath()
        val fileSystem = path.fileSystem
        val source = VaultInputSource(input, size, progressIntervalMillis, progressListener)
        try {
            fileSystem.register(source)
            fileSystem.ensureOpen(path)
            fileSystem.ensureWritable(path)
            val existing = fileSystem.resolveNodeOrNull(path)
            if (existing != null && !replaceExisting) throw FileAlreadyExistsException(file.errorDescription())
            if (existing?.directory == true || path.toAbsolutePath().normalize().nameCount == 0) {
                throw IsDirectoryException(file.errorDescription())
            }
            if (existing == null) {
                val absolute = path.toAbsolutePath().normalize()
                val parent = absolute.parent ?: fileSystem.rootDirectory
                fileSystem.writeNew(
                    fileSystem.getDirectoryNode(parent), absolute.fileName.toString(), source, lastModifiedMillis
                )
            } else {
                fileSystem.overwrite(existing, source)
            }
            fileSystem.ensureOpen(path)
            fileSystem.notifyChanged()
        } finally {
            source.close()
            fileSystem.unregister(source)
        }
    }

    @Throws(IOException::class)
    override fun newInputStream(file: Path, vararg options: OpenOption): InputStream {
        val cryptomatorPath = file.requireCryptomatorPath()
        val parsedOptions = options.toOpenOptions()
        if (parsedOptions.write || parsedOptions.append || parsedOptions.create || parsedOptions.createNew ||
            parsedOptions.truncateExisting || parsedOptions.deleteOnClose) {
            throw UnsupportedOperationException(options.contentToString())
        }
        val node = cryptomatorPath.fileSystem.resolveNode(cryptomatorPath)
            ?: throw IsDirectoryException(file.errorDescription())
        if (node.directory) throw IsDirectoryException(file.errorDescription())
        val fileSystem = cryptomatorPath.fileSystem
        val stream = VaultInputStream(fileSystem, fileSystem.openReader(node))
        try {
            fileSystem.register(stream)
        } catch (error: Exception) {
            stream.revoke()
            throw error
        }
        return stream
    }

    @Throws(IOException::class)
    override fun newOutputStream(file: Path, vararg options: OpenOption): OutputStream {
        val effectiveOptions = if (options.isEmpty()) {
            setOf(StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)
        } else {
            options.toSet() + StandardOpenOption.WRITE
        }
        val channel = newByteChannel(file, effectiveOptions)
        return ChannelOutputStream(channel)
    }

    @Throws(IOException::class)
    override fun newFileChannel(
        file: Path,
        options: Set<OpenOption>,
        vararg attributes: FileAttribute<*>
    ): java8.nio.channels.FileChannel {
        file.requireCryptomatorPath()
        if (attributes.isNotEmpty()) throw UnsupportedOperationException(attributes.contentToString())
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun newByteChannel(
        file: Path,
        options: Set<OpenOption>,
        vararg attributes: FileAttribute<*>
    ): SeekableByteChannel {
        val path = file.requireCryptomatorPath()
        if (attributes.isNotEmpty()) throw UnsupportedOperationException(attributes.contentToString())
        val parsed = options.toOpenOptions()
        if (parsed.deleteOnClose || parsed.sync || parsed.dsync || parsed.sparse) {
            throw UnsupportedOperationException(options.toString())
        }
        val fileSystem = path.fileSystem
        fileSystem.ensureOpen(path)
        if (parsed.write) fileSystem.ensureWritable(path)
        if (path.toAbsolutePath().normalize().nameCount == 0) throw IsDirectoryException(file.errorDescription())
        val existing = fileSystem.resolveNodeOrNull(path)
        if (parsed.createNew && existing != null) throw FileAlreadyExistsException(file.errorDescription())
        if (existing == null && !parsed.create && !parsed.createNew) throw NoSuchFileException(file.errorDescription())
        if (existing?.directory == true) throw IsDirectoryException(file.errorDescription())
        if (existing == null) {
            val parent = path.toAbsolutePath().normalize().parent ?: fileSystem.rootDirectory
            fileSystem.getDirectoryNode(parent)
        }

        if (!parsed.write) {
            val node = existing ?: throw NoSuchFileException(file.errorDescription())
            val stream = fileSystem.openReader(node)
            val channel = ReadOnlyVaultChannel(fileSystem, stream)
            try {
                fileSystem.register(channel)
            } catch (error: Exception) {
                channel.revoke()
                throw error
            }
            return channel
        }

        var data = ByteArray(0)
        var etag: String? = null
        if (existing != null) {
            if (existing.solid != null) throw FileAlreadyExistsException(path.errorDescription())
            val read = fileSystem.entry!!.session.read(checkNotNull(existing.cryptomator))
            try {
                if (read.bytes.size > MAX_PLAINTEXT_BYTES) throw IOException("File exceeds the in-memory edit limit")
                etag = read.etag
                if (!parsed.truncateExisting) data = read.bytes.clone()
            } finally {
                read.close()
            }
        }
        val channel = WritableVaultChannel(fileSystem, path, existing, etag, data, parsed.append)
        try {
            fileSystem.register(channel)
        } catch (error: Exception) {
            channel.revoke()
            throw error
        }
        return channel
    }

    @Throws(IOException::class)
    override fun newDirectoryStream(
        directory: Path,
        filter: DirectoryStream.Filter<in Path>
    ): DirectoryStream<Path> {
        val path = directory.requireCryptomatorPath()
        return PathListDirectoryStream(path.fileSystem.getDirectoryChildren(path), filter)
    }

    /** Visits presentation metadata from a single enumeration, without retaining a node cache. */
    internal fun visitFileList(
        directory: Path, onEntry: (Path, BasicFileAttributes, Boolean) -> Unit
    ) {
        val path = directory.requireCryptomatorPath()
        path.fileSystem.visitFileList(path, onEntry)
    }

    internal fun hasNestedCryptomatorMarkers(directory: Path): Boolean {
        val path = directory.requireCryptomatorPath()
        val folder = path.fileSystem.entry?.solidFolder ?: return false
        val node = path.fileSystem.getDirectoryNode(path)
        return try {
            path.fileSystem.withStorageAccess { folder.hasCryptomatorMarkers(node?.solid) }
        } catch (error: IOException) {
            if (!path.fileSystem.isOpen || Thread.currentThread().isInterrupted) throw error
            false
        }
    }

    @Throws(IOException::class)
    override fun createDirectory(directory: Path, vararg attributes: FileAttribute<*>) {
        val path = directory.requireCryptomatorPath()
        if (attributes.isNotEmpty()) throw UnsupportedOperationException(attributes.contentToString())
        path.fileSystem.createDirectory(path)
    }

    override fun createSymbolicLink(link: Path, target: Path, vararg attributes: FileAttribute<*>) {
        link.requireCryptomatorPath()
        throw UnsupportedOperationException("Cryptomator symbolic links are not supported")
    }

    override fun createLink(link: Path, existing: Path) {
        link.requireCryptomatorPath()
        throw UnsupportedOperationException("Cryptomator hard links are not supported")
    }

    @Throws(IOException::class)
    override fun delete(path: Path) {
        path.requireCryptomatorPath()
        throw UnsupportedOperationException("Cryptomator deletion is not supported")
    }

    @Throws(IOException::class)
    override fun readSymbolicLink(link: Path): Path {
        link.requireCryptomatorPath()
        throw UnsupportedOperationException("Cryptomator symbolic links are not supported")
    }

    @Throws(IOException::class)
    override fun copy(source: Path, target: Path, vararg options: CopyOption) {
        val sourcePath = source.requireCryptomatorPath()
        val targetPath = target.requireCryptomatorPath()
        val copyOptions = options.toCopyOptions()
        if (copyOptions.atomicMove) throw UnsupportedOperationException(StandardCopyOption.ATOMIC_MOVE.toString())
        val sourceNode = sourcePath.fileSystem.resolveNode(sourcePath)
            ?: throw NoSuchFileException(source.errorDescription())
        if (sourcePath.fileSystem === targetPath.fileSystem &&
            sourcePath.toAbsolutePath().normalize() == targetPath.toAbsolutePath().normalize()) return
        if (sourceNode.directory) {
            if (targetPath.fileSystem.resolveNodeOrNull(targetPath) != null) {
                throw FileAlreadyExistsException(target.errorDescription())
            }
            targetPath.fileSystem.createDirectory(targetPath)
            return
        }
        val existingTarget = targetPath.fileSystem.resolveNodeOrNull(targetPath)
        if (existingTarget != null && !copyOptions.replaceExisting) {
            throw FileAlreadyExistsException(target.errorDescription())
        }
        if (existingTarget?.directory == true) throw IsDirectoryException(target.errorDescription())
        val stream = sourcePath.fileSystem.openReader(sourceNode)
        val input = VaultInputStream(sourcePath.fileSystem, stream)
        try {
            sourcePath.fileSystem.register(input)
            input.use {
                copyFrom(target, it, stream.size(), copyOptions.replaceExisting,
                    copyOptions.progressIntervalMillis, copyOptions.progressListener,
                    sourceNode.solid?.document?.lastModifiedMillis)
            }
        } finally {
            input.close()
        }
    }

    @Throws(IOException::class)
    override fun move(source: Path, target: Path, vararg options: CopyOption) {
        source.requireCryptomatorPath()
        target.requireCryptomatorPath()
        throw UnsupportedOperationException("Cryptomator move is not supported")
    }

    @Throws(IOException::class)
    override fun isSameFile(path: Path, path2: Path): Boolean {
        val first = path.requireCryptomatorPath()
        val second = path2 as? CryptomatorPath ?: return false
        if (first.fileSystem !== second.fileSystem) return false
        first.fileSystem.resolveNode(first)
        first.fileSystem.resolveNode(second)
        return first.toAbsolutePath().normalize() == second.toAbsolutePath().normalize()
    }

    override fun isHidden(path: Path): Boolean {
        val cryptomatorPath = path.requireCryptomatorPath()
        val name = cryptomatorPath.fileName?.toString() ?: return false
        return name.startsWith(".")
    }

    override fun getFileStore(path: Path): FileStore {
        val cryptomatorPath = path.requireCryptomatorPath()
        return cryptomatorPath.fileSystem.vaultRoot.fileSystem.provider().getFileStore(
            cryptomatorPath.fileSystem.vaultRoot
        )
    }

    @Throws(IOException::class)
    override fun checkAccess(path: Path, vararg modes: AccessMode) {
        val cryptomatorPath = path.requireCryptomatorPath()
        val accessModes = modes.toAccessModes()
        if (accessModes.execute) throw AccessDeniedException(path.errorDescription())
        if (accessModes.write) cryptomatorPath.fileSystem.ensureWritable(cryptomatorPath)
        cryptomatorPath.fileSystem.resolveNode(cryptomatorPath)
    }

    override fun <V : FileAttributeView> getFileAttributeView(
        path: Path,
        type: Class<V>,
        vararg options: LinkOption
    ): V? {
        val cryptomatorPath = path.requireCryptomatorPath()
        if (!type.isAssignableFrom(CryptomatorBasicFileAttributeView::class.java)) return null
        @Suppress("UNCHECKED_CAST")
        return CryptomatorBasicFileAttributeView(cryptomatorPath) as V
    }

    @Throws(IOException::class)
    override fun <A : BasicFileAttributes> readAttributes(
        path: Path,
        type: Class<A>,
        vararg options: LinkOption
    ): A {
        val cryptomatorPath = path.requireCryptomatorPath()
        if (!type.isAssignableFrom(CryptomatorFileAttributes::class.java)) {
            throw UnsupportedOperationException(type.toString())
        }
        @Suppress("UNCHECKED_CAST")
        return cryptomatorPath.fileSystem.readAttributes(cryptomatorPath) as A
    }

    override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): Map<String, Any> {
        path.requireCryptomatorPath()
        throw UnsupportedOperationException()
    }

    override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) {
        path.requireCryptomatorPath()
        throw UnsupportedOperationException()
    }

    @Throws(IOException::class)
    override fun observe(path: Path, intervalMillis: Long): PathObservable =
        path.requireCryptomatorPath().fileSystem.observe(intervalMillis)

    @Throws(IOException::class)
    override fun search(directory: Path, query: String, intervalMillis: Long, listener: (List<Path>) -> Unit) {
        directory.requireCryptomatorPath()
        WalkFileTreeSearchable.search(directory, query, intervalMillis, listener)
    }

    internal fun restorePath(vaultRoot: Path, mountId: String, opaquePathToken: String?): CryptomatorPath {
        val active = mounts[mountId]
        val restored = if (active != null && opaquePathToken != null) active.resolvePathToken(opaquePathToken) else null
        if (restored != null) return active!!.getPath(restored)
        val closedFileSystem = CryptomatorFileSystem(this, vaultRoot, mountId, null)
        return closedFileSystem.rootDirectory
    }
}

internal class CryptomatorFileSystem(
    private val fileSystemProvider: CryptomatorFileSystemProvider,
    val vaultRoot: Path,
    val mountId: String,
    val entry: CryptomatorSessions.Entry?
) : FileSystem(), ByteStringListPathCreator {
    val rootDirectory = CryptomatorPath(this, "/".toByteString())

    private val lock = Any()
    @Volatile private var closed = entry == null
    private val pathTokens = mutableMapOf<String, ByteString>()
    private val pathTokenByPath = mutableMapOf<ByteString, String>()
    private val resources = mutableSetOf<VaultMemoryResource>()
    private val observables = mutableSetOf<CryptomatorPathObservable>()

    override fun provider(): FileSystemProvider = fileSystemProvider

    fun ensureOpen(path: Path? = null) {
        if (!isOpen) throw IOException("Encrypted folder is locked: " + (path?.errorDescription() ?: ""))
    }

    override fun close() {
        val pending: List<VaultMemoryResource>
        val notify: List<CryptomatorPathObservable>
        synchronized(lock) {
            if (closed) return
            closed = true
            pending = resources.toList()
            resources.clear()
            pathTokens.clear()
            pathTokenByPath.clear()
            notify = observables.toList()
        }
        fileSystemProvider.remove(this)
        pending.forEach { it.revoke() }
        notify.forEach { it.notifyChanged() }
    }

    override fun isOpen(): Boolean = !closed && entry?.isUsable == true && !vaultRoot.isLockedCryptomatorPath

    val isLocked: Boolean get() = !isOpen

    override fun isReadOnly(): Boolean {
        val mounted = entry ?: return true
        if (!mounted.isUsable) return true
        return mounted.solidFolder?.let { !it.isWritable } ?: (mounted.parent != null)
    }

    fun ensureWritable(path: Path) {
        ensureOpen(path)
        if (isReadOnly) throw AccessDeniedException(path.errorDescription())
    }

    override fun getSeparator(): String = "/"

    override fun getRootDirectories(): Iterable<Path> = listOf(rootDirectory)

    override fun getFileStores(): Iterable<FileStore> = throw UnsupportedOperationException()

    override fun supportedFileAttributeViews(): Set<String> = setOf("basic")

    override fun getPath(first: String, vararg more: String): CryptomatorPath =
        getPath(ByteStringBuilder(first.toByteString()).apply {
            more.forEach { append('/'.code.toByte()).append(it.toByteString()) }
        }.toByteString())

    override fun getPath(first: ByteString, vararg more: ByteString): CryptomatorPath =
        CryptomatorPath(this, ByteStringBuilder(first).apply {
            more.forEach { append('/'.code.toByte()).append(it) }
        }.toByteString())

    override fun getPathMatcher(syntaxAndPattern: String): PathMatcher = throw UnsupportedOperationException()

    override fun getUserPrincipalLookupService(): UserPrincipalLookupService = throw UnsupportedOperationException()

    override fun newWatchService(): WatchService = throw UnsupportedOperationException()

    fun getPathToken(path: ByteString): String = synchronized(lock) {
        pathTokenByPath[path]?.let { return@synchronized it }
        if (closed) return@synchronized UUID.randomUUID().toString()
        val token = UUID.randomUUID().toString()
        pathTokens[token] = path
        pathTokenByPath[path] = token
        token
    }

    fun resolvePathToken(token: String): ByteString? = synchronized(lock) { pathTokens[token] }

    internal fun register(resource: VaultMemoryResource) {
        ensureOpen()
        synchronized(lock) {
            ensureOpen()
            resources += resource
        }
    }

    internal fun unregister(resource: VaultMemoryResource) {
        synchronized(lock) { resources -= resource }
    }

    fun notifyChanged() {
        FileChangeNotifications.changed(vaultRoot)
        val snapshot = synchronized(lock) { observables.toList() }
        snapshot.forEach { it.notifyChanged() }
    }

    fun observe(intervalMillis: Long): PathObservable {
        ensureOpen()
        return CryptomatorPathObservable(this, intervalMillis).also {
            synchronized(lock) {
                ensureOpen()
                observables += it
            }
        }
    }

    internal fun removeObservable(observable: CryptomatorPathObservable) {
        synchronized(lock) { observables -= observable }
    }

    fun resolveNode(path: CryptomatorPath): MountedVaultNode? {
        val absolute = path.toAbsolutePath().normalize()
        val node = resolveNodeOrNull(path)
        if (node == null && absolute.nameCount != 0) throw NoSuchFileException(absolute.errorDescription())
        return node
    }

    fun resolveNodeOrNull(path: CryptomatorPath): MountedVaultNode? {
        if (path.fileSystem !== this) throw ProviderMismatchException(path.errorDescription())
        ensureOpen(path)
        val absolute = path.toAbsolutePath().normalize()
        var current: MountedVaultNode? = null
        val count = absolute.nameCount
        for (index in 0 until count) {
            val name = absolute.getName(index).toString()
            val child = listEntries(current).singleOrNull { it.name == name } ?: return null
            current = child
            if (index != count - 1) {
                if (!child.directory) throw NotDirectoryException(absolute.errorDescription())
            }
        }
        return current
    }

    fun getDirectoryNode(path: CryptomatorPath): MountedVaultNode? {
        if (path.fileSystem !== this) throw ProviderMismatchException(path.errorDescription())
        val node = resolveNode(path)
        if (node != null && !node.directory) throw NotDirectoryException(path.errorDescription())
        return node
    }

    fun getDirectoryChildren(directory: CryptomatorPath): List<Path> {
        val node = getDirectoryNode(directory)
        ensureOpen(directory)
        return listEntries(node).map { child ->
            directory.toAbsolutePath().normalize().resolve(child.name.toByteString())
        }
    }

    fun visitFileList(
        directory: CryptomatorPath, onEntry: (Path, BasicFileAttributes, Boolean) -> Unit
    ) {
        val absolute = directory.toAbsolutePath().normalize()
        val parent = getDirectoryNode(absolute)
        val folder = entry?.solidFolder
        for (node in listEntries(parent)) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val child = absolute.resolve(node.name.toByteString())
            val nestedVault = try {
                node.directory && folder != null &&
                    withStorageAccess { folder.hasCryptomatorMarkers(node.solid) }
            } catch (error: IOException) {
                if (!isOpen || Thread.currentThread().isInterrupted) throw error
                false
            }
            // An enumerated size is display metadata only, never authorization to read the file.
            val attributes = try {
                node.solid?.listedPlaintextSize?.let { toAttributes(node, it) }
                    ?: readNodeAttributes(child, node)
            } catch (error: IOException) {
                if (!isOpen || Thread.currentThread().isInterrupted) throw error
                continue
            }
            ensureOpen(child)
            onEntry(child, attributes, nestedVault)
        }
        ensureOpen(absolute)
    }

    private fun listEntries(parent: MountedVaultNode?): List<MountedVaultNode> {
        ensureOpen()
        val solid = entry!!.solidFolder
        return withStorageAccess {
            if (solid != null) {
                solid.list(parent?.solid).map { MountedVaultNode(it.name, it.isDirectory, it.document.id, solid = it) }
            } else {
                entry.session.list(parent?.cryptomator?.directoryId ?: "").map {
                    MountedVaultNode(it.name, it.directory, it.path, cryptomator = it)
                }
            }
        }
    }

    fun openReader(node: MountedVaultNode): RemoteStore.Reader {
        ensureOpen()
        val opened = withStorageAccess {
            if (node.solid != null) {
                val folder = entry!!.solidFolder
                try {
                    folder.openReader(node.solid)
                } catch (error: IOException) {
                    if (Thread.currentThread().isInterrupted || !isOpen || error.isVaultStorageChange()) throw error
                    WipingByteReader(folder.readFile(node.solid, MAX_PLAINTEXT_BYTES))
                }
            } else {
                entry!!.session.openNestedReader(checkNotNull(node.cryptomator))
            }
        }
        return MountedVaultReader(this, opened).also {
            try { register(it) } catch (error: Exception) { it.close(); throw error }
        }
    }

    fun writeNew(
        parent: MountedVaultNode?, name: String, source: RemoteStore.Reader, lastModifiedMillis: Long? = null
    ) {
        val solid = entry!!.solidFolder
        if (solid != null) solid.writeNew(parent?.solid, name, source, lastModifiedMillis)
        else entry.session.writeNew(parent?.cryptomator?.directoryId ?: "", name, source)
    }

    fun overwrite(node: MountedVaultNode, source: RemoteStore.Reader) {
        val cryptomator = node.cryptomator ?: throw FileAlreadyExistsException(node.name)
        entry!!.session.overwrite(cryptomator, source)
    }

    fun createDirectory(directory: CryptomatorPath) {
        ensureWritable(directory)
        val absolute = directory.toAbsolutePath().normalize()
        if (absolute.nameCount == 0) throw FileAlreadyExistsException(directory.errorDescription())
        val parent = absolute.parent ?: rootDirectory
        val parentNode = getDirectoryNode(parent)
        if (resolveNodeOrNull(absolute) != null) throw FileAlreadyExistsException(directory.errorDescription())
        val solid = entry!!.solidFolder
        if (solid != null) solid.createDirectory(parentNode?.solid, absolute.fileName.toString())
        else entry.session.createDirectory(parentNode?.cryptomator?.directoryId ?: "", absolute.fileName.toString())
        ensureOpen(directory)
        notifyChanged()
    }

    fun overwrite(path: CryptomatorPath, bytes: ByteArray, etag: String): String {
        if (path.fileSystem !== this) throw ProviderMismatchException(path.errorDescription())
        ensureWritable(path)
        if (bytes.size > 16 * 1024 * 1024) throw IOException("File exceeds the in-memory edit limit")
        val node = resolveNode(path) ?: throw NoSuchFileException(path.errorDescription())
        if (node.directory) throw IsDirectoryException(path.errorDescription())
        val cryptomator = node.cryptomator ?: throw FileAlreadyExistsException(path.errorDescription())
        val newEtag = withStorageAccess { entry!!.session.overwriteAndGetEtag(cryptomator, bytes, etag) }
        ensureOpen(path)
        notifyChanged()
        return newEtag
    }

    internal fun readAttributes(path: CryptomatorPath): CryptomatorFileAttributes {
        return readNodeAttributes(path, resolveNode(path))
    }

    private fun readNodeAttributes(path: CryptomatorPath, node: MountedVaultNode?): CryptomatorFileAttributes {
        val size = if (node == null || node.directory) 0 else {
            val stream = openReader(node)
            try { stream.size() } finally { stream.close() }
        }
        ensureOpen(path)
        return toAttributes(node, size)
    }

    private fun toAttributes(node: MountedVaultNode?, size: Long): CryptomatorFileAttributes {
        val cipherPath = node?.encryptedId ?: "root"
        return CryptomatorFileAttributes(
            node?.solid?.document?.lastModifiedMillis, FileTime.fromMillis(0), null,
            if (node == null || node.directory) BasicFileType.DIRECTORY else BasicFileType.REGULAR_FILE,
            size, CryptomatorFileKey(mountId, cipherPath)
        )
    }

    internal fun <T> withStorageAccess(operation: () -> T): T {
        try {
            return operation()
        } catch (error: IOException) {
            if (error.isVaultStorageChange()) entry?.notifyStorageChange()
            throw error
        }
    }

    override fun equals(other: Any?): Boolean = other is CryptomatorFileSystem &&
        mountId == other.mountId && vaultRoot == other.vaultRoot

    override fun hashCode(): Int = 31 * mountId.hashCode() + vaultRoot.hashCode()
}

internal data class MountedVaultNode(
    val name: String,
    val directory: Boolean,
    val encryptedId: String,
    val cryptomator: VaultSession.Node? = null,
    val solid: SolidExplorerFolder.Entry? = null
)

internal class CryptomatorPath : ByteStringListPath<CryptomatorPath> {
    val fileSystem: CryptomatorFileSystem

    constructor(fileSystem: CryptomatorFileSystem, path: ByteString) : super(SEPARATOR, path) {
        this.fileSystem = fileSystem
    }

    private constructor(fileSystem: CryptomatorFileSystem, absolute: Boolean, segments: List<ByteString>) :
        super(SEPARATOR, absolute, segments) {
        this.fileSystem = fileSystem
    }

    override fun isPathAbsolute(path: ByteString): Boolean = path.isNotEmpty() && path[0] == SEPARATOR

    override fun createPath(path: ByteString): CryptomatorPath = CryptomatorPath(fileSystem, path)

    override fun createPath(absolute: Boolean, segments: List<ByteString>): CryptomatorPath =
        CryptomatorPath(fileSystem, absolute, segments)

    override val defaultDirectory: CryptomatorPath get() = fileSystem.rootDirectory

    override val uriScheme: String get() = "cryptomator"

    override val uriAuthority: UriAuthority get() = UriAuthority(null, fileSystem.mountId, null)

    override fun getFileSystem(): FileSystem = fileSystem

    override fun getRoot(): CryptomatorPath? = if (isAbsolute) fileSystem.rootDirectory else null

    override fun toRealPath(vararg options: LinkOption): CryptomatorPath {
        fileSystem.ensureOpen(this)
        fileSystem.resolveNode(this)
        return toAbsolutePath().normalize()
    }

    override fun toFile(): java.io.File = throw UnsupportedOperationException()

    override fun register(watcher: WatchService, events: Array<out java8.nio.file.WatchEvent.Kind<*>>, vararg modifiers: java8.nio.file.WatchEvent.Modifier): java8.nio.file.WatchKey =
        throw UnsupportedOperationException()

    override val uriPath: ByteString
        get() = ("/" + fileSystem.getPathToken(toAbsolutePath().normalize().toByteString())).toByteString()

    override fun writeToParcel(dest: Parcel, flags: Int) {
        val absolute = toAbsolutePath().normalize()
        val token = fileSystem.getPathToken(absolute.toByteString())
        dest.writeByte(SEPARATOR)
        dest.writeBooleanCompat(true)
        dest.writeParcelableListCompat(listOf(token.toByteString()), flags)
        dest.writeParcelable(fileSystem.vaultRoot as Parcelable, flags)
        dest.writeString(fileSystem.mountId)
        dest.writeString(token)
    }

    companion object {
        private const val SEPARATOR: Byte = '/'.code.toByte()

        @JvmField val CREATOR = object : Parcelable.Creator<CryptomatorPath> {
            override fun createFromParcel(source: Parcel): CryptomatorPath {
                source.readByte()
                source.readBooleanCompat()
                source.readParcelableListCompat<Parcelable>()
                val vaultRoot = source.readParcelable<Parcelable>() as Path
                val mountId = source.readString() ?: throw IllegalArgumentException("Missing mount UUID")
                val pathToken = source.readString()
                return CryptomatorFileSystemProvider.restorePath(vaultRoot, mountId, pathToken)
            }

            override fun newArray(size: Int): Array<CryptomatorPath?> = arrayOfNulls(size)
        }
    }
}

internal interface VaultMemoryResource {
    fun revoke()
}

private class WipingReadResource(read: VaultSession.ReadFile) : VaultMemoryResource {
    private val read = java.lang.ref.WeakReference(read)

    override fun revoke() {
        read.get()?.close()
        read.clear()
    }
}

private class MountedVaultReader(
    private val fileSystem: CryptomatorFileSystem,
    private val delegate: RemoteStore.Reader
) : RemoteStore.Reader, VaultMemoryResource {
    private val closed = java.util.concurrent.atomic.AtomicBoolean()

    override fun size(): Long {
        fileSystem.ensureOpen()
        return delegate.size()
    }

    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        fileSystem.ensureOpen()
        if (closed.get()) throw IOException("Vault reader is closed")
        try {
            fileSystem.withStorageAccess { delegate.readFully(position, destination, offset, length) }
        } catch (error: IOException) {
            if (!fileSystem.isOpen && offset in 0..destination.size && length in 0..destination.size - offset) {
                destination.fill(0, offset, offset + length)
            }
            throw error
        }
        if (!fileSystem.isOpen || closed.get()) {
            destination.fill(0, offset, offset + length)
            throw IOException("Vault reader is closed")
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try { delegate.close() } finally { fileSystem.unregister(this) }
    }
    override fun revoke() = close()
}

private class WipingByteReader(private val bytes: ByteArray) : RemoteStore.Reader {
    private var closed = false
    @Synchronized override fun size(): Long = bytes.size.toLong()
    @Synchronized override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        if (closed) throw IOException("Vault reader is closed")
        RemoteStore.checkRange(size(), position, destination, offset, length)
        bytes.copyInto(destination, offset, position.toInt(), position.toInt() + length)
    }
    @Synchronized override fun close() {
        closed = true
        bytes.fill(0)
    }
}

private class ReadOnlyVaultChannel(
    private val fileSystem: CryptomatorFileSystem,
    private val stream: RemoteStore.Reader
) : SeekableByteChannel, VaultMemoryResource {
    private var position = 0L
    private var closed = false
    private val lock = Any()

    override fun read(destination: ByteBuffer): Int = synchronized(lock) {
        ensureOpen()
        fileSystem.ensureOpen()
        if (!destination.hasRemaining()) return@synchronized 0
        val size = stream.size()
        if (position >= size) return@synchronized -1
        val buffer = ByteArray(minOf(destination.remaining().toLong(), READ_BUFFER_BYTES.toLong(), size - position).toInt())
        try {
            stream.readFully(position, buffer, 0, buffer.size)
            destination.put(buffer)
            position += buffer.size
            buffer.size
        } finally {
            buffer.fill(0)
        }
    }

    override fun write(source: ByteBuffer): Int = throw java.nio.channels.NonWritableChannelException()

    override fun position(): Long = synchronized(lock) { ensureOpen(); fileSystem.ensureOpen(); position }

    override fun position(newPosition: Long): SeekableByteChannel = synchronized(lock) {
        ensureOpen()
        fileSystem.ensureOpen()
        if (newPosition < 0) throw IllegalArgumentException("Negative position")
        position = newPosition
        this
    }

    override fun size(): Long = synchronized(lock) { ensureOpen(); fileSystem.ensureOpen(); stream.size() }

    override fun truncate(size: Long): SeekableByteChannel = throw java.nio.channels.NonWritableChannelException()

    override fun isOpen(): Boolean = synchronized(lock) { !closed && fileSystem.isOpen }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            stream.close()
            fileSystem.unregister(this)
        }
    }

    override fun revoke() = close()

    private fun ensureOpen() {
        if (closed) throw java.nio.channels.ClosedChannelException()
    }
}

private class WritableVaultChannel(
    private val fileSystem: CryptomatorFileSystem,
    private val path: CryptomatorPath,
    private val existingNode: MountedVaultNode?,
    private val etag: String?,
    initial: ByteArray,
    private val append: Boolean
) : SeekableByteChannel, VaultMemoryResource {
    private var bytes = initial
    private var length = initial.size
    private var position = if (append) length.toLong() else 0L
    private var closed = false
    private val lock = Any()

    override fun read(destination: ByteBuffer): Int = synchronized(lock) {
        ensureOpen()
        fileSystem.ensureOpen(path)
        if (!destination.hasRemaining()) return@synchronized 0
        if (position >= length) return@synchronized -1
        val count = minOf(destination.remaining(), length - position.toInt())
        destination.put(bytes, position.toInt(), count)
        position += count
        count
    }

    override fun write(source: ByteBuffer): Int = synchronized(lock) {
        ensureOpen()
        fileSystem.ensureOpen(path)
        if (!source.hasRemaining()) return@synchronized 0
        if (append) position = length.toLong()
        if (position > MAX_PLAINTEXT_BYTES || source.remaining().toLong() > MAX_PLAINTEXT_BYTES - position) {
            throw IOException("File exceeds the 16 MiB in-memory edit limit")
        }
        val start = position.toInt()
        val count = source.remaining()
        ensureCapacity(start + count)
        if (start > length) bytes.fill(0, length, start)
        source.get(bytes, start, count)
        position += count
        length = maxOf(length, position.toInt())
        count
    }

    override fun position(): Long = synchronized(lock) { ensureOpen(); fileSystem.ensureOpen(path); position }

    override fun position(newPosition: Long): SeekableByteChannel = synchronized(lock) {
        ensureOpen()
        fileSystem.ensureOpen(path)
        if (newPosition < 0 || newPosition > MAX_PLAINTEXT_BYTES) throw IllegalArgumentException("Invalid position")
        position = newPosition
        this
    }

    override fun size(): Long = synchronized(lock) { ensureOpen(); fileSystem.ensureOpen(path); length.toLong() }

    override fun truncate(size: Long): SeekableByteChannel = synchronized(lock) {
        ensureOpen()
        fileSystem.ensureOpen(path)
        if (size < 0) throw IllegalArgumentException("Negative size")
        if (size < length) {
            bytes.fill(0, size.toInt(), length)
            length = size.toInt()
            if (position > size) position = size
        }
        this
    }

    override fun isOpen(): Boolean = synchronized(lock) { !closed && fileSystem.isOpen }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            try {
                fileSystem.ensureOpen(path)
                if (existingNode == null) {
                    val parent = path.toAbsolutePath().normalize().parent ?: fileSystem.rootDirectory
                    val parentNode = fileSystem.getDirectoryNode(parent)
                    val plaintext = bytes.copyOf(length)
                    try {
                        VaultInputSource(ByteArrayInputStream(plaintext), length.toLong(), 0, null).use {
                            fileSystem.writeNew(parentNode, path.fileName.toString(), it)
                        }
                    } finally {
                        plaintext.fill(0)
                    }
                } else {
                    val plaintext = bytes.copyOf(length)
                    try {
                        fileSystem.entry!!.session.overwrite(checkNotNull(existingNode.cryptomator), plaintext, etag)
                    } finally {
                        plaintext.fill(0)
                    }
                }
                fileSystem.ensureOpen(path)
                fileSystem.notifyChanged()
            } finally {
                wipeLocked()
                fileSystem.unregister(this)
            }
        }
    }

    override fun revoke() {
        synchronized(lock) {
            if (!closed) closed = true
            wipeLocked()
        }
        fileSystem.unregister(this)
    }

    private fun ensureOpen() {
        if (closed) throw java.nio.channels.ClosedChannelException()
    }

    private fun ensureCapacity(required: Int) {
        if (required <= bytes.size) return
        val capacity = maxOf(required, minOf(MAX_PLAINTEXT_BYTES, maxOf(32, bytes.size * 2)))
        val replacement = bytes.copyOf(capacity)
        bytes.fill(0)
        bytes = replacement
    }

    private fun wipeLocked() {
        bytes.fill(0)
        bytes = ByteArray(0)
        length = 0
        position = 0
    }
}

private class VaultInputStream(
    private val fileSystem: CryptomatorFileSystem,
    private val stream: RemoteStore.Reader
) : InputStream(), VaultMemoryResource {
    private var position = 0L
    private var closed = false
    private val buffer = ByteArray(READ_BUFFER_BYTES)
    private var bufferOffset = 0
    private var bufferLength = 0

    @Synchronized override fun read(): Int {
        val one = ByteArray(1)
        return try { if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff } finally { one.fill(0) }
    }

    @Synchronized override fun read(destination: ByteArray, offset: Int, length: Int): Int {
        ensureOpen()
        fileSystem.ensureOpen()
        if (offset < 0 || length < 0 || length > destination.size - offset) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (bufferOffset == bufferLength) {
            val size = stream.size()
            if (position >= size) return -1
            buffer.fill(0)
            bufferOffset = 0
            bufferLength = minOf(buffer.size.toLong(), size - position).toInt()
            stream.readFully(position, buffer, 0, bufferLength)
            position += bufferLength
        }
        val count = minOf(length, bufferLength - bufferOffset)
        System.arraycopy(buffer, bufferOffset, destination, offset, count)
        buffer.fill(0, bufferOffset, bufferOffset + count)
        bufferOffset += count
        return count
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        buffer.fill(0)
        stream.close()
        fileSystem.unregister(this)
    }

    override fun revoke() = close()

    private fun ensureOpen() {
        if (closed) throw IOException("Stream is closed")
    }
}

private class ChannelOutputStream(private val channel: SeekableByteChannel) : OutputStream() {
    private var closed = false

    override fun write(value: Int) {
        val bytes = byteArrayOf(value.toByte())
        try { write(bytes) } finally { bytes.fill(0) }
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (closed) throw IOException("Stream is closed")
        if (offset < 0 || length < 0 || length > bytes.size - offset) throw IndexOutOfBoundsException()
        try {
            val buffer = ByteBuffer.wrap(bytes, offset, length)
            while (buffer.hasRemaining()) channel.write(buffer)
        } catch (error: Throwable) {
            abort()
            throw error
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        channel.close()
    }

    fun abort() {
        if (closed) return
        closed = true
        (channel as? WritableVaultChannel)?.revoke()
    }
}

internal class CryptomatorPathObservable(
    private val fileSystem: CryptomatorFileSystem,
    intervalMillis: Long
) : AbstractPathObservable(intervalMillis) {
    fun notifyChanged() = notifyObservers()

    override fun onCloseLocked() {
        fileSystem.removeObservable(this)
    }
}

private class CryptomatorBasicFileAttributeView(private val path: CryptomatorPath) : BasicFileAttributeView {
    override fun name(): String = "basic"

    override fun readAttributes(): BasicFileAttributes = path.fileSystem.readAttributes(path)

    override fun setTimes(lastModifiedTime: FileTime?, lastAccessTime: FileTime?, createTime: FileTime?) {
        if (lastModifiedTime != null || lastAccessTime != null || createTime != null) {
            throw UnsupportedOperationException()
        }
    }
}

@Parcelize
private data class CryptomatorFileKey(val mountId: String, val cipherPath: String) : Parcelable

@Parcelize
internal class CryptomatorFileAttributes(
    val lastModifiedMillis: Long?,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime?,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable
) : AbstractBasicFileAttributes() {
    @IgnoredOnParcel
    override val lastModifiedTime: FileTime? = lastModifiedMillis?.let(FileTime::fromMillis)
}

private fun Path.requireCryptomatorPath(): CryptomatorPath =
    this as? CryptomatorPath ?: throw ProviderMismatchException(toString())

private fun Path.errorDescription(): String =
    if (this is CryptomatorPath) toUri().toString() else toString()

val Path.isCryptomatorPath: Boolean get() = this is CryptomatorPath

internal fun mountedVaultEntry(path: Path): CryptomatorSessions.Entry? =
    (path as? CryptomatorPath)?.fileSystem?.entry

val Path.isSolidExplorerPath: Boolean get() = mountedVaultEntry(this)?.solidFolder != null

internal val Path.supportsSolidExplorerWrites: Boolean
    get() = mountedVaultEntry(this)?.solidFolder?.supportsWrite == true

internal val Path.isSolidExplorerFolderLocation: Boolean
    get() = fileName?.toString()?.endsWith(".sec", ignoreCase = true) == true &&
        (isLinuxPath || isDocumentPath || (isCryptomatorPath && !isSolidExplorerPath))

val Path.isSolidExplorerExportable: Boolean
    get() = isSolidExplorerPath && !isLockedCryptomatorPath && !cryptomatorVaultRoot.isCryptomatorPath

internal val Path.physicalVaultLocation: Path
    get() {
        var path = this
        while (path.isCryptomatorPath) path = path.cryptomatorVaultRoot
        return path
    }

internal val Path.lockedVaultLocation: Path
    get() {
        var path = this
        while (path.isLockedCryptomatorPath) path = path.cryptomatorVaultRoot
        return path
    }

val Path.cryptomatorVaultRoot: Path
    get() = requireCryptomatorPath().fileSystem.vaultRoot

val Path.isLockedCryptomatorPath: Boolean
    get() = (this as? CryptomatorPath)?.fileSystem?.isLocked == true

internal fun Throwable.isVaultStorageChange(): Boolean =
    generateSequence(this) { it.cause }.take(12)
        .any { it is LocalDocumentTree.IdentityChangedException }

internal fun Path.vaultLockNotice(): Pair<Path, CryptomatorSessions.LockReason>? {
    var path = this
    while (path.isArchivePath) path = path.archiveFile
    if (!path.isLockedCryptomatorPath) return null
    var reason = CryptomatorSessions.LockReason.MANUAL
    while (path.isLockedCryptomatorPath) {
        val current = mountedVaultEntry(path)?.lockReason
        if (current != null && current.ordinal > reason.ordinal) reason = current
        path = path.cryptomatorVaultRoot
    }
    return path to reason
}
