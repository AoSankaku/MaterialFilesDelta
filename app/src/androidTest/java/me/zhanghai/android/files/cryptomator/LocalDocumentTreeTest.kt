package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.content.Intent
import android.os.Environment
import android.os.SystemClock
import android.system.Os
import android.test.InstrumentationTestCase
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultSession
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.HashSet
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.provider.common.copyTo
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings

/** Exercises the descriptor-relative adapter against ordinary app-owned local files. */
class LocalDocumentTreeTest : InstrumentationTestCase() {
    private lateinit var fixture: File

    override fun setUp() {
        super.setUp()
        val context = instrumentation.targetContext
        fixture = File(context.cacheDir, "local-tree-test-${UUID.randomUUID()}").canonicalFile
        assertTrue("Create a unique cache fixture", fixture.mkdir())
    }

    override fun tearDown() {
        deleteFixture(fixture)
        super.tearDown()
    }

    fun testExactChildLookupPreservesFilenameCase() {
        val external = checkNotNull(instrumentation.targetContext.getExternalFilesDir(null))
        val root = File(external, "local-case-test-${UUID.randomUUID()}").canonicalFile
        assertTrue(root.mkdir())
        try {
            File(root, "Encrypted.C9R").writeBytes(byteArrayOf(7))
            LocalDocumentTree(root.path, false).useAuto { tree ->
                assertNull(tree.findChild(tree.rootId(), "encrypted.c9r"))
                val exact = checkNotNull(tree.findChild(tree.rootId(), "Encrypted.C9R"))
                assertEquals(7, tree.read(exact.id).use { it.read() })
            }
        } finally {
            deleteFixture(root)
        }
    }

    fun testChildrenAndExactLookupReportObservedModificationTimes() {
        val file = File(fixture, "ciphertext").apply { writeBytes(byteArrayOf(1)) }
        val directory = File(fixture, "directory")
        assertTrue(directory.mkdir())
        assertTrue(file.setLastModified(1_693_587_605_000L))
        assertTrue(directory.setLastModified(1_707_888_000_000L))
        LocalDocumentTree(fixture.absolutePath, false).useAuto { tree ->
            val root = tree.rootId()
            val children = tree.children(root).associateBy { it.name }
            for (entry in listOf(file, directory)) {
                assertEquals(entry.lastModified(), children.getValue(entry.name).lastModifiedMillis)
                assertEquals(entry.lastModified(), tree.findChild(root, entry.name)?.lastModifiedMillis)
            }
        }
    }

    fun testSolidExplorerCopyAndExportKeepOriginalModificationTime() {
        verifySolidExplorerCopyAndExportModificationTimes(
            fixture, mapOf("dated.txt" to 1_707_888_000_237L, "epoch.txt" to 0L)
        )
    }

    @Suppress("DEPRECATION")
    fun testSolidExplorerSharedStorageCopyAndExportKeepOriginalModificationTime() {
        val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        val shared = File(documents, "material-files-solid-time-${UUID.randomUUID()}").canonicalFile
        assertTrue("Create a temporary shared Documents fixture", shared.mkdirs())
        try {
            verifySolidExplorerCopyAndExportModificationTimes(
                shared, mapOf("dated.txt" to 1_707_888_000_000L)
            )
        } finally {
            deleteFixture(shared)
        }
    }

