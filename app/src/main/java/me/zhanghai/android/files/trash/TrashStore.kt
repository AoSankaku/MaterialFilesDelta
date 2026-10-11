/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import android.content.Context
import android.os.Environment
import android.os.Parcel
import android.os.Parcelable
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.UUID
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.Files
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.app.appClassLoader
import me.zhanghai.android.files.compat.isEmulatedCompat
import me.zhanghai.android.files.compat.isPrimaryCompat
import me.zhanghai.android.files.compat.isRemovableCompat
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.compat.stateCompat
import me.zhanghai.android.files.provider.common.ByteStringListPath
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.delete
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.common.ByteStringListPathCreator
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.provider.linux.media.MediaScanner
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.storage.StorageVolumeListLiveData
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.use
import me.zhanghai.android.files.util.valueCompat

/** A user-visible item in the trash. Paths retain their native Linux byte representation. */
data class TrashEntry(
    val id: String,
    val originalPath: Path,
    val trashedPath: Path,
    val deletedAt: Long,
    val rawVault: Boolean = false
)

internal data class TrashVolume(val path: Path, val primary: Boolean)

data class TrashListing(val entries: List<TrashEntry>, val unreadableItems: Int)

@Parcelize
internal class TrashRecord(
    val id: String,
    val storageRoot: @WriteWith<ParcelableParceler> Path,
    val originalPath: @WriteWith<ParcelableParceler> Path,
    val deletedAt: Long,
    val rawVault: Boolean = false,
    val version: Int = VERSION
) : Parcelable {
    companion object {
        const val VERSION = 1
    }
}

/** Operations are injectable so transaction and failure behavior can be tested without JNI. */
internal interface TrashFileOperations {
    fun realPath(path: Path): Path
    fun readAttributes(path: Path): BasicFileAttributes
    fun createDirectory(path: Path)
    fun createFile(path: Path)
    fun list(path: Path): List<Path>
    fun moveToTrash(source: Path, target: Path)
    fun moveToOriginal(source: Path, target: Path)
    fun delete(path: Path)
}

internal interface TrashMetadataRepository {
    val unreadableCount: Int
        get() = 0

    @Throws(IOException::class)
    fun readAll(): List<TrashRecord>

    @Throws(IOException::class)
    fun write(record: TrashRecord)

    @Throws(IOException::class)
    fun delete(id: String)
}

internal class TrashSafeMoveUnavailableException(cause: Throwable) :
    IOException("Safe move is unavailable on this filesystem", cause)

internal class AtomicTrashMetadataRepository(private val root: File) : TrashMetadataRepository {
    override var unreadableCount: Int = 0
        private set

    override fun readAll(): List<TrashRecord> {
        unreadableCount = 0
        if (!root.exists()) return emptyList()
        if (!root.isDirectory) throw IOException("Trash metadata root is not a directory")
        val files = root.listFiles() ?: throw IOException("Failed to list trash metadata")
        val ids = files.mapNotNull { file ->
            when {
                TrashStore.isValidId(file.name) -> file.name
                file.name.endsWith(BACKUP_SUFFIX) &&
                    TrashStore.isValidId(file.name.removeSuffix(BACKUP_SUFFIX)) ->
                    file.name.removeSuffix(BACKUP_SUFFIX)
                file.name.endsWith(NEW_SUFFIX) &&
                    TrashStore.isValidId(file.name.removeSuffix(NEW_SUFFIX)) ->
                    file.name.removeSuffix(NEW_SUFFIX)
                else -> null
            }
        }.distinct()
        val records = mutableListOf<TrashRecord>()
        for (id in ids) {
            try {
                records.add(read(File(root, id), id))
            } catch (exception: IOException) {
                unreadableCount++
                Log.e(TAG, "Unable to read trash metadata $id", exception)
            }
        }
        return records
    }

