/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import androidx.lifecycle.Lifecycle
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.FileListFragment
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultCreator

@Suppress("DEPRECATION")
class VaultMediaBackNavigationTest : InstrumentationTestCase() {
    fun testClosingImageAndVideoReturnsToSameUnlockedVaultPane() {
        val context = instrumentation.targetContext
        val directory = File(checkNotNull(context.externalCacheDir), "media-back-${UUID.randomUUID()}")
        assertTrue(directory.mkdir())
        val autoLandscape = onMain {
            Settings.VIDEO_AUTO_LANDSCAPE.valueCompat.also {
                Settings.VIDEO_AUTO_LANDSCAPE.putValue(false)
            }
        }
        try {
            LocalStore(LocalDocumentTree(directory.path)).use { store ->
                val password = "media-back-fixture-password".toCharArray()
                val session = try {
                    VaultCreator.create(store, password)
                } finally {
                    password.fill('\u0000')
                }
                session.use {
                    val folderName = "preview-folder"
                    val image = "image.png"
                    val video = "outside-preview.mp4"
                    session.createDirectory("", folderName)
                    val directoryId = session.list("").single { it.name == folderName }.directoryId
                    for (name in listOf(image, video)) {
                        val contents = instrumentation.context.assets.open(name).use { it.readBytes() }
                        session.writeNew(directoryId, name, contents)
                    }

                    val physical = Paths.get(directory.path)
                    val owner = CryptomatorSessions.forApplication(context.applicationContext as Application)
                    val entry = checkNotNull(onMain {
                        owner.create(physical, session, store, AutoLockSettings.DEFAULT_SECONDS, null)
                    })
                    var listActivity: FileListActivity? = null
                    try {
                        val folder = CryptomatorFileSystemProvider.mount(physical, entry).resolve(folderName)
                        val list = instrumentation.startActivitySync(
                            FileListActivity.createViewIntent(folder)
                                .setClass(context, FileListActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ) as FileListActivity
                        listActivity = list
                        await("The vault file pane did not open") {
                            val pane = list.filePane
                            pane != null && pane.isResumed && pane.isPaneInitialized &&
                                pane.currentPath == folder
                        }
                        val pane = onMain { checkNotNull(list.filePane) }
                        repeat(2) {
                            openAndClose(pane, folder.resolve(image)) {
                                it.onBackPressedDispatcher.onBackPressed()
                            }
                            assertReturnedToVault(list, pane, folder, entry)
                            openAndClose(pane, folder.resolve(video), checkPlayback = true) {
                                assertTrue(it.onSupportNavigateUp())
                            }
                            assertReturnedToVault(list, pane, folder, entry)
                        }
                        onMain {
                            context.startActivity(Intent(Intent.ACTION_MAIN)
                                .addCategory(Intent.CATEGORY_HOME)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }
                        await("The file list did not stop after returning to Home") {
                            !list.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                        }
                        // Wait past the old immediate-lock threshold after the activity stopped.
                        SystemClock.sleep(1_500L)
                        onMain {
                            assertTrue("Returning to Home locked the vault", entry.isUsable)
                            assertFalse(folder.isLockedCryptomatorPath)
                        }
                        Files.newInputStream(folder.resolve(image)).use { input ->
                            assertTrue("The vault file was unreadable on Home", input.read() >= 0)
                        }
                        onMain { owner.onTaskRemoved() }
                        await("Removing the task did not lock the vault") {
                            entry.revoked && folder.isLockedCryptomatorPath
                        }
                        assertEquals(CryptomatorSessions.LockReason.MANUAL, entry.lockReason)
                    } finally {
                        onMain {
                            listActivity?.finish()
                            owner.revoke(entry, false)
                        }
                        instrumentation.waitForIdleSync()
                    }
                }
            }
        } finally {
            onMain { Settings.VIDEO_AUTO_LANDSCAPE.putValue(autoLandscape) }
            directory.deleteRecursively()
        }
    }

    private val FileListActivity.filePane: FileListFragment?
        get() = supportFragmentManager.findFragmentById(android.R.id.content) as? FileListFragment

    private fun openAndClose(
        pane: FileListFragment,
        path: Path,
        checkPlayback: Boolean = false,
        close: (ImageViewerActivity) -> Unit
    ) {
        val item = path.loadFileItem()
        val monitor = instrumentation.addMonitor(ImageViewerActivity::class.java.name, null, false)
        var viewer: ImageViewerActivity? = null
        try {
            onMain { pane.openFile(item) }
            val opened = instrumentation.waitForMonitorWithTimeout(monitor, 10_000L)
                as? ImageViewerActivity ?: error("The vault media viewer did not open")
            viewer = opened
            await("The viewer did not show the selected file") {
                opened.hasWindowFocus() && opened.title.toString() == path.fileName.toString()
            }
            var player: VideoPlaybackView? = null
            if (checkPlayback) {
                await("The playing vault video did not keep the screen awake") {
                    player = findPlayingVideo(opened.window.decorView)
                    player?.keepScreenOn == true
                }
            }
            onMain { close(opened) }
            await("The media viewer did not close") { opened.isFinishing || opened.isDestroyed }
            player?.let { playingView ->
                await("Closing the vault video did not release its screen-on flag") {
                    !playingView.keepScreenOn
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            onMain { viewer?.takeUnless { it.isFinishing }?.finish() }
        }
    }

    private fun findPlayingVideo(view: View): VideoPlaybackView? {
        if (view is VideoPlaybackView && view.isPlaying) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findPlayingVideo(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun assertReturnedToVault(
        list: FileListActivity,
        pane: FileListFragment,
        folder: Path,
        entry: CryptomatorSessions.Entry
    ) {
        await("Closing the viewer did not resume the file list") {
            list.filePane?.let { it.isResumed && it.isPaneInitialized } == true
        }
        onMain {
            assertSame("Closing the viewer changed the active pane", pane, list.filePane)
            assertTrue("Closing the viewer locked the vault", entry.isUsable)
            assertFalse(folder.isLockedCryptomatorPath)
            assertEquals("Closing the viewer changed the active folder", folder, pane.currentPath)
        }
    }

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
