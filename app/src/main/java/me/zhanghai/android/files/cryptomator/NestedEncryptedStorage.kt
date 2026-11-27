/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultSession
import org.deltavault.core.VaultStream
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder

/** Creates a read-only view rooted at an authenticated Cryptomator directory. */
internal fun cryptomatorFolderStorage(root: CryptomatorPath): LocalStore.DocumentTree {
    val fileSystem = root.fileSystem
    fileSystem.ensureOpen(root)
    val mountedNode = fileSystem.resolveNode(root.toAbsolutePath().normalize())
    val rootNode = mountedNode?.let {
        it.cryptomator ?: throw IOException("The directory is not backed by Cryptomator")
    }
    if (rootNode != null && !rootNode.directory) throw IOException("The selected Cryptomator entry is not a folder")
    val directoryId = if (rootNode == null) "" else {
        rootNode.directoryId ?: throw IOException("Cryptomator folder has no authenticated directory ID")
    }
    val session = fileSystem.entry?.session ?: throw IOException("Cryptomator vault is locked")
    return CryptomatorDirectoryTree(session, directoryId) { fileSystem.ensureOpen(root) }
}

internal fun solidExplorerVaultStorage(root: CryptomatorPath): RemoteStore {
    val mounted = root.fileSystem
    val folder = mounted.entry?.solidFolder ?: throw IOException("Solid Explorer folder is locked")
    val directory = mounted.getDirectoryNode(root)?.solid
        ?: throw IOException("The nested vault directory is unavailable")
    return SolidExplorerVaultStore(folder, directory)
}

/** Creates a read-only view rooted at an authenticated directory node. */
internal fun cryptomatorFolderStorage(
    session: VaultSession,
    directory: VaultSession.Node
): LocalStore.DocumentTree {
    val directoryId = directory.directoryId
    if (!directory.directory || directoryId == null) {
        throw IOException("The selected Cryptomator entry is not a folder")
    }
    return CryptomatorDirectoryTree(session, directoryId) {}
}

/** Prefers ranges and supports small files on providers that only offer sequential reads. */
internal fun VaultSession.openNestedReader(node: VaultSession.Node): RemoteStore.Reader = try {
    VaultStreamRemoteReader(openStream(node))
} catch (streamError: IOException) {
    if (streamError is InterruptedIOException || Thread.currentThread().isInterrupted || !isOpen) {
        throw streamError
    }
    try {
        // VaultSession.read authenticates the whole file and enforces its existing 16 MiB limit.
        VaultFileMemoryReader(this, read(node))
    } catch (readError: IOException) {
        readError.addSuppressed(streamError)
        throw readError
    }
}

