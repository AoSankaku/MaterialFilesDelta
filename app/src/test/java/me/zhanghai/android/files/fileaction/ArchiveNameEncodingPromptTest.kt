/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.content.Intent
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.commitNow
import androidx.lifecycle.lifecycleScope
import java.nio.charset.Charset
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.spi.FileSystemProvider
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.ArchiveFileSystemProvider
import me.zhanghai.android.files.provider.archive.archiveFileNameCharset
import me.zhanghai.android.files.provider.archive.archiveHasNameEncodingDecision
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.archive.archiveResolveNameEncoding
import me.zhanghai.android.files.provider.archive.archiveRefresh
import me.zhanghai.android.files.provider.archive.prepareArchiveSourceReplacement
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingPolicy
import me.zhanghai.android.files.provider.archive.archiveApplyNameEncoding
import me.zhanghai.android.files.provider.archive.archiveNameEncodingState
import me.zhanghai.android.files.util.getArgs
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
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
        if (FileSystemProvider.installedProviders().none { it.scheme == "archive" }) {
            FileSystemProvider.installProvider(ArchiveFileSystemProvider)
        }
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

    @Test fun queuedRequestsForTheSameArchiveShareTheAcceptedChoice() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = Fragment()
            host.supportFragmentManager.commitNow { add(parent, "parent") }
            val prompt = ArchiveNameEncodingPrompt(parent)
            val results = mutableListOf<Boolean>()
            repeat(2) {
                host.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    results += prompt.request(request())
                }
            }
            parent.childFragmentManager.executePendingTransactions()
            val dialog = parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingDialogFragment>().single()
            shadowOf(Looper.getMainLooper()).idle()
            (dialog.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            parent.childFragmentManager.executePendingTransactions()
            assertEquals(listOf(true, true), results)
            assertTrue(parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingDialogFragment>().isEmpty())
        }
    }

    @Test fun queuedDifferentArchivesReceiveTheirOwnDialogAndDecision() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = Fragment()
            host.supportFragmentManager.commitNow { add(parent, "parent") }
            val other = Paths.get("/tmp/other-${java.util.UUID.randomUUID()}.zip").createArchiveRootPath()
            val prompt = ArchiveNameEncodingPrompt(parent)
            val results = mutableListOf<Boolean>()
            for (path in listOf(target, other)) {
                host.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                    results += prompt.request(ArchiveNameEncodingRequiredException(
                        path, ArchiveNameEncodingSuggestion("windows-31j", "�.jpg", "写真.jpg")
                    ))
                }
            }
            parent.childFragmentManager.executePendingTransactions()
            var dialog = parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingDialogFragment>().single()
            shadowOf(Looper.getMainLooper()).idle()
            (dialog.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            parent.childFragmentManager.executePendingTransactions()
            assertEquals(listOf(true), results)
            dialog = parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingDialogFragment>().single()
            shadowOf(Looper.getMainLooper()).idle()
            (dialog.requireDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(true, true), results)
            assertNull(target.archiveFileNameCharset)
            assertEquals(Charset.forName("windows-31j"), other.archiveFileNameCharset)
        }
    }

    @Test fun detachedFragmentsDoNotLeaveAPendingPrompt() = runBlocking {
        assertFalse(ArchiveNameEncodingPrompt(Fragment()).request(request()))
    }

    @Test fun cancellationCannotDismissAReattachedRequest() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val parent = Fragment()
            host.supportFragmentManager.commitNow { add(parent, "parent") }
            val prompt = ArchiveNameEncodingPrompt(parent)
            val job = host.lifecycleScope.launch(start = CoroutineStart.UNDISPATCHED) {
                prompt.request(request())
            }
            parent.childFragmentManager.executePendingTransactions()
            val dialog = parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingDialogFragment>().single()
            val oldToken = dialog.requestToken!!
            dialog.setRequestListener(oldToken + 1) {}
            job.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.isAdded)
            dialog.requireDialog().cancel()
        }
    }

    @Test fun theBackgroundActionSurvivesIntentParcelingAndReturnsTheDecision() {
        var result: Boolean? = null
        val action = request().getUserAction(object : Continuation<Boolean> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(value: Result<Boolean>) { result = value.getOrThrow() }
        }, RuntimeEnvironment.getApplication())
        val parcel = Parcel.obtain()
        val restored = try {
            action.intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
        assertEquals(ArchiveNameEncodingDialogActivity::class.java.name, restored.component!!.className)
        val args = restored.extras!!.getArgs<ArchiveNameEncodingDialogFragment.Args>()
        assertEquals(target, args.path)
        assertEquals("写真.jpg", args.repairedName)
        args.listener(true)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(true, result)
    }

    @Test fun aDelayedBackgroundRequestKeepsTheRevisionOfItsOriginalSuggestion() {
        val error = request()
        target.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("UTF-8"))
        val action = error.getUserAction(object : Continuation<Boolean> {
            override val context = EmptyCoroutineContext
            override fun resumeWith(result: Result<Boolean>) {}
        }, RuntimeEnvironment.getApplication())
        val args = action.intent.extras!!.getArgs<ArchiveNameEncodingDialogFragment.Args>()
        assertEquals(0L, args.expectedRevision)
    }

    @Test fun theDecisionSurvivesRefreshAndDownloadCompletionHandoff() {
        val source = Paths.get("/tmp/encoding-${java.util.UUID.randomUUID()}.zip.part")
        val root = source.createArchiveRootPath()
        root.archiveResolveNameEncoding("windows-31j")
        root.archiveRefresh()
        assertEquals(Charset.forName("windows-31j"), root.archiveFileNameCharset)
        val finalFile = source.resolveSibling("${source.fileName}.zip")
        val replacement = prepareArchiveSourceReplacement(listOf(root), source, finalFile)
        val finalRoot = replacement.map(root)
        assertTrue(finalRoot.archiveHasNameEncodingDecision)
        assertEquals(Charset.forName("windows-31j"), finalRoot.archiveFileNameCharset)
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

    @Test fun previewKeepsExactNamesAndDetailsAreOptional() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Fragment()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            val request = ArchiveNameEncodingRequiredException(target,
                ArchiveNameEncodingSuggestion("windows-31j", "�T���l.jpg", "日本語/フ\u3099ァイル.jpg"))
            val fragment = ArchiveNameEncodingDialogFragment.showInline(parent, request) {}!!
            parent.childFragmentManager.executePendingTransactions()
            val dialog = fragment.requireDialog()
            assertEquals(request.suggestion.originalName,
                dialog.findViewById<TextView>(R.id.archiveNameEncodingCurrentName).text.toString())
            assertEquals(request.suggestion.repairedName,
                dialog.findViewById<TextView>(R.id.archiveNameEncodingRepairedName).text.toString())
            val details = dialog.findViewById<View>(R.id.archiveNameEncodingDetails)
            assertEquals(View.GONE, details.visibility)
            dialog.findViewById<View>(R.id.archiveNameEncodingDetailsToggle).performClick()
            assertEquals(View.VISIBLE, details.visibility)
        }
    }

    @Test fun settingsCanReopenAfterKeepingNamesAndApplyJapaneseEncoding() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Fragment()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            target.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)
            ArchiveNameEncodingSettingsDialogFragment.show(parent, target)
            parent.childFragmentManager.executePendingTransactions()
            val fragment = parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingSettingsDialogFragment>().single()
            val dialog = fragment.requireDialog() as AlertDialog
            shadowOf(Looper.getMainLooper()).idle()
            dialog.listView.performItemClick(dialog.listView.getChildAt(2), 2, 2)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(Charset.forName("windows-31j"), target.archiveFileNameCharset)
        }
    }

    @Test fun aStaleSettingsDialogCannotOverwriteANewerChoice() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Fragment()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            ArchiveNameEncodingSettingsDialogFragment.show(parent, target)
            parent.childFragmentManager.executePendingTransactions()
            val fragment = parent.childFragmentManager.fragments
                .filterIsInstance<ArchiveNameEncodingSettingsDialogFragment>().single()
            val japanese = ArchiveNameEncodingPolicy.explicit("windows-31j")
            target.archiveApplyNameEncoding(japanese)
            val dialog = fragment.requireDialog() as AlertDialog
            shadowOf(Looper.getMainLooper()).idle()
            dialog.listView.performItemClick(dialog.listView.getChildAt(1), 1, 1)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertEquals(japanese, target.archiveNameEncodingState.policy)
        }
    }

    @Test fun aBusyReaderKeepsConfirmationOpenAndCanBeRetriedAfterRelease() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val parent = Fragment()
            controller.get().supportFragmentManager.commitNow { add(parent, "parent") }
            var result: Boolean? = null
            val fragment = ArchiveNameEncodingDialogFragment.showInline(parent, request()) { result = it }!!
            parent.childFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val dialog = fragment.requireDialog() as AlertDialog
            val lock = target.fileSystem.javaClass.getDeclaredField("lock")
                .apply { isAccessible = true }.get(target.fileSystem) as java.util.concurrent.locks.Lock
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            val reader = executor.submit {
                lock.lock()
                try { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
                finally { lock.unlock() }
            }
            try {
                assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(dialog.isShowing)
                assertTrue(fragment.isAdded)
                assertNull(result)
            } finally {
                release.countDown()
                reader.get(3, java.util.concurrent.TimeUnit.SECONDS)
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS))
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(true, result)
            assertEquals(Charset.forName("windows-31j"), target.archiveFileNameCharset)
        }
    }

    private fun request() = ArchiveNameEncodingRequiredException(
        target, ArchiveNameEncodingSuggestion("windows-31j", "�T���l.jpg", "写真.jpg")
    )

    private class IOExceptionForTest(cause: Throwable) : java.io.IOException(cause)
}
