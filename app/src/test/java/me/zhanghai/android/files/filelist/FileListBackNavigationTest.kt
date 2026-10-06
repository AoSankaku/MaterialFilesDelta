/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class FileListBackNavigationTest {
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
    fun firstBackWhilePaneRestoreIsPendingDoesNotFinishActivity() {
        verifyBackWhilePaneRestoreIsPending(Intent(Intent.ACTION_VIEW), shouldFinish = false)
    }

    @Test
    fun pickerBackWhilePaneRestoreIsPendingCancelsImmediately() {
        verifyBackWhilePaneRestoreIsPending(
            Intent(Intent.ACTION_OPEN_DOCUMENT), shouldFinish = true
        )
    }

    private fun verifyBackWhilePaneRestoreIsPending(intent: Intent, shouldFinish: Boolean) {
        // Do not idle the PAUSED main looper: the restoration coroutine must remain suspended at
        // its disk read, matching a back press during the initial state restoration window.
        val controller = Robolectric.buildActivity(FileListActivity::class.java, intent)
            .create().start().resume()
        try {
            val activity = controller.get()
            val fragment = activity.supportFragmentManager.fragments
                .single { it is FileListFragment }
            assertFalse((fragment as FileListFragment).isPaneInitialized)

            activity.onBackPressedDispatcher.onBackPressed()

            assertEquals(shouldFinish, activity.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