private class CryptomatorDirectoryTree(
    private val session: VaultSession,
    private val rootDirectoryId: String,
    private val checkMount: () -> Unit
) : LocalStore.DocumentTree {
    private val gate = Any()
    private val rootToken = UUID.randomUUID().toString()
    private val nodesById = mutableMapOf<String, VaultSession.Node>()
    // Cipher paths are opaque and let each authenticated entry keep a stable random document ID.
    private val idsByCipherPath = mutableMapOf<String, String>()
    private val readers = mutableSetOf<ScopedReader>()
    private var closed = false

    override fun rootId(): String {
        checkAccessible()
        return rootToken
    }

    override fun children(id: String): List<LocalStore.Document> {
        val directoryId = synchronized(gate) {
            ensureOpenLocked()
            if (id == rootToken) {
                rootDirectoryId
            } else {
                val node = nodesById[id] ?: throw IOException("Unknown Cryptomator document ID")
                if (!node.directory || node.directoryId == null) {
                    throw IOException("The requested Cryptomator entry is not a folder")
                }
                node.directoryId
            }
        }
        checkMount()
        val nodes = session.list(directoryId)
        checkAccessible()
        return nodes.map { node ->
            synchronized(gate) {
                ensureOpenLocked()
                val childId = idsByCipherPath.getOrPut(node.path) { UUID.randomUUID().toString() }
                nodesById[childId] = node
                LocalStore.Document(childId, node.name, node.directory, -1, node.lastModifiedMillis)
            }
        }
    }

    override fun read(id: String): InputStream = ReaderInputStream(openReader(id))

    override fun openReader(id: String): RemoteStore.Reader {
        val node = synchronized(gate) {
            ensureOpenLocked()
            val value = nodesById[id] ?: throw IOException("Unknown Cryptomator document ID")
            if (value.directory) throw IOException("A Cryptomator folder cannot be read as a file")
            value
        }
        checkMount()
        val delegate = session.openNestedReader(node)
        val reader = ScopedReader(delegate, ::checkAccessible) { unregister(it) }
        val accepted = synchronized(gate) {
            if (closed) false else readers.add(reader)
        }
        if (!accepted) {
            reader.close()
            throw IOException("Cryptomator folder storage is closed")
        }
        return reader
    }

    override fun write(id: String, ciphertext: ByteArray) = readOnly()

    override fun write(id: String, ciphertext: java.nio.channels.ReadableByteChannel, size: Long) = readOnly()

    override fun create(parentId: String, name: String, directory: Boolean): LocalStore.Document = readOnly()

    override fun rename(id: String, newName: String): LocalStore.Document = readOnly()

    override fun delete(id: String) = readOnly()

    override fun close() {
        val pending = synchronized(gate) {
            if (closed) return
            closed = true
            nodesById.clear()
            idsByCipherPath.clear()
            readers.toList().also { readers.clear() }
        }
        pending.forEach { it.close() }
    }

    private fun checkAccessible() {
        synchronized(gate) { ensureOpenLocked() }
        checkMount()
        if (!session.isOpen) throw IOException("Cryptomator vault is locked")
    }

    private fun ensureOpenLocked() {
        if (closed) throw IOException("Cryptomator folder storage is closed")
    }

    private fun unregister(reader: ScopedReader) {
        synchronized(gate) { readers.remove(reader) }
    }

    private fun readOnly(): Nothing = throw IOException("Cryptomator folder storage is read-only")
}

private class ReaderInputStream(private val reader: RemoteStore.Reader) : InputStream() {
    private var closed = false
    private var position = 0L

    @Synchronized override fun read(): Int {
        val oneByte = ByteArray(1)
        return try {
            if (read(oneByte, 0, 1) < 0) -1 else oneByte[0].toInt() and 0xff
        } finally {
            oneByte.fill(0)
        }
    }

    @Synchronized override fun read(destination: ByteArray, offset: Int, length: Int): Int {
        ensureOpen()
        if (offset < 0 || length < 0 || length > destination.size - offset) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        val size = reader.size()
        if (position >= size) return -1
        val count = minOf(length, RemoteStore.MAX_RANGE_BYTES, (size - position).toIntClamped())
        reader.readFully(position, destination, offset, count)
        position += count
        return count
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        reader.close()
    }

    private fun ensureOpen() {
        if (closed) throw IOException("Cryptomator input stream is closed")
    }
}

private class VaultStreamRemoteReader(private val stream: VaultStream) : RemoteStore.Reader {
    private val closed = AtomicBoolean()

    override fun size(): Long {
        ensureOpen()
        return stream.size()
    }

    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        ensureOpen()
        val size = stream.size()
        RemoteStore.checkRange(size, position, destination, offset, length)
        if (length == 0) return
        try {
            val count = stream.read(position, destination, offset, length)
            if (count != length) throw IOException("Cryptomator stream returned an incomplete range")
            ensureOpen()
        } catch (error: IOException) {
            destination.fill(0, offset, offset + length)
            close()
            throw error
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        stream.close()
    }

    private fun ensureOpen() {
        if (closed.get()) throw IOException("Cryptomator reader is closed")
    }
}

private class VaultFileMemoryReader(
    private val session: VaultSession,
    private val file: VaultSession.ReadFile
) : RemoteStore.Reader {
    private var closed = false

    @Synchronized override fun size(): Long {
        ensureOpen()
        return file.bytes.size.toLong()
    }

    @Synchronized
    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        RemoteStore.checkRange(size(), position, destination, offset, length)
        val start = position.toInt()
        file.bytes.copyInto(destination, offset, start, start + length)
        if (!session.isOpen) {
            destination.fill(0, offset, offset + length)
            ensureOpen()
        }
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        file.close()
    }

    private fun ensureOpen() {
        if (closed || !session.isOpen) {
            close()
            throw IOException("Cryptomator reader is closed")
        }
    }
}

