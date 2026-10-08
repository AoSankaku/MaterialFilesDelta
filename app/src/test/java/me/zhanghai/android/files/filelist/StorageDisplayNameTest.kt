/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.os.Looper
import android.os.Process
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import java.io.File
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.compat.pathCompat
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.StorageVolumeListLiveData
import me.zhanghai.android.files.util.valueCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.StorageVolumeBuilder

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class StorageDisplayNameTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val primaryPath get() = Paths.get("/storage/emulated/0")
    private val sdPath get() = Paths.get("/storage/3033-4204")

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, context)
        shadowOf(context).grantPermissions("me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        val manager = shadowOf(context.getSystemService(StorageManager::class.java))
        manager.resetStorageVolumeList()
        manager.addStorageVolume(volume("/storage/emulated/0", "Internal shared storage", primary = true))
        manager.addStorageVolume(volume("/storage/3033-4204", "SD Card"))
        manager.addStorageVolume(volume("/storage/A1B2-C3D4", "Photo library"))
        manager.addStorageVolume(volume("/storage/5678-ABCD", "USB drive"))
        // The volume LiveData can already be initialized by application startup.
        StorageVolumeListLiveData.value
        context.sendBroadcast(Intent(Intent.ACTION_MEDIA_MOUNTED, Uri.fromFile(File("/storage"))))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("The fixture must use the application's Linux provider: ${primaryPath.javaClass}",
            primaryPath.isLinuxPath)
        assertEquals(listOf("/storage/emulated/0", "/storage/3033-4204", "/storage/A1B2-C3D4", "/storage/5678-ABCD"),
            StorageVolumeListLiveData.valueCompat.map { it.pathCompat })
    }

    @Test
    fun primaryStorageUsesRequestedNameByDefault() {
        assertTrue(Settings.FILE_LIST_USE_STORAGE_NAMES.valueCompat)
        assertEquals("Internal Storage", primaryPath.getStorageDisplayName(context))
    }

    @Test
    fun secondaryStorageUsesItsDescriptionRegardlessOfTheDeviceSpecificId() {
        assertEquals("SD Card", sdPath.getStorageDisplayName(context))
        assertEquals("Photo library", Paths.get("/storage/A1B2-C3D4").getStorageDisplayName(context))
        assertEquals("USB drive", Paths.get("/storage/5678-ABCD").getStorageDisplayName(context))
    }

    @Test
    fun onePersistedSwitchChangesBothStorageNamesImmediately() {
        Settings.FILE_LIST_USE_STORAGE_NAMES.putValue(false)
        assertFalse(Settings.FILE_LIST_USE_STORAGE_NAMES.valueCompat)
        assertFalse(defaultSharedPreferences.getBoolean("key_file_list_use_storage_names", true))
        assertEquals("0", primaryPath.getStorageDisplayName(context))
        assertEquals("3033-4204", sdPath.getStorageDisplayName(context))
        Settings.FILE_LIST_USE_STORAGE_NAMES.putValue(true)
        assertEquals("Internal Storage", primaryPath.getStorageDisplayName(context))
        assertEquals("SD Card", sdPath.getStorageDisplayName(context))
    }

    @Test
    fun ordinaryDirectoriesAndStorageChildrenKeepTheirNames() {
        assertEquals("0", Paths.get("/another/0").getStorageDisplayName(context))
        assertEquals("DCIM", primaryPath.resolve("DCIM").getStorageDisplayName(context))
        assertEquals("3033-4204", sdPath.resolve("3033-4204").getStorageDisplayName(context))
        assertEquals("UNKNOWN", Paths.get("/storage/UNKNOWN").getStorageDisplayName(context))
    }

    @Test
    fun friendlyLabelsPreserveActualPathsAndFileNames() {
        assertEquals("Internal Storage", primaryPath.getStorageDisplayName(context))
        assertEquals("0", primaryPath.name)
        assertEquals("/storage/emulated/0", primaryPath.toString())
        assertEquals(File("/storage/emulated/0").path, primaryPath.toUserFriendlyString())
        assertEquals("SD Card", sdPath.getStorageDisplayName(context))
        assertEquals("3033-4204", sdPath.name)
        assertEquals("/storage/3033-4204", sdPath.toString())
        assertEquals(File("/storage/3033-4204").path, sdPath.toUserFriendlyString())
    }

    @Test
    fun providerPathsAreNotMistakenForLocalStorageRoots() {
        val remotePath = mock(Path::class.java)
        `when`(remotePath.fileName).thenReturn(Paths.get("3033-4204"))
        `when`(remotePath.toString()).thenReturn("/storage/3033-4204")
        assertEquals("3033-4204", remotePath.getStorageDisplayName(context))
    }

    private fun volume(path: String, description: String, primary: Boolean = false): StorageVolume {
        // Robolectric runs on Windows here; Android's volume paths use forward slashes.
        val linuxPath = path
        val directory = object : File(path) {
            override fun getPath(): String = linuxPath
            override fun getAbsolutePath(): String = linuxPath
        }
        return StorageVolumeBuilder(path, directory, description, Process.myUserHandle(), Environment.MEDIA_MOUNTED)
            .setIsPrimary(primary)
            .setIsRemovable(!primary)
            .setIsEmulated(primary)
            .build()
    }
}
