package me.zhanghai.android.files.cryptomator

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

    private fun assertIOException(message: String = "Expected IOException", block: () -> Unit) {
        try {
            block()
            fail(message)
        } catch (_: IOException) {
            // Expected.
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
