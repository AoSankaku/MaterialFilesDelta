/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.sync

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.system.Os
import android.test.InstrumentationTestCase
import android.view.ViewGroup
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java8.nio.file.Paths
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.viewer.image.ImageViewerFragment
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity
import org.videolan.libvlc.MediaPlayer

/** Native VLC/Coil checks against small, disposable media fixtures. */
class SyncMediaPreviewDeviceTest : InstrumentationTestCase() {
    private lateinit var root: File
    private val activities = mutableListOf<Activity>()
    override fun setUp() {
        super.setUp()
        root = File(instrumentation.targetContext.cacheDir, "media-inspect-${UUID.randomUUID()}").apply { mkdirs() }
        // Sync accepts physical roots, while Android's cacheDir can use a symlink alias.
        root = File(CryptomatorVault.resolveRealPath(Paths.get(root.toURI())).toString())
    }
    override fun tearDown() {
        try {
            instrumentation.runOnMainSync { activities.asReversed().forEach { it.finish() } }
            instrumentation.waitForIdleSync()
            check(root.canonicalPath.startsWith(instrumentation.targetContext.cacheDir.canonicalPath + File.separator))
            root.deleteRecursively()
        } finally { super.tearDown() }
    }

    fun testMp3AndVideoDecodeSamplesWithTheBundledVlc() {
        for (name in listOf("tone.mp3", "sample.mp4")) {
            val file = fixture(name)
            val result = inspect(file)
            assertEquals("Native decoder failed for $name: $result", SyncMediaInspectionStatus.SAMPLE_OK, result.status)
            assertEquals(entry(file).digest, result.actualDigest)
        }
    }

    fun testInvalidAudioAndVideoReportDecodeFailure() {
        for (extension in listOf("mp3", "mp4")) {
            val file = File(root, "broken.$extension").apply { writeBytes(byteArrayOf(0, 1, 2, 3, 4)) }
            assertEquals("Invalid $extension was accepted", SyncMediaInspectionStatus.DECODE_FAILED, inspect(file).status)
        }
    }

    fun testImageDecodeFailureAndChangedHashAreDistinct() {
        val valid = png("valid.png")
        val expected = entry(valid)
        assertEquals(SyncMediaInspectionStatus.SAMPLE_OK, inspect(valid).status)
        val invalid = File(root, "broken.png").apply { writeBytes(valid.readBytes().copyOf(20)) }
        assertEquals(SyncMediaInspectionStatus.DECODE_FAILED, inspect(invalid).status)
        valid.writeBytes(byteArrayOf(1, 2, 3, 4))
        val stale = runBlocking { SyncMediaInspector.inspect(instrumentation.targetContext,
            root.toURI().toString(), valid.name, expected) }
        assertEquals(SyncMediaInspectionStatus.CHANGED, stale.status)
        assertEquals(entry(valid).digest, stale.actualDigest)
    }

    fun testAudioPreviewPlaysInsideAppAndReleasesThePlayerOnStop() {
        val file = fixture("tone.mp3")
        val path = Paths.get(file.toURI())
        val intent = SyncPreviewIntents.create(instrumentation.targetContext, path, false)
        assertEquals(VideoPreviewActivity::class.java.name, intent.component!!.className)
        val activity = launch(intent)
        var view: VideoPlaybackView? = null
        instrumentation.runOnMainSync {
            view = (activity.findViewById<ViewGroup>(android.R.id.content)).getChildAt(0) as VideoPlaybackView
        }
        val playerField = VideoPlaybackView::class.java.getDeclaredField("mediaPlayer").apply { isAccessible = true }
        await("MP3 playback did not advance") {
            var playing = false
            instrumentation.runOnMainSync {
                val player = playerField.get(view) as? MediaPlayer
                playing = player?.isPlaying == true && player.time > 150
            }
            playing
        }
        instrumentation.runOnMainSync {
            assertTrue(view!!.areControlsVisible)
            assertTrue(view!!.getPlaybackSnapshot().positionMs > 0)
            activity.finish()
        }
        await("Stopped preview retained its native player") {
            var released = false
            instrumentation.runOnMainSync { released = playerField.get(view) == null }
            released
        }
    }

    fun testReadOnlyImagePreviewRejectsDeletion() {
        val file = png("preview.png")
        val activity = launch(SyncPreviewIntents.create(instrumentation.targetContext, Paths.get(file.toURI()), false))
            as ImageViewerActivity
        await("Image fragment did not become ready") {
            var ready = false
            instrumentation.runOnMainSync {
                ready = activity.supportFragmentManager.findFragmentById(android.R.id.content) is ImageViewerFragment
            }
            ready
        }
        instrumentation.runOnMainSync {
            val fragment = activity.supportFragmentManager.findFragmentById(android.R.id.content) as ImageViewerFragment
            fragment.delete(Paths.get(file.toURI()), false)
        }
        assertTrue("Read-only preview deleted the compared file", file.exists())
    }

    fun testRootReplacementAfterHashNeverReachesTheDecoder() {
        val nested = File(root, "nested").apply { mkdirs() }
        val file = File(nested, "sample.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val expected = entry(file)
        val movedRoot = File(root.parentFile, "${root.name}-original")
        var replaced = false
        var decoded = false
        try {
            val result = runBlocking {
                SyncMediaInspector.inspectWithDecoder(instrumentation.targetContext,
                    root.toURI().toString(), "nested/sample.png", expected,
                    onBytes = {
                        if (!replaced) {
                            assertTrue(root.renameTo(movedRoot))
                            Os.symlink(movedRoot.path, root.path)
                            replaced = true
                        }
                    },
                    sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                        decoded = true
                        SyncMediaInspectionStatus.SAMPLE_OK
                    })
            }
            assertTrue(replaced)
            assertTrue(result.status == SyncMediaInspectionStatus.CHANGED ||
                result.status == SyncMediaInspectionStatus.UNREADABLE)
            assertFalse("A replaced root reached the decoder", decoded)
        } finally {
            if (replaced) assertTrue(root.delete())
            if (movedRoot.exists()) assertTrue(movedRoot.renameTo(root))
        }
    }

    private fun fixture(name: String): File = File(root, name).apply {
        instrumentation.context.assets.open("media-preview/$name").use { input -> outputStream().use { input.copyTo(it) } }
    }
    private fun png(name: String): File = File(root, name).apply {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        try { outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        finally { bitmap.recycle() }
    }
    private fun entry(file: File): SyncEntry = SyncEntry(false, file.length(),
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) })
    private fun inspect(file: File): SyncMediaInspectionResult = runBlocking {
        SyncScanner.validateRoot(Paths.get(root.toURI()))
        SyncMediaInspector.inspect(instrumentation.targetContext, root.toURI().toString(), file.name, entry(file))
    }
    private fun launch(intent: Intent): Activity = instrumentation.startActivitySync(
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)).also { activities += it; instrumentation.waitForIdleSync() }
    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 12_000
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        fail(message)
    }
}
