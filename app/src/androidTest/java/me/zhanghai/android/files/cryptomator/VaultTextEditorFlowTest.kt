/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.FileListFragment
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultCreator

@Suppress("DEPRECATION")
class VaultTextEditorFlowTest : InstrumentationTestCase() {
    fun testOpeningVaultTextFromFileListAcceptsKeyboardAndSavesFromToolbar() {
        val context = instrumentation.targetContext
        val directory = File(checkNotNull(context.externalCacheDir), "text-editor-${UUID.randomUUID()}")
        assertTrue(directory.mkdir())
        val physical = Paths.get(directory.path)
        val owner = CryptomatorSessions.forApplication(context.applicationContext as Application)
        val store = LocalStore(LocalDocumentTree(directory.path))
        val password = "test-vault-password".toCharArray()
        val session = try {
            VaultCreator.create(store, password)
        } finally {
            password.fill('\u0000')
        }
        var entry: CryptomatorSessions.Entry? = null
        var listActivity: FileListActivity? = null
        var editorActivity: VaultTextEditorActivity? = null
        val monitor = instrumentation.addMonitor(VaultTextEditorActivity::class.java.name, null, false)
        try {
            val fileName = "notes.md"
            session.writeNew("", fileName, "first".toByteArray())
            val mountedEntry = checkNotNull(onMain {
                owner.create(physical, session, store, AutoLockSettings.DEFAULT_SECONDS, null)
            })
            entry = mountedEntry
            val root = CryptomatorFileSystemProvider.mount(physical, mountedEntry)
            val path = root.resolve(fileName)
            val list = instrumentation.startActivitySync(
                FileListActivity.createViewIntent(root)
                    .setClass(context, FileListActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ) as FileListActivity
            listActivity = list
            await("The vault file pane did not load") {
                val pane = list.supportFragmentManager.findFragmentById(android.R.id.content)
                    as? FileListFragment
                pane != null && pane.isResumed && pane.isPaneInitialized && pane.currentPath == root
            }
            val item = path.loadFileItem()
            onMain {
                (list.supportFragmentManager.findFragmentById(android.R.id.content)
                    as FileListFragment).openFile(item)
            }
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 10_000L)
                as? VaultTextEditorActivity ?: error("The file did not open in the full-screen editor")
            editorActivity = activity
            val editor = onMain { activity.findViewById<EditText>(R.id.textEdit) }
            val toolbar = onMain { activity.findViewById<Toolbar>(R.id.toolbar) }
            await("The file did not load into the text field") {
                editor.isShown && editor.isEnabled && editor.text.toString() == "first"
            }
            onMain {
                assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
            tap(editor)
            await("The keyboard did not appear after tapping the text field") {
                ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            onMain { editor.setSelection(editor.length()) }
            instrumentation.sendStringSync(" line")
            await("Typed characters did not reach the text field") { editor.text.toString() == "first line" }
            onMain {
                assertTrue(toolbar.findViewById<View>(R.id.action_save).isShown)
                assertTrue(toolbar.menu.performIdentifierAction(R.id.action_save, 0))
            }
            await("Save did not finish in the editor") {
                editor.isEnabled && !toolbar.menu.findItem(R.id.action_save).isEnabled
            }
            assertEquals("first line", read(path))
            onMain {
                assertFalse(activity.isFinishing)
                owner.revoke(mountedEntry, false)
            }
            await("Lock did not clear and close the editor") { activity.isFinishing && editor.length() == 0 }
        } finally {
            instrumentation.removeMonitor(monitor)
            onMain {
                editorActivity?.finish()
                listActivity?.finish()
                entry?.let { owner.revoke(it, false) }
            }
            instrumentation.waitForIdleSync()
            session.close()
            store.close()
            directory.deleteRecursively()
        }
    }

    private fun tap(view: View) {
        val (x, y) = onMain {
            val coordinates = IntArray(2).also(view::getLocationOnScreen)
            (coordinates[0] + view.width / 2f) to (coordinates[1] + view.height / 3f)
        }
        val timestamp = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(timestamp, SystemClock.uptimeMillis(), action, x, y, 0)
            try {
                instrumentation.sendPointerSync(event)
            } finally {
                event.recycle()
            }
        }
    }

    private fun read(path: Path): String =
        CryptomatorFileSystemProvider.readVaultFile(path).use { it.bytes.toString(Charsets.UTF_8) }

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            if (onMain(condition)) return
            SystemClock.sleep(40L)
        }
        error(message)
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }
}
