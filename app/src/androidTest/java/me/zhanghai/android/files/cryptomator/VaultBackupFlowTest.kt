package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.os.Environment
import android.test.InstrumentationTestCase
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.solidexplorer.SolidExplorerWritesDisabledException
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultSession

class VaultBackupFlowTest : InstrumentationTestCase() {
    private lateinit var fixture: File
    private lateinit var history: File
    private lateinit var restored: File
    private lateinit var sessions: CryptomatorSessions

    override fun setUp() {
        super.setUp()
        val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        fixture = File(documents, "vault-backup-test-${UUID.randomUUID()}").canonicalFile
        assertTrue(fixture.mkdir())
        history = childDirectory("history")
        restored = childDirectory("restored")
        sessions = CryptomatorSessions.get(instrumentation.targetContext.applicationContext as Application)
    }

    override fun tearDown() {
        try {
            if (this::fixture.isInitialized) removeFixture(fixture)
        } finally {
            super.tearDown()
        }
    }

    fun testSolidGenerationsRestoreAfterSourceMovesAndRejectCorruptedCiphertext() {
        val original = childDirectory("sample.sec")
        val password = "backup-test-user-password".toCharArray()
        val plaintext = ByteArray(40_000) { (it % 223).toByte() }
        val permission = SolidExplorerWriteSettings(File(fixture, "write-permission")).apply { setAllowed(true) }
        try {
            SolidExplorerFolder.create(LocalDocumentTree(original.path), password, permission).use { folder ->
                folder.createDirectory(null, "empty-directory")
                folder.writeNew(null, "private.txt", object : RemoteStore.Reader {
                    override fun size() = plaintext.size.toLong()
                    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
                        plaintext.copyInto(destination, offset, position.toInt(), position.toInt() + length)
                    }
                    override fun close() = Unit
                })
            }

            val source = Paths.get(original.path)
            val historyPath = Paths.get(history.path)
            val first = VaultBackupOperations.backup(source, true, historyPath, sessions)
            val second = VaultBackupOperations.backup(source, true, historyPath, sessions)
            assertTrue(first != second)
            val generations = VaultBackupOperations.generations(historyPath)
            assertEquals(setOf(first, second), generations.map { it.directory }.toSet())
            val generation = generations.single { it.directory == first }
            val backupRoot = File(first.toString(), original.name)
            assertFalse(File(backupRoot, "private.txt").exists())
            assertFalse(File(backupRoot, "empty-directory").exists())
            assertTrue(original.renameTo(File(fixture, "original-unavailable")))

            val restoredFolder = Paths.get(restored.path)
            permission.setAllowed(false)
            try {
                VaultBackupOperations.restore(generation, restoredFolder, "blocked", sessions, permission)
                fail("A Solid Explorer restore must require write permission")
            } catch (_: SolidExplorerWritesDisabledException) {
                assertTrue(restored.list().orEmpty().isEmpty())
            }
            permission.setAllowed(true)
            val destination = VaultBackupOperations.restore(generation, restoredFolder, "recovered", sessions, permission)
            assertEquals("recovered.sec", destination.fileName.toString())
            SolidExplorerFolder.unlock(LocalDocumentTree(destination.toString(), false), password).use { opened ->
                val files = opened.list(null)
                assertTrue(files.single { it.name == "empty-directory" }.isDirectory)
                assertTrue(plaintext.contentEquals(opened.readFile(files.single { it.name == "private.txt" }, plaintext.size)))
            }
            try {
                VaultBackupOperations.restore(generation, restoredFolder, "recovered", sessions, permission)
                fail("Restore must never replace an existing folder")
            } catch (_: VaultBackupOperations.TargetExists) {
                assertTrue(File(destination.toString()).isDirectory)
            }

            val payload = checkNotNull(backupRoot.listFiles()).single { it.isFile && it.length() > plaintext.size }
            RandomAccessFile(payload, "rw").use { file ->
                val offset = file.length() - 1
                file.seek(offset)
                val byte = file.readUnsignedByte()
                file.seek(offset)
                file.write(byte xor 1)
            }
            try {
                VaultBackupOperations.restore(generation, restoredFolder, "corrupt", sessions, permission)
                fail("A modified generation must fail its saved digest check")
            } catch (_: VaultBackupOperations.ChangedBackup) {
                assertEquals(listOf("recovered.sec"), restored.list()?.toList())
            }
        } finally {
            password.fill('\u0000')
            plaintext.fill(0)
        }
    }

    fun testCryptomatorBackupRestoresAnUnlockableVault() {
        val password = "backup-test-user-password".toCharArray()
        try {
            val tree = LocalDocumentTree(fixture.path)
            VaultTreeTransaction.create(tree, "sample-vault", password, VaultTreeTransaction.Control(),
                { id -> tree.scope(id, true) })
            val source = Paths.get(File(fixture, "sample-vault").path)
            LocalStore(LocalDocumentTree(source.toString())).use { store ->
                VaultSession.unlock(store, password).use { vault ->
                    vault.writeNew("", "notes.txt", byteArrayOf(1, 2, 3))
                }
            }
            val historyPath = Paths.get(history.path)
            VaultBackupOperations.backup(source, false, historyPath, sessions)
            val generation = VaultBackupOperations.generations(historyPath).single()
            val destination = VaultBackupOperations.restore(generation, Paths.get(restored.path), "vault-restored", sessions)
            LocalStore(LocalDocumentTree(destination.toString(), false)).use { store ->
                VaultSession.unlock(store, password).use { vault ->
                    vault.openStream(vault.list("").single { it.name == "notes.txt" }).use { stream ->
                        val bytes = ByteArray(3)
                        assertEquals(3, stream.read(0, bytes, 0, bytes.size))
                        assertTrue(bytes.contentEquals(byteArrayOf(1, 2, 3)))
                    }
                }
            }
        } finally {
            password.fill('\u0000')
        }
    }

    private fun childDirectory(name: String): File = File(fixture, name).also { assertTrue(it.mkdir()) }

    private fun removeFixture(file: File) {
        if (file.isDirectory && file.canonicalFile == file.absoluteFile) {
            checkNotNull(file.listFiles()).forEach(::removeFixture)
        }
        assertTrue(file.delete())
    }
}
