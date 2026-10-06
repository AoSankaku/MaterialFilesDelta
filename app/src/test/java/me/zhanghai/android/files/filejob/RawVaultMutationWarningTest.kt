package me.zhanghai.android.files.filejob

import android.app.Application
import android.os.Looper
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.cryptomator.RawVaultWarningRegistry
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class RawVaultMutationWarningTest {
    @Before
    fun initializeApplication() {
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    private val provider = mock(FileSystemProvider::class.java)
    private val fileSystem = mock(FileSystem::class.java).also {
        `when`(it.provider()).thenReturn(provider)
    }
    private val vaultRoot = path()
    private val vaultMarker = path()
    private val masterkeyMarker = path()
    private val ciphertextFile = path()

    init {
        `when`(vaultRoot.toRealPath()).thenReturn(vaultRoot)
        `when`(vaultRoot.resolve("vault.cryptomator")).thenReturn(vaultMarker)
        `when`(vaultRoot.resolve("masterkey.cryptomator")).thenReturn(masterkeyMarker)
        `when`(ciphertextFile.toRealPath()).thenReturn(ciphertextFile)
        `when`(ciphertextFile.parent).thenReturn(vaultRoot)
        attributes(vaultRoot, directory = true)
        attributes(vaultMarker, regular = true)
        missing(ciphertextFile)
    }

    @Test
    fun canceledMoveWarningStopsBeforeTheMutation() {
        var mutationStarted = false
        var warningShown = false

        val completed = runWithRawVaultMutationWarning(
            listOf(ciphertextFile, vaultRoot),
            confirm = { warningShown = true; false },
            mutation = { mutationStarted = true }
        )

        assertTrue(warningShown)
        assertFalse(completed)
        assertFalse(mutationStarted)
    }

    @Test
    fun canceledWriteWarningStopsBeforeTheMutationAndPlainPathsNeedNoWarning() {
        var mutationStarted = false
        var warningShown = false
        val plainPath = path()
        val plainVaultMarker = path()
        val plainMasterkeyMarker = path()
        `when`(plainPath.toRealPath()).thenReturn(plainPath)
        `when`(plainPath.resolve("vault.cryptomator")).thenReturn(plainVaultMarker)
        `when`(plainPath.resolve("masterkey.cryptomator")).thenReturn(plainMasterkeyMarker)
        attributes(plainPath, directory = true)
        missing(plainVaultMarker)
        missing(plainMasterkeyMarker)

        val completed = runWithRawVaultMutationWarning(
            listOf(ciphertextFile),
            confirm = { warningShown = true; false },
            mutation = { mutationStarted = true }
        )
        assertTrue(warningShown)
        warningShown = false
        val plainCompleted = runWithRawVaultMutationWarning(
            listOf(plainPath),
            confirm = { warningShown = true; false },
            mutation = { mutationStarted = true }
        )

        assertFalse(completed)
        assertTrue(plainCompleted)
        assertFalse(warningShown)
        assertTrue(mutationStarted)
    }

    @Test
    fun confirmedWriteWarningRunsMutation() {
        var mutationStarted = false
        var warningShown = false

        val completed = runWithRawVaultMutationWarning(
            listOf(ciphertextFile),
            confirm = { warningShown = true; true },
            mutation = { mutationStarted = true }
        )

        assertTrue(warningShown)
        assertTrue(completed)
        assertTrue(mutationStarted)
    }

    @Test
    fun canceledMoveJobStopsBeforeMovingVaultSource() {
        var warningShown = false
        val job = MoveFileJob(listOf(ciphertextFile), path()) {
            warningShown = true
            false
        }

        runJob(job)

        assertTrue(warningShown)
        assertTrue(noFileMutationProviderCalls())
    }

    @Test
    fun canceledBatchRenameWarningStopsBeforeAnyMutation() {
        val target = path()
        val temporary = path()
        `when`(ciphertextFile.resolveSibling(anyString())).thenReturn(temporary)
        `when`(ciphertextFile.resolveSibling("renamed")).thenReturn(target)
        var warningShown = false
        val job = BatchRenameFileJob(listOf(ciphertextFile), listOf("renamed")) {
            warningShown = true
            false
        }

        runJob(job)

        assertTrue(warningShown)
        assertTrue(noFileMutationProviderCalls())
    }

    @Test
    fun canceledWriteJobNotifiesFalseAndDoesNotWrite() {
        var warningShown = false
        val results = mutableListOf<Boolean>()
        val job = WriteFileJob(ciphertextFile, byteArrayOf(1, 2, 3), { results += it }) {
            warningShown = true
            false
        }

        runJob(job)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(warningShown)
        assertEquals(listOf(false), results)
        assertTrue(noFileMutationProviderCalls())
    }

    @Test
    fun activeScopeKeepsWarningAfterVaultMarkersAreRemovedAndUnregistersOnExit() {
        missing(vaultMarker)
        missing(masterkeyMarker)
        val scope = checkNotNull(RawVaultBrowseScope.create(vaultRoot))
        RawVaultWarningRegistry.register(scope)

        assertTrue(vaultRoot.isRawVaultCiphertextPath)

        RawVaultWarningRegistry.unregister(scope)
        assertFalse(vaultRoot.isRawVaultCiphertextPath)
    }

    @Test
    fun symlinkEntryInsideVaultWarnsEvenWhenItsTargetIsOutside() {
        val linkEntry = path()
        val outsideTarget = path()
        `when`(linkEntry.toRealPath()).thenReturn(outsideTarget)
        `when`(linkEntry.parent).thenReturn(vaultRoot)
        missing(outsideTarget)

        assertTrue(linkEntry.isRawVaultCiphertextPath)
    }

    private fun runJob(job: FileJob) {
        job.javaClass.getDeclaredMethod("run").apply { isAccessible = true }.invoke(job)
    }

    private fun noFileMutationProviderCalls(): Boolean = mockingDetails(provider).invocations.none {
        it.method.name in setOf("delete", "move", "newByteChannel", "newDirectoryStream")
    }

    private fun path(): Path = mock(Path::class.java).also {
        `when`(it.fileSystem).thenReturn(fileSystem)
    }

    private fun attributes(path: Path, directory: Boolean = false, regular: Boolean = false) {
        val attrs = mock(BasicFileAttributes::class.java)
        `when`(attrs.isDirectory).thenReturn(directory)
        `when`(attrs.isRegularFile).thenReturn(regular)
        doReturn(attrs).`when`(provider).readAttributes(
            path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
    }

    private fun missing(path: Path) {
        doThrow(NoSuchFileException("missing")).`when`(provider).readAttributes(
            path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
    }
}
