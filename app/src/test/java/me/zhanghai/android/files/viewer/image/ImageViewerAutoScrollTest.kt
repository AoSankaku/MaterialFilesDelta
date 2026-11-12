/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.Intent
import android.os.Looper
import android.widget.EditText
import androidx.appcompat.view.menu.MenuBuilder
import androidx.viewpager2.widget.ViewPager2
import java.util.concurrent.TimeUnit
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "night")
@LooperMode(LooperMode.Mode.PAUSED)
class ImageViewerAutoScrollTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
    }

    @Test fun advancesOnlyAfterTheChosenSecondsAndStopsWhenTheViewerPauses() {
        viewer("one.jpg", "two.jpg", "three.jpg").use { controller ->
            val activity = controller.get()
            val pager = pager(activity)
            fragment(activity).startImageAutoScroll(2)
            assertTrue(pager.keepScreenOn)
            shadowOf(Looper.getMainLooper()).idleFor(1999, TimeUnit.MILLISECONDS)
            assertEquals(0, pager.currentItem)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS)
            assertEquals(1, pager.currentItem)
            controller.pause().stop()
            assertFalse(pager.keepScreenOn)
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            assertEquals(1, pager.currentItem)
        }
    }

    @Test fun reachingTheLastImageStopsAndRestoresTheStartMenuItem() {
        viewer("one.jpg", "two.jpg").use { controller ->
            val activity = controller.get()
            fragment(activity).startImageAutoScroll(1)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(1, pager(activity).currentItem)
            assertFalse(pager(activity).keepScreenOn)
            val item = menu(activity).findItem(R.id.action_image_auto_scroll)
            assertTrue(item.isVisible)
            assertFalse(item.isEnabled)
            shadowOf(Looper.getMainLooper()).idleFor(10, TimeUnit.SECONDS)
            assertEquals(1, pager(activity).currentItem)
        }
    }

    @Test fun automaticPagingStopsBeforeAVideoAndDoesNotStartIt() {
        viewer("one.jpg", "two.jpg", "movie.mp4", "three.jpg").use { controller ->
            val activity = controller.get()
            fragment(activity).startImageAutoScroll(1)
            shadowOf(Looper.getMainLooper()).idleFor(5, TimeUnit.SECONDS)
            assertEquals(1, pager(activity).currentItem)
            assertFalse(pager(activity).keepScreenOn)
        }
    }

    @Test fun manuallySelectingAVideoStopsImmediately() {
        viewer("one.jpg", "two.jpg", "movie.mp4", "three.jpg").use { controller ->
            val activity = controller.get()
            fragment(activity).startImageAutoScroll(30)
            assertTrue(pager(activity).keepScreenOn)
            pager(activity).setCurrentItem(2, false)
            assertFalse(pager(activity).keepScreenOn)
            assertFalse(menu(activity).findItem(R.id.action_image_auto_scroll).isVisible)
            shadowOf(Looper.getMainLooper()).idleFor(30, TimeUnit.SECONDS)
            assertEquals(2, pager(activity).currentItem)
        }
    }

    @Test fun manuallySelectingAnImageRestartsItsReadingInterval() {
        viewer("one.jpg", "two.jpg", "three.jpg").use { controller ->
            val activity = controller.get()
            fragment(activity).startImageAutoScroll(2)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            pager(activity).setCurrentItem(1, false)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(1, pager(activity).currentItem)
            shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals(2, pager(activity).currentItem)
        }
    }

    @Test fun rotationCancelsTheOldTimerAndKeepsThePreviouslyChosenSeconds() {
        viewer("one.jpg", "two.jpg", "three.jpg").use { controller ->
            fragment(controller.get()).startImageAutoScroll(7)
            controller.recreate()
            val activity = controller.get()
            (pager(activity).adapter as ImageViewerAdapter).setForeground(false)
            shadowOf(Looper.getMainLooper()).idleFor(8, TimeUnit.SECONDS)
            assertEquals(0, pager(activity).currentItem)
            val fragment = fragment(activity)
            assertTrue(fragment.onOptionsItemSelected(menu(activity).findItem(R.id.action_image_auto_scroll)))
            fragment.childFragmentManager.executePendingTransactions()
            val dialog = fragment.childFragmentManager.fragments.filterIsInstance<ImageAutoScrollDialogFragment>().single()
            assertEquals("7", dialog.requireDialog().findViewById<EditText>(R.id.imageAutoScrollSecondsEdit).text.toString())
        }
    }

    private fun viewer(vararg names: String): ActivityController<ImageViewerActivity> {
        val paths = names.map { Paths.get("/pictures/$it") }
        val intent = Intent(RuntimeEnvironment.getApplication(), ImageViewerActivity::class.java)
            .apply { ImageViewerActivity.putExtras(this, paths, 0) }
        return Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
            .create().start().resume().also {
                // This test exercises navigation/lifecycle, without opening image/video decoders.
                (pager(it.get()).adapter as ImageViewerAdapter).setForeground(false)
            }
    }

    private fun pager(activity: ImageViewerActivity) = activity.findViewById<ViewPager2>(R.id.viewPager)
    private fun fragment(activity: ImageViewerActivity) =
        activity.supportFragmentManager.fragments.filterIsInstance<ImageViewerFragment>().single()
    private fun menu(activity: ImageViewerActivity) = MenuBuilder(activity).also {
        activity.menuInflater.inflate(R.menu.image_viewer, it)
        fragment(activity).onPrepareOptionsMenu(it)
    }
}
