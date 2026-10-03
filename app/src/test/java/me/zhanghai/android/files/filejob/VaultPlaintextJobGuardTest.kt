package me.zhanghai.android.files.filejob

import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.net.URI
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import org.junit.Assert.assertTrue
import org.junit.Test

class VaultPlaintextJobGuardTest {
    @Test
    fun backgroundJobsRejectVaultPlaintextBeforeCreatingDestinations() {
        TestFileSystemProvider.install()
        val vaultFile = CryptomatorFileSystemProvider.restorePath(
            Paths.get(URI.create("file:///tmp/vault")), UUID.randomUUID().toString(), null
        ).resolve("private.png")
        val plainDirectory = Paths.get(URI.create("file:///tmp/plain"))
        val plainArchive = plainDirectory.resolve("private.zip")

        listOf(
            CopyFileJob(listOf(vaultFile), plainDirectory),
            MoveFileJob(listOf(vaultFile), plainDirectory),
            ArchiveFileJob(listOf(vaultFile), plainArchive, 0, 0, null),
            OpenFileJob(vaultFile, MimeType("image/png"), false)
        ).forEach { job ->
            val run = job.javaClass.getDeclaredMethod("run").apply { isAccessible = true }
            try {
                run.invoke(job)
                throw AssertionError("Vault plaintext job must be rejected: ${job.javaClass.simpleName}")
            } catch (e: InvocationTargetException) {
                assertTrue("Expected a vault policy rejection for ${job.javaClass.simpleName}",
                    e.cause is IOException && e.cause?.message?.startsWith("Vault files cannot") == true)
            }
        }
    }
}
