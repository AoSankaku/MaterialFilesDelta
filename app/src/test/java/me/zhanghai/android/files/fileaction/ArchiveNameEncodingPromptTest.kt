/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.app.Application
import android.os.Bundle
import android.os.Looper
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow
import java.nio.charset.Charset
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiveFileNameCharset
import me.zhanghai.android.files.provider.archive.archiveHasNameEncodingDecision
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.*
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
class ArchiveNameEncodingPromptTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    private lateinit var target: Path

    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        target = Paths.get("/tmp/encoding-${java.util.UUID.randomUUID()}.zip")
            .createArchiveRootPath().resolve("nested.zip").createArchiveRootPath()
    }

    @Test fun automaticRepairAppliesOnlyToTheTargetArchiveAndKeepsHostOpen() {
        choose(AlertDialog.BUTTON_POSITIVE) { result ->
            assertEquals(true, result)
            assertEquals(Charset.forName("windows-31j"), target.archiveFileNameCharset)
            assertTrue(target.archiveHasNameEncodingDecision)
        }
    }

    @Test fun keepingCurrentNamesResolvesThePromptWithoutChangingEncoding() {
        choose(AlertDialog.BUTTON_NEUTRAL) { result ->
            assertEquals(true, result)
            assertNull(target.archiveFileNameCharset)
            assertTrue(target.archiveHasNameEncodingDecision)
        }
    }

    @Test fun cancellationDoesNotRememberAChoiceOrCloseTheHost() {
        choose(AlertDialog.BUTTON_NEGATIVE) { result ->
            assertEquals(false, result)
            assertFalse(target.archiveHasNameEncodingDecision)
        }
    }

    @Test fun wrappedRequestsAreFoundAndCauseCyclesAreSafe() {
        val request = request()
        assertSame(request, ArchiveNameEncodingPrompt.findRequest(IOExceptionForTest(request)))
        val first = IllegalStateException()
        val second = IllegalStateException(first)
        first.initCause(second)
        assertNull(ArchiveNameEncodingPrompt.findRequest(first))
    }

    private fun choose(button: Int, check: (Boolean?) -> Unit) {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = Fragment()
            host.supportFragmentManager.commitNow { add(parent, "parent") }
            var result: Boolean? = null
            val dialog = ArchiveNameEncodingDialogFragment.showInline(parent, request()) {
                result = it
            }!!
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            (dialog.requireDialog() as AlertDialog).getButton(button).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            check(result)
            assertFalse(host.isFinishing)
        }
    }

    private fun request() = ArchiveNameEncodingRequiredException(
        target, ArchiveNameEncodingSuggestion("windows-31j", "�T���l.jpg", "写真.jpg")
    )

    private class IOExceptionForTest(cause: Throwable) : java.io.IOException(cause)
}
