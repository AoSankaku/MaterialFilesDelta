/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.system.OsConstants
import java.io.IOException
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CancellationException
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.RawVaultWarningRegistry
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.ByteStringListPath
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.document.DocumentPath
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.provider.sftp.isSftpPath
import me.zhanghai.android.files.provider.webdav.WebDavDirectorySnapshot
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.provider.webdav.strongEntityTag
import me.zhanghai.android.files.provider.webdav.isWebDavPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.NextcloudServer
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.storage.isNextcloudPath
import me.zhanghai.android.files.util.toHexString
import me.zhanghai.android.files.util.valueCompat

/** Fully validates and snapshots one provider-backed directory tree. */
object SyncScanner {
    fun validateRoot(path: Path): Path {
        val isRawVaultPath = if (path is LinuxPath) {
            RawVaultWarningRegistry.contains(path)
        } else {
            path.isRawVaultCiphertextPath
        }
        if (path.isArchivePath || path.isCryptomatorPath || isRawVaultPath ||
            !path.isSupportedSyncPath
        ) {
            throw IOException("Unsupported sync root")
        }
        if (path.fileSystem.isReadOnly) throw IOException("Unsupported sync root")

        var root = path.toAbsolutePath().normalize()
        val rootAttributes = readAttributes(root)
        if (!rootAttributes.isDirectory || rootAttributes.isSymbolicLink || rootAttributes.isOther) {
            throw IOException("Unsupported sync root")
        }

        if (root is LinuxPath) {
            val physical = CryptomatorVault.resolveRealPath(root).normalize()
            // Reject roots reached through a symlink or alternate path spelling. Using the
            // canonical physical path also makes overlap checks reliable for Linux storage.
            if (physical != root) throw IOException("Unsupported sync root")
            root = physical
        } else if (!root.isWebDavPath) {
            validateProviderAncestors(root)
        }

        rejectVaultRootOrAncestor(root)
        return root
    }

    fun scan(root: Path, callbacks: SyncCallbacks, side: SyncSide? = null): Map<String, SyncEntry> {
        return scan(root, callbacks, side, null)
    }

    internal fun scan(
        root: Path,
        callbacks: SyncCallbacks,
        side: SyncSide?,
        digestCache: SyncDigestCache?
    ): Map<String, SyncEntry> {
        val progress = SyncScanProgressReporter(callbacks, finalCheck = false)
        val inventory = inventory(root, callbacks, side, progress)
        progress.setTotals(inventory.totalEntries, inventory.totalBytes)
        val result = scanInventory(inventory, callbacks, digestCache, progress)
        progress.finish(side)
        return result
    }