    override fun write(record: TrashRecord) {
        if (!TrashStore.isValidId(record.id)) throw IOException("Invalid trash item ID")
        if (!root.exists() && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Failed to create trash metadata directory")
        }
        val atomicFile = AtomicFile(File(root, record.id))
        val output = atomicFile.startWrite()
        var committed = false
        try {
            val bytes = Parcel.obtain().use { parcel ->
                parcel.writeParcelable(record, 0)
                parcel.marshall()
            }
            output.write(bytes)
            output.fd.sync()
            atomicFile.finishWrite(output)
            committed = true
            val persisted = read(File(root, record.id), record.id)
            if (persisted.version != record.version || persisted.deletedAt != record.deletedAt ||
                persisted.storageRoot != record.storageRoot || persisted.originalPath != record.originalPath ||
                persisted.rawVault != record.rawVault
            ) {
                throw IOException("Trash metadata write was not committed")
            }
        } catch (exception: Exception) {
            if (!committed) atomicFile.failWrite(output)
            if (exception is IOException) throw exception
            throw IOException("Failed to encode trash metadata", exception)
        }
    }

    override fun delete(id: String) {
        if (!TrashStore.isValidId(id)) throw IOException("Invalid trash item ID")
        val file = File(root, id)
        AtomicFile(file).delete()
        if (file.exists() || File("${file.path}.bak").exists() || File("${file.path}.new").exists()) {
            throw IOException("Failed to delete trash metadata")
        }
    }

    private fun read(file: File, expectedId: String): TrashRecord {
        val bytes = AtomicFile(file).openRead().use { it.readBytes() }
        val record = try {
            Parcel.obtain().use { parcel ->
                parcel.unmarshall(bytes, 0, bytes.size)
                parcel.setDataPosition(0)
                parcel.readParcelable<Parcelable>(appClassLoader) as? TrashRecord
            }
        } catch (exception: RuntimeException) {
            throw IOException("Invalid trash metadata ${file.name}", exception)
        } ?: throw IOException("Invalid trash metadata ${file.name}")
        if (record.id != expectedId) throw IOException("Mismatched trash metadata ID ${file.name}")
        return record
    }

    private companion object {
        const val TAG = "TrashStore"
        const val BACKUP_SUFFIX = ".bak"
        const val NEW_SUFFIX = ".new"
    }
}

internal class NativeTrashFileOperations : TrashFileOperations {
    override fun realPath(path: Path): Path {
        val bytes = path.requireLinuxBytes()
        val realPath = try {
            Syscall.realpath(bytes)
        } catch (exception: SyscallException) {
            throw exception.toFileSystemException(path.toString())
        }
        return (path.fileSystem as ByteStringListPathCreator).getPath(realPath)
    }