    private fun verifySolidExplorerCopyAndExportModificationTimes(root: File, modificationTimes: Map<String, Long>) {
        val context = instrumentation.targetContext
        val scope = Paths.get(root.path)
        val sourceDirectory = File(root, "source").apply { assertTrue(mkdir()) }
        val outputDirectory = File(root, "output").apply { assertTrue(mkdir()) }
        val encryptedDirectory = File(root, "vault.sec").apply { assertTrue(mkdir()) }
        val physicalVault = Paths.get(encryptedDirectory.path)
        val fixtures = modificationTimes.map { (name, millis) ->
            File(sourceDirectory, name).apply {
                writeText(name)
                assertTrue(setLastModified(millis))
                assertEquals(millis, lastModified())
            }
        }
        val password = "solid-time-fixture".toCharArray()
        val writes = SolidExplorerWriteSettings(File(fixture, "write-permission")).apply { setAllowed(true) }
        val folder = try {
            SolidExplorerFolder.create(LocalDocumentTree(encryptedDirectory.path), password, writes)
        } finally {
            password.fill('\u0000')
        }
        val owner = CryptomatorSessions.forApplication(context.applicationContext as Application)
        val entryReference = AtomicReference<CryptomatorSessions.Entry>()
        var activity: FileListActivity? = null
        try {
            activity = instrumentation.startActivitySync(FileListActivity.createViewIntent(scope)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as FileListActivity
            instrumentation.runOnMainSync {
                entryReference.set(owner.createSolid(physicalVault, folder, 60))
            }
            val entry = checkNotNull(entryReference.get())
            val mounted = CryptomatorFileSystemProvider.mount(physicalVault, entry)
            val files = fixtures.map { original ->
                mounted.resolve(original.name).also { target ->
                    Paths.get(original.path).copyTo(target)
                    assertEquals(original.lastModified(),
                        target.readAttributes(BasicFileAttributes::class.java).lastModifiedTime().toMillis())
                }
            }
            val stored = folder.list().associateBy { it.name }
            for (original in fixtures) {
                val document = stored.getValue(original.name).document
                assertEquals(original.lastModified(), File(encryptedDirectory, document.name).lastModified())
            }
            instrumentation.runOnMainSync {
                FileJobService.exportSolidExplorer(files, Paths.get(outputDirectory.path), context)
            }
            awaitExportedFiles(outputDirectory, fixtures)
        } finally {
            instrumentation.runOnMainSync {
                activity?.finish()
                val entry = entryReference.get()
                if (entry == null) folder.close() else owner.revoke(entry, false)
            }
        }
    }

    private fun awaitExportedFiles(outputDirectory: File, originals: List<File>) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (originals.all { original ->
                val file = File(outputDirectory, original.name)
                file.isFile && file.lastModified() == original.lastModified()
            }) break
            SystemClock.sleep(50)
        }
        for (original in originals) {
            val file = File(outputDirectory, original.name)
            assertTrue("${original.name} was not exported", file.isFile)
            assertEquals(original.lastModified(), file.lastModified())
            assertEquals(original.readText(), file.readText())
        }
    }

    fun testVaultCreateWriteSeekReopenAndFolderConversion() {
        val password = "local-tree-test-password-123".toCharArray()
        val expected = "ordinary local files work without a document picker".toByteArray(StandardCharsets.UTF_8)
        try {
            val creationTree = LocalDocumentTree(fixture.absolutePath)
            VaultTreeTransaction.create(
                creationTree, "created-vault", password, VaultTreeTransaction.Control(),
                { id -> creationTree.scope(id, true) },
            )

            LocalDocumentTree(fixture.absolutePath).useAuto { parent ->
                val vault = parent.children(parent.rootId()).single { it.name == "created-vault" }
                parent.scope(vault.id, true).useAuto { scoped ->
                    LocalStore(scoped).useAuto { store ->
                        VaultSession.unlock(store, password).useAuto { session ->
                            session.writeNew("", "sample.txt", expected)
                            val node = session.list("").single()
                            session.openStream(node).useAuto { stream ->
                                val slice = ByteArray(12)
                                assertEquals(12, stream.read(8, slice, 0, slice.size))
                                assertTrue(expected.copyOfRange(8, 20).contentEquals(slice))
                            }
                        }
                    }
                }

                val source = File(fixture, "plain-folder")
                assertTrue(source.mkdir())
                val sourceFile = File(source, "notes.txt")
                FileOutputStream(sourceFile).use { it.write(expected) }
                val sourceDocument = parent.children(parent.rootId()).single { it.name == "plain-folder" }
                val sourceTree = parent.scope(sourceDocument.id, false)
                val converted = VaultTreeTransaction.encrypt(
                    parent, sourceTree, sourceDocument, password, VaultTreeTransaction.Control(),
                    { id -> parent.scope(id, true) },
                    { id, _ -> parent.scope(id, false) },
                )
                assertNotNull(converted.plaintextBackupName)
                assertTrue(expected.contentEquals(
                    File(fixture, converted.plaintextBackupName!! + File.separator + "notes.txt").readBytes()))

                LocalDocumentTree(fixture.absolutePath).useAuto { reopenedParent ->
                    val convertedVault = reopenedParent.children(reopenedParent.rootId())
                        .single { it.name == "plain-folder" }
                    reopenedParent.scope(convertedVault.id, true).useAuto { scoped ->
                        LocalStore(scoped).useAuto { store ->
                            VaultSession.unlock(store, password).useAuto { session ->
                                val node = session.list("").single { it.name == "notes.txt" }
                                session.openStream(node).useAuto { stream ->
                                    val actual = ByteArray(expected.size)
                                    assertEquals(expected.size, stream.read(0, actual, 0, actual.size))
                                    assertTrue(expected.contentEquals(actual))
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            password.fill('\u0000')
            expected.fill(0)
        }
    }

    fun testScopeIdentityAndMutationsStayInsideSelectedFolder() {
        LocalDocumentTree(fixture.absolutePath).useAuto { tree ->
            val selected = tree.create(tree.rootId(), "selected", true)
            val sibling = tree.create(tree.rootId(), "sibling", true)
            tree.create(sibling.id, "outside.txt", false)
            val selectedFile = tree.create(selected.id, "inside.txt", false)

            assertEquals(selected.id, tree.scope(selected.id, false).useAuto { it.rootId() })
            assertIOException { tree.scope("not-an-enumerated-id", false) }
            assertIOException { tree.delete(tree.rootId()) }
            assertIOException { tree.rename(tree.rootId(), "renamed-root") }
            assertIOException { tree.create(tree.rootId(), "../escape", true) }
            assertIOException { tree.create(tree.rootId(), "a/b", true) }
            assertIOException { tree.rename(selected.id, "../escape") }
            assertIOException { tree.rename(selected.id, sibling.name) }

            tree.scope(selected.id, false).useAuto { readOnly ->
                assertEquals(listOf("inside.txt"), readOnly.children(readOnly.rootId()).map { it.name })
                assertIOException { readOnly.create(readOnly.rootId(), "blocked", true) }
                assertIOException { readOnly.rename(selectedFile.id, "renamed.txt") }
                assertIOException { readOnly.delete(selectedFile.id) }
                assertIOException { readOnly.write(selectedFile.id, byteArrayOf(1)) }
            }
            tree.delete(selectedFile.id)
            assertNull(tree.findChild(selected.id, selectedFile.name))
            assertIOException { tree.create(tree.rootId(), "selected", true) }
            tree.delete(selected.id)
            assertTrue(tree.children(tree.rootId()).none { it.id == selected.id })
        }
    }

    fun testDeletedDocumentIdsStayStaleAcrossRepeatedNameReuse() {
        LocalDocumentTree(fixture.absolutePath).useAuto { tree ->
            val oldIds = ArrayList<String>()
            val newIds = HashSet<String>()
            var previousId: String? = null
            repeat(64) {
                val created = tree.create(tree.rootId(), "reused-name", false)
                assertTrue("Each newly created node receives a fresh identity", newIds.add(created.id))
                previousId?.let { staleId ->
                    assertIOException("A stale identity stays invalid while its name exists again") {
                        tree.read(staleId).close()
                    }
                }
                previousId = created.id
                tree.delete(created.id)
                oldIds.add(created.id)
                assertIOException { tree.read(created.id).close() }
            }
            oldIds.forEach { staleId -> assertIOException { tree.read(staleId).close() } }
        }
    }

    fun testSymlinksAndReplacedLeavesOrAncestorsAreRejected() {
        val childLink = File(fixture, "child-link")
        Os.symlink("/", childLink.absolutePath)
        try {
            LocalDocumentTree(fixture.absolutePath).useAuto { tree ->
                assertIOException { tree.children(tree.rootId()) }
                assertIOException { tree.findChild(tree.rootId(), childLink.name) }
            }
        } finally {
            childLink.delete()
        }

        val ancestorLink = File(fixture.parentFile, fixture.name + "-ancestor-link")
        Os.symlink(fixture.absolutePath, ancestorLink.absolutePath)
        try {
            assertIOException { LocalDocumentTree(ancestorLink.absolutePath) }
        } finally {
            ancestorLink.delete()
        }

        LocalDocumentTree(fixture.absolutePath).useAuto { tree ->
            val leaf = tree.create(tree.rootId(), "leaf", false)
            val leafPath = File(fixture, leaf.name)
            val movedLeaf = File(fixture, "leaf-original")
            assertTrue(leafPath.renameTo(movedLeaf))
            assertTrue(File(fixture, leaf.name).createNewFile())
            assertIOException { tree.read(leaf.id) }

            val folder = tree.create(tree.rootId(), "folder", true)
            val childPath = File(File(fixture, folder.name), "child")
            assertTrue(childPath.createNewFile())
            val child = tree.children(folder.id).single()
            val movedFolder = File(fixture, "folder-original")
            assertTrue(File(fixture, folder.name).renameTo(movedFolder))
            assertTrue(File(fixture, folder.name).mkdir())
            assertIOException { tree.read(child.id) }
        }
    }

    fun testEnumerationReportsCurrentSizeAndRejectsReplacedIdentityUntilReopen() {
        val path = File(fixture, "versioned")
        path.writeBytes(byteArrayOf(1))
        val empty = File(fixture, "empty")
        assertTrue(empty.mkdir())
        LocalDocumentTree(fixture.absolutePath, false).useAuto { tree ->
            val initial = tree.children(tree.rootId())
            val observed = initial.single { it.name == path.name }
            assertEquals(1L, observed.size)
            assertEquals(-1L, initial.single { it.directory }.size)

            path.writeBytes(byteArrayOf(1, 2, 3))
            val updated = tree.children(tree.rootId()).single { it.name == path.name }
            assertEquals(observed.id, updated.id)
            assertEquals(3L, updated.size)
            assertEquals(1L, observed.size)
            assertEquals(updated.id, tree.findChild(tree.rootId(), path.name)?.id)
            assertEquals(3L, tree.findChild(tree.rootId(), path.name)?.size)
            assertNull(tree.findChild(tree.rootId(), "absent"))

            val previous = File(empty, "previous")
            assertTrue(path.renameTo(previous))
            path.writeBytes(byteArrayOf(4, 5))
            assertIdentityChanged { tree.children(tree.rootId()) }
            assertIdentityChanged { tree.findChild(tree.rootId(), path.name) }
            assertIdentityChanged { tree.read(observed.id).close() }
            assertIdentityChanged { tree.children(tree.rootId()) }
        }
        LocalDocumentTree(fixture.absolutePath, false).useAuto { reopened ->
            val replacement = reopened.children(reopened.rootId()).single { it.name == path.name }
            assertEquals(2L, replacement.size)
            assertTrue(reopened.read(replacement.id).use { it.readBytes() }.contentEquals(byteArrayOf(4, 5)))
            assertTrue(path.delete())
            assertIdentityChanged { reopened.findChild(reopened.rootId(), path.name) }
            assertIdentityChanged { reopened.read(replacement.id).close() }
        }
    }

    fun testOpenedReaderRejectsAtomicReplacementAndObservedSymlink() {
        val path = File(fixture, "contents").apply { writeBytes(byteArrayOf(1)) }
        val replacement = File(fixture, "replacement").apply { writeBytes(byteArrayOf(2)) }
        LocalDocumentTree(fixture.absolutePath, false).useAuto { tree ->
            val entry = checkNotNull(tree.findChild(tree.rootId(), path.name))
            tree.openReader(entry.id).useAuto { reader ->
                Os.rename(replacement.absolutePath, path.absolutePath)
                val output = ByteArray(1)
                assertIdentityChanged { reader.readFully(0, output, 0, output.size) }
                assertEquals(0.toByte(), output.single())
            }
        }
        LocalDocumentTree(fixture.absolutePath, false).useAuto { tree ->
            val entry = checkNotNull(tree.findChild(tree.rootId(), path.name))
            Os.symlink("/", replacement.absolutePath)
            Os.rename(replacement.absolutePath, path.absolutePath)
            assertIdentityChanged { tree.findChild(tree.rootId(), path.name) }
            assertIdentityChanged { tree.read(entry.id).close() }
        }
    }

    fun testCancellationAndCloseInvalidateOpenStreams() {
        LocalDocumentTree(fixture.absolutePath).useAuto { tree ->
            val file = tree.create(tree.rootId(), "file", false)
            FileOutputStream(File(fixture, file.name)).use { it.write(byteArrayOf(1, 2, 3)) }
            val stream = tree.read(file.id)
            try {
                Thread.currentThread().interrupt()
                assertIOException { tree.children(tree.rootId()) }
                assertTrue("Clear the test thread interrupt", Thread.interrupted())
                tree.close()
                assertIOException { stream.read() }
            } finally {
                Thread.interrupted()
                stream.close()
            }
        }
    }

    fun testClosingAReaderWhileSwitchingFilesDoesNotReportAStorageChange() {
        val oldBytes = ByteArray(256 * 1024) { 23 }
        File(fixture, "outgoing").writeBytes(oldBytes)
        File(fixture, "incoming").writeBytes(byteArrayOf(41))
        val reads = Executors.newSingleThreadExecutor()
        try {
            LocalDocumentTree(fixture.absolutePath, false).useAuto { tree ->
                val outgoing = checkNotNull(tree.findChild(tree.rootId(), "outgoing"))
                val incoming = checkNotNull(tree.findChild(tree.rootId(), "incoming"))
                repeat(256) {
                    val reader = tree.openReader(outgoing.id)
                    val started = CountDownLatch(1)
                    val read = reads.submit {
                        val bytes = ByteArray(oldBytes.size)
                        started.countDown()
                        try {
                            repeat(4) {
                                reader.readFully(0, bytes, 0, bytes.size)
                                assertTrue(oldBytes.contentEquals(bytes))
                            }
                        } catch (error: IOException) {
                            // Closing during the read is expected. An identity error is not.
                            if (error is LocalDocumentTree.IdentityChangedException ||
                                error.message != "The local reader is closed.") throw error
                        }
                    }
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    reader.close()
                    tree.openReader(incoming.id).useAuto { next ->
                        val byte = ByteArray(1)
                        next.readFully(0, byte, 0, 1)
                        assertEquals(41.toByte(), byte.single())
                    }
                    read.get(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            reads.shutdownNow()
        }
    }

    private fun assertIOException(message: String = "Expected IOException", block: () -> Unit) {
        try {
            block()
            fail(message)
        } catch (_: IOException) {
            // Expected.
        }
    }

    private fun assertIdentityChanged(block: () -> Unit) {
        try {
            block()
            fail("An anchored tree must reject a replaced entry instead of repinning it")
        } catch (_: LocalDocumentTree.IdentityChangedException) {
        }
    }

    private inline fun <T : AutoCloseable, R> T.useAuto(block: (T) -> R): R {
        try {
            return block(this)
        } finally {
            close()
        }
    }

    private fun deleteFixture(file: File) {
        if (!file.exists() && !isSymlink(file)) return
        if (!isSymlink(file) && file.isDirectory) file.listFiles()?.forEach { deleteFixture(it) }
        file.delete()
    }

    private fun isSymlink(file: File): Boolean = try {
        Os.lstat(file.absolutePath)
        android.system.OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
    } catch (_: Exception) { false }
}
