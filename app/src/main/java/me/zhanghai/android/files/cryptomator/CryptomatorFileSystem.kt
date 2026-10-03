/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.os.Parcel
import android.os.Parcelable
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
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
import me.zhanghai.android.files.provider.common.FileTimeParceler
import me.zhanghai.android.files.provider.common.decodedPathByteString
import me.zhanghai.android.files.util.readParcelable
import me.zhanghai.android.files.util.readParcelableListCompat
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
            if (entry.revoked) throw IllegalStateException("Vault session is revoked")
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
        return cryptomatorPath.fileSystem.entry!!.session.openStream(node)
    }

    /** Returns a wiping in-memory read and its strong ciphertext ETag for editor conflict checks. */
    fun readVaultFile(path: Path): VaultSession.ReadFile {
        val cryptomatorPath = path.requireCryptomatorPath()
        val node = cryptomatorPath.fileSystem.resolveNode(cryptomatorPath)
            ?: throw IsDirectoryException(path.errorDescription())
        if (node.directory) throw IsDirectoryException(path.errorDescription())
        val fileSystem = cryptomatorPath.fileSystem
        val read = fileSystem.entry!!.session.read(node)
        try {
            fileSystem.register(WipingReadResource(read))
        } catch (error: Exception) {
            read.close()
            throw error
        }
        return read
    }

    /** Replace a previously read file only if its ciphertext ETag is still current. */
    fun overwriteVaultFile(path: Path, bytes: ByteArray, etag: String) {
        val cryptomatorPath = path.requireCryptomatorPath()
        cryptomatorPath.fileSystem.overwrite(cryptomatorPath, bytes, etag)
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
        progressListener: ((Long) -> Unit)?
    ) {
        val path = file.requireCryptomatorPath()
        val fileSystem = path.fileSystem
        val source = VaultCopySource(input, size, progressIntervalMillis, progressListener)
        try {
            fileSystem.register(source)
            fileSystem.ensureOpen(path)
            val existing = fileSystem.resolveNodeOrNull(path)
            if (existing != null && !replaceExisting) throw FileAlreadyExistsException(file.errorDescription())
            if (existing?.directory == true || path.toAbsolutePath().normalize().nameCount == 0) {
                throw IsDirectoryException(file.errorDescription())
            }
            if (existing == null) {
                val absolute = path.toAbsolutePath().normalize()
                val parent = absolute.parent ?: fileSystem.rootDirectory
                fileSystem.entry!!.session.writeNew(fileSystem.getDirectoryId(parent), absolute.fileName.toString(), source)
            } else {
                fileSystem.entry!!.session.overwrite(existing, source)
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
        val stream = VaultInputStream(fileSystem, fileSystem.entry!!.session.openStream(node))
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
        if (path.toAbsolutePath().normalize().nameCount == 0) throw IsDirectoryException(file.errorDescription())
        val existing = fileSystem.resolveNodeOrNull(path)
        if (parsed.createNew && existing != null) throw FileAlreadyExistsException(file.errorDescription())
        if (existing == null && !parsed.create && !parsed.createNew) throw NoSuchFileException(file.errorDescription())
        if (existing?.directory == true) throw IsDirectoryException(file.errorDescription())
        if (existing == null) {
            val parent = path.toAbsolutePath().normalize().parent ?: fileSystem.rootDirectory
            fileSystem.getDirectoryId(parent)
        }

        if (!parsed.write) {
            val node = existing ?: throw NoSuchFileException(file.errorDescription())
            val stream = fileSystem.entry!!.session.openStream(node)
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
            val read = fileSystem.entry!!.session.read(existing)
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
        val stream = sourcePath.fileSystem.entry!!.session.openStream(sourceNode)
        val input = VaultInputStream(sourcePath.fileSystem, stream)
        try {
            sourcePath.fileSystem.register(input)
            input.use {
                copyFrom(target, it, stream.size(), copyOptions.replaceExisting,
                    copyOptions.progressIntervalMillis, copyOptions.progressListener)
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
        cryptomatorPath.fileSystem.resolveNode(cryptomatorPath)
            ?: throw NoSuchFileException(path.errorDescription())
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
        if (closed || entry == null || entry.revoked) throw IOException("Cryptomator vault is locked: " + (path?.errorDescription() ?: ""))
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

    override fun isOpen(): Boolean = !closed && entry?.revoked == false

    val isLocked: Boolean get() = !isOpen

    override fun isReadOnly(): Boolean = false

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

    fun resolveNode(path: CryptomatorPath): VaultSession.Node? {
        val absolute = path.toAbsolutePath().normalize()
        val node = resolveNodeOrNull(path)
        if (node == null && absolute.nameCount != 0) throw NoSuchFileException(absolute.errorDescription())
        return node
    }

    fun resolveNodeOrNull(path: CryptomatorPath): VaultSession.Node? {
        if (path.fileSystem !== this) throw ProviderMismatchException(path.errorDescription())
        ensureOpen(path)
        val absolute = path.toAbsolutePath().normalize()
        var directoryId = ""
        var current: VaultSession.Node? = null
        val count = absolute.nameCount
        for (index in 0 until count) {
            val name = absolute.getName(index).toString()
            val child = entry!!.session.list(directoryId).singleOrNull { it.name == name } ?: return null
            current = child
            if (index != count - 1) {
                if (!child.directory) throw NotDirectoryException(absolute.errorDescription())
                directoryId = child.directoryId
            }
        }
        return current
    }

    fun getDirectoryId(path: CryptomatorPath): String {
        if (path.fileSystem !== this) throw ProviderMismatchException(path.errorDescription())
        val node = resolveNode(path)
        if (node == null) return ""
        if (!node.directory) throw NotDirectoryException(path.errorDescription())
        return node.directoryId
    }

    fun getDirectoryChildren(directory: CryptomatorPath): List<Path> {
        val directoryId = getDirectoryId(directory)
        ensureOpen(directory)
        return entry!!.session.list(directoryId).map { node ->
            directory.toAbsolutePath().normalize().resolve(node.name.toByteString())
        }
    }

    fun createDirectory(directory: CryptomatorPath) {
        ensureOpen(directory)
        val absolute = directory.toAbsolutePath().normalize()
        if (absolute.nameCount == 0) throw FileAlreadyExistsException(directory.errorDescription())
        val parent = absolute.parent ?: rootDirectory
        val parentId = getDirectoryId(parent)
        if (resolveNodeOrNull(absolute) != null) throw FileAlreadyExistsException(directory.errorDescription())
        entry!!.session.createDirectory(parentId, absolute.fileName.toString())
        ensureOpen(directory)
        notifyChanged()
    }

    fun overwrite(path: CryptomatorPath, bytes: ByteArray, etag: String) {
        if (path.fileSystem !== this) throw ProviderMismatchException(path.errorDescription())
        ensureOpen(path)
        if (bytes.size > 16 * 1024 * 1024) throw IOException("File exceeds the in-memory edit limit")
        val node = resolveNode(path) ?: throw NoSuchFileException(path.errorDescription())
        if (node.directory) throw IsDirectoryException(path.errorDescription())
        entry!!.session.overwrite(node, bytes, etag)
        ensureOpen(path)
        notifyChanged()
    }

    internal fun readAttributes(path: CryptomatorPath): CryptomatorFileAttributes {
        val node = resolveNode(path)
        val size = if (node == null || node.directory) 0 else {
            val stream = entry!!.session.openStream(node)
            try { stream.size() } finally { stream.close() }
        }
        ensureOpen(path)
        val cipherPath = node?.path ?: "root"
        return CryptomatorFileAttributes(
            FileTime.fromMillis(0), FileTime.fromMillis(0), FileTime.fromMillis(0),
            if (node == null || node.directory) BasicFileType.DIRECTORY else BasicFileType.REGULAR_FILE,
            size, CryptomatorFileKey(mountId, cipherPath)
        )
    }

    override fun equals(other: Any?): Boolean = other is CryptomatorFileSystem &&
        mountId == other.mountId && vaultRoot == other.vaultRoot

    override fun hashCode(): Int = 31 * mountId.hashCode() + vaultRoot.hashCode()
}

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

/** Sequential adapter for the core's fixed-length source; it never retains plaintext itself. */
private class VaultCopySource(
    private val input: InputStream,
    private val length: Long,
    private val progressIntervalMillis: Long,
    private val progressListener: ((Long) -> Unit)?
) : RemoteStore.Reader, VaultMemoryResource {
    @Volatile private var closed = false
    private var position = 0L
    private var pendingProgress = 0L
    private var lastProgressMillis = System.currentTimeMillis()
    private var complete = false

    override fun size(): Long {
        ensureOpen()
        if (length < 0) throw IOException("Copy source size is unavailable")
        if (position == length) finish()
        return length
    }

    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        ensureOpen()
        RemoteStore.checkRange(this.length, position, destination, offset, length)
        if (position != this.position) throw IOException("Copy source must be read sequentially")
        var used = 0
        var zeroReads = 0
        while (used < length) {
            ensureOpen()
            val count = input.read(destination, offset + used, length - used)
            if (count < 0) throw IOException("Copy source ended before its declared size")
            if (count == 0) {
                if (++zeroReads > 64) throw IOException("Copy source made no progress")
                continue
            }
            zeroReads = 0
            used += count
            this.position += count
            pendingProgress += count
            ensureOpen()
            val now = System.currentTimeMillis()
            if (progressListener != null && now - lastProgressMillis >= progressIntervalMillis) {
                progressListener.invoke(pendingProgress)
                pendingProgress = 0
                lastProgressMillis = now
            }
        }
        if (this.position == this.length) finish()
    }

    private fun finish() {
        if (complete) return
        ensureOpen()
        if (input.read() != -1) throw IOException("Copy source exceeds its declared size")
        ensureOpen()
        if (pendingProgress > 0 || length == 0L) progressListener?.invoke(pendingProgress)
        pendingProgress = 0
        complete = true
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            input.close()
        } catch (_: IOException) {
            // Revocation and cleanup must continue even if a source provider fails to close.
        }
    }

    override fun revoke() = close()

    private fun ensureOpen() {
        if (closed) throw IOException("Copy source is closed")
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }
}

private class ReadOnlyVaultChannel(
    private val fileSystem: CryptomatorFileSystem,
    private val stream: VaultStream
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
            val count = stream.read(position, buffer, 0, buffer.size)
            if (count <= 0) return@synchronized -1
            destination.put(buffer, 0, count)
            position += count
            count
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
    private val existingNode: VaultSession.Node?,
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
                    val parentId = fileSystem.getDirectoryId(parent)
                    val plaintext = bytes.copyOf(length)
                    try {
                        fileSystem.entry!!.session.writeNew(parentId, path.fileName.toString(), plaintext)
                    } finally {
                        plaintext.fill(0)
                    }
                } else {
                    val plaintext = bytes.copyOf(length)
                    try {
                        fileSystem.entry!!.session.overwrite(existingNode, plaintext, etag)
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
    private val stream: VaultStream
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
            bufferLength = stream.read(position, buffer, 0, minOf(buffer.size.toLong(), size - position).toInt())
            if (bufferLength <= 0) return -1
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
    override val lastModifiedTime: @WriteWith<FileTimeParceler> FileTime,
    override val lastAccessTime: @WriteWith<FileTimeParceler> FileTime,
    override val creationTime: @WriteWith<FileTimeParceler> FileTime,
    override val type: BasicFileType,
    override val size: Long,
    override val fileKey: Parcelable
) : AbstractBasicFileAttributes()

private fun Path.requireCryptomatorPath(): CryptomatorPath =
    this as? CryptomatorPath ?: throw ProviderMismatchException(toString())

private fun Path.errorDescription(): String =
    if (this is CryptomatorPath) toUri().toString() else toString()

val Path.isCryptomatorPath: Boolean get() = this is CryptomatorPath

val Path.cryptomatorVaultRoot: Path
    get() = requireCryptomatorPath().fileSystem.vaultRoot

val Path.isLockedCryptomatorPath: Boolean
    get() = (this as? CryptomatorPath)?.fileSystem?.isLocked == true
