/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import me.zhanghai.android.files.viewer.image.ImageViewerActivity

class VideoBrightnessRotationTest : InstrumentationTestCase() {
    fun testBothViewerWindowsRetainBrightnessThroughTwoRotations() {
        val context = instrumentation.targetContext
        val application = context.applicationContext as Application
        val file = File.createTempFile("rotation-video-", ".mp4", checkNotNull(context.getExternalFilesDir(null)))
        val autoLandscape = onMain {
            Settings.VIDEO_AUTO_LANDSCAPE.valueCompat.also { Settings.VIDEO_AUTO_LANDSCAPE.putValue(false) }
        }
        try {
            file.outputStream().use { output ->
                instrumentation.context.assets.open("outside-preview.mp4").use { it.copyTo(output) }
            }
            val path = Paths.get(file.canonicalPath)
            val gallery = Intent(context, ImageViewerActivity::class.java).apply {
                ImageViewerActivity.putExtras(this, listOf(path), 0, listOf("video/mp4"))
            }
            val preview = VideoPreviewActivity.createIntent(context, path, "video/mp4".asMimeType())
            verifyRotations(application, gallery)
            verifyRotations(application, preview)
        } finally {
            onMain { Settings.VIDEO_AUTO_LANDSCAPE.putValue(autoLandscape) }
            assertTrue(file.delete())
        }
    }

    private fun verifyRotations(application: Application, intent: Intent) {
        val lifecycle = ResumedViewer(checkNotNull(intent.component).className)
        onMain { application.registerActivityLifecycleCallbacks(lifecycle) }
        try {
            instrumentation.startActivitySync(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            var viewer = awaitViewer(lifecycle)
            val baseline = onMain { viewer.activity.window.attributes.screenBrightness }
            val adjusted = onMain {
                adjustBrightness(viewer.player)
                viewer.activity.window.attributes.screenBrightness
            }
            assertTrue("Brightness gesture did not set a window adjustment", adjusted in 0f..1f && adjusted != baseline)

            repeat(2) {
                val previous = viewer.activity
                val nextOrientation = onMain {
                    val currentOrientation = previous.resources.configuration.orientation
                    val rotate = checkNotNull(findView(viewer.player) {
                        it.contentDescription == previous.getString(R.string.video_controls_rotate)
                    })
                    assertTrue(rotate.performClick())
                    if (currentOrientation == Configuration.ORIENTATION_LANDSCAPE) {
                        Configuration.ORIENTATION_PORTRAIT
                    } else {
                        Configuration.ORIENTATION_LANDSCAPE
                    }
                }
                viewer = awaitViewer(lifecycle, previous, nextOrientation)
                assertEquals("Adjusted brightness after rotating ${lifecycle.activityName}", adjusted,
                    onMain { viewer.activity.window.attributes.screenBrightness }, 0.001f)
            }

            finish(viewer.activity)
            assertEquals("Finishing the viewer restores its original brightness", baseline,
                onMain { viewer.activity.window.attributes.screenBrightness }, 0.001f)
        } finally {
            onMain { application.unregisterActivityLifecycleCallbacks(lifecycle) }
            lifecycle.current?.takeUnless { it.isDestroyed }?.let(::finish)
        }
    }

    private fun awaitViewer(
        lifecycle: ResumedViewer, previous: Activity? = null, orientation: Int? = null
    ): Viewer = waitFor("Video did not become ready in ${lifecycle.activityName}") {
        val activity = lifecycle.current ?: return@waitFor null
        if (activity === previous || activity.isDestroyed || !activity.hasWindowFocus() ||
            (orientation != null && activity.resources.configuration.orientation != orientation)
        ) return@waitFor null
        val player = findView(activity.window.decorView) { it is VideoPlaybackView } as? VideoPlaybackView
            ?: return@waitFor null
        if (!prepared.getBoolean(player) || player.width <= 0 || player.height <= 0) return@waitFor null
        Viewer(activity, player)
    }

    private fun adjustBrightness(player: VideoPlaybackView) {
        val x = player.width * 0.25f
        val startY = player.height * 0.60f
        val endY = player.height * 0.32f
        val surface = gestureSurface.get(player) as View
        val startTime = SystemClock.uptimeMillis()
        val moves = listOf(MotionEvent.ACTION_DOWN to startY, MotionEvent.ACTION_MOVE to endY, MotionEvent.ACTION_UP to endY)
        moves.forEachIndexed { index, (action, y) ->
            val event = MotionEvent.obtain(startTime, startTime + index * 60, action, x, y, 0)
            try {
                assertTrue(surface.dispatchTouchEvent(event))
            } finally {
                event.recycle()
            }
        }
    }

    private fun finish(activity: Activity) {
        onMain { activity.finish() }
        waitFor("Viewer did not finish") { true.takeIf { activity.isDestroyed } }
    }

    private fun findView(root: View, matches: (View) -> Boolean): View? {
        if (matches(root)) return root
        if (root is ViewGroup) {
            for (index in 0 until root.childCount) {
                findView(root.getChildAt(index), matches)?.let { return it }
            }
        }
        return null
    }

    private fun <T : Any> waitFor(message: String, query: () -> T?): T {
        val deadline = SystemClock.elapsedRealtime() + 15_000
        while (SystemClock.elapsedRealtime() < deadline) {
            onMain(query)?.let { return it }
            SystemClock.sleep(50)
        }
        error(message)
    }

    private fun <T> onMain(block: () -> T): T {
        val result = AtomicReference<Result<T>>()
        instrumentation.runOnMainSync { result.set(runCatching(block)) }
        return result.get().getOrThrow()
    }

    private data class Viewer(val activity: Activity, val player: VideoPlaybackView)

    private class ResumedViewer(val activityName: String) : Application.ActivityLifecycleCallbacks {
        @Volatile var current: Activity? = null
            private set

        override fun onActivityResumed(activity: Activity) {
            if (activity.javaClass.name == activityName) current = activity
        }

        override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
        override fun onActivityStarted(activity: Activity) = Unit
        override fun onActivityPaused(activity: Activity) = Unit
        override fun onActivityStopped(activity: Activity) = Unit
        override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
        override fun onActivityDestroyed(activity: Activity) = Unit
    }

    companion object {
        private val prepared = VideoPlaybackView::class.java.getDeclaredField("hasPrepared").apply { isAccessible = true }
        private val gestureSurface = VideoPlaybackView::class.java.getDeclaredField("gestureSurface").apply { isAccessible = true }
    }
}