private class ScopedReader(
    private val delegate: RemoteStore.Reader,
    private val checkAccessible: () -> Unit,
    private val onClose: (ScopedReader) -> Unit
) : RemoteStore.Reader {
    private val closed = AtomicBoolean()

    override fun size(): Long {
        ensureOpen()
        try {
            checkAccessible()
            return delegate.size()
        } catch (error: IOException) {
            close()
            throw error
        }
    }

    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
        ensureOpen()
        val size = try {
            checkAccessible()
            delegate.size()
        } catch (error: IOException) {
            close()
            throw error
        }
        RemoteStore.checkRange(size, position, destination, offset, length)
        try {
            delegate.readFully(position, destination, offset, length)
            checkAccessible()
            ensureOpen()
        } catch (error: IOException) {
            if (offset >= 0 && length >= 0 && length <= destination.size - offset) {
                destination.fill(0, offset, offset + length)
            }
            close()
            throw error
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        try {
            delegate.close()
        } finally {
            onClose(this)
        }
    }

    private fun ensureOpen() {
        if (closed.get()) throw IOException("Encrypted storage reader is closed")
    }
}

/** Read-only RemoteStore rooted at one directory inside an unlocked Solid Explorer folder. */
internal class SolidExplorerVaultStore(
    private val folder: SolidExplorerFolder,
    private val root: SolidExplorerFolder.Entry
) : RemoteStore {
    private val gate = Any()
    private val readers = mutableSetOf<ScopedReader>()
    private val outstandingBytes = mutableListOf<WeakReference<ByteArray>>()
    private val directoryIndexes =
        LinkedHashMap<String, Map<String, SolidExplorerFolder.Entry>>(8, 0.75f, true)
    private var indexWeight = 0
    private var closed = false

    init {
        require(root.isDirectory) { "The selected Solid Explorer entry is not a folder" }
    }

    override fun get(path: String, maxBytes: Int): RemoteStore.Blob {
        ensureOpen()
        if (maxBytes < 0) throw IllegalArgumentException("maxBytes must not be negative")
        val entry = resolve(path, allowRoot = false)
        if (entry.isDirectory) throw IOException("A folder cannot be read as a file")
        // Cryptomator's bounded object reads never need more than its 17 MiB ciphertext limit.
        val bytes = folder.readFile(entry, minOf(maxBytes, MAX_CRYPTOMATOR_GET_BYTES))
        synchronized(gate) {
            if (closed) {
                bytes.fill(0)
                throw IOException("Solid Explorer vault storage is closed")
            }
            outstandingBytes.removeAll { it.get() == null }
            outstandingBytes += WeakReference(bytes)
        }
        return RemoteStore.Blob(bytes, "")
    }

    override fun openReader(path: String): RemoteStore.Reader {
        ensureOpen()
        val entry = resolve(path, allowRoot = false)
        if (entry.isDirectory) throw IOException("A folder cannot be opened as a file")
        val delegate = folder.openReader(entry)
        val size = try {
            delegate.size()
        } catch (error: RuntimeException) {
            delegate.close()
            throw error
        }
        if (size < 0 || size > MAX_CRYPTOMATOR_STREAM_BYTES) {
            delegate.close()
            throw IOException("Solid Explorer file exceeds the Cryptomator streaming limit")
        }
        val reader = ScopedReader(delegate, ::ensureOpen) { unregister(it) }
        val accepted = synchronized(gate) {
            if (closed) false else readers.add(reader)
        }
        if (!accepted) {
            reader.close()
            throw IOException("Solid Explorer vault storage is closed")
        }
        return reader
    }

    override fun list(path: String): List<RemoteStore.Entry> {
        ensureOpen()
        val directory = resolve(path, allowRoot = true)
        if (!directory.isDirectory) throw IOException("The requested parent is not a folder")
        val entries = indexedChildren(directory).values.map { child ->
            RemoteStore.Entry(
                if (path.isEmpty()) child.name else "$path/${child.name}", child.isDirectory,
                child.document.lastModifiedMillis
            )
        }
        ensureOpen()
        return entries
    }

    override fun put(path: String, bytes: ByteArray, expectedEtag: String?, createOnly: Boolean) = readOnly()

    override fun mkdir(path: String) = readOnly()

    override fun move(sourcePath: String, destinationPath: String) = readOnly()

    override fun close() {
        val pendingReaders: List<ScopedReader>
        val pendingBytes: List<WeakReference<ByteArray>>
        synchronized(gate) {
            if (closed) return
            closed = true
            pendingReaders = readers.toList()
            readers.clear()
            pendingBytes = outstandingBytes.toList()
            outstandingBytes.clear()
            directoryIndexes.clear()
            indexWeight = 0
        }
        pendingReaders.forEach { it.close() }
        pendingBytes.forEach { it.get()?.fill(0) }
    }

    private fun resolve(path: String, allowRoot: Boolean): SolidExplorerFolder.Entry {
        val components = parseVaultPath(path, allowRoot)
        var current = root
        for (component in components) {
            if (!current.isDirectory) throw IOException("A path component is not a folder")
            current = indexedChildren(current)[component] ?: throw IOException("No such Solid Explorer entry")
        }
        ensureOpen()
        return current
    }

    private fun indexedChildren(directory: SolidExplorerFolder.Entry): Map<String, SolidExplorerFolder.Entry> {
        val id = directory.document.id
        synchronized(gate) {
            ensureOpenLocked()
            directoryIndexes[id]?.let { return it }
        }
        val index = linkedMapOf<String, SolidExplorerFolder.Entry>()
        for (child in folder.list(directory)) {
            validateSegment(child.name)
            if (index.put(child.name, child) != null) throw IOException("Duplicate Solid Explorer filename")
        }
        synchronized(gate) {
            ensureOpenLocked()
            directoryIndexes[id]?.let { return it }
            val weight = index.size + 1
            if (weight <= MAX_INDEX_WEIGHT) {
                // VaultSession resolves many child directory IDs against the same sibling list.
                val oldest = directoryIndexes.values.iterator()
                while (indexWeight + weight > MAX_INDEX_WEIGHT && oldest.hasNext()) {
                    indexWeight -= oldest.next().size + 1
                    oldest.remove()
                }
                directoryIndexes[id] = index
                indexWeight += weight
            }
        }
        return index
    }

    private fun ensureOpen() {
        synchronized(gate) { ensureOpenLocked() }
        folder.ensureOpen()
    }

    private fun ensureOpenLocked() {
        if (closed) throw IOException("Solid Explorer vault storage is closed")
    }

    private fun unregister(reader: ScopedReader) {
        synchronized(gate) { readers.remove(reader) }
    }

    private fun readOnly(): Nothing = throw IOException("Solid Explorer vault storage is read-only")

    companion object {
        private const val MAX_CRYPTOMATOR_GET_BYTES = 17 * 1024 * 1024
        private const val MAX_CRYPTOMATOR_STREAM_BYTES = 1L shl 40
        private const val MAX_INDEX_WEIGHT = 16_384
    }
}

private fun parseVaultPath(path: String, allowRoot: Boolean): List<String> {
    if (path.isEmpty()) {
        if (allowRoot) return emptyList()
        throw IOException("A file path is required")
    }
    if (path.length > MAX_VAULT_PATH_CHARS || path.startsWith('/') || path.startsWith('\\') ||
        path.endsWith('/') || path.contains('\\') || path.any { it.isISOControl() }) {
        throw IOException("Invalid vault path")
    }
    val components = path.split('/')
    if (components.any { it.isEmpty() }) throw IOException("Invalid vault path")
    components.forEach(::validateSegment)
    return components
}

private fun validateSegment(segment: String) {
    if (segment.isEmpty() || segment == "." || segment == ".." || segment.contains('/') ||
        segment.contains('\\') || segment.any { it.isISOControl() }) {
        throw IOException("Invalid vault path component")
    }
}

private fun Long.toIntClamped(): Int = minOf(this, Int.MAX_VALUE.toLong()).toInt()

private const val MAX_VAULT_PATH_CHARS = 64 * 1024