    override fun readAttributes(path: Path): BasicFileAttributes =
        path.readAttributes(BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    override fun createDirectory(path: Path) {
        path.fileSystem.provider().createDirectory(path)
    }

    override fun createFile(path: Path) {
        Files.createFile(path)
    }

    override fun list(path: Path): List<Path> = Files.newDirectoryStream(path).use { stream ->
        stream.toList()
    }

    override fun moveToTrash(source: Path, target: Path) {
        moveNoReplace(source, target)
    }

    override fun moveToOriginal(source: Path, target: Path) {
        moveNoReplace(source, target)
    }

    override fun delete(path: Path) {
        path.delete()
    }

    private fun moveNoReplace(source: Path, target: Path) {
        try {
            Syscall.renameNoReplace(source.requireLinuxBytes(), target.requireLinuxBytes())
        } catch (exception: SyscallException) {
            if (exception.errno == OsConstants.ENOSYS || exception.errno == OsConstants.EINVAL ||
                exception.errno == OsConstants.EOPNOTSUPP
            ) {
                throw TrashSafeMoveUnavailableException(exception)
            }
            throw exception.toFileSystemException(source.toString(), target.toString())
        }
        MediaScanner.scan(source.toFile(), true)
        MediaScanner.scan(target.toFile())
    }
}

/** Durable metadata plus atomic same-volume moves for the shared-storage trash. */
internal class TrashStore(
    private val metadata: TrashMetadataRepository,
    private val operations: TrashFileOperations,
    private val volumes: () -> List<TrashVolume>,
    private val now: () -> Long = System::currentTimeMillis
) {
    constructor(context: Context) : this(
        AtomicTrashMetadataRepository(File(context.noBackupFilesDir, METADATA_DIRECTORY)),
        NativeTrashFileOperations(),
        { mountedVolumes() }
    )

    fun canTrash(path: Path): Boolean = try {
        lexicalEligibility(path) != null
    } catch (_: Exception) {
        false
    }

    @Synchronized
    @Throws(IOException::class)
    fun trash(path: Path, rawVault: Boolean = false): TrashEntry {
        val lexicalEligibility = lexicalEligibility(path)
            ?: throw IOException("This file is outside mounted shared storage")
        val eligibility = canonicalEligibility(path, lexicalEligibility)
            ?: throw IOException("This file is outside mounted shared storage")
        val source = eligibility.originalPath
        try {
            operations.readAttributes(source)
        } catch (exception: NoSuchFileException) {
            throw exception
        }

        val trashRoot = trashRoot(eligibility.storageRoot)
        ensureTrashRoot(trashRoot)
        ensureNoMedia(trashRoot)

        val id = newUniqueId(trashRoot)
        val bucket = trashRoot.resolve(id)
        operations.createDirectory(bucket)
        val record = TrashRecord(id, eligibility.storageRoot, source, now(), rawVault)
        // Persist first. A crash after the rename can then always be reconciled from this record.
        try {
            metadata.write(record)
        } catch (exception: IOException) {
            try {
                removeEmptyBucket(bucket)
            } catch (cleanupException: IOException) {
                exception.addSuppressed(cleanupException)
            }
            throw exception
        }
        val payload = payloadPath(eligibility.storageRoot, id)
        try {
            operations.moveToTrash(source, payload)
            notifyMovedEntry(source, payload)
            if (path != source) FileChangeNotifications.removed(path)
        } catch (exception: IOException) {
            // A failed move normally leaves the original untouched. Remove the prepared row only
            // when both paths prove that the move did not happen; if inspection fails, retain it.
            try {
                val payloadExists = existsNoFollow(payload)
                val sourceExists = existsNoFollow(source)
                if (!payloadExists && sourceExists) {
                    removeEmptyBucket(bucket)
                    metadata.delete(id)
                } else {
                    if (!sourceExists) {
                        FileChangeNotifications.removed(source)
                        if (path != source) FileChangeNotifications.removed(path)
                    }
                    if (payloadExists) FileChangeNotifications.changed(payload)
                }
            } catch (cleanupException: IOException) {
                exception.addSuppressed(cleanupException)
            }
            throw exception
        }
        return record.toEntry()
    }

    @Synchronized
    @Throws(IOException::class)
    fun list(): List<TrashEntry> = listWithWarnings().entries

    @Synchronized
    @Throws(IOException::class)
    fun listWithWarnings(): TrashListing {
        val records = metadata.readAll()
        var unreadableItems = metadata.unreadableCount
        val entries = records.mapNotNull { record ->
            if (!isValidRecord(record)) {
                unreadableItems++
                Log.w(TAG, "Ignoring invalid trash metadata ${record.id}")
                null
            } else {
                record.toEntry()
            }
        }.sortedByDescending { it.deletedAt }
        return TrashListing(entries, unreadableItems)
    }

    @Synchronized
    @Throws(IOException::class)
    fun restore(id: String) {
        val record = requireRecord(id)
        val storageRoot = requireMountedStorageRoot(record)
        validateRecordPaths(record, storageRoot)
        val root = trashRoot(storageRoot)
        requireExistingDirectory(root, "Trash root")
        val bucket = root.resolve(id)
        val payload = payloadPath(storageRoot, id)
        val bucketExists = existsNoFollow(bucket)
        if (bucketExists) requireExistingDirectory(bucket, "Trash bucket")

        if (!bucketExists || !existsNoFollow(payload)) {
            // A previous restore may have completed its rename before the process died.
            if (existsNoFollow(record.originalPath)) {
                validateExistingParentsNoSymlinks(storageRoot, record.originalPath.parent)
                removeBucketIfPresent(bucket)
                metadata.delete(id)
                return
            }
            throw NoSuchFileException(payload.toString())
        }

        if (existsNoFollow(record.originalPath)) {
            throw FileAlreadyExistsException(payload.toString(), record.originalPath.toString(), null)
        }
        createMissingParents(storageRoot, record.originalPath.parent)
        // Atomic renameat2(RENAME_NOREPLACE): never let a concurrent creation be overwritten.
        try {
            operations.moveToOriginal(payload, record.originalPath)
            notifyMovedEntry(payload, record.originalPath)
        } catch (exception: IOException) {
            try {
                val payloadExists = existsNoFollow(payload)
                val originalExists = existsNoFollow(record.originalPath)
                if (!payloadExists) FileChangeNotifications.removed(payload)
                if (!payloadExists && originalExists) {
                    FileChangeNotifications.changed(record.originalPath)
                }
            } catch (inspectionException: IOException) {
                exception.addSuppressed(inspectionException)
            }
            throw exception
        }
        removeEmptyBucket(bucket)
        metadata.delete(id)
    }

    @Synchronized
    @Throws(IOException::class)
    fun deletePermanently(id: String) {
        val record = requireRecord(id)
        val storageRoot = requireMountedStorageRoot(record)
        validateRecordPaths(record, storageRoot)
        val root = trashRoot(storageRoot)
        requireExistingDirectory(root, "Trash root")
        val bucket = root.resolve(id)
        val payload = payloadPath(storageRoot, id)
        val bucketExists = existsNoFollow(bucket)
        if (bucketExists) requireExistingDirectory(bucket, "Trash bucket")

        if (bucketExists && existsNoFollow(payload)) {
            deleteRecursivelyNoFollow(payload)
        } else if (!existsNoFollow(record.originalPath)) {
            // The payload may have been fully deleted before a crash interrupted cleanup.
        } else {
            // A crash before the initial trash move left the original untouched.
            validateExistingParentsNoSymlinks(storageRoot, record.originalPath.parent)
            removeBucketIfPresent(bucket)
            metadata.delete(id)
            return
        }
        removeBucketIfPresent(bucket)
        metadata.delete(id)
    }

    private fun lexicalEligibility(path: Path): LexicalEligibility? {
        if (!path.isLinuxPath || path.isAbsolute.not() || path.nameCount == 0) return null
        val absolute = path.normalize()
        val candidateVolumes = volumes().filter { volume -> volume.path.isLinuxPath }
        if (candidateVolumes.isEmpty()) return null

        val absoluteMatch = candidateVolumes
            .map { it.path.normalize() to it.primary }
            .filter { (root, _) -> absolute.startsWith(root) }
            .maxByOrNull { (root, _) -> root.nameCount }
        val alias = if (absoluteMatch == null) {
            PRIMARY_ALIASES.asSequence()
                .map { aliasPath -> path.fileSystem.getPath(aliasPath) }
                .firstOrNull { absolute.startsWith(it) }
        } else null
        val volumeRoot = absoluteMatch?.first
            ?: candidateVolumes.firstOrNull { it.primary }?.path?.normalize()?.takeIf { alias != null }
            ?: return null
        val source = if (alias != null) {
            volumeRoot.resolve(alias.relativize(absolute))
        } else {
            absolute
        }
        if (source == volumeRoot) return null
        val reservedRoot = trashRoot(volumeRoot)
        if (source.startsWith(reservedRoot)) return null
        return LexicalEligibility(volumeRoot)
    }

    private fun canonicalEligibility(
        path: Path,
        lexical: LexicalEligibility
    ): Eligibility? {
        val parent = path.toAbsolutePath().normalize().parent ?: return null
        val leaf = path.fileName ?: return null
        val canonicalParent = operations.realPath(parent)
        val canonicalRoot = operations.realPath(lexical.storageRoot)
        if (canonicalRoot != lexical.storageRoot.normalize()) return null
        if (!canonicalParent.startsWith(canonicalRoot)) return null
        val source = canonicalParent.resolve(leaf)
        if (source == canonicalRoot) return null
        val reservedRoot = trashRoot(canonicalRoot)
        if (source.startsWith(reservedRoot)) return null
        return Eligibility(canonicalRoot, source)
    }

    /** Pure lexical helper used by UI eligibility without calling realpath or stat on the UI thread. */
    private fun newUniqueId(root: Path): String {
        repeat(MAX_ID_ATTEMPTS) {
            val id = UUID.randomUUID().toString()
            if (!existsNoFollow(root.resolve(id))) return id
        }
        throw IOException("Failed to allocate a trash item ID")
    }

    private fun ensureTrashRoot(root: Path) {
        try {
            val attributes = operations.readAttributes(root)
            requireDirectory(attributes, "Trash root")
        } catch (_: NoSuchFileException) {
            try {
                operations.createDirectory(root)
            } catch (exception: FileAlreadyExistsException) {
                // Validate the directory that won the race below.
            }
            requireExistingDirectory(root, "Trash root")
        }
    }

    private fun ensureNoMedia(root: Path) {
        val marker = root.resolve(NOMEDIA_FILE)
        try {
            val attributes = operations.readAttributes(marker)
            if (attributes.isSymbolicLink || !attributes.isRegularFile) {
                throw IOException("Invalid trash .nomedia marker")
            }
        } catch (_: NoSuchFileException) {
            try {
                operations.createFile(marker)
            } catch (exception: FileAlreadyExistsException) {
                // Validate the marker that won the race below.
            }
            val attributes = operations.readAttributes(marker)
            if (attributes.isSymbolicLink || !attributes.isRegularFile) {
                throw IOException("Invalid trash .nomedia marker")
            }
        }
    }

    private fun requireRecord(id: String): TrashRecord {
        if (!isValidId(id)) throw IOException("Invalid trash item ID")
        val record = metadata.readAll().firstOrNull { it.id == id }
            ?: throw NoSuchFileException(id)
        if (!isValidRecord(record)) throw IOException("Invalid trash metadata")
        return record
    }

    private fun requireMountedStorageRoot(record: TrashRecord): Path {
        val root = record.storageRoot
        if (!root.isLinuxPath || root != root.normalize()) throw IOException("Invalid storage root")
        val mountedRoots = volumes().filter { volume -> volume.path.isLinuxPath }.mapNotNull { volume ->
            try {
                operations.realPath(volume.path)
            } catch (_: IOException) {
                null
            }
        }
        val mountedRoot = mountedRoots.firstOrNull { it == root }
            ?: throw IOException("The storage volume is unavailable")
        if (operations.realPath(root) != root) throw IOException("Invalid storage root")
        requireExistingDirectory(root, "Storage root")
        return mountedRoot
    }

    private fun validateRecordPaths(record: TrashRecord, root: Path) {
        if (!isValidRecord(record) || record.storageRoot != root) throw IOException("Invalid trash metadata")
        val parent = record.originalPath.parent ?: throw IOException("Invalid original path")
        if (!parent.startsWith(root) || record.originalPath.startsWith(trashRoot(root))) {
            throw IOException("Invalid original path")
        }
    }

    private fun isValidRecord(record: TrashRecord): Boolean {
        if (!isValidId(record.id) || record.version != TrashRecord.VERSION) return false
        val root = record.storageRoot
        val original = record.originalPath
        if (!root.isLinuxPath || !original.isLinuxPath || !root.isAbsolute || !original.isAbsolute) {
            return false
        }
        if (root != root.normalize() || original != original.normalize()) return false
        if (root.fileSystem != original.fileSystem || !original.startsWith(root) || original == root) {
            return false
        }
        val parent = original.parent ?: return false
        if (!parent.startsWith(root) || original.startsWith(trashRoot(root))) return false
        return true
    }

    private fun requireExistingDirectory(path: Path, description: String) {
        val attributes = operations.readAttributes(path)
        requireDirectory(attributes, description)
    }

    private fun requireDirectory(attributes: BasicFileAttributes, description: String) {
        if (attributes.isSymbolicLink || !attributes.isDirectory) {
            throw IOException("$description is not a real directory")
        }
    }

    private fun existsNoFollow(path: Path): Boolean = try {
        operations.readAttributes(path)
        true
    } catch (_: NoSuchFileException) {
        false
    }

    private fun notifyMovedEntry(source: Path, target: Path) {
        FileChangeNotifications.removed(source)
        FileChangeNotifications.changed(target)
    }

    private fun createMissingParents(root: Path, parent: Path) {
        if (!parent.startsWith(root)) {
            throw IOException("Restore parent is outside the storage volume")
        }
        var current = root
        requireExistingDirectory(current, "Storage root")
        if (parent == root) return
        val relative = root.relativize(parent)
        if (relative.nameCount == 0) return
        for (index in 0 until relative.nameCount) {
            current = current.resolve(relative.getName(index))
            try {
                val attributes = operations.readAttributes(current)
                requireDirectory(attributes, "Restore parent")
            } catch (_: NoSuchFileException) {
                operations.createDirectory(current)
                requireExistingDirectory(current, "Restore parent")
            }
        }
    }

    private fun deleteRecursivelyNoFollow(path: Path) {
        data class Frame(val path: Path, var expanded: Boolean = false)
        val pending = ArrayDeque<Frame>()
        pending.addLast(Frame(path))
        while (pending.isNotEmpty()) {
            throwIfInterrupted()
            val frame = pending.peekLast()
            if (!frame.expanded) {
                val attributes = operations.readAttributes(frame.path)
                if (attributes.isDirectory && !attributes.isSymbolicLink) {
                    frame.expanded = true
                    val children = operations.list(frame.path)
                    for (child in children.asReversed()) pending.addLast(Frame(child))
                } else {
                    operations.delete(frame.path)
                    pending.removeLast()
                }
            } else {
                operations.delete(frame.path)
                pending.removeLast()
            }
        }
    }

    private fun removeEmptyBucket(bucket: Path) {
        if (!existsNoFollow(bucket)) return
        requireExistingDirectory(bucket, "Trash bucket")
        if (operations.list(bucket).isNotEmpty()) {
            throw IOException("Trash bucket is not empty")
        }
        operations.delete(bucket)
    }

    private fun removeBucketIfPresent(bucket: Path) {
        if (existsNoFollow(bucket)) removeEmptyBucket(bucket)
    }

    private fun validateExistingParentsNoSymlinks(root: Path, parent: Path) {
        if (!parent.startsWith(root)) throw IOException("Restore parent is outside the storage volume")
        var current = root
        requireExistingDirectory(current, "Storage root")
        if (parent == root) return
        val relative = root.relativize(parent)
        if (relative.nameCount == 0) return
        for (index in 0 until relative.nameCount) {
            current = current.resolve(relative.getName(index))
            requireExistingDirectory(current, "Restore parent")
        }
    }

    private fun throwIfInterrupted() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
    }

