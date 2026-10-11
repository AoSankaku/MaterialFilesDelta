/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.trash

import android.os.Parcel
import android.os.Looper
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.util.UUID
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.common.ByteString
import me.zhanghai.android.files.provider.common.ByteStringListPath
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.use
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class TrashStoreTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: Path
    private lateinit var operations: MemoryTrashFileOperations
    private lateinit var metadata: MemoryTrashMetadataRepository
    private lateinit var store: TrashStore
    private var mounted = true

    @Before
    fun setUp() {
        root = path("/storage/emulated/0")
        operations = MemoryTrashFileOperations(root)
        operations.addDirectory(root)
        metadata = MemoryTrashMetadataRepository()
        mounted = true
        store = TrashStore(metadata, operations, {
            if (mounted) listOf(TrashVolume(root, primary = true)) else emptyList()
        }) { FIXED_TIME }
    }

    @Test
    fun trashAndRestoreFileAndDirectoryAndAllowDuplicateNames() {
        val folder = root.resolve("folder")
        val nested = folder.resolve("nested")
        val file = nested.resolve("same.txt")
        operations.addDirectory(folder)
        operations.addDirectory(nested)
        operations.addFile(file, "directory content")

        val directoryEntry = store.trash(folder)
        assertFalse(operations.contains(folder))
        assertTrue(operations.contains(directoryEntry.trashedPath.resolve("nested/same.txt")))
        store.restore(directoryEntry.id)
        assertEquals("directory content", operations.content(file))

        val first = root.resolve("first/same.txt")
        val second = root.resolve("second/same.txt")
        operations.addDirectory(first.parent)
        operations.addDirectory(second.parent)
        operations.addFile(first, "first")
        operations.addFile(second, "second")
        val firstEntry = store.trash(first)
        val secondEntry = store.trash(second)

        assertTrue(firstEntry.id != secondEntry.id)
        assertEquals(first.fileName, second.fileName)
        store.restore(firstEntry.id)
        store.restore(secondEntry.id)
        assertEquals("first", operations.content(first))
        assertEquals("second", operations.content(second))
    }

    @Test
    fun nativeTrashMovesNotifyOnlyAfterTheMoveSucceeds() {
        val file = root.resolve("notify.txt")
        val aliasPath = path("/sdcard/notify.txt")
        operations.addFile(file, "contents")
        operations.failTrashMove = true
        val events = mutableListOf<Pair<Path, Boolean>>()
        val listener: (Path, Boolean) -> Unit = { path, isRemoved -> events += path to isRemoved }
        FileChangeNotifications.addListener(listener)
        try {
            assertThrows<IOException> { store.trash(file) }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(events.isEmpty())

            operations.failTrashMove = false
            val entry = store.trash(aliasPath)
            store.restore(entry.id)
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(
                listOf(
                    file to true,
                    entry.trashedPath to false,
                    aliasPath to true,
                    entry.trashedPath to true,
                    file to false
                ),
                events
            )
        } finally {
            FileChangeNotifications.removeListener(listener)
        }
    }

    @Test
    fun failedTrashMoveNotifiesAliasWhenSourceWasActuallyRemoved() {
        val file = root.resolve("partial-notify.txt")
        val aliasPath = path("/sdcard/partial-notify.txt")
        operations.addFile(file, "contents")
        operations.failTrashMoveAfterMove = true
        val events = mutableListOf<Pair<Path, Boolean>>()
        val listener: (Path, Boolean) -> Unit = { path, isRemoved -> events += path to isRemoved }
        FileChangeNotifications.addListener(listener)
        try {
            assertThrows<IOException> { store.trash(aliasPath) }
            shadowOf(Looper.getMainLooper()).idle()

            val payload = store.list().single().trashedPath
            assertEquals(
                listOf(file to true, aliasPath to true, payload to false),
                events
            )
        } finally {
            FileChangeNotifications.removeListener(listener)
        }
    }

    @Test
    fun restoreConflictNeverOverwritesNewOriginal() {
        val file = root.resolve("conflict.txt")
        operations.addFile(file, "trashed")
        val entry = store.trash(file)
        operations.addFile(file, "new file")

        assertThrows<FileAlreadyExistsException> { store.restore(entry.id) }

        assertEquals("new file", operations.content(file))
        assertEquals("trashed", operations.content(entry.trashedPath))
        assertEquals(1, store.list().size)
    }

    @Test
    fun canTrashUsesOnlyLexicalChecksAndTrashCanonicalizesPrimaryAliases() {
        val directory = root.resolve("Documents")
        val file = directory.resolve("alias.txt")
        operations.addDirectory(directory)
        operations.addFile(file, "contents")
        val aliasPath = path("/sdcard/Documents/alias.txt")

        assertTrue(store.canTrash(aliasPath))
        assertEquals(0, operations.realPathCalls)
        assertFalse(store.canTrash(root))
        assertFalse(store.canTrash(root.resolve("${TrashStore.TRASH_DIRECTORY}/payload")))
        assertFalse(store.canTrash(path("/system/build.prop")))

        val entry = store.trash(aliasPath)
        assertEquals(file, entry.originalPath)
        assertTrue(operations.realPathCalls > 0)
    }

    @Test
    fun persistenceFailureDoesNotMoveSource() {
        val file = root.resolve("source.txt")
        operations.addFile(file, "contents")
        metadata.failWrite = true

        assertThrows<IOException> { store.trash(file) }

        assertEquals("contents", operations.content(file))
        assertTrue(metadata.records.isEmpty())
        assertEquals(listOf(".nomedia"), operations.list(root.resolve(TrashStore.TRASH_DIRECTORY))
            .map { it.fileName.toString() })
    }

    @Test
    fun failedMoveCleansPreparedMetadataOnlyWhenSourceAndPayloadProveItDidNotMove() {
        val file = root.resolve("source.txt")
        operations.addFile(file, "contents")
        operations.failTrashMove = true

        assertThrows<IOException> { store.trash(file) }

        assertEquals("contents", operations.content(file))
        assertTrue(metadata.records.isEmpty())
    }

    @Test
    fun preMoveRecordCanBeRecoveredWithoutTouchingOriginal() {
        val file = root.resolve("source.txt")
        operations.addFile(file, "contents")
        val trashRoot = root.resolve(TrashStore.TRASH_DIRECTORY)
        val id = UUID.randomUUID().toString()
        val bucket = trashRoot.resolve(id)
        operations.addDirectory(trashRoot)
        operations.addFile(trashRoot.resolve(".nomedia"), "")
        operations.addDirectory(bucket)
        metadata.seed(TrashRecord(id, root, file, FIXED_TIME))

        assertEquals(id, store.list().single().id)
        store.restore(id)

        assertEquals("contents", operations.content(file))
        assertTrue(metadata.records.isEmpty())
        assertFalse(operations.contains(bucket))
    }

    @Test
    fun listRetainsMetadataWhileVolumeIsUnavailableAndSurfacesRepositoryErrors() {
        val file = root.resolve("source.txt")
        operations.addFile(file, "contents")
        val entry = store.trash(file)
        mounted = false

        assertEquals(entry.id, store.list().single().id)
        assertThrows<IOException> { store.restore(entry.id) }
        metadata.failRead = true
        assertThrows<IOException> { store.list() }
    }

    @Test
    fun atomicMetadataParcelRoundTripPreservesInvalidUtf8PathBytes() {
        val base = root.resolve("bytes") as ByteStringListPath<*>
        val invalidName = ByteString.fromBytes(byteArrayOf(0x66, 0x80.toByte(), 0x2e, 0x74, 0x78, 0x74))
        val original = base.resolve(invalidName)
        val repository = AtomicTrashMetadataRepository(temporaryFolder.newFolder("trash-metadata"))
        val record = TrashRecord(UUID.randomUUID().toString(), root, original, FIXED_TIME, rawVault = true)

        repository.write(record)

        val restored = repository.readAll().single().originalPath as ByteStringListPath<*>
        assertArrayEquals(invalidName.toBytes(), restored.fileNameByteString!!.toBytes())
        assertEquals(original, restored)
        assertTrue(repository.readAll().single().rawVault)
    }

    @Test
    fun rawVaultProvenanceSurvivesStoreReconstructionAndRestore() {
        val metadataDirectory = temporaryFolder.newFolder("durable-trash")
        val repository = AtomicTrashMetadataRepository(metadataDirectory)
        val file = root.resolve("vault-item")
        operations.addFile(file, "ciphertext")
        val firstStore = TrashStore(repository, operations, {
            listOf(TrashVolume(root, primary = true))
        }) { FIXED_TIME }
        val entry = firstStore.trash(file, rawVault = true)
        val nextStore = TrashStore(AtomicTrashMetadataRepository(metadataDirectory), operations, {
            listOf(TrashVolume(root, primary = true))
        }) { FIXED_TIME }

        assertTrue(nextStore.list().single().rawVault)
        nextStore.restore(entry.id)

        assertEquals("ciphertext", operations.content(file))
        assertTrue(nextStore.list().isEmpty())
    }

    @Test
    fun corruptMetadataIsReportedWithoutHidingHealthyRecordsOrDeletingTheCorruptFile() {
        val directory = temporaryFolder.newFolder("trash-records")
        val repository = AtomicTrashMetadataRepository(directory)
        val healthy = TrashRecord(UUID.randomUUID().toString(), root, root.resolve("healthy"), FIXED_TIME)
        repository.write(healthy)
        val corruptId = UUID.randomUUID().toString()
        val corruptFile = File(directory, corruptId).apply {
            writeBytes(Parcel.obtain().use { parcel ->
                parcel.writeString("invalid.parcelable.Creator")
                parcel.marshall()
            })
        }
        val interruptedId = UUID.randomUUID().toString()
        val interruptedWrite = File(directory, "$interruptedId.new")
            .apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val storeWithDiskMetadata = TrashStore(repository, operations, {
            listOf(TrashVolume(root, primary = true))
        }) { FIXED_TIME }

        val listing = storeWithDiskMetadata.listWithWarnings()

        assertEquals(listOf(healthy.id), listing.entries.map { it.id })
        assertEquals(2, listing.unreadableItems)
        assertTrue(corruptFile.exists())
        assertTrue(interruptedWrite.exists())
    }

    @Test
    fun metadataDeleteFailureAfterRestoreCanBeReconciledOnRetry() {
        val file = root.resolve("source.txt")
        operations.addFile(file, "contents")
        val entry = store.trash(file)
        metadata.failDelete = true

        assertThrows<IOException> { store.restore(entry.id) }

        assertEquals("contents", operations.content(file))
        assertTrue(metadata.records.containsKey(entry.id))
        metadata.failDelete = false
        store.restore(entry.id)
        assertTrue(metadata.records.isEmpty())
        assertEquals("contents", operations.content(file))
    }

    @Test
    fun metadataDeleteFailureAfterPermanentDeleteCanBeReconciledOnRetry() {
        val file = root.resolve("source.txt")
        operations.addFile(file, "contents")
        val entry = store.trash(file)
        metadata.failDelete = true

        assertThrows<IOException> { store.deletePermanently(entry.id) }

        assertFalse(operations.contains(entry.trashedPath))
        assertTrue(metadata.records.containsKey(entry.id))
        metadata.failDelete = false
        store.deletePermanently(entry.id)
        assertTrue(metadata.records.isEmpty())
    }

    @Test
    fun permanentDeleteRetainsMetadataAfterPartialFailureAndDoesNotFollowSymlinks() {
        val folder = root.resolve("folder")
        val first = folder.resolve("a.txt")
        val blocked = folder.resolve("b.txt")
        val outside = root.resolve("outside.txt")
        val symlink = folder.resolve("outside-link")
        operations.addDirectory(folder)
        operations.addFile(first, "first")
        operations.addFile(blocked, "blocked")
        operations.addFile(outside, "outside")
        operations.addSymbolicLink(symlink)
        val entry = store.trash(folder)
        val payloadFolder = entry.trashedPath
        operations.failDeletePath = payloadFolder.resolve("b.txt")

        assertThrows<IOException> { store.deletePermanently(entry.id) }

        assertTrue(metadata.records.containsKey(entry.id))
        assertFalse(operations.contains(payloadFolder.resolve("a.txt")))
        assertTrue(operations.contains(payloadFolder.resolve("b.txt")))
        assertTrue(operations.contains(outside))

        operations.failDeletePath = null
        store.deletePermanently(entry.id)
        assertTrue(metadata.records.isEmpty())
        assertTrue(operations.contains(outside))
    }

    @Test
    fun interruptedPermanentDeleteRetainsPayloadAndMetadata() {
        val folder = root.resolve("folder")
        operations.addDirectory(folder)
        operations.addFile(folder.resolve("a.txt"), "first")
        val entry = store.trash(folder)

        Thread.currentThread().interrupt()
        try {
            assertThrows<InterruptedIOException> { store.deletePermanently(entry.id) }
        } finally {
            Thread.interrupted()
        }

        assertTrue(operations.contains(entry.trashedPath))
        assertTrue(metadata.records.containsKey(entry.id))
    }

    @Test
    fun restoreRejectsSymlinkedParentsAndKeepsPayload() {
        val folder = root.resolve("folder")
        val nested = folder.resolve("nested")
        val file = nested.resolve("file.txt")
        operations.addDirectory(folder)
        operations.addDirectory(nested)
        operations.addFile(file, "contents")
        val entry = store.trash(file)
        operations.remove(folder)
        operations.addSymbolicLink(folder)

        assertThrows<IOException> { store.restore(entry.id) }

        assertTrue(operations.contains(entry.trashedPath))
        assertTrue(metadata.records.containsKey(entry.id))
    }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit) {
        try {
            block()
        } catch (exception: Throwable) {
            if (exception is T) return
            throw AssertionError("Expected ${T::class.java.name}, got $exception", exception)
        }
        throw AssertionError("Expected ${T::class.java.name}")
    }

    private fun path(path: String): Path = LinuxFileSystemProvider.getPath(
        URI.create("file://${if (path.startsWith('/')) path else "/$path"}")
    )

    private class MemoryTrashMetadataRepository : TrashMetadataRepository {
        val records = linkedMapOf<String, TrashRecord>()
        var failRead = false
        var failWrite = false
        var failDelete = false

        override fun readAll(): List<TrashRecord> {
            if (failRead) throw IOException("metadata read failed")
            return records.values.toList()
        }

        override fun write(record: TrashRecord) {
            if (failWrite) throw IOException("metadata write failed")
            records[record.id] = record
        }

        override fun delete(id: String) {
            if (failDelete) throw IOException("metadata delete failed")
            records.remove(id)
        }

        fun seed(record: TrashRecord) {
            records[record.id] = record
        }
    }

    private class MemoryTrashFileOperations(private val root: Path) : TrashFileOperations {
        private data class Node(
            val directory: Boolean = false,
            val symbolicLink: Boolean = false,
            val content: String = ""
        )

        private val nodes = linkedMapOf<Path, Node>()
        var failTrashMove = false
        var failTrashMoveAfterMove = false
        var failRestoreMove = false
        var failDeletePath: Path? = null
        var realPathCalls = 0

        fun addDirectory(path: Path) {
            nodes[path] = Node(directory = true)
        }

        fun addFile(path: Path, content: String) {
            nodes[path] = Node(content = content)
        }

        fun addSymbolicLink(path: Path) {
            nodes[path] = Node(symbolicLink = true)
        }

        fun contains(path: Path): Boolean = path in nodes

        fun content(path: Path): String = nodes[path]?.content ?: throw AssertionError("Missing $path")

        fun remove(path: Path) {
            nodes.remove(path)
        }

        override fun realPath(path: Path): Path {
            realPathCalls++
            val alias = path.fileSystem.getPath("/sdcard")
            return if (path.startsWith(alias)) root.resolve(alias.relativize(path)) else path
        }

        override fun readAttributes(path: Path): BasicFileAttributes {
            val node = nodes[path] ?: throw NoSuchFileException(path.toString())
            val attributes = mock(BasicFileAttributes::class.java)
            `when`(attributes.isDirectory).thenReturn(node.directory && !node.symbolicLink)
            `when`(attributes.isRegularFile).thenReturn(!node.directory && !node.symbolicLink)
            `when`(attributes.isSymbolicLink).thenReturn(node.symbolicLink)
            return attributes
        }

        override fun createDirectory(path: Path) {
            if (path in nodes) throw FileAlreadyExistsException(path.toString())
            requireParentDirectory(path)
            addDirectory(path)
        }

        override fun createFile(path: Path) {
            if (path in nodes) throw FileAlreadyExistsException(path.toString())
            requireParentDirectory(path)
            addFile(path, "")
        }

        override fun list(path: Path): List<Path> {
            val node = nodes[path] ?: throw NoSuchFileException(path.toString())
            if (!node.directory || node.symbolicLink) throw IOException("Not a directory: $path")
            return nodes.keys.filter { it != path && it.parent == path }.sortedBy { it.toString() }
        }

        override fun moveToTrash(source: Path, target: Path) {
            if (failTrashMove) throw IOException("move failed")
            move(source, target, replace = false)
            if (failTrashMoveAfterMove) throw IOException("move failed after mutation")
        }

        override fun moveToOriginal(source: Path, target: Path) {
            if (failRestoreMove) throw IOException("restore move failed")
            move(source, target, replace = false)
        }

        override fun delete(path: Path) {
            if (failDeletePath == path) throw IOException("delete failed for $path")
            val node = nodes[path] ?: throw NoSuchFileException(path.toString())
            if (node.directory && list(path).isNotEmpty()) throw IOException("Directory is not empty")
            nodes.remove(path)
        }

        private fun move(source: Path, target: Path, replace: Boolean) {
            if (!replace && target in nodes) throw FileAlreadyExistsException(target.toString())
            requireParentDirectory(target)
            if (source !in nodes) throw NoSuchFileException(source.toString())
            val moving = nodes.entries.filter { it.key == source || it.key.startsWith(source) }
            moving.forEach { nodes.remove(it.key) }
            for ((oldPath, node) in moving) {
                val relative = source.relativize(oldPath)
                val newPath = if (relative.nameCount == 0) target else target.resolve(relative)
                nodes[newPath] = node
            }
        }

        private fun requireParentDirectory(path: Path) {
            val parent = path.parent ?: return
            val node = nodes[parent] ?: throw NoSuchFileException(parent.toString())
            if (!node.directory || node.symbolicLink) throw IOException("Not a directory: $parent")
        }
    }

    companion object {
        private const val FIXED_TIME = 1_800_000_000_000L
    }
}
