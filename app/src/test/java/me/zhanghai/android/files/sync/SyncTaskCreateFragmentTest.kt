/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import com.google.android.material.materialswitch.MaterialSwitch
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.showSoftInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
class SyncTaskCreateFragmentTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        StartupRecovery.initializeGate(application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
        shadowOf(application).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
    }

    @Test
    fun choosingEitherFolderHidesKeyboardAndCancellationPreservesForm() {
        val controller = Robolectric.buildActivity(SyncTaskActivity::class.java, Intent())
            .create().start()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            // MaterialSwitch tries to build ON/OFF text layouts from Robolectric's null defaults.
            // The form test doesn't cover switch labels, so disable only those labels in its fixture.
            activity.findViewById<MaterialSwitch>(R.id.logSwitch).showText = false
            controller.resume()

            val fragment = activity.supportFragmentManager.fragments
                .filterIsInstance<SyncTaskCreateFragment>().single()
            val taskNameEdit = activity.findViewById<EditText>(R.id.taskNameEdit)
            val leftPathText = activity.findViewById<TextView>(R.id.leftPathText)
            val rightPathText = activity.findViewById<TextView>(R.id.rightPathText)
            val inputMethodManager = activity.getSystemService(InputMethodManager::class.java)
            val inputMethodShadow = shadowOf(inputMethodManager)
            val originalTaskName = "Night sync"
            taskNameEdit.setText(originalTaskName)

            showKeyboard(taskNameEdit, inputMethodShadow)
            activity.findViewById<android.view.View>(R.id.leftPathButton).performClick()
            assertPickerLaunchAndKeyboardHidden(fragment, taskNameEdit, inputMethodShadow)
            val leftLaunch = shadowOf(activity).getNextStartedActivityForResult()
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, leftLaunch.intent.action)
            assertEquals(originalTaskName, taskNameEdit.text.toString())

            val leftPath = Paths.get("/left-folder")
            val expectedFolderText = java.io.File("/left-folder").path
            shadowOf(activity).callOnActivityResult(
                leftLaunch.requestCode,
                Activity.RESULT_OK,
                Intent().apply { extraPath = leftPath }
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(expectedFolderText, leftPathText.text.toString())

            showKeyboard(taskNameEdit, inputMethodShadow)
            activity.findViewById<android.view.View>(R.id.rightPathButton).performClick()
            assertPickerLaunchAndKeyboardHidden(fragment, taskNameEdit, inputMethodShadow)
            val rightLaunch = shadowOf(activity).getNextStartedActivityForResult()
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, rightLaunch.intent.action)
            assertEquals(originalTaskName, taskNameEdit.text.toString())

            shadowOf(activity).callOnActivityResult(
                rightLaunch.requestCode, Activity.RESULT_CANCELED, null
            )
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(originalTaskName, taskNameEdit.text.toString())
            assertEquals(expectedFolderText, leftPathText.text.toString())
            assertEquals(
                activity.getString(R.string.sync_folder_not_selected),
                rightPathText.text.toString()
            )
            assertTrue(fragment.isAdded)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun showKeyboard(
        taskNameEdit: EditText,
        inputMethodShadow: org.robolectric.shadows.ShadowInputMethodManager
    ) {
        taskNameEdit.requestFocus()
        taskNameEdit.showSoftInput()
        assertTrue(inputMethodShadow.isSoftInputVisible)
    }

    private fun assertPickerLaunchAndKeyboardHidden(
        fragment: SyncTaskCreateFragment,
        taskNameEdit: EditText,
        inputMethodShadow: org.robolectric.shadows.ShadowInputMethodManager
    ) {
        assertFalse(inputMethodShadow.isSoftInputVisible)
        assertFalse(taskNameEdit.isFocused)
        val root = fragment.requireView() as ViewGroup
        assertEquals(ViewGroup.FOCUS_BEFORE_DESCENDANTS, root.descendantFocusability)
        assertTrue(root.isFocused)
    }
}
