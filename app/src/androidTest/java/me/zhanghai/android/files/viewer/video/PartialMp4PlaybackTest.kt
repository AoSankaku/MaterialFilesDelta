/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.content.Intent
import android.os.SystemClock
import android.system.Os
import android.test.InstrumentationTestCase
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat

class PartialMp4PlaybackTest : InstrumentationTestCase() {
    fun testMissingIndexShowsReasonAndStartsAfterAppend() {
        withPartialVideo("moov-end.mp4") { player, fixture ->
            awaitRetry(player, R.string.video_partial_index_missing)
            assertEquals("No video should play before the MP4 index arrives", 0L,
                onMain { player.getPlaybackSnapshot().positionMs })
            fixture.appendTail()
            await("Playback did not start automatically after the index arrived") {
                if (player.isPlaying && snapshotPosition(player) > 250L && !retryVisible(player)) Unit else null
            }
        }
    }

    fun testPartialPlaybackResumesNearItsLastPositionAfterAppend() {
        withPartialVideo("moov-start.mp4") { player, fixture ->
            val stoppedAt = awaitPlayablePrefixEnd(player)
            fixture.appendTail()
            awaitResumedPlayback(player, stoppedAt)
        }
    }

    fun testCompletionRenameFollowsOnlyTheOriginalFile() {
        withPartialVideo("moov-start.mp4") { player, fixture ->
            val stoppedAt = awaitPlayablePrefixEnd(player)
            val original = Os.stat(fixture.partial.absolutePath)
            fixture.complete.writeBytes(fixture.contents)
            val unrelated = Os.stat(fixture.complete.absolutePath)
            assertTrue("The same-named complete file must be a different inode",
                original.st_dev != unrelated.st_dev || original.st_ino != unrelated.st_ino)
            assertTrue(fixture.partial.renameTo(fixture.finishing))

            // The final name points to another inode until the downloader's rename is complete.
            val deadline = SystemClock.elapsedRealtime() + 3_000L
            while (SystemClock.elapsedRealtime() < deadline) {
                onMain {
                    assertTrue("The viewer followed a different inode with the expected name",
                        retryVisible(player) && !player.isPlaying)
                }
                SystemClock.sleep(80)
            }

            fixture.appendTail(fixture.finishing)
            assertTrue(fixture.complete.delete())
            assertTrue(fixture.finishing.renameTo(fixture.complete))
            val completed = Os.stat(fixture.complete.absolutePath)
            assertEquals(original.st_dev, completed.st_dev)
            assertEquals(original.st_ino, completed.st_ino)
            awaitResumedPlayback(player, stoppedAt)
        }
    }

    private fun awaitPlayablePrefixEnd(player: VideoPlaybackView): Long {
        await("A fast-start MP4 prefix should play before the download is complete") {
            if (player.isPlaying && snapshotPosition(player) > 500L) Unit else null
        }
        awaitRetry(player, R.string.video_partial_data_needed)
        val stoppedAt = onMain { snapshotPosition(player) }
        assertTrue("Partial EOF jumped away from the playable interval: $stoppedAt ms",
            stoppedAt in 900L..3_300L)
        return stoppedAt
    }

    private fun awaitResumedPlayback(player: VideoPlaybackView, stoppedAt: Long) {
        val resumedAt = await("The enlarged file did not resume automatically") {
            val position = snapshotPosition(player)
            position.takeIf { player.isPlaying && !retryVisible(player) && position > 100L }
        }
        assertTrue("Playback resumed at $resumedAt ms instead of near $stoppedAt ms",
            resumedAt in (stoppedAt - 700L)..(stoppedAt + 1_000L))
        await("Playback did not continue beyond the old end of the download") {
            val position = snapshotPosition(player)
            if (player.isPlaying && position > 100L) {
                assertTrue("After reopening playback fell back to $position ms",
                    position >= stoppedAt - 700L)
            }
            if (player.isPlaying && position >= stoppedAt + 350L) Unit else null
        }
    }

    private fun withPartialVideo(
        assetName: String, verify: (player: VideoPlaybackView, fixture: DownloadFixture) -> Unit
    ) {
        val context = instrumentation.targetContext
        val asset = instrumentation.context.assets.open("partial-mp4-playback/$assetName").use {
            it.readBytes()
        }
        val fixtureDirectory = File(context.cacheDir, "partial-video-${UUID.randomUUID()}")
        assertTrue(fixtureDirectory.mkdir())
        val fixture = DownloadFixture(fixtureDirectory, asset)
        val autoLandscape = onMain {
            Settings.VIDEO_AUTO_LANDSCAPE.valueCompat.also { Settings.VIDEO_AUTO_LANDSCAPE.putValue(false) }
        }
        try {
            fixture.writePrefix()
            val intent = VideoPreviewActivity.createIntent(
                context, Paths.get(fixture.partial.canonicalPath), "video/mp4".asMimeType()
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = instrumentation.startActivitySync(intent) as VideoPreviewActivity
            try {
                val player = await("The video activity did not attach its player") {
                    findPlaybackView(activity.window.decorView)
                }
                verify(player, fixture)
            } finally {
                onMain { activity.finish() }
                await("The video activity did not finish") { Unit.takeIf { activity.isDestroyed } }
            }
        } finally {
            onMain { Settings.VIDEO_AUTO_LANDSCAPE.putValue(autoLandscape) }
            fixtureDirectory.listFiles()?.forEach { assertTrue(it.delete()) }
            assertTrue(fixtureDirectory.delete())
        }
    }

    private fun awaitRetry(player: VideoPlaybackView, reason: Int) {
        val expected = player.context.getString(reason)
        await("Expected a visible Retry action and the explanation: $expected") {
            val message = player.findViewById<TextView>(R.id.error_message)
            if (message.isShown && message.text.toString() == expected && retryVisible(player)) Unit
            else null
        }
    }

    private fun retryVisible(player: VideoPlaybackView): Boolean {
        val action = player.findViewById<TextView>(R.id.error_action)
        return action.isShown && action.isEnabled && action.text.toString() == player.context.getString(R.string.retry)
    }

    private fun snapshotPosition(player: VideoPlaybackView) = player.getPlaybackSnapshot().positionMs

    private fun findPlaybackView(root: View): VideoPlaybackView? {
        if (root is VideoPlaybackView) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findPlaybackView(root.getChildAt(index))?.let { return it }
            }
        }
        return null
    }

    private fun <T : Any> await(message: String, query: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 15_000L
        while (SystemClock.elapsedRealtime() < deadline) {
            onMain(query)?.let { return it }
            SystemClock.sleep(35)
        }
        error(message)
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private class DownloadFixture(directory: File, val contents: ByteArray) {
        val partial = File(directory, "video.mp4.part")
        val complete = File(directory, "video.mp4")
        val finishing = File(directory, "finishing")
        private val downloadedBytes = contents.size * 3 / 5

        fun writePrefix() {
            partial.outputStream().use { it.write(contents, 0, downloadedBytes) }
        }

        fun appendTail(target: File = partial) {
            check(target.length() == downloadedBytes.toLong()) { "The test source changed before append" }
            FileOutputStream(target, true).use {
                it.write(contents, downloadedBytes, contents.size - downloadedBytes)
            }
            check(target.length() == contents.size.toLong()) { "The file did not reach its complete size" }
        }
    }
}
