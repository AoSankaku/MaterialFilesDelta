package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.os.Bundle
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FilePaneLayoutPersistenceTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val app = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, app)
        CustomThemeHelper.initialize(app)
        NightModeHelper.initialize(app)
        shadowOf(app).grantPermissions("me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
    }

    @Test
    fun switchingAndClosingPanesPersistBeforeTheActivityStops() {
        val store = FilePaneStateStore(RuntimeEnvironment.getApplication())
        val session = seed(store)
        Robolectric.buildActivity(FileListActivity::class.java, launcher()).create().use { controller ->
            controller.get().movePane(1)
            assertEquals(1L, store.readSession(session)?.selectedId)

            controller.get().closePane(1)
            val saved = checkNotNull(store.readSession(session))
            assertEquals(listOf(0L), saved.panes.map { it.id })
            assertEquals(0L, saved.selectedId)
        }
    }

    @Test
    fun aStaleAndroidTaskCannotOverrideTheCurrentPaneOrReopenAClosedPane() {
        val store = FilePaneStateStore(RuntimeEnvironment.getApplication())
        val session = seed(store)
        val obsoleteTaskState = Bundle()
        Robolectric.buildActivity(FileListActivity::class.java, launcher()).create().use { controller ->
            controller.saveInstanceState(obsoleteTaskState)
        }
        store.writeSession(session, FilePaneSession(listOf(pane(1)), 1, 2))

        Robolectric.buildActivity(FileListActivity::class.java, launcher())
            .create(obsoleteTaskState).use { controller ->
                val fragments = controller.get().supportFragmentManager
                assertNotNull(fragments.findFragmentByTag("filePane:1"))
                assertEquals("filePane:1", fragments.primaryNavigationFragment?.tag)
                assertEquals(listOf(1L), store.readSession(session)?.panes?.map { it.id })
            }
    }

    private fun seed(store: FilePaneStateStore): String = FilePaneStateStore.newSessionId().also { session ->
        store.writeSession(session, FilePaneSession(listOf(pane(0), pane(1)), 0, 2))
        store.writeLatestSessionId(session)
    }

    private fun pane(id: Long) = FilePaneDescriptor(id, FileListActivity.createViewIntent(Paths.get("/pane-$id")))

    private fun launcher() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
}