    /** Captures one metadata-only inventory. No file contents are opened during this pass. */
    internal fun inventory(
        root: Path,
        callbacks: SyncCallbacks,
        side: SyncSide?,
        progress: SyncScanProgressReporter
    ): SyncScanInventory {
        callbacks.checkCancelled()
        val validatedRoot = try {
            validateRoot(root)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: Exception) {
            throw SyncPathFailure(side, "", exception)
        }
        val rootSnapshot = try {
            (validatedRoot as? WebDavPath)?.let { WebDavDirectorySnapshot.read(it) }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: Exception) {
            throw SyncPathFailure(side, "", exception)
        }
        val rootAttributes = try {
            (rootSnapshot?.attributes ?: readAttributes(validatedRoot)).also { attributes ->
                requireSafeAttributes(validatedRoot, attributes)
                if (!attributes.isDirectory) throw IOException("Sync root changed during scan")
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: Exception) {
            throw SyncPathFailure(side, "", exception)
        }

        var visited = 0
        var totalBytes = 0L

        fun walk(
            directory: Path,
            parent: String,
            depth: Int,
            expectedAttributes: BasicFileAttributes? = null,
            capturedSnapshot: WebDavDirectorySnapshot? = null
        ): List<SyncScanNode> {
            callbacks.checkCancelled()
            if (depth > MAX_DEPTH) throw IOException("Sync tree is too deep")
            val snapshot = capturedSnapshot ?: (directory as? WebDavPath)?.let(WebDavDirectorySnapshot::read)
            val directoryAttributes = snapshot?.attributes ?: readAttributes(directory)
            requireSafeAttributes(directory, directoryAttributes)
            if (!directoryAttributes.isDirectory) throw IOException("Sync tree changed during scan")
            if (expectedAttributes != null) verifyInventoryAttributes(directory, expectedAttributes, directoryAttributes)
            if (snapshot == null && CryptomatorVault.isVaultRoot(directory)) {
                throw IOException("Unsupported sync root")
            }
            val nodes = mutableListOf<SyncScanNode>()
            val names = HashSet<String>()
            fun addChild(child: Path, name: String, capturedAttributes: BasicFileAttributes? = null) {
                val relative = if (parent.isEmpty()) name else "$parent/$name"
                try {
                    if (!names.add(name)) throw IOException("Ambiguous sync filename")
                    if (name == VAULT_MARKER || name == MASTER_KEY_MARKER) {
                        throw IOException("Unsupported sync root")
                    }
                    if (name.startsWith(RESERVED_PREFIX)) throw SyncRecoveryException()
                    SyncPlanner.validateRelativePath(relative)
                    val attributes = capturedAttributes ?: readAttributes(child)
                    requireSafeAttributes(child, attributes)
                    visited++
                    if (visited > MAX_ENTRIES) throw IOException("Sync tree is too large")
                    progress.discovered(side)
                    if (attributes.isDirectory) {
                        val children = walk(child, relative, depth + 1, attributes)
                        nodes += SyncScanNode(relative, child, attributes, children)
                    } else {
                        if (attributes.size() < 0) throw IOException("Invalid sync file size")
                        totalBytes = saturatedAdd(totalBytes, attributes.size())
                        nodes += SyncScanNode(relative, child, attributes, emptyList())
                    }
                } catch (exception: CancellationException) {
                    throw exception
                } catch (exception: InterruptedIOException) {
                    throw exception
                } catch (exception: SyncPathFailure) {
                    throw exception
                } catch (exception: Exception) {
                    throw SyncPathFailure(side, relative, exception)
                }
            }

            if (snapshot != null) {
                for ((name, member) in snapshot.members) {
                    callbacks.checkCancelled()
                    addChild(member.path, name, member.attributes)
                }
            } else {
                val stream = directory.newDirectoryStream()
                try {
                    val iterator = stream.iterator()
                    while (iterator.hasNext()) {
                        callbacks.checkCancelled()
                        val child = iterator.next()
                        val name = nameOf(child)
                        addChild(child, name)
                    }
                } catch (e: DirectoryIteratorException) {
                    val cause = e.cause ?: e
                    when (cause) {
                        is CancellationException, is InterruptedIOException, is SyncPathFailure -> throw cause
                        else -> throw SyncPathFailure(side, parent, cause)
                    }
                } finally {
                    stream.close()
                }
            }
            return nodes
        }

        val rootNode = try {
            SyncScanNode("", validatedRoot, rootAttributes,
                walk(validatedRoot, "", 0, rootAttributes, rootSnapshot))
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: SyncPathFailure) {
            throw exception
        } catch (exception: Exception) {
            throw SyncPathFailure(side, "", exception)
        }
        return SyncScanInventory(side, validatedRoot, rootAttributes, rootNode, visited, totalBytes)
    }

    private fun verifyInventoryAttributes(
        path: Path,
        expected: BasicFileAttributes,
        current: BasicFileAttributes
    ) {
        requireSafeAttributes(path, current)
        if (expected.isDirectory != current.isDirectory || expected.isRegularFile != current.isRegularFile ||
            expected.size() != current.size() || expected.lastModifiedTime() != current.lastModifiedTime() ||
            (expected.fileKey() != null && expected.fileKey() != current.fileKey()) ||
            expected.strongEntityTag != current.strongEntityTag
        ) {
            throw IOException("Sync entry changed during inventory")
        }
    }

    /** Hashes or reuses the captured files after validating their captured metadata again. */
    internal fun scanInventory(
        inventory: SyncScanInventory,
        callbacks: SyncCallbacks,
        digestCache: SyncDigestCache?,
        progress: SyncScanProgressReporter
    ): Map<String, SyncEntry> {
        try {
            if (validateRoot(inventory.root) != inventory.root) {
                throw IOException("Sync root changed during scan")
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: SyncPathFailure) {
            throw exception
        } catch (exception: Exception) {
            throw SyncPathFailure(inventory.side, "", exception)
        }
        val entries = LinkedHashMap<String, SyncEntry>()
        val cachedFilesSeen = mutableSetOf<String>()
        val hashBuffer = ByteArray(BUFFER_SIZE)
        var physicalBytesHashed = 0L

        fun verifyRootIdentity(relativePath: String) {
            val current = readAttributes(inventory.root)
            requireSafeAttributes(inventory.root, current)
            if (!current.isDirectory ||
                (inventory.rootAttributes.fileKey() != null &&
                    current.fileKey() != inventory.rootAttributes.fileKey()) ||
                current.lastModifiedTime() != inventory.rootAttributes.lastModifiedTime() ||
                current.strongEntityTag != inventory.rootAttributes.strongEntityTag
            ) {
                throw SyncPathFailure(inventory.side, relativePath, IOException("Sync root changed during scan"))
            }
        }

        fun verifyMetadata(node: SyncScanNode, current: BasicFileAttributes) {
            requireSafeAttributes(node.path, current)
            val expected = node.attributes
            if (current.isDirectory != expected.isDirectory || current.isRegularFile != expected.isRegularFile ||
                current.size() != expected.size() || current.lastModifiedTime() != expected.lastModifiedTime() ||
                (expected.fileKey() != null && current.fileKey() != expected.fileKey()) ||
                expected.strongEntityTag != current.strongEntityTag
            ) {
                throw IOException("Sync entry changed during scan")
            }
        }

        fun verifyMetadataIgnoringModificationTime(
            node: SyncScanNode,
            expected: BasicFileAttributes,
            current: BasicFileAttributes
        ) {
            requireSafeAttributes(node.path, current)
            if (current.isDirectory != expected.isDirectory || current.isRegularFile != expected.isRegularFile ||
                current.size() != expected.size() ||
                (expected.fileKey() != null && current.fileKey() != expected.fileKey()) ||
                expected.strongEntityTag != current.strongEntityTag
            ) {
                throw IOException("Sync entry changed during scan")
            }
        }

        fun verifyDirectorySnapshot(node: SyncScanNode, snapshot: WebDavDirectorySnapshot) {
            verifyMetadata(node, snapshot.attributes)
            val expectedChildren = node.children.associateBy { nameOf(it.path) }
            if (snapshot.members.keys != expectedChildren.keys) {
                throw IOException("WebDAV directory contents changed during scan")
            }
            for ((name, member) in snapshot.members) {
                val child = expectedChildren[name] ?: throw IOException("Unexpected WebDAV member")
                if (name == VAULT_MARKER || name == MASTER_KEY_MARKER) {
                    throw IOException("Unsupported sync root")
                }
                if (name.startsWith(RESERVED_PREFIX)) throw SyncRecoveryException()
                SyncPlanner.validateRelativePath(child.relativePath)
                if (member.path != child.path) throw IOException("WebDAV member path changed during scan")
                verifyMetadata(child, member.attributes)
            }
        }

        fun walkWebDav(node: SyncScanNode, isRoot: Boolean, parentAttributes: BasicFileAttributes?) {
            callbacks.checkCancelled()
            try {
                if (parentAttributes != null) verifyMetadata(node, parentAttributes)
                val path = node.path as? WebDavPath ?: throw IOException("Mixed WebDAV scan paths")
                if (node.attributes.isDirectory) {
                    if (!isRoot) {
                        verifyRootIdentity(node.relativePath)
                        validateAncestors(inventory.root, node.path, includeLeaf = false)
                    }
                    val entrySnapshot = WebDavDirectorySnapshot.read(path)
                    verifyDirectorySnapshot(node, entrySnapshot)
                    if (!isRoot) {
                        putUnique(entries, node.relativePath, SyncEntry(directory = true))
                        progress.entryCompleted(inventory.side)
                    }
                    for (child in node.children) {
                        val childName = nameOf(child.path)
                        val member = entrySnapshot.members[childName]
                            ?: throw IOException("Missing WebDAV member in directory snapshot")
                        walkWebDav(child, isRoot = false, parentAttributes = member.attributes)
                    }
                    val exitSnapshot = WebDavDirectorySnapshot.read(path)
                    verifyDirectorySnapshot(node, exitSnapshot)
                    if (!isRoot) {
                        verifyRootIdentity(node.relativePath)
                        validateAncestors(inventory.root, node.path, includeLeaf = false)
                    }
                    if (isRoot && validateRoot(inventory.root) != inventory.root) {
                        throw IOException("Sync root changed during scan")
                    }
                    return
                }

                val snapshotAttributes = parentAttributes
                    ?: throw IOException("Missing WebDAV parent snapshot")
                val hasKnownModificationTime = snapshotAttributes.lastModifiedTime().toMillis() > 0
                val cachedDigest = digestCache?.find(node.relativePath, snapshotAttributes)
                val attributesForHash = if (cachedDigest != null || hasKnownModificationTime) {
                    snapshotAttributes
                } else {
                    WebDavDirectorySnapshot.readFreshFileAttributes(path).also {
                        verifyMetadataIgnoringModificationTime(node, snapshotAttributes, it)
                    }
                }
                val digest = cachedDigest ?: hashFile(
                    node.path,
                    attributesForHash,
                    callbacks,
                    hashBuffer,
                    finalAttributesReader = {
                        WebDavDirectorySnapshot.readFreshFileAttributes(path)
                    }
                ) { bytes ->
                    physicalBytesHashed = saturatedAdd(physicalBytesHashed, bytes)
                    progress.bytesChecked(inventory.side, bytes)
                    callbacks.onProgress(SyncStatus.SCANNING, 0, 0, physicalBytesHashed, 0)
                }.also { value ->
                    if (digestCache?.remember(node.relativePath, snapshotAttributes, value) == true) {
                        cachedFilesSeen += node.relativePath
                    }
                }
                if (cachedDigest != null) {
                    cachedFilesSeen += node.relativePath
                    progress.bytesChecked(inventory.side, snapshotAttributes.size())
                }
                putUnique(entries, node.relativePath,
                    SyncEntry(directory = false, size = snapshotAttributes.size(), digest = digest))
                progress.entryCompleted(inventory.side)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: InterruptedIOException) {
                throw exception
            } catch (exception: SyncPathFailure) {
                throw exception
            } catch (exception: Exception) {
                throw SyncPathFailure(inventory.side, node.relativePath, exception)
            }
        }

        fun walk(node: SyncScanNode, isRoot: Boolean = false) {
            callbacks.checkCancelled()
            if (isRoot) {
                verifyRootIdentity("")
                if (CryptomatorVault.isVaultRoot(node.path)) throw IOException("Unsupported sync root")
                node.children.forEach { child ->
                    try {
                        walk(child)
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: InterruptedIOException) {
                        throw exception
                    } catch (exception: SyncPathFailure) {
                        throw exception
                    } catch (exception: Exception) {
                        throw SyncPathFailure(inventory.side, child.relativePath, exception)
                    }
                }
                // The root may have gained entries while its captured children were checked.
                verifyRootIdentity("")
                return
            } else {
                verifyRootIdentity(node.relativePath)
                validateAncestors(inventory.root, node.path, includeLeaf = false)
                val current = readAttributes(node.path)
                verifyMetadata(node, current)
                if (node.attributes.isDirectory) {
                    if (CryptomatorVault.isVaultRoot(node.path)) throw IOException("Unsupported sync root")
                    putUnique(entries, node.relativePath, SyncEntry(directory = true))
                    progress.entryCompleted(inventory.side)
                    node.children.forEach { child ->
                        try {
                            walk(child)
                        } catch (exception: CancellationException) {
                            throw exception
                        } catch (exception: InterruptedIOException) {
                            throw exception
                        } catch (exception: SyncPathFailure) {
                            throw exception
                        } catch (exception: Exception) {
                            throw SyncPathFailure(inventory.side, child.relativePath, exception)
                        }
                    }
                    // Recheck after the captured children: a new entry added while the last
                    // captured file was hashed must invalidate this inventory.
                    verifyRootIdentity(node.relativePath)
                    validateAncestors(inventory.root, node.path, includeLeaf = false)
                    verifyMetadata(node, readAttributes(node.path))
                    return
                }

                val cachedDigest = digestCache?.find(node.relativePath, current)
                val digest = cachedDigest ?: hashFile(node.path, current, callbacks, hashBuffer) { bytes ->
                    physicalBytesHashed = saturatedAdd(physicalBytesHashed, bytes)
                    progress.bytesChecked(inventory.side, bytes)
                    callbacks.onProgress(SyncStatus.SCANNING, 0, 0, physicalBytesHashed, 0)
                }.also { value ->
                    if (digestCache?.remember(node.relativePath, current, value) == true) {
                        cachedFilesSeen += node.relativePath
                    }
                }
                if (cachedDigest != null) {
                    cachedFilesSeen += node.relativePath
                    progress.bytesChecked(inventory.side, current.size())
                }
                putUnique(entries, node.relativePath,
                    SyncEntry(directory = false, size = current.size(), digest = digest))
                progress.entryCompleted(inventory.side)
            }
        }

        callbacks.onProgress(SyncStatus.SCANNING, 0, 0, 0, 0)
        progress.checking(inventory.side)
        try {
            if (inventory.root is WebDavPath) {
                walkWebDav(inventory.rootNode, isRoot = true, parentAttributes = null)
            } else {
                walk(inventory.rootNode, isRoot = true)
            }
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: SyncPathFailure) {
            throw exception
        } catch (exception: Exception) {
            throw SyncPathFailure(inventory.side, "", exception)
        }

        digestCache?.let { cache ->
            val state = cache.finishScan(cachedFilesSeen)
            inventory.side?.let { callbacks.onScanCache(it, state) }
        }
        return entries.toSortedMap()
    }

    internal fun readEntry(path: Path, callbacks: SyncCallbacks): SyncEntry? {
        callbacks.checkCancelled()
        val attributes = try {
            readAttributes(path)
        } catch (_: NoSuchFileException) {
            return null
        }
        requireSafeAttributes(path, attributes)
        return if (attributes.isDirectory) {
            if (CryptomatorVault.isVaultRoot(path)) throw IOException("Unsupported sync root")
            SyncEntry(directory = true)
        } else {
            SyncEntry(
                directory = false,
                size = attributes.size(),
                digest = hashFile(path, attributes, callbacks) { }
            )
        }
    }

    internal fun hashFile(
        path: Path,
        initialAttributes: BasicFileAttributes,
        callbacks: SyncCallbacks,
        buffer: ByteArray = ByteArray(BUFFER_SIZE),
        finalAttributesReader: (() -> BasicFileAttributes)? = null,
        onBytes: (Long) -> Unit
    ): String {
        require(buffer.size >= BUFFER_SIZE) { "Hash buffer must be at least $BUFFER_SIZE bytes" }
        requireSafeAttributes(path, initialAttributes)
        if (!initialAttributes.isRegularFile) throw IOException("Sync file changed during access")
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        path.newInputStream(LinkOption.NOFOLLOW_LINKS as OpenOption).use { input ->
            while (true) {
                callbacks.checkCancelled()
                val count = input.read(buffer)
                if (count == -1) break
                digest.update(buffer, 0, count)
                total += count
                onBytes(count.toLong())
            }
        }
        val finalAttributes = finalAttributesReader?.invoke() ?: when (path) {
            is WebDavPath -> WebDavDirectorySnapshot.readFreshFileAttributes(path)
            else -> readAttributes(path)
        }
        if (!finalAttributes.isRegularFile || finalAttributes.isSymbolicLink ||
            finalAttributes.size() != initialAttributes.size() || total != initialAttributes.size() ||
            finalAttributes.lastModifiedTime() != initialAttributes.lastModifiedTime() ||
            (initialAttributes.fileKey() != null && finalAttributes.fileKey() != initialAttributes.fileKey()) ||
            initialAttributes.strongEntityTag != finalAttributes.strongEntityTag
        ) {
            throw IOException("Sync file changed during access")
        }
        return digest.digest().toHexString().lowercase(Locale.ROOT)
    }

    internal fun nameOf(path: Path): String {
        val fileName = path.fileName ?: throw IOException("Invalid sync path")
        val encoded = if (path is ByteStringListPath<*>) {
            path.getNameByteString(path.nameCount - 1).toBytes()
        } else {
            fileName.toString().toByteArray(Charsets.UTF_8)
        }
        val name = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(encoded)).toString()
        } catch (_: Exception) {
            throw IOException("Invalid sync filename")
        }
        if (name.toByteArray(Charsets.UTF_8).contentEquals(encoded).not()) {
            throw IOException("Invalid sync filename")
        }
        try {
            SyncPlanner.validateRelativePath(name)
        } catch (_: IllegalArgumentException) {
            throw IOException("Invalid sync filename")
        }
        return name
    }

