/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storage

import android.app.Application
import androidx.lifecycle.Observer
import com.topjohnwu.superuser.Shell
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.navigation.NavigationItem
import me.zhanghai.android.files.navigation.NavigationItemListLiveData
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mockStatic
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileSystemRootVisibilityTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, context)
        shadowOf(context).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        Settings.STORAGES.putValue(defaultStorages())
        Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.putValue(false)
    }

    @Test
    fun existingVisibleRootStartsHiddenWithoutRootOrOverride() {
        val root = Settings.STORAGES.valueCompat.first() as FileSystemRoot

        assertTrue(root.isVisible)
        assertFalse(root.isVisibleInNavigation(false, false))
        assertTrue(root.isVisibleInNavigation(null, false))
        assertTrue(root.isVisibleInNavigation(true, false))
        assertTrue(root.isVisibleInNavigation(false, true))
        assertFalse(root.copy(isVisible = false).isVisibleInNavigation(true, true))
        assertFalse(Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.valueCompat)
    }

    @Test
    fun explicitShowAndHidePersistStoredVisibilityAndOverride() {
        val root = Settings.STORAGES.valueCompat.first() as FileSystemRoot

        Storages.setFileSystemRootVisibility(root, true)
        assertTrue(Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.valueCompat)
        assertTrue(defaultSharedPreferences.getBoolean(
            context.getString(R.string.pref_key_root_storage_visibility_overridden), false
        ))
        val shownRoot = Settings.STORAGES.valueCompat.first() as FileSystemRoot
        assertTrue(shownRoot.isVisible)
        assertTrue(shownRoot.isVisibleInNavigation(false, true))

        Storages.setFileSystemRootVisibility(shownRoot, false)
        val hiddenRoot = Settings.STORAGES.valueCompat.first() as FileSystemRoot
        assertTrue(Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.valueCompat)
        assertFalse(hiddenRoot.isVisible)
        assertFalse(hiddenRoot.isVisibleInNavigation(true, true))
    }

    @Test
    fun changingNameOrOrderDoesNotEnableRootOverrideAndOtherStorageKeepsStoredVisibility() {
        val root = Settings.STORAGES.valueCompat.first() as FileSystemRoot
        val hiddenPrimary = PrimaryStorageVolume(null, false)
        Settings.STORAGES.putValue(listOf(root, hiddenPrimary))

        Storages.replace(root.copy(customName = "Root"))
        Storages.move(0, 1)

        assertFalse(Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.valueCompat)
        assertFalse(Settings.STORAGES.valueCompat.filterIsInstance<FileSystemRoot>().single()
            .isVisibleInNavigation(false, false))

        Storages.setFileSystemRootVisibility(root, true)
        assertTrue(Settings.ROOT_STORAGE_VISIBILITY_OVERRIDDEN.valueCompat)
        assertFalse(hiddenPrimary.isVisibleInNavigation(false, true))
    }

    @Test
    fun showingRootUpdatesNavigationItemsWithoutChangingStoredVisibility() {
        val mockedShell = mockStatic(Shell::class.java)
        mockedShell.`when`<Boolean> { Shell.isAppGrantedRoot() }.thenReturn(false)
        val values = mutableListOf<List<NavigationItem?>>()
        val observer = Observer<List<NavigationItem?>> { values += it }
        NavigationItemListLiveData.observeForever(observer)
        try {
            val root = Settings.STORAGES.valueCompat.first() as FileSystemRoot
            assertTrue(root.isVisible)
            assertFalse(values.last().any { it?.id == root.id })

            Storages.setFileSystemRootVisibility(root, true)

            assertTrue(Settings.STORAGES.valueCompat.first().isVisible)
            assertTrue(values.last().any { it?.id == root.id })
        } finally {
            NavigationItemListLiveData.removeObserver(observer)
            mockedShell.close()
        }
    }

    private fun defaultStorages(): List<Storage> = listOf(FileSystemRoot(null, true))
}
