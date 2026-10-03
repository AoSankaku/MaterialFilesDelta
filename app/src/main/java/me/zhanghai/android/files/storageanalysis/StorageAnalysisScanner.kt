/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storageanalysis

import android.system.Os
import android.system.OsConstants
import android.system.ErrnoException
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.PriorityQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.provider.linux.LinuxFileKey
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.DirectoryStream
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes

internal interface StorageAnalysisFileAccess {
    fun getPath(path: String): Path
    fun resolveRealPath(path: Path): Path
    fun readAttributes(path: Path): BasicFileAttributes
    fun newDirectoryStream(path: Path): DirectoryStream<Path>
}

internal interface StorageAnalysisFileHasher {
    fun hash(path: Path, fileKey: Any, size: Long, modified: Long,
        cancellation: ScanCancellation, buffer: ByteArray): String?
}

private object LinuxStorageAnalysisFileAccess : StorageAnalysisFileAccess {
    override fun getPath(path: String): Path = Paths.get(path)
    override fun resolveRealPath(path: Path): Path = CryptomatorVault.resolveRealPath(path)
    override fun readAttributes(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    override fun newDirectoryStream(path: Path): DirectoryStream<Path> = Files.newDirectoryStream(path)
}

data class StorageFileEntry(val path: String, val name: String, val size: Long, val modified: Long)
data class DuplicateFileGroup(val hash: String, val size: Long, val files: List<StorageFileEntry>) {
    val reclaimableBytes: Long get() = size * (files.size - 1L)
}
data class StorageDirectory(
    val path: String,
    val name: String,
    val size: Long,
    val directFileBytes: Long,
    val omittedDirectoryBytes: Long,
    val children: List<StorageDirectory>
)
data class ScanProgress(
    val phase: ScanPhase,
    val filesVisited: Long,
    val directoriesVisited: Long,
    val inaccessibleEntries: Long,
    val symbolicLinksSkipped: Long,
    val opaqueVaultsSkipped: Long,
    val directoriesOmitted: Long,
    val duplicateCandidatesOmitted: Long
)
enum class ScanPhase { SCANNING, CHECKING_DUPLICATES, SCANNING_APPLICATIONS }
data class StorageScanResult(
    val largestFiles: List<StorageFileEntry>,
    val duplicates: List<DuplicateFileGroup>,
    val directoryTree: StorageDirectory,
    val filesVisited: Long,
    val directoriesVisited: Long,
    val inaccessibleEntries: Long,
    val symbolicLinksSkipped: Long,
    val opaqueVaultsSkipped: Long,
    val directoriesOmitted: Long,
    val duplicateCandidatesOmitted: Long
)

/** Cancels scans promptly and closes currently open directory and file streams. */
class ScanCancellation {
    private val cancelled = AtomicBoolean()
    private val lock = Any()
    private val openResources = LinkedHashSet<Closeable>()

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        val resources = synchronized(lock) { openResources.toList().also { openResources.clear() } }
        resources.forEach { try { it.close() } catch (_: Exception) { } }
    }

    fun check() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException("Analysis cancelled")
    }

    fun track(resource: Closeable): Closeable {
        val closed = AtomicBoolean()
        lateinit var tracked: Closeable
        tracked = Closeable {
            if (closed.compareAndSet(false, true)) {
                synchronized(lock) { openResources.remove(tracked) }
                resource.close()
            }
        }
        val rejected = synchronized(lock) {
            if (cancelled.get()) true else {
                openResources += tracked
                false
            }
        }
        if (rejected) {
            try { tracked.close() } catch (_: Exception) { }
            throw CancellationException("Analysis cancelled")
        }
        return tracked
    }
}

