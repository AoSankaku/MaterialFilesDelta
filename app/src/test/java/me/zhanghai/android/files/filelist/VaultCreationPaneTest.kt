package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.os.Looper
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorUnlockDialogFragment
import me.zhanghai.android.files.cryptomator.CryptomatorCreateActivity
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.spy
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class VaultCreationPaneTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        val app = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, app)
        CustomThemeHelper.initialize(app)
        NightModeHelper.initialize(app)
        shadowOf(app).grantPermissions("me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        shadowOf(app).grantPermissions(android.Manifest.permission.READ_EXTERNAL_STORAGE,
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
    }

    @Test fun aCreationResultPreservesAllOtherPanesWhileWaitingForResume() {
        Robolectric.buildActivity(FileListActivity::class.java, Intent(Intent.ACTION_VIEW)).create().use { controller ->
            val host = controller.get()
            val fragment = host.supportFragmentManager.fragments.filterIsInstance<FileListFragment>().single()
            @Suppress("UNCHECKED_CAST")
            val states = FileListActivity::class.java.getDeclaredMethod("getPaneStates")
                .apply { isAccessible = true }.invoke(host) as MutableMap<Long, FilePaneDescriptor>
            val other = FilePaneDescriptor(1, FileListActivity.createViewIntent(Paths.get("/other")), "Other", "/other")
            val third = FilePaneDescriptor(2, FileListActivity.createViewIntent(Paths.get("/third")), "Third", "/third")
            states[1] = other
            states[2] = third
            val panes = FilePaneNavigation(listOf(0, 1, 2), 0, 3)
            FileListActivity::class.java.getDeclaredField("panes").apply { isAccessible = true }.set(host, panes)
            val vault = Paths.get("/storage/emulated/0/Documents/NewVault")
            fragment.onVaultCreated(vault)
            fragment.onVaultCreated(null)
            val model = FileListFragment::class.java.getDeclaredMethod("getViewModel")
                .apply { isAccessible = true }.invoke(fragment) as FileListViewModel
            assertEquals(vault, model.pendingCreatedVault)
            assertSame(panes, FileListActivity::class.java.getDeclaredField("panes")
                .apply { isAccessible = true }.get(host))
            assertEquals(setOf(0L, 1L, 2L), states.keys)
            assertSame(other, states[1])
            assertSame(third, states[2])
            assertNull(shadowOf(host).nextStartedActivity)
        }
    }

    @Test fun aReadyPaneConsumesTheResultOnceAndKeepsTheSamePaneSession() {
        Robolectric.buildActivity(FileListActivity::class.java, Intent(Intent.ACTION_VIEW)).create().use { controller ->
            val host = controller.get()
            val fragment = spy(host.supportFragmentManager.fragments.filterIsInstance<FileListFragment>().single())
            @Suppress("UNCHECKED_CAST")
            val states = FileListActivity::class.java.getDeclaredMethod("getPaneStates")
                .apply { isAccessible = true }.invoke(host) as MutableMap<Long, FilePaneDescriptor>
            states[1] = FilePaneDescriptor(1, FileListActivity.createViewIntent(Paths.get("/other")), "Other", "/other")
            states[2] = FilePaneDescriptor(2, FileListActivity.createViewIntent(Paths.get("/third")), "Third", "/third")
            FileListActivity::class.java.getDeclaredField("panes").apply { isAccessible = true }
                .set(host, FilePaneNavigation(listOf(0, 1, 2), 0, 3))
            // Model presentation readiness directly: full ActivityController.recreate() attaches
            // a viewport and loops in the host's API28 WindowInsetsCompat implementation.
            doReturn(true).`when`(fragment).isResumed
            FileListFragment::class.java.getDeclaredField("isFileListInitialized")
                .apply { isAccessible = true }.setBoolean(fragment, true)
            fragment.onVaultCreated(Paths.get("/storage/emulated/0/Documents/NewVault"))
            val paneManager = fragment.childFragmentManager
            paneManager.executePendingTransactions()
            val shown = paneManager.findFragmentByTag(CryptomatorUnlockDialogFragment.RESULT_KEY)
            assertTrue("The result must resume the existing pane's unlock flow", shown is CryptomatorUnlockDialogFragment)
            assertFalse((shown as CryptomatorUnlockDialogFragment).showsDialog)
            val panes = FileListActivity::class.java.getDeclaredField("panes")
                .apply { isAccessible = true }.get(host) as FilePaneNavigation
            assertEquals(listOf(0L, 1L, 2L), panes.ids)
            assertEquals(0L, panes.selectedId)
            val model = FileListFragment::class.java.getDeclaredMethod("getViewModel")
                .apply { isAccessible = true }.invoke(fragment) as FileListViewModel
            assertNull(model.pendingCreatedVault)
            FileListFragment::class.java.getDeclaredMethod("showPendingCreatedVault")
                .apply { isAccessible = true }.invoke(fragment)
            paneManager.executePendingTransactions()
            assertSame(shown, paneManager.findFragmentByTag(CryptomatorUnlockDialogFragment.RESULT_KEY))
            assertNull(shadowOf(host).nextStartedActivity)

            host.movePane(1)
            val selected = FileListActivity::class.java.getDeclaredField("panes")
                .apply { isAccessible = true }.get(host) as FilePaneNavigation
            assertEquals(1L, selected.selectedId)
            assertEquals(listOf(0L, 1L, 2L), selected.ids)
        }
    }

    @Test fun committedVaultInvalidatesTheParentAndConvertedSubtreeWithoutClearingOtherPanesCaches() {
        val parent = Paths.get("/storage/emulated/0/Documents")
        val destination = parent.resolve("NewVault")
        val child = destination.resolve("old-plain-folder")
        val unrelated = Paths.get("/unrelated")
        for (path in listOf(parent, destination, child, unrelated)) {
            assertTrue(FileListCache.put(path, emptyList(), FileListCache.revision(path)))
        }
        CryptomatorCreateActivity.notifyCreatedVault(destination)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(FileListCache.get(parent))
        assertNull(FileListCache.get(destination))
        assertNull(FileListCache.get(child))
        assertNotNull(FileListCache.get(unrelated))
        FileListCache.refresh(unrelated)
    }
}
