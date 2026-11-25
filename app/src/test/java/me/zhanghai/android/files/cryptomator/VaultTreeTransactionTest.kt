package me.zhanghai.android.files.cryptomator

import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class VaultTreeTransactionTest {

    @Test
    fun verifiedCopyKeepsTheSourceAndPublishesANewVault() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source.sec", true)
        val sourceTree = backing.view(source.id)
        val empty = sourceTree.create(source.id, "empty", true)
        val file = sourceTree.create(source.id, "note.txt", false)
        val contents = "source remains available".toByteArray()
        sourceTree.write(file.id, contents)
        val password = "test-password".toCharArray()
        try {
            val result = VaultTreeTransaction.copyVerified(
                backing.view("parent"), sourceTree, "migrated",
                password, VaultTreeTransaction.Control()
            ) { backing.view(it) }
            assertEquals(VaultTreeTransaction.VerifiedCopy(1, 1), result)
            val roots = backing.view("parent").children("parent")
            assertEquals(setOf("source.sec", "migrated"), roots.map { it.name }.toSet())
            assertEquals(source.id, roots.single { it.name == "source.sec" }.id)
            assertTrue(backing.view(source.id).children(source.id).any { it.id == empty.id })
            assertArrayEquals(contents, backing.bytes(file.id))
            val published = roots.single { it.name == "migrated" }
            LocalStore(backing.view(published.id)).use { store ->
                VaultSession.unlock(store, password).use { vault ->
                    val entries = vault.list("")
                    assertTrue(entries.any { it.directory && it.name == "empty" })
                    val migratedFile = entries.single { !it.directory && it.name == "note.txt" }
                    vault.read(migratedFile).use { assertArrayEquals(contents, it.bytes) }
                }
            }
        } finally {
            password.fill('\u0000')
        }
    }

    @Test
    fun verifiedCopyRejectsASameLengthSourceChangeBeforePublication() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source.sec", true)
        val sourceTree = backing.view(source.id)
        val file = sourceTree.create(source.id, "note.txt", false)
        sourceTree.write(file.id, byteArrayOf(1, 2))
        val edited = byteArrayOf(3, 4)
        val control = VaultTreeTransaction.Control { stage ->
            if (stage == 2) backing.replaceBytes(file.id, edited.copyOf())
        }
        try {
            VaultTreeTransaction.copyVerified(
                backing.view("parent"), sourceTree, "migrated",
                "test-password".toCharArray(), control
            ) { backing.view(it) }
            throw AssertionError("An edited source must prevent publication")
        } catch (expected: VaultTreeTransaction.StageFailure) {
            assertTrue(expected.cause?.message.orEmpty().contains("changed during migration"))
        }
        assertFalse(backing.view("parent").children("parent").any { it.name == "migrated" })
        assertArrayEquals(edited, backing.bytes(file.id))
    }

    @Test
    fun convertsNestedUnicodeAndLargeFilesAndKeepsPlaintextBackup() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "資料", true)
        val sourceTree = backing.view(source.id)
        sourceTree.create(source.id, "empty", true)
        val nested = sourceTree.create(source.id, "nested", true)
        val unicodeName = "cafe\u0301.txt"
        val smallBytes = "Unicode content".toByteArray()
        sourceTree.write(sourceTree.create(nested.id, unicodeName, false).id, smallBytes)
        val largeBytes = ByteArray(17 * 1024 * 1024) { ((it * 31) xor (it ushr 7)).toByte() }
        sourceTree.write(sourceTree.create(source.id, "large.bin", false).id, largeBytes)

        val password = "long-enough-test-passphrase".toCharArray()
        val result = VaultTreeTransaction.encrypt(
            backing.view("parent"),
            backing.view(source.id),
            source,
            password,
            VaultTreeTransaction.Control(),
        ) { id -> backing.view(id) }

        assertEquals("資料", result.targetName)
        assertNotNull(result.plaintextBackupName)
        val siblings = backing.view("parent").children("parent")
        assertTrue(siblings.any { it.name == result.plaintextBackupName && it.directory })
        val published = siblings.single { it.name == "資料" }
        val store = LocalStore(backing.view(published.id))
        val session = VaultSession.unlock(store, password)
        try {
            val root = session.list("")
            assertTrue(root.any { it.directory && it.name == "empty" })
            assertTrue(root.any { it.directory && it.name == "nested" })
            val largeNode = root.single { !it.directory && it.name == "large.bin" }
            val stream = session.openStream(largeNode)
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            try {
                assertEquals(largeBytes.size.toLong(), stream.size())
                var position = 0L
                while (position < stream.size()) {
                    val length = minOf(buffer.size.toLong(), stream.size() - position).toInt()
                    val count = stream.read(position, buffer, 0, length)
                    assertEquals(length, count)
                    digest.update(buffer, 0, count)
                    buffer.fill(0, 0, count)
                    position += count
                }
            } finally {
                buffer.fill(0)
                stream.close()
            }
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(largeBytes), digest.digest())

            val nestedNode = root.single { it.directory && it.name == "nested" }
            val normalizedUnicode = session.list(nestedNode.directoryId).single()
            assertEquals("café.txt", normalizedUnicode.name)
            session.read(normalizedUnicode).use { assertArrayEquals(smallBytes, it.bytes) }
        } finally {
            store.close()
            session.close()
        }

        val backup = siblings.single { it.name == result.plaintextBackupName }
        val backupTree = backing.view(backup.id)
        val backupLarge = backing.bytes(backupTree.children(backup.id).single { it.name == "large.bin" }.id)
        assertArrayEquals(largeBytes, backupLarge)
        backupLarge.fill(0)
        password.fill('\u0000')
        largeBytes.fill(0)
        smallBytes.fill(0)
    }

    @Test
    fun rejectsNfcCollisionsBeforeCreatingAnyStage() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "café", false).id, byteArrayOf(1))
        sourceTree.write(sourceTree.create(source.id, "cafe\u0301", false).id, byteArrayOf(2))
        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected NFC collision to be rejected")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("NFC"))
        }
        assertEquals(listOf("source"), backing.view("parent").children("parent").map { it.name })
    }

    @Test
    fun rejectsAnIncompleteNestedVaultMarker() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "masterkey.cryptomator", false).id, byteArrayOf(1))
        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected the incomplete vault marker to be rejected")
        } catch (expected: IOException) {
            assertTrue(expected.message.orEmpty().contains("another Cryptomator vault"))
        }
        assertEquals(listOf("source"), backing.view("parent").children("parent").map { it.name })
    }

    @Test
    fun restoresSourceWhenVaultPublicationFails() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        val original = "keep me".toByteArray()
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, original)
        backing.failRenameTo = "source"

        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected staged vault publication to fail")
        } catch (expected: VaultTreeTransaction.StageFailure) {
            assertTrue(expected.stageName.startsWith(".cryptomator-stage-"))
        }

        val siblings = backing.view("parent").children("parent")
        val restored = siblings.single { it.name == "source" }
        val restoredTree = backing.view(restored.id)
        val restoredBytes = backing.bytes(restoredTree.children(restored.id).single().id)
        assertArrayEquals(original, restoredBytes)
        assertFalse(siblings.any { it.name.contains("plaintext-backup") })
        assertTrue(siblings.any { it.name.startsWith(".cryptomator-stage-") })
        original.fill(0)
        restoredBytes.fill(0)
    }

    @Test
    fun restoresSourceWhenProviderAutoSuffixesRename() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        val original = "recoverable".toByteArray()
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, original)
        backing.suffixRenameFor = "plaintext-backup"

        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected the incorrect provider rename response to fail closed")
        } catch (expected: VaultTreeTransaction.StageFailure) {
            assertTrue(expected.stageName.startsWith(".cryptomator-stage-"))
        }

        val siblings = backing.view("parent").children("parent")
        val restored = siblings.single { it.name == "source" }
        val restoredBytes = backing.bytes(backing.view(restored.id).children(restored.id).single().id)
        assertArrayEquals(original, restoredBytes)
        assertFalse(siblings.any { it.name.contains("plaintext-backup") })
        restoredBytes.fill(0)
        original.fill(0)
    }

    @Test
    fun recoveryErrorUsesProvidersActualAutoSuffixedName() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, byteArrayOf(4, 2))
        backing.suffixRenameFor = "plaintext-backup"
        backing.failRenameTo = "source" // Refuse the rollback so the exact recovery name is surfaced.

        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected a recovery-required result")
        } catch (expected: VaultTreeTransaction.StageFailure) {
            val recovery = generateSequence<Throwable>(expected) { it.cause }
                .filterIsInstance<VaultTreeTransaction.RecoveryRequired>()
                .single()
            assertTrue(recovery.backupName.endsWith(" (1)"))
            val siblings = backing.view("parent").children("parent")
            assertTrue(siblings.any { it.name == recovery.backupName })
            assertFalse(siblings.any { it.name == "source" })
        }
    }

    @Test
    fun reportsRecoveryNameWhenProviderMovesSourceThenThrows() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        val original = "recovery copy".toByteArray()
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, original)
        backing.throwAfterRenameTo = "plaintext-backup"

        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected an uncertain provider rename to be reported")
        } catch (expected: VaultTreeTransaction.StageFailure) {
            val recovery = generateSequence<Throwable>(expected) { it.cause }
                .filterIsInstance<VaultTreeTransaction.RecoveryRequired>()
                .single()
            assertEquals("source", recovery.targetName)
            val siblings = backing.view("parent").children("parent")
            assertFalse(siblings.any { it.name == "source" })
            val retained = siblings.single { it.name == recovery.backupName }
            val retainedBytes = backing.bytes(backing.view(retained.id).children(retained.id).single().id)
            assertArrayEquals(original, retainedBytes)
            retainedBytes.fill(0)
        }
        original.fill(0)
    }

    @Test
    fun sourceChangeDuringConversionPreventsPublication() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        val file = sourceTree.create(source.id, "note.txt", false)
        sourceTree.write(file.id, "before".toByteArray())
        backing.onReaderOpen = { id, count ->
            if (id == file.id && count == 3) backing.replaceBytes(id, "changed".toByteArray())
        }

        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                VaultTreeTransaction.Control(),
            ) { id -> backing.view(id) }
            throw AssertionError("Expected source manifest revalidation to fail")
        } catch (expected: VaultTreeTransaction.StageFailure) {
            assertTrue(expected.stageName.startsWith(".cryptomator-stage-"))
        }

        val siblings = backing.view("parent").children("parent")
        assertTrue(siblings.any { it.id == source.id && it.name == "source" })
        assertFalse(siblings.any { it.name.contains("plaintext-backup") })
        assertTrue(siblings.any { it.name.startsWith(".cryptomator-stage-") })
        val changed = backing.bytes(backing.view(source.id).children(source.id).single().id)
        assertArrayEquals("changed".toByteArray(), changed)
        changed.fill(0)
    }

    @Test
    fun cancellationAfterPreflightLeavesSourceUntouched() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, byteArrayOf(9, 8, 7))
        lateinit var control: VaultTreeTransaction.Control
        control = VaultTreeTransaction.Control { stage -> if (stage == 1) control.cancel() }
        try {
            VaultTreeTransaction.encrypt(
                backing.view("parent"),
                backing.view(source.id),
                source,
                "test-password".toCharArray(),
                control,
            ) { id -> backing.view(id) }
            throw AssertionError("Expected cancelled transaction")
        } catch (_: IOException) {
            // Closing either SAF scope interrupts the transaction before any source rename.
        }
        assertEquals(listOf("source"), backing.view("parent").children("parent").map { it.name })
        val unchanged = backing.bytes(backing.view(source.id).children(source.id).single().id)
        assertArrayEquals(byteArrayOf(9, 8, 7), unchanged)
        unchanged.fill(0)
    }

    @Test
    fun cancellationDuringBackupHashClosesReaderBeforeWipingPasswordAndRestoresSource() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, "keep me".toByteArray())
        backing.blockReaderOpenCount = 4 // Preflight, encrypt, recheck, then rehash moved backup.
        val password = "test-password".toCharArray()
        val passwordWiped = AtomicBoolean()
        val control = VaultTreeTransaction.Control()
        val passwordCleanup = AutoCloseable {
            backing.closeOrder.add("password")
            password.fill('\u0000')
            passwordWiped.set(true)
        }
        control.track(passwordCleanup, 2)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit {
                VaultTreeTransaction.encrypt(
                    backing.view("parent"),
                    backing.view(source.id),
                    source,
                    password,
                    control,
                    scopedTree = { id -> backing.view(id) },
                    backupSourceTree = { id, _ -> backing.view(id) },
                )
            }
            assertTrue(backing.blockedReaderEntered.await(10, TimeUnit.SECONDS))
            assertTrue(control.cancel())
            assertTrue(passwordWiped.get())
            assertTrue(backing.closeOrder.indexOf("reader-4") < backing.closeOrder.indexOf("password"))
            try {
                future.get(10, TimeUnit.SECONDS)
                throw AssertionError("Expected cancellation to abort the conversion")
            } catch (expected: ExecutionException) {
                assertTrue(generateSequence<Throwable>(expected) { it.cause }
                    .any { it is VaultTreeTransaction.StageFailure })
            }
            val siblings = backing.view("parent").children("parent")
            assertTrue(siblings.any { it.name == "source" })
            assertFalse(siblings.any { it.name.contains("plaintext-backup") })
            assertTrue(siblings.any { it.name.startsWith(".cryptomator-stage-") })
            val restored = siblings.single { it.name == "source" }
            assertTrue(backing.view(restored.id).children(restored.id).any { it.name == "note.txt" })
        } finally {
            control.release(passwordCleanup)
            passwordCleanup.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationDuringFinalRenameSkipsPublishedVaultAuthentication() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, "keep me".toByteArray())
        val renameEntered = CountDownLatch(1)
        val finishRename = CountDownLatch(1)
        backing.onRename = { _, newName ->
            if (newName == "source") {
                renameEntered.countDown()
                check(finishRename.await(10, TimeUnit.SECONDS))
            }
        }
        val password = "test-password".toCharArray()
        val control = VaultTreeTransaction.Control()
        val passwordWiped = AtomicBoolean()
        val passwordCleanup = AutoCloseable {
            password.fill('\u0000')
            passwordWiped.set(true)
        }
        control.track(passwordCleanup, 2)
        val executor = Executors.newSingleThreadExecutor()
        var publishedTreeOpened = false
        val scopedTreeOpenCounts = HashMap<String, Int>()
        try {
            val future = executor.submit {
                VaultTreeTransaction.encrypt(
                    backing.view("parent"),
                    backing.view(source.id),
                    source,
                    password,
                    control,
                    scopedTree = { id ->
                        val count = scopedTreeOpenCounts[id] ?: 0
                        scopedTreeOpenCounts[id] = count + 1
                        if (count > 0) publishedTreeOpened = true
                        backing.view(id)
                    },
                    backupSourceTree = { id, _ -> backing.view(id) },
                )
            }
            assertTrue(renameEntered.await(10, TimeUnit.SECONDS))
            assertTrue(control.cancel())
            assertTrue(passwordWiped.get())
            finishRename.countDown()
            try {
                future.get(10, TimeUnit.SECONDS)
                throw AssertionError("Expected post-publication cancellation to require recovery review")
            } catch (expected: ExecutionException) {
                assertTrue(generateSequence<Throwable>(expected) { it.cause }
                    .any { it is VaultTreeTransaction.RecoveryRequired })
            }
            assertFalse(publishedTreeOpened)
            val siblings = backing.view("parent").children("parent")
            assertTrue(siblings.any { it.name == "source" })
            assertTrue(siblings.any { it.name.contains("plaintext-backup") })
        } finally {
            finishRename.countDown()
            control.release(passwordCleanup)
            passwordCleanup.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancellationDuringPublishedVaultListClosesTrackedStoreBeforePassword() {
        val backing = MemoryDocuments()
        val source = backing.create("parent", "source", true)
        val sourceTree = backing.view(source.id)
        sourceTree.write(sourceTree.create(source.id, "note.txt", false).id, "keep me".toByteArray())
        backing.blockChildrenOnRenameTo = "source"
        val password = "test-password".toCharArray()
        val control = VaultTreeTransaction.Control()
        val passwordCleanup = AutoCloseable {
            backing.closeOrder.add("password")
            password.fill('\u0000')
        }
        control.track(passwordCleanup, 2)
        val executor = Executors.newSingleThreadExecutor()
        var verificationOpened = false
        val scopedTreeOpenCounts = HashMap<String, Int>()
        try {
            val future = executor.submit {
                VaultTreeTransaction.encrypt(
                    backing.view("parent"),
                    backing.view(source.id),
                    source,
                    password,
                    control,
                    scopedTree = { id ->
                        val count = scopedTreeOpenCounts[id] ?: 0
                        scopedTreeOpenCounts[id] = count + 1
                        if (count > 0) {
                            verificationOpened = true
                            backing.nextViewCloseLabel = "verify-tree"
                        }
                        backing.view(id)
                    },
                    backupSourceTree = { id, _ -> backing.view(id) },
                )
            }
            assertTrue(backing.blockedChildrenEntered.await(10, TimeUnit.SECONDS))
            assertTrue(verificationOpened)
            assertTrue(control.cancel())
            assertTrue(backing.closeOrder.contains("verify-tree"))
            assertTrue(backing.closeOrder.contains("password"))
            val storeCloseIndex = backing.closeOrder.indexOf("verify-tree")
            val passwordWipeIndex = backing.closeOrder.indexOf("password")
            assertTrue(storeCloseIndex >= 0 && storeCloseIndex < passwordWipeIndex)
            try {
                future.get(10, TimeUnit.SECONDS)
                throw AssertionError("Expected cancellation during post-publication verification")
            } catch (expected: ExecutionException) {
                assertTrue(generateSequence<Throwable>(expected) { it.cause }
                    .any { it is VaultTreeTransaction.RecoveryRequired })
            }
            val siblings = backing.view("parent").children("parent")
            assertTrue(siblings.any { it.name == "source" })
            assertTrue(siblings.any { it.name.contains("plaintext-backup") })
        } finally {
            control.release(passwordCleanup)
            passwordCleanup.close()
            executor.shutdownNow()
        }
    }

    private class MemoryDocuments {
        private data class Item(
            var id: String,
            var parent: String?,
            var name: String,
            val directory: Boolean,
            var data: ByteArray? = null,
        )

        private val items = LinkedHashMap<String, Item>()
        private val readerOpenCounts = HashMap<String, Int>()
        val closeOrder = CopyOnWriteArrayList<String>()
        private var nextId = 0
        var failRenameTo: String? = null
        var suffixRenameFor: String? = null
        var throwAfterRenameTo: String? = null
        var blockReaderOpenCount: Int? = null
        var blockChildrenOnRenameTo: String? = null
        @Volatile var blockChildrenRootId: String? = null
        var nextViewCloseLabel: String? = null
        var onReaderOpen: ((String, Int) -> Unit)? = null
        var onRename: ((String, String) -> Unit)? = null
        val blockedReaderEntered = CountDownLatch(1)
        val blockedChildrenEntered = CountDownLatch(1)
        private val unblockBlockedReader = CountDownLatch(1)
        private val unblockBlockedChildren = CountDownLatch(1)

        init {
            items["parent"] = Item("parent", null, "parent", true)
        }

        fun view(rootId: String): LocalStore.DocumentTree = MemoryView(rootId, nextViewCloseLabel.also {
            nextViewCloseLabel = null
        })

        fun create(parentId: String, name: String, directory: Boolean): LocalStore.Document =
            createItem(parentId, name, directory)

        fun bytes(id: String): ByteArray = items[id]?.data?.clone() ?: throw IOException("No file data")

        fun replaceBytes(id: String, bytes: ByteArray) {
            val item = items[id] ?: throw IOException("Missing file")
            item.data?.fill(0)
            item.data = bytes.clone()
            bytes.fill(0)
        }

        private fun createItem(parentId: String, name: String, directory: Boolean): LocalStore.Document {
            val parent = items[parentId] ?: throw IOException("Missing parent")
            if (!parent.directory || items.values.any { it.parent == parentId && it.name == name }) throw IOException("Collision")
            val id = "doc-" + (++nextId)
            items[id] = Item(id, parentId, name, directory, if (directory) null else byteArrayOf())
            return LocalStore.Document(id, name, directory)
        }

        private inner class MemoryView(private val root: String, private val closeLabel: String?) : LocalStore.DocumentTree {
            private var closed = false
            private val readers = CopyOnWriteArrayList<RemoteStore.Reader>()
            override fun rootId(): String = root

            override fun children(id: String): List<LocalStore.Document> {
                ensureOpen()
                if (root == blockChildrenRootId && id != root) {
                    blockedChildrenEntered.countDown()
                    if (!unblockBlockedChildren.await(10, TimeUnit.SECONDS)) {
                        throw IOException("Timed out waiting for cancellation of a blocked listing.")
                    }
                    ensureOpen()
                }
                val parent = items[id] ?: throw IOException("Missing folder")
                if (!parent.directory) throw IOException("Not a folder")
                return items.values.filter { it.parent == id }.sortedBy { it.name }
                    .map { LocalStore.Document(it.id, it.name, it.directory) }
            }

            override fun read(id: String): ByteArrayInputStream {
                ensureOpen()
                return ByteArrayInputStream(bytes(id))
            }

            override fun openReader(id: String): RemoteStore.Reader {
                ensureOpen()
                val count = (readerOpenCounts[id] ?: 0) + 1
                readerOpenCounts[id] = count
                onReaderOpen?.invoke(id, count)
                val data = bytes(id)
                val reader = object : RemoteStore.Reader {
                    private val readerClosed = AtomicBoolean()
                    override fun size(): Long = data.size.toLong()
                    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
                        if (blockReaderOpenCount == count) {
                            blockedReaderEntered.countDown()
                            while (!unblockBlockedReader.await(25, TimeUnit.MILLISECONDS)) {
                                if (readerClosed.get()) throw IOException("Reader closed")
                            }
                        }
                        if (readerClosed.get()) throw IOException("Reader closed")
                        RemoteStore.checkRange(data.size.toLong(), position, destination, offset, length)
                        System.arraycopy(data, position.toInt(), destination, offset, length)
                    }
                    override fun close() {
                        if (readerClosed.compareAndSet(false, true)) {
                            closeOrder.add("reader-$count")
                            if (blockReaderOpenCount == count) unblockBlockedReader.countDown()
                            data.fill(0)
                        }
                    }
                }
                readers.add(reader)
                return reader
            }

            override fun write(id: String, ciphertext: ByteArray) {
                ensureOpen()
                val item = items[id] ?: throw IOException("Missing file")
                if (item.directory) throw IOException("Folder cannot be written")
                item.data?.fill(0)
                item.data = ciphertext.clone()
            }

            override fun write(id: String, ciphertext: ReadableByteChannel, size: Long) {
                ensureOpen()
                if (size > Int.MAX_VALUE) throw IOException("Test provider limit")
                val output = ByteArrayOutputStream(size.toInt())
                val buffer = ByteBuffer.allocate(8192)
                var total = 0L
                while (true) {
                    buffer.clear()
                    val count = ciphertext.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count
                    if (total > size) throw IOException("Too many bytes")
                    output.write(buffer.array(), 0, count)
                    buffer.array().fill(0)
                }
                if (total != size) throw IOException("Short stream")
                val bytes = output.toByteArray()
                write(id, bytes)
                bytes.fill(0)
                output.toByteArray().fill(0)
            }

            override fun create(parentId: String, name: String, directory: Boolean): LocalStore.Document {
                ensureOpen()
                return createItem(parentId, name, directory)
            }

            override fun rename(id: String, newName: String): LocalStore.Document {
                ensureOpen()
                if (failRenameTo == newName) {
                    failRenameTo = null
                    throw IOException("Injected publish failure")
                }
                val item = items[id] ?: throw IOException("Missing document")
                val actualName = if (suffixRenameFor != null && newName.contains(suffixRenameFor!!)) {
                    suffixRenameFor = null
                    "$newName (1)"
                } else newName
                if (items.values.any { it.parent == item.parent && it.name == actualName }) throw IOException("Collision")
                onRename?.invoke(id, newName)
                item.name = actualName
                if (newName == blockChildrenOnRenameTo) blockChildrenRootId = item.id
                if (throwAfterRenameTo != null && newName.contains(throwAfterRenameTo!!)) {
                    throwAfterRenameTo = null
                    throw IOException("Injected post-rename failure")
                }
                return LocalStore.Document(item.id, item.name, item.directory)
            }

            override fun delete(id: String) {
                ensureOpen()
                items.remove(id) ?: throw IOException("Missing document")
            }

            override fun close() {
                closed = true
                closeOrder.add(closeLabel ?: "tree-$root")
                if (root == blockChildrenRootId) unblockBlockedChildren.countDown()
                readers.forEach { it.close() }
            }

            private fun ensureOpen() {
                if (closed) throw IOException("Tree closed")
            }
        }
    }
}
