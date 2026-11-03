/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputLayout
import java8.nio.file.Paths
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchiveFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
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
class ArchivePasswordPromptTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    private lateinit var target: java8.nio.file.Path

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        target = ArchiveFileSystemProvider.getOrNewFileSystem(
            Paths.get("/tmp/outer.zip")
        ).rootDirectory.resolve("inner.zip").createArchiveRootPath()
    }

    @Test
    fun inlineDialogAcceptsPasswordAndKeepsHostOpen() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = addParent(host)
            var result: Boolean? = null
            val dialog = requireNotNull(
                ArchivePasswordDialogFragment.showInline(parent, target) { result = it }
            )
            host.supportFragmentManager.executePendingTransactions()
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val alert = dialog.requireDialog() as androidx.appcompat.app.AlertDialog
            val edit = alert.findViewById<EditText>(R.id.passwordEdit)!!
            val layout = alert.findViewById<TextInputLayout>(R.id.passwordLayout)!!
            assertTrue(edit.isShown)

            alert.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(
                host.getString(R.string.file_action_archive_password_error_empty), layout.error
            )
            edit.setText("secret")
            alert.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()

            shadowOf(Looper.getMainLooper()).idle()
            parent.childFragmentManager.executePendingTransactions()
            assertEquals(true, result)
            assertFalse(host.isFinishing)
            assertFalse(dialog.isAdded)
        }
    }

    @Test
    fun inlineDialogCancellationResolvesFalseAndKeepsHostOpen() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = addParent(host)
            var result: Boolean? = null
            val dialog = requireNotNull(
                ArchivePasswordDialogFragment.showInline(parent, target) { result = it }
            )
            host.supportFragmentManager.executePendingTransactions()
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()

            dialog.requireDialog().cancel()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(false, result)
            assertFalse(host.isFinishing)
        }
    }

    @Test
    fun errorLookupFindsNestedPasswordRequestsAndStopsAtCycles() {
        val request = ArchivePasswordRequiredException(target, "password required")
        val first = IllegalStateException("list failure")
        val second = IllegalArgumentException("decoder failure")
        first.initCause(second)
        second.initCause(request)

        assertSame(request, ArchivePasswordPrompt.findPasswordRequest(first))

        val cycleA = IllegalStateException("cycle A")
        val cycleB = IllegalStateException("cycle B")
        cycleA.initCause(cycleB)
        cycleB.initCause(cycleA)
        assertEquals(null, ArchivePasswordPrompt.findPasswordRequest(cycleA))
        assertEquals(null, ArchivePasswordPrompt.findPasswordRequest(null))
    }

    @Test
    fun requestSubmitsPasswordAndCoalescesQueuedSameArchiveRequests() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = addParent(host)
            val prompt = ArchivePasswordPrompt(parent)
            val firstError = ArchivePasswordRequiredException(
                target.resolve("first.jpg"), "password required"
            )
            val secondError = ArchivePasswordRequiredException(
                target.resolve("second.jpg"), "password required"
            )
            var firstResult: Boolean? = null
            var secondResult: Boolean? = null

            host.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                firstResult = prompt.request(firstError)
            }
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = parent.childFragmentManager.findFragmentByTag("archive-password-dialog")
                as ArchivePasswordDialogFragment
            dialog.requireDialog()
            host.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                secondResult = prompt.request(secondError)
            }
            dialog.requireDialog().findViewById<EditText>(R.id.passwordEdit)!!.setText("secret")
            (dialog.requireDialog() as androidx.appcompat.app.AlertDialog)
                .getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).performClick()
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(true, firstResult)
            assertEquals(true, secondResult)
            assertFalse(dialog.isAdded)
            assertEquals(null,
                parent.childFragmentManager.findFragmentByTag("archive-password-dialog"))
        }
    }

    @Test
    fun cancellingRequestAfterParentRemovalDoesNotTouchDetachedDialog() {
        val controller = Robolectric.buildActivity(Host::class.java).setup()
        val host = controller.get()
        val parent = addParent(host)
        val prompt = ArchivePasswordPrompt(parent)
        val error = ArchivePasswordRequiredException(target, "password required")
        val job: Job = host.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
            prompt.request(error)
        }
        parent.childFragmentManager.executePendingTransactions()
        val dialog = parent.childFragmentManager.findFragmentByTag("archive-password-dialog")
            as ArchivePasswordDialogFragment
        val oldRequestToken = dialog.requestToken!!
        dialog.setRequestListener(oldRequestToken + 1) {}
        dialog.cancelRequest(oldRequestToken)
        assertTrue("An older cancellation must not dismiss the new request", dialog.isAdded)

        job.cancel()
        host.supportFragmentManager.beginTransaction().remove(parent).commitNow()
        controller.pause().stop().destroy()
        shadowOf(Looper.getMainLooper()).idle()
        dialog.cancelRequest(oldRequestToken + 1)
        assertFalse(dialog.isAdded)
    }

    private fun addParent(host: Host): Fragment = Fragment().also { fragment ->
        host.supportFragmentManager.commitNow {
            add(android.R.id.content, fragment, "password-prompt-parent")
        }
    }
}