/** Read-only bounded file-system analysis. Results retain only top files, duplicate candidates, and directory nodes. */
internal class StorageAnalysisScanner(
    private val isVaultRoot: (Path) -> Boolean = CryptomatorVault::isVaultRoot,
    private val fileAccess: StorageAnalysisFileAccess = LinuxStorageAnalysisFileAccess,
    private val fileHasher: StorageAnalysisFileHasher = LinuxStorageAnalysisFileHasher
) {
    fun scan(
        rootPath: String,
        cancellation: ScanCancellation,
        onProgress: (ScanProgress) -> Unit = {}
    ): StorageScanResult {
        val requestedRoot = fileAccess.getPath(rootPath).toAbsolutePath().normalize()
        // LinuxPath intentionally does not implement Path.toRealPath(); use the app's raw-path
        // resolver so primary-storage aliases are resolved before enforcing the scan boundary.
        val root = fileAccess.resolveRealPath(requestedRoot).normalize()
        val rootAttributes = readNoFollow(root)
        require(rootAttributes.isDirectory) { "The selected storage is unavailable" }
        require(!rootAttributes.isSymbolicLink && !isVaultRoot(root)) {
            "The selected storage is not available for analysis"
        }

        val topFiles = PriorityQueue<FileCandidate>(compareBy<FileCandidate> { it.size }.thenBy { it.path.toString() })
        val duplicateCandidates = HashMap<Long, MutableList<FileCandidate>>()
        var duplicateCandidatesStored = 0
        var duplicateCandidatesOmitted = 0L
        var files = 0L
        var directories = 0L
        var inaccessible = 0L
        var symbolicLinks = 0L
        var opaqueVaults = 0L
        var directoriesOmitted = 0L
        var directoryNodes = 1
        val directoryRoot = MutableDirectory(root)

        fun report(phase: ScanPhase, filesCount: Long = files) = onProgress(
            ScanProgress(phase, filesCount, directories, inaccessible, symbolicLinks, opaqueVaults,
                directoriesOmitted, duplicateCandidatesOmitted)
        )

        val first = try {
            openFrame(root, directoryRoot, cancellation = cancellation)
        } catch (e: IOException) {
            inaccessible++
            null
        } catch (e: SecurityException) {
            inaccessible++
            null
        } catch (e: RuntimeException) {
            cancellation.check()
            inaccessible++
            null
        }
        val stack = ArrayDeque<DirectoryFrame>()
        if (first != null) stack.addLast(first)
        try {
            while (stack.isNotEmpty()) {
                cancellation.check()
                val frame = stack.last()
                val hasNext = try {
                    frame.iterator.hasNext()
                } catch (_: DirectoryIteratorException) {
                    inaccessible++
                    stack.removeLast().close()
                    continue
                }
                if (!hasNext) {
                    stack.removeLast().close()
                    continue
                }
                val child = try {
                    frame.iterator.next()
                } catch (_: DirectoryIteratorException) {
                    inaccessible++
                    stack.removeLast().close()
                    continue
                }
                cancellation.check()
                val attributes = try {
                    readNoFollow(child)
                } catch (_: IOException) {
                    inaccessible++
                    continue
                } catch (_: SecurityException) {
                    inaccessible++
                    continue
                } catch (_: RuntimeException) {
                    cancellation.check()
                    inaccessible++
                    continue
                }
                if (attributes.isSymbolicLink) {
                    symbolicLinks++
                    continue
                }
                if (!child.normalize().startsWith(root)) {
                    inaccessible++
                    continue
                }
                // Resolving each listed path also rejects a path whose parent was replaced by a
                // symlink between lstat and use. The canonical path must remain exactly within
                // this selected root; aliases are skipped rather than followed.
                val resolvedChild = try {
                    fileAccess.resolveRealPath(child).normalize()
                } catch (_: IOException) {
                    inaccessible++
                    continue
                } catch (_: SecurityException) {
                    inaccessible++
                    continue
                } catch (_: RuntimeException) {
                    cancellation.check()
                    inaccessible++
                    continue
                }
                if (resolvedChild != child.normalize() || !resolvedChild.startsWith(root)) {
                    symbolicLinks++
                    continue
                }
                if (attributes.isDirectory) {
                    directories++
                    if (directories % PROGRESS_INTERVAL == 0L) report(ScanPhase.SCANNING)
                    if (isVaultRoot(child)) {
                        opaqueVaults++
                        continue
                    }
                    if (frame.depth >= MAX_DIRECTORY_DEPTH) {
                        directoriesOmitted++
                        continue
                    }
                    val treeParent = frame.nearestIncluded ?: directoryRoot
                    val included = if (directoryNodes < MAX_DIRECTORY_NODES) {
                        MutableDirectory(child).also { treeParent.children += it }.also { directoryNodes++ }
                    } else {
                        directoriesOmitted++
                        null
                    }
                    val nearest = included ?: treeParent
                    try {
                        stack.addLast(openFrame(resolvedChild, included, nearest, frame.depth + 1, cancellation))
                    } catch (_: IOException) {
                        inaccessible++
                    } catch (_: SecurityException) {
                        inaccessible++
                    } catch (_: DirectoryIteratorException) {
                        inaccessible++
                    } catch (_: RuntimeException) {
                        cancellation.check()
                        inaccessible++
                    }
                    continue
                }
                if (!attributes.isRegularFile) continue
                files++
                val entry = FileCandidate(child, child.fileName?.toString().orEmpty(), attributes.size(),
                    attributes.lastModifiedTime().toMillis(), attributes.fileKey())
                val nearest = frame.nearestIncluded ?: directoryRoot
                if (frame.directory == null) nearest.omittedDirectoryBytes += entry.size
                else frame.directory.directFileBytes += entry.size
                if (topFiles.size < MAX_LARGEST_FILES) topFiles += entry
                else if (entry.size > topFiles.peek().size) {
                    topFiles.remove()
                    topFiles += entry
                }
                if (entry.size > 0 && entry.fileKey != null) {
                    if (duplicateCandidatesStored < MAX_DUPLICATE_CANDIDATES) {
                        duplicateCandidates.getOrPut(entry.size) { ArrayList(2) } += entry
                        duplicateCandidatesStored++
                    } else {
                        duplicateCandidatesOmitted++
                    }
                } else if (entry.size > 0) duplicateCandidatesOmitted++
                if (files % PROGRESS_INTERVAL == 0L) report(ScanPhase.SCANNING)
            }
        } finally {
            while (stack.isNotEmpty()) stack.removeLast().close()
        }

        report(ScanPhase.CHECKING_DUPLICATES)
        val (duplicates, hashReadFailures) = findDuplicates(root, duplicateCandidates, cancellation) { checked ->
            report(ScanPhase.CHECKING_DUPLICATES, checked)
        }
        inaccessible += hashReadFailures
        return StorageScanResult(
            topFiles.toList().sortedWith(compareByDescending<FileCandidate> { it.size }.thenBy { it.name })
                .map(FileCandidate::toEntry),
            duplicates,
            directoryRoot.freeze(),
            files, directories, inaccessible, symbolicLinks, opaqueVaults, directoriesOmitted,
            duplicateCandidatesOmitted
        )
    }

    private fun findDuplicates(
        root: Path,
        candidates: Map<Long, List<FileCandidate>>,
        cancellation: ScanCancellation,
        onProgress: (Long) -> Unit
    ): Pair<List<DuplicateFileGroup>, Long> {
        val duplicateHashes = HashMap<String, MutableList<FileCandidate>>()
        val buffer = ByteArray(HASH_BUFFER_SIZE)
        var processed = 0
        var readFailures = 0L
        for ((_, sameSize) in candidates) {
            if (sameSize.size < 2) continue
            for (candidate in sameSize) {
                cancellation.check()
                try {
                    if (!candidate.matchesCurrentMetadata(root, cancellation)) continue
                    val digest = fileHasher.hash(candidate.path, candidate.fileKey!!, candidate.size,
                        candidate.modified, cancellation, buffer) ?: continue
                    if (!candidate.matchesCurrentMetadata(root, cancellation)) continue
                    candidate.hash = digest
                    duplicateHashes.getOrPut(digest) { ArrayList(2) }.add(candidate)
                } catch (e: IOException) {
                    // An unavailable file is omitted from duplicate results but counted in the scan pass.
                    readFailures++
                } catch (e: SecurityException) {
                    // The scan remains useful when one file becomes inaccessible.
                    readFailures++
                } catch (e: ErrnoException) {
                    readFailures++
                }
                if (++processed % HASH_PROGRESS_INTERVAL == 0) onProgress(processed.toLong())
            }
        }
        cancellation.check()
        val groups = duplicateHashes.values.asSequence().filter { it.size > 1 }
            .map { group ->
                val first = group.first()
                DuplicateFileGroup(first.hash!!, first.size, group.map(FileCandidate::toEntry))
            }
            .sortedByDescending { it.reclaimableBytes }
            .toList()
        return groups to readFailures
    }

    private fun readNoFollow(path: Path): BasicFileAttributes =
        fileAccess.readAttributes(path)

    private fun openFrame(
        path: Path,
        included: MutableDirectory?,
        nearest: MutableDirectory = included ?: error("Root directory has no aggregate node"),
        depth: Int = 0,
        cancellation: ScanCancellation
    ): DirectoryFrame {
        val stream = fileAccess.newDirectoryStream(path)
        val registration = cancellation.track(stream)
        return try {
            DirectoryFrame(path, included, nearest, depth, stream.iterator(), registration)
        } catch (e: Throwable) {
            registration.close()
            throw e
        }
    }

    private fun FileCandidate.matchesCurrentMetadata(root: Path, cancellation: ScanCancellation): Boolean {
        return try {
            cancellation.check()
            val resolvedPath = fileAccess.resolveRealPath(path).normalize()
            if (resolvedPath != path.normalize() || !resolvedPath.startsWith(root)) return false
            var parent = path.parent
            while (parent != null && parent.startsWith(root)) {
                if (parent != root && isVaultRoot(parent)) return false
                if (parent == root) break
                parent = parent.parent
            }
            val attributes = fileAccess.readAttributes(path)
            isStableDuplicateCandidate(size, modified, attributes.size(),
                attributes.lastModifiedTime().toMillis(), attributes.isRegularFile, attributes.isSymbolicLink) &&
                attributes.fileKey() == fileKey
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    private data class FileCandidate(
        val path: Path,
        val name: String,
        val size: Long,
        val modified: Long,
        val fileKey: Any?,
        var hash: String? = null
    ) {
        fun toEntry() = StorageFileEntry(path.toString(), name, size, modified)
    }

    private data class DirectoryFrame(
        val path: Path,
        val directory: MutableDirectory?,
        val nearestIncluded: MutableDirectory,
        val depth: Int,
        val iterator: Iterator<Path>,
        private val registration: Closeable
    ) : Closeable {
        override fun close() = registration.close()
    }

    private class MutableDirectory(val path: Path) {
        val name: String = path.fileName?.toString() ?: path.toString()
        val children = ArrayList<MutableDirectory>()
        var directFileBytes = 0L
        var omittedDirectoryBytes = 0L

        fun freeze(): StorageDirectory {
            val frozenChildren = children.map(MutableDirectory::freeze)
            val size = directFileBytes + omittedDirectoryBytes + frozenChildren.sumOf { it.size }
            return StorageDirectory(path.toString(), name, size, directFileBytes, omittedDirectoryBytes, frozenChildren)
        }
    }

    companion object {
        const val MAX_LARGEST_FILES = 100
        const val MAX_DUPLICATE_CANDIDATES = 20_000
        const val MAX_DIRECTORY_NODES = 20_000
        private const val MAX_DIRECTORY_DEPTH = 256
        private const val PROGRESS_INTERVAL = 256L
        private const val HASH_PROGRESS_INTERVAL = 16
        private const val HASH_BUFFER_SIZE = 64 * 1024
    }
}

private object LinuxStorageAnalysisFileHasher : StorageAnalysisFileHasher {
    override fun hash(path: Path, fileKey: Any, size: Long, modified: Long,
        cancellation: ScanCancellation, buffer: ByteArray): String? {
        cancellation.check()
        val descriptor = Os.open(path.toString(),
            OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or
                OsConstants.O_NONBLOCK, 0)
        val input = try {
            FileInputStream(descriptor)
        } catch (e: Throwable) {
            try { Os.close(descriptor) } catch (_: ErrnoException) { }
            throw e
        }
        val ownedResources = compositeCloseable(input, Closeable { Os.close(descriptor) })
        val registration = cancellation.track(ownedResources)
        try {
            if (!input.matchesCandidate(fileKey, size, modified)) return null
            val digest = MessageDigest.getInstance("SHA-256")
            while (true) {
                cancellation.check()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
            if (!input.matchesCandidate(fileKey, size, modified)) return null
            return digest.digest().toHex()
        } finally {
            registration.close()
        }
    }

    private fun FileInputStream.matchesCandidate(fileKey: Any, size: Long, modified: Long): Boolean {
        val stat = Os.fstat(getFD())
        return isExpectedOpenFile(fileKey, size, modified, stat.st_dev, stat.st_ino,
            stat.st_mode, stat.st_size, stat.st_mtime)
    }

    private fun ByteArray.toHex(): String {
        val digits = "0123456789abcdef"
        return buildString(size * 2) {
            for (byte in this@toHex) {
                val value = byte.toInt() and 0xff
                append(digits[value ushr 4])
                append(digits[value and 0x0f])
            }
        }
    }
}

internal fun isExpectedOpenFile(
    expectedFileKey: Any,
    expectedSize: Long,
    expectedModifiedMillis: Long,
    deviceId: Long,
    inodeNumber: Long,
    mode: Int,
    actualSize: Long,
    actualModifiedSeconds: Long
): Boolean = (mode and OsConstants.S_IFMT) == OsConstants.S_IFREG &&
    actualSize == expectedSize && actualModifiedSeconds == expectedModifiedMillis / 1000 &&
    LinuxFileKey(deviceId, inodeNumber) == expectedFileKey

/** Owns both a stream wrapper and a separately opened OS descriptor, attempting both closes. */
internal fun compositeCloseable(first: Closeable, second: Closeable): Closeable {
    val closed = AtomicBoolean()
    return Closeable {
        if (!closed.compareAndSet(false, true)) return@Closeable
        var failure: Throwable? = null
        try {
            first.close()
        } catch (throwable: Throwable) {
            failure = throwable
        }
        try {
            second.close()
        } catch (throwable: Throwable) {
            val previousFailure = failure
            if (previousFailure == null) failure = throwable else previousFailure.addSuppressed(throwable)
        }
        failure?.let { throw it }
    }
}

internal fun isStableDuplicateCandidate(
    expectedSize: Long,
    expectedModified: Long,
    actualSize: Long,
    actualModified: Long,
    isRegularFile: Boolean,
    isSymbolicLink: Boolean
): Boolean = isRegularFile && !isSymbolicLink && expectedSize == actualSize && expectedModified == actualModified
