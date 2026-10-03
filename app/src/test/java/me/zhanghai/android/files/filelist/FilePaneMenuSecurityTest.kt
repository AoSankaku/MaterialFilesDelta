/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FilePaneMenuSecurityTest {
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
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
    }

    @Test
    fun inactiveVaultPaneNamesAreShownOnlyInSecureMenuWindow() {
        Robolectric.buildActivity(FileListActivity::class.java, Intent(Intent.ACTION_VIEW))
            .create().use { controller ->
                val host = controller.get()
                host.window.addFlags(FLAG_SECURE)
                val states = FileListActivity::class.java.getDeclaredMethod("getPaneStates")
                    .apply { isAccessible = true }.invoke(host) as MutableMap<Long, FilePaneDescriptor>
                states[0]!!.apply { title = "Ordinary folder"; path = "/ordinary" }
                states[1] = FilePaneDescriptor(1, Intent(Intent.ACTION_VIEW), "Secret folder", "/vault/Secret folder")
                FileListActivity::class.java.getDeclaredField("panes").apply { isAccessible = true }
                    .set(host, FilePaneNavigation(listOf(0, 1), 0, 2))

                host.showPaneMenu(View(host))
                val shown = ShadowDialog.getLatestDialog()
                assertNotNull("vault pane metadata needs a secure dialog instead of a popup layer", shown)
                val menu = shown as AlertDialog
                assertTrue(menu.isShowing)
                assertTrue(menu.window!!.attributes.flags and FLAG_SECURE != 0)
                assertEquals(3, menu.listView.adapter.count)
                val vaultRow = menu.listView.adapter.getView(1, null, menu.listView)
                assertEquals("2. Secret folder", vaultRow.findViewById<TextView>(R.id.titleText).text.toString())
                assertEquals("/vault/Secret folder", vaultRow.findViewById<TextView>(R.id.pathText).text.toString())
                assertTrue(vaultRow.findViewById<View>(R.id.closeButton).isEnabled)
            }
    }
}