    internal fun pathFor(root: Path, relativePath: String): Path {
        SyncPlanner.validateRelativePath(relativePath)
        var result = root
        val normalizeUnicodeNames = isNextcloudPath(root)
        for (segment in relativePath.split('/')) {
            val physicalSegment = if (normalizeUnicodeNames) {
                SyncPathNames.normalizeRelativePath(segment)
            } else segment
            val name = try {
                root.fileSystem.getPath(physicalSegment)
            } catch (_: Exception) {
                throw IOException("Invalid sync path")
            }
            if (name.isAbsolute || name.nameCount != 1 || name.toString() != physicalSegment) {
                throw IOException("Invalid sync path")
            }
            result = result.resolve(name)
        }
        val normalized = result.normalize()
        if (!normalized.startsWith(root) || normalized == root) throw IOException("Invalid sync path")
        return normalized
    }

    internal fun validateAncestors(root: Path, path: Path, includeLeaf: Boolean) {
        if (!path.normalize().startsWith(root)) {
            throw IOException("Invalid sync path")
        }
        if (path.normalize() == root) {
            val attributes = readAttributes(root)
            requireSafeAttributes(root, attributes)
            if (!attributes.isDirectory) throw IOException("Sync path ancestor is not a directory")
            return
        }
        val last = if (includeLeaf) path else path.parent
        var current: Path? = path.root
        if (current == null || root.root != current) throw IOException("Invalid sync path")
        current = root
        val relative = root.relativize(last ?: root)
        for (index in 0 until relative.nameCount) {
            current = current!!.resolve(relative.getName(index))
            val attributes = readAttributes(current!!)
            requireSafeAttributes(current!!, attributes)
            val isLeaf = includeLeaf && index == relative.nameCount - 1
            if (!attributes.isDirectory && !isLeaf) {
                throw IOException("Sync path ancestor is not a directory")
            }
        }
    }

