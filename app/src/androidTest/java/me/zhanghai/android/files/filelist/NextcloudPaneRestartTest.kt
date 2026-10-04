/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.content.Intent
import android.os.NetworkOnMainThreadException
import android.test.InstrumentationTestCase
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.net.URI
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java8.nio.file.Paths
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.NextcloudCredentialEncryption
import me.zhanghai.android.files.storage.NextcloudServer
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.valueCompat

/** Run only on a disposable emulator. The host force-stops and relaunches between these phases. */
@Suppress("DEPRECATION")
class NextcloudPaneRestartTest : InstrumentationTestCase() {
    fun testPrepareSavedOfflineNextcloudPane() {
        val context = instrumentation.targetContext
        val encrypted = NextcloudCredentialEncryption.encrypt(context, UUID.randomUUID().toString())
        val server = NextcloudServer(
            null, "Restart test Nextcloud", "https://127.0.0.1:24479", "restart-user", "restart-user",
            encrypted.ciphertext, encrypted.iv
        )
        val path = server.path.resolve("Documents")
        instrumentation.runOnMainSync {
            Settings.STORAGES.putValue(Settings.STORAGES.valueCompat + server)
            val store = FilePaneStateStore(context)
            val sessionId = FilePaneStateStore.newSessionId()
            store.writeSession(
                sessionId,
                FilePaneSession(listOf(FilePaneDescriptor(0, FileListActivity.createViewIntent(path))), 0, 1)
            )
            store.writePaneState(
                sessionId, 0,
                FileListSavedState(TrailData.of(path), false, "", false, "", fileItemSetOf(), true, true)
            )
            store.writeLatestSessionId(sessionId)
            assertEquals(sessionId, store.readLatestSessionId())
            assertEquals(path, store.readPaneState(sessionId, 0)!!.trailData.currentPath)
        }
        File(context.filesDir, PATH_MARKER).writeText(path.toUri().toString())
    }

    fun testSavedOfflineNextcloudPaneCanLaunchAfterProcessDeath() {
        val context = instrumentation.targetContext
        val expectedPath = Paths.get(URI(File(context.filesDir, PATH_MARKER).readText()))
        val launchIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setClass(context, FileListActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(launchIntent) as FileListActivity
        val completed = CountDownLatch(1)
        var result: Stateful<List<FileItem>>? = null
        val observer = Observer<Stateful<List<FileItem>>> { state ->
            if (state !is me.zhanghai.android.files.util.Loading) {
                result = state
                completed.countDown()
            }
        }
        var viewModel: FileListViewModel? = null
        try {
            instrumentation.runOnMainSync {
                val fragment = activity.supportFragmentManager
                    .findFragmentById(android.R.id.content) as FileListFragment
                viewModel = ViewModelProvider(fragment)[FileListViewModel::class.java]
                assertEquals(expectedPath, viewModel!!.currentPath)
                assertNull(viewModel!!.rawVaultScope)
                viewModel!!.fileListLiveData.observeForever(observer)
            }
            assertTrue("Offline directory load did not settle", completed.await(20, TimeUnit.SECONDS))
            assertTrue("An offline connection should appear as a list error", result is Failure)
            var cause: Throwable? = (result as Failure).throwable
            repeat(16) {
                assertFalse("Network access was attempted on the UI thread", cause is NetworkOnMainThreadException)
                cause = cause?.cause
            }
            instrumentation.runOnMainSync {
                assertEquals(expectedPath, viewModel!!.currentPath)
                assertFalse(activity.isFinishing)
            }
        } finally {
            instrumentation.runOnMainSync {
                viewModel?.fileListLiveData?.removeObserver(observer)
                activity.finish()
            }
        }
    }

    companion object {
        private const val PATH_MARKER = "nextcloud-pane-restart-path.txt"
    }
}
