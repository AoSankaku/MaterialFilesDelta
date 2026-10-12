/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import java.time.Duration
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filejob.FileJobProgress
import me.zhanghai.android.files.filejob.FileJobProgressSnapshot
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "w360dp-h640dp")
@LooperMode(LooperMode.Mode.PAUSED)
class FileMoveProgressViewTest {
    class HostActivity : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun pauseAnimationFrames() {
        // Process progress deliveries without auto-advancing into endless animation frames.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
    }

    @After
    fun tearDown() {
        FileJobProgress.remove(101)
        FileJobProgress.remove(102)
        drainMainThread()
    }

    @Test
    fun progressReservesListAndFabSpaceAndRestoresItOnCompletion() {
        withLayout { _, root, strip ->
            val list = root.findViewById<View>(R.id.swipeRefreshLayout)
            val fab = root.findViewById<View>(R.id.speedDialView)
            val initialMargin = bottomMargin(fab)
            assertEquals(View.GONE, strip.visibility)

            FileJobProgress.register(snapshot())
            drainMainThread()
            measureAndLayout(root)

            assertEquals(View.VISIBLE, strip.visibility)
            assertTrue(strip.height > 0)
            assertEquals(strip.height + bottomMargin(strip), bottomMargin(list))
            assertEquals(initialMargin + strip.height, bottomMargin(fab))
            assertTrue(list.bottom <= strip.top)
            assertFalse(strip.isClickable)
            assertFalse(strip.isFocusable)

            FileJobProgress.update(snapshot(max = 100, progress = 45, indeterminate = false))
            drainMainThread()
            val progress = strip.findViewById<ProgressBar>(R.id.transferProgress)
            assertFalse(progress.isIndeterminate)
            assertEquals(45, progress.progress)

            FileJobProgress.remove(101)
            drainMainThread()
            measureAndLayout(root)
            assertEquals(View.GONE, strip.visibility)
            assertEquals(0, bottomMargin(list))
            assertEquals(initialMargin, bottomMargin(fab))
        }
    }

    @Test
    fun mobileDrawerCoversPaneProgress() {
        withLayout { _, root, strip ->
            val drawer = root.findViewById<ViewGroup>(R.id.drawerLayout)
            val navigation = root.findViewById<View>(R.id.navigationFragment)
            assertSame(root.findViewById(R.id.contentLayout), strip.parent)
            var paneChild: View = strip
            while (paneChild.parent !== drawer) paneChild = paneChild.parent as View
            assertTrue(drawer.indexOfChild(navigation) > drawer.indexOfChild(paneChild))
            assertEquals(0f, strip.elevation)
        }
    }

    @Test
    @Config(qualifiers = "sw600dp-w960dp-h600dp-land")
    fun tabletProgressStaysInsideFileContentAlongsideSidebar() {
        withLayout { _, root, strip ->
            val content = root.findViewById<View>(R.id.contentLayout)
            val drawer = root.findViewById<ViewGroup>(R.id.persistentDrawerLayout)
            assertSame(content, strip.parent)
            assertSame(drawer, content.parent)
            FileJobProgress.register(snapshot())
            drainMainThread()
            measureAndLayout(root)
            val list = root.findViewById<View>(R.id.swipeRefreshLayout)
            assertTrue("List bottom ${list.bottom}, strip top ${strip.top}, " +
                "strip height ${strip.height}, list margin ${bottomMargin(list)}, " +
                "strip margin ${bottomMargin(strip)}", list.bottom <= strip.top)
        }
    }

    @Test
    fun concurrentMovesStayCompactAndNextJobRemainsAfterFirstCompletes() {
        withLayout { activity, root, strip ->
            FileJobProgress.register(snapshot())
            FileJobProgress.register(snapshot(id = 102, title = "Second move"))
            drainMainThread()
            measureAndLayout(root)
            assertEquals(activity.getString(R.string.file_move_progress_multiple_format, 2),
                strip.findViewById<TextView>(R.id.titleText).text.toString())
            assertTrue(strip.height < root.height / 4)

            FileJobProgress.remove(101)
            drainMainThread()
            assertEquals(View.VISIBLE, strip.visibility)
            assertEquals("Second move", strip.findViewById<TextView>(R.id.titleText).text.toString())
        }
    }

    @Test
    fun stoppedScreenReceivesLatestProgressOnReturn() {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.layoutInflater.inflate(R.layout.file_list_fragment, null)
            val strip = root.findViewById<FileMoveProgressView>(R.id.fileMoveProgress)
            strip.bind(activity, root.findViewById(R.id.swipeRefreshLayout),
                root.findViewById(R.id.speedDialView))
            controller.pause().stop()
            FileJobProgress.register(snapshot())
            drainMainThread()
            assertEquals(View.GONE, strip.visibility)
            controller.start().resume()
            assertEquals(View.VISIBLE, strip.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun withLayout(block: (HostActivity, View, FileMoveProgressView) -> Unit) {
        val controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.layoutInflater.inflate(R.layout.file_list_fragment, null)
            activity.setContentView(root)
            val strip = root.findViewById<FileMoveProgressView>(R.id.fileMoveProgress)
            strip.bind(activity, root.findViewById(R.id.swipeRefreshLayout),
                root.findViewById(R.id.speedDialView))
            root.dispatchApplyWindowInsets(checkNotNull(WindowInsetsCompat.Builder()
                .setSystemWindowInsets(Insets.of(0, 0, 0, 24)).build().toWindowInsets()))
            measureAndLayout(root)
            block(activity, root, strip)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun snapshot(id: Int = 101, title: String = "Moving files", max: Int = 0,
        progress: Int = 0, indeterminate: Boolean = true) =
        FileJobProgressSnapshot(id, title, null, max, progress, indeterminate)

    private fun bottomMargin(view: View) =
        (view.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin

    private fun measureAndLayout(root: View) {
        val metrics = root.resources.displayMetrics
        repeat(2) {
            forceLayoutTree(root)
            root.measure(View.MeasureSpec.makeMeasureSpec(metrics.widthPixels, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(metrics.heightPixels, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, root.measuredWidth, root.measuredHeight)
        }
    }

    private fun forceLayoutTree(view: View) {
        view.forceLayout()
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) forceLayoutTree(view.getChildAt(index))
        }
    }

    // A window traversal can hold a sync barrier in front of Handler deliveries. Advance one
    // frame to release it, while keeping the indeterminate animation bounded.
    private fun drainMainThread() =
        shadowOf(android.os.Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
}