    private fun validateProviderAncestors(root: Path) {
        var current: Path? = root
        var count = 0
        while (current != null && count++ < MAX_DEPTH) {
            val attributes = try {
                readAttributes(current)
            } catch (_: UnsupportedOperationException) {
                break
            }
            if (attributes.isSymbolicLink || (!attributes.isDirectory && current != root)) {
                throw IOException("Unsupported sync root")
            }
            current = current.parent
        }
    }

    private fun rejectVaultRootOrAncestor(root: Path) {
        if (root.isWebDavPath) {
            // DAV server paths above the saved storage root may not be collections. Check only
            // the user-selected subtree and its known saved-root boundary.
            val boundary = savedWebDavBoundary(root)
            var current: Path? = root
            while (current != null) {
                checkVaultMarkers(current)
                if (current == boundary) return
                current = current.parent
            }
            throw IOException("Unsupported sync root")
        }
        if (root is LinuxPath) {
            var current: Path? = root
            var depth = 0
            while (current != null) {
                if (depth++ >= MAX_DEPTH) throw IOException("Unsupported sync root")
                checkLinuxVaultMarkers(current as LinuxPath)
                current = current.parent
            }
            return
        }
        if (CryptomatorVault.findContainingVault(root) != null) {
            throw IOException("Unsupported sync root")
        }
        var current: Path? = root
        var depth = 0
        while (current != null && depth++ < MAX_DEPTH) {
            checkVaultMarkers(current)
            current = current.parent
        }
    }

