/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.os.NetworkOnMainThreadException
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.MutableLiveData
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.extraPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class FileListPickPathValidationTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
        shadowOf(application).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
            android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
    }

    @Test
    fun writableRemoteFolderPickValidatesOffMainThreadAndReturnsResult() {
        val remote = RemoteFixture()
        val selected = remote.newPath("/nextcloud/Documents", remote.newPath("/nextcloud", null))
        val mainThreadMetadataAccess = AtomicBoolean()
        val metadataAccessed = AtomicBoolean()
        remote.stubReadAttributes { path ->
            if (Looper.myLooper() == Looper.getMainLooper()) {
                mainThreadMetadataAccess.set(true)
                throw NetworkOnMainThreadException()
            }
            metadataAccessed.set(true)
            attributes(isDirectory = !path.toString().contains(".cryptomator"))
        }

        withPicker { activity, fragment ->
            invokePickPaths(fragment, linkedSetOf(selected))
            awaitMain { activity.isFinishing }

            val shadow = shadowOf(activity)
            assertTrue(mainThreadMetadataAccess.get().not())
            assertTrue(metadataAccessed.get())
            assertEquals(android.app.Activity.RESULT_OK, shadow.resultCode)
            assertEquals(selected.fileProviderUri, shadow.resultIntent!!.data)
        }
    }

    @Test
    fun rawVaultPickWaitsForExplicitConfirmation() {
        val remote = RemoteFixture()
        val parent = remote.newPath("/nextcloud", null)
        val vaultRoot = remote.newPath("/nextcloud/Vault", parent)
        val vaultMarker = remote.newPath("/nextcloud/Vault/vault.cryptomator", vaultRoot)
        org.mockito.Mockito.`when`(vaultRoot.resolve("vault.cryptomator")).thenReturn(vaultMarker)
        remote.stubReadAttributes { path ->
            when (path) {
                vaultRoot -> attributes(isDirectory = true)
                vaultMarker -> attributes(isRegularFile = true)
                else -> attributes(isDirectory = !path.toString().contains(".cryptomator"))
            }
        }

        withPicker { activity, fragment ->
            invokePickPaths(fragment, linkedSetOf(vaultRoot))
            awaitMain { (ShadowDialog.getLatestDialog() as? AlertDialog)?.isShowing == true }

            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertFalse(activity.isFinishing)
            assertEquals(0, shadowOf(activity).resultCode)
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
            awaitMain { activity.isFinishing }

            assertTrue(activity.isFinishing)
            assertEquals(android.app.Activity.RESULT_OK, shadowOf(activity).resultCode)
            assertEquals(vaultRoot.fileProviderUri, shadowOf(activity).resultIntent!!.data)
        }
    }

    @Test
    fun newerPickCancelsAnOlderRemoteValidation() {
        val remote = RemoteFixture()
        val parent = remote.newPath("/nextcloud", null)
        val older = remote.newPath("/nextcloud/older", parent)
        val newer = remote.newPath("/nextcloud/newer", parent)
        val oldValidationStarted = CountDownLatch(1)
        val firstOldValidation = AtomicBoolean(true)
        remote.stubReadAttributes { path ->
            if (path === older && firstOldValidation.compareAndSet(true, false)) {
                oldValidationStarted.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (exception: InterruptedException) {
                    throw IOException("Validation cancelled", exception)
                }
            }
            attributes(isDirectory = !path.toString().contains(".cryptomator"))
        }

        withPicker { activity, fragment ->
            invokePickPaths(fragment, linkedSetOf(older))
            assertTrue(oldValidationStarted.await(5, TimeUnit.SECONDS))
            invokePickPaths(fragment, linkedSetOf(newer))
            awaitMain { activity.isFinishing }

            val shadow = shadowOf(activity)
            assertEquals(android.app.Activity.RESULT_OK, shadow.resultCode)
            assertEquals(newer.fileProviderUri, shadow.resultIntent!!.data)
        }
    }

    @Test
    fun providerValidationFailureKeepsPickerOpenAndShowsGenericRetryMessage() {
        val remote = RemoteFixture()
        val selected = remote.newPath("/nextcloud/Documents", remote.newPath("/nextcloud", null))
        remote.stubReadAttributes { throw IllegalStateException("private provider details") }

        withPicker { activity, fragment ->
            invokePickPaths(fragment, linkedSetOf(selected))
            awaitMain {
                ShadowToast.getTextOfLatestToast() ==
                    activity.getString(R.string.file_list_pick_validation_failed)
            }

            assertFalse(activity.isFinishing)
            assertEquals(0, shadowOf(activity).resultCode)
            assertEquals(
                activity.getString(R.string.file_list_pick_validation_failed),
                ShadowToast.getTextOfLatestToast()
            )
        }
    }

    @Test
    fun readOnlyPickSkipsRemoteMetadataValidationAndDoesNotGrantWriteAccess() {
        val remote = RemoteFixture()
        val selected = remote.newPath("/nextcloud/Documents", remote.newPath("/nextcloud", null))
        val metadataAccessed = AtomicBoolean()
        remote.stubReadAttributes {
            metadataAccessed.set(true)
            throw NetworkOnMainThreadException()
        }

        withPicker(Intent.ACTION_GET_CONTENT) { activity, fragment ->
            invokePickPaths(fragment, linkedSetOf(selected))

            val shadow = shadowOf(activity)
            assertTrue(activity.isFinishing)
            assertEquals(android.app.Activity.RESULT_OK, shadow.resultCode)
            assertEquals(selected.fileProviderUri, shadow.resultIntent!!.data)
            assertEquals(0, shadow.resultIntent!!.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertFalse(metadataAccessed.get())
        }
    }

    private fun withPicker(
        action: String = Intent.ACTION_OPEN_DOCUMENT_TREE,
        block: (FileListActivity, FileListFragment) -> Unit
    ) {
        val controller = Robolectric.buildActivity(
            FileListActivity::class.java, Intent(action).apply {
                // Avoid depending on the user's persisted default directory in this fixture.
                extraPath = Paths.get("/")
                if (action == Intent.ACTION_GET_CONTENT) type = "*/*"
            }
        ).create().start().resume()
        try {
            val activity = controller.get()
            val fragment = activity.supportFragmentManager.fragments
                .filterIsInstance<FileListFragment>().single()
            awaitMain { fragment.isPaneInitialized }
            val viewModel = viewModel(fragment)
            // The production file-list loader may still be resolving the host's virtual storage.
            // The pick path validation under test only needs the same successful empty listing.
            @Suppress("UNCHECKED_CAST")
            (viewModel.fileListLiveData as MutableLiveData<me.zhanghai.android.files.util.Stateful<List<FileItem>>>)
                .value = Success(emptyList())
            block(activity, fragment)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= deadline) error("Timed out waiting for the picker flow")
            Thread.sleep(5)
        }
    }

    private fun invokePickPaths(fragment: FileListFragment, paths: LinkedHashSet<Path>) {
        FileListFragment::class.java.getDeclaredMethod("pickPaths", LinkedHashSet::class.java)
            .apply { isAccessible = true }
            .invoke(fragment, paths)
    }

    private fun viewModel(fragment: FileListFragment): FileListViewModel {
        val delegate = FileListFragment::class.java
            .getDeclaredField("viewModel\$delegate").apply { isAccessible = true }
            .get(fragment) as Lazy<*>
        return delegate.value as FileListViewModel
    }

    private class RemoteFixture {
        val fileSystem = mock(FileSystem::class.java)
        val provider = mock(FileSystemProvider::class.java)
        private val paths = mutableMapOf<String, Path>()

        init {
            org.mockito.Mockito.`when`(fileSystem.provider()).thenReturn(provider)
        }

        fun newPath(value: String, parent: Path?): Path = mock(Path::class.java).also { path ->
            org.mockito.Mockito.`when`(path.fileSystem).thenReturn(fileSystem)
            org.mockito.Mockito.`when`(path.parent).thenReturn(parent)
            org.mockito.Mockito.`when`(path.toString()).thenReturn(value)
            org.mockito.Mockito.`when`(path.toRealPath()).thenReturn(path)
            org.mockito.Mockito.`when`(path.toUri()).thenReturn(URI.create("https://cloud.test$value"))
            paths[value] = path
            val vaultMarker = mock(Path::class.java).also { marker ->
                org.mockito.Mockito.`when`(marker.fileSystem).thenReturn(fileSystem)
                org.mockito.Mockito.`when`(marker.parent).thenReturn(path)
                org.mockito.Mockito.`when`(marker.toString()).thenReturn("$value/vault.cryptomator")
                org.mockito.Mockito.`when`(marker.toRealPath()).thenReturn(marker)
                org.mockito.Mockito.`when`(marker.toUri())
                    .thenReturn(URI.create("https://cloud.test$value/vault.cryptomator"))
            }
            val masterkeyMarker = mock(Path::class.java).also { marker ->
                org.mockito.Mockito.`when`(marker.fileSystem).thenReturn(fileSystem)
                org.mockito.Mockito.`when`(marker.parent).thenReturn(path)
                org.mockito.Mockito.`when`(marker.toString()).thenReturn("$value/masterkey.cryptomator")
                org.mockito.Mockito.`when`(marker.toRealPath()).thenReturn(marker)
                org.mockito.Mockito.`when`(marker.toUri())
                    .thenReturn(URI.create("https://cloud.test$value/masterkey.cryptomator"))
            }
            org.mockito.Mockito.`when`(path.resolve("vault.cryptomator")).thenReturn(vaultMarker)
            org.mockito.Mockito.`when`(path.resolve("masterkey.cryptomator")).thenReturn(masterkeyMarker)
        }

        fun stubReadAttributes(action: (Path) -> BasicFileAttributes) {
            doAnswer { invocation -> action(invocation.getArgument(0)) }.`when`(provider)
                .readAttributes(
                    any(Path::class.java) ?: paths.values.first(),
                    eq(BasicFileAttributes::class.java),
                    any(LinkOption::class.java) ?: LinkOption.NOFOLLOW_LINKS
                )
        }

    }

    private companion object {
        fun attributes(isDirectory: Boolean = false, isRegularFile: Boolean = false) =
            mock(BasicFileAttributes::class.java).also {
                org.mockito.Mockito.`when`(it.isSymbolicLink).thenReturn(false)
                org.mockito.Mockito.`when`(it.isDirectory).thenReturn(isDirectory)
                org.mockito.Mockito.`when`(it.isRegularFile).thenReturn(isRegularFile)
            }

    }
}
