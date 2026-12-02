/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.text

import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import androidx.core.view.children
import androidx.fragment.app.DialogFragment
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.MimeType

@Suppress("DEPRECATION")
class TextEditorCloseFlowTest : InstrumentationTestCase() {
    fun testSaveAndClosePreservesDraftUntilTheWriteSucceeds() {
        val context = instrumentation.targetContext
        val file = File.createTempFile("text-editor-close-", ".txt", context.cacheDir)
        file.writeText("original")
        val intent = TextEditorActivity.createIntent(context, Paths.get(file.path), MimeType.TEXT_PLAIN)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent) as TextEditorActivity
        try {
            await {
                activity.findViewById<EditText>(R.id.textEdit)?.let {
                    it.isEnabled && it.text.toString() == "original"
                } == true
            }
            onMain {
                val editor = activity.findViewById<EditText>(R.id.textEdit)
                editor.append(" 日本語")
                activity.onBackPressedDispatcher.onBackPressed()
                val dialog = findCloseDialog(activity)
                assertEquals(activity.getString(R.string.keep_editing), dialog.getButton(AlertDialog.BUTTON_NEUTRAL).text)
                assertEquals(activity.getString(R.string.discard), dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text)
                dialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            }
            instrumentation.waitForIdleSync()
            assertEquals("original", file.readText())
            onMain {
                assertFalse(activity.isFinishing)
                assertEquals("original 日本語", activity.findViewById<EditText>(R.id.textEdit).text.toString())
                setEncoding(activity, "US-ASCII")
                saveAndClose(activity)
            }
            await { activity.findViewById<EditText>(R.id.textEdit).isEnabled }
            assertEquals("original", file.readText())
            onMain {
                assertFalse(activity.isFinishing)
                assertEquals("original 日本語", activity.findViewById<EditText>(R.id.textEdit).text.toString())
                setEncoding(activity, "UTF-8")
                saveAndClose(activity)
            }
            await { activity.isFinishing }
            assertEquals("original 日本語", file.readText())
        } finally {
            onMain { activity.finish() }
            file.delete()
        }
    }

    private fun setEncoding(activity: TextEditorActivity, charset: String) {
        val editor = activity.supportFragmentManager.findFragmentById(android.R.id.content)
            as TextEditorFragment
        val toolbar = activity.findViewById<Toolbar>(R.id.toolbar)
        val encodings = checkNotNull(toolbar.menu.findItem(R.id.action_encoding).subMenu)
        val encoding = encodings.children.first { it.titleCondensed == charset }
        assertTrue(editor.onOptionsItemSelected(encoding))
    }

    private fun saveAndClose(activity: TextEditorActivity) {
        assertTrue(activity.onSupportNavigateUp())
        val save = findCloseDialog(activity).getButton(AlertDialog.BUTTON_POSITIVE)
        assertEquals(activity.getString(R.string.text_editor_save_and_close), save.text)
        save.performClick()
    }

    private fun findCloseDialog(activity: TextEditorActivity): AlertDialog {
        val editor = checkNotNull(activity.supportFragmentManager.findFragmentById(android.R.id.content))
        val prompt = editor.childFragmentManager.fragments.filterIsInstance<DialogFragment>().single()
        return prompt.requireDialog() as AlertDialog
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(condition)) return
            SystemClock.sleep(40L)
        }
        error("Editor did not reach the expected state")
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }
}