    private fun checkLinuxVaultMarkers(directory: LinuxPath) {
        for (marker in listOf(VAULT_MARKER, MASTER_KEY_MARKER)) {
            val markerPath = directory.resolve(marker) as LinuxPath
            try {
                Syscall.lstat(markerPath.toByteString())
            } catch (e: SyscallException) {
                if (e.errno == OsConstants.ENOENT) continue
                throw e.toFileSystemException(markerPath.toString())
            }
            throw IOException("Unsupported sync root")
        }
    }

    private fun savedWebDavBoundary(path: Path): Path {
        val webDavPath = path as? WebDavPath ?: throw IOException("Unsupported sync root")
        val matchingRoots = Settings.STORAGES.valueCompat.mapNotNull { storage ->
            val storagePath = when (storage) {
                is WebDavServer -> storage.path.takeIf { storage.authority == webDavPath.authority }
                is NextcloudServer -> storage.path.takeIf { storage.authority == webDavPath.authority }
                else -> null
            }
            storagePath?.normalize()?.takeIf { path.normalize().startsWith(it) }
        }
        // The same account may have several saved bookmarks on one DAV server. Choose the
        // outermost saved root containing this selection so vault markers between it and the
        // selected directory are still detected.
        val boundary = matchingRoots.minByOrNull { it.nameCount }
            ?: throw IOException("Unsupported sync root")
        return boundary
    }