    private fun trashRoot(storageRoot: Path): Path = storageRoot.resolve(TRASH_DIRECTORY)

    private fun payloadPath(storageRoot: Path, id: String): Path =
        trashRoot(storageRoot).resolve(id).resolve(PAYLOAD_NAME)

    private fun TrashRecord.toEntry(): TrashEntry = TrashEntry(
        id = id,
        originalPath = originalPath,
        trashedPath = payloadPath(storageRoot, id),
        deletedAt = deletedAt,
        rawVault = rawVault
    )

    private data class Eligibility(val storageRoot: Path, val originalPath: Path)

    private data class LexicalEligibility(val storageRoot: Path)

    companion object {
        const val TRASH_DIRECTORY = ".MaterialFiles-trash"
        private const val METADATA_DIRECTORY = "trash"
        private const val NOMEDIA_FILE = ".nomedia"
        private const val PAYLOAD_NAME = "payload"
        private const val MAX_ID_ATTEMPTS = 5
        private const val TAG = "TrashStore"
        private val PRIMARY_ALIASES = listOf("/sdcard", "/storage/self/primary")

        private fun mountedVolumes(): List<TrashVolume> =
            StorageVolumeListLiveData.valueCompat
                .filter { volume ->
                    volume.stateCompat == Environment.MEDIA_MOUNTED &&
                        (volume.isPrimaryCompat || volume.isRemovableCompat && !volume.isEmulatedCompat)
                }
                .mapNotNull { volume ->
                    try {
                        TrashVolume(Paths.get(volume.pathCompat), volume.isPrimaryCompat)
                    } catch (_: RuntimeException) {
                        null
                    }
                }

        internal fun isValidId(id: String): Boolean = try {
            UUID.fromString(id).toString() == id
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}

private fun Path.requireLinuxBytes() =
    (this as? ByteStringListPath<*>)?.toByteString()
        ?: throw IOException("Path is not a local Linux path")