    private fun checkVaultMarkers(directory: Path) {
        for (marker in listOf(VAULT_MARKER, MASTER_KEY_MARKER)) {
            val markerPath = directory.resolve(marker)
            try {
                readAttributes(markerPath)
            } catch (_: NoSuchFileException) {
                continue
            }
            throw IOException("Unsupported sync root")
        }
    }

    private val Path.isSupportedSyncPath: Boolean
        get() = this is LinuxPath || this is DocumentPath || isSftpPath || isWebDavPath

    internal fun requireSafeAttributes(path: Path, attributes: BasicFileAttributes) {
        if (attributes.isSymbolicLink || attributes.isOther ||
            (!attributes.isDirectory && !attributes.isRegularFile)
        ) {
            throw IOException("Unsupported sync entry")
        }
        if (path.isArchivePath || path.isCryptomatorPath) throw IOException("Unsupported sync entry")
    }

    private fun readAttributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun putUnique(entries: MutableMap<String, SyncEntry>, path: String, entry: SyncEntry) {
        if (entries.put(path, entry) != null) throw IOException("Ambiguous sync filename")
    }

    private fun saturatedAdd(first: Long, second: Long): Long =
        if (second > 0 && first > Long.MAX_VALUE - second) Long.MAX_VALUE else first + second

    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_DEPTH = 128
    private const val MAX_ENTRIES = 100_000
    private const val RESERVED_PREFIX = ".materialfiles-sync-"
    private const val VAULT_MARKER = "vault.cryptomator"
    private const val MASTER_KEY_MARKER = "masterkey.cryptomator"
}

internal data class SyncScanNode(
    val relativePath: String,
    val path: Path,
    val attributes: BasicFileAttributes,
    val children: List<SyncScanNode>
)

internal data class SyncScanInventory(
    val side: SyncSide?,
    val root: Path,
    val rootAttributes: BasicFileAttributes,
    val rootNode: SyncScanNode,
    val totalEntries: Int,
    val totalBytes: Long
)

/** Reports one combined scan pass; discovery totals are intentionally unknown until both walks end. */
internal class SyncScanProgressReporter(
    private val callbacks: SyncCallbacks,
    private val finalCheck: Boolean
) {
    private var discoveredEntries = 0
    private var totalEntries: Int? = null
    private var totalBytes: Long? = null
    private var checkedEntries = 0
    private var checkedBytes = 0L

    fun discovered(side: SyncSide?) {
        discoveredEntries = (discoveredEntries + 1).coerceAtMost(Int.MAX_VALUE)
        callbacks.onScanProgress(SyncScanProgress(
            stage = SyncScanStage.DISCOVERING,
            side = side,
            completedEntries = discoveredEntries,
            finalCheck = finalCheck
        ))
    }

    fun setTotals(entries: Int, bytes: Long) {
        totalEntries = entries
        totalBytes = bytes
    }

    fun checking(side: SyncSide?) = publish(SyncScanStage.CHECKING, side)

    fun bytesChecked(side: SyncSide?, bytes: Long) {
        if (bytes > 0) checkedBytes = saturatedAdd(checkedBytes, bytes)
        publish(SyncScanStage.CHECKING, side)
    }

    fun entryCompleted(side: SyncSide?) {
        if (checkedEntries < Int.MAX_VALUE) checkedEntries++
        publish(SyncScanStage.CHECKING, side)
    }

    fun finish(side: SyncSide?) = publish(SyncScanStage.CHECKING, side, finished = true)

    private fun publish(stage: SyncScanStage, side: SyncSide?, finished: Boolean = false) {
        callbacks.onScanProgress(SyncScanProgress(
            stage = stage,
            side = side,
            completedEntries = checkedEntries,
            totalEntries = totalEntries,
            checkedBytes = checkedBytes,
            totalBytes = totalBytes,
            finalCheck = finalCheck,
            finished = finished
        ))
    }

    private fun saturatedAdd(first: Long, second: Long): Long =
        if (second > 0 && first > Long.MAX_VALUE - second) Long.MAX_VALUE else first + second
}
