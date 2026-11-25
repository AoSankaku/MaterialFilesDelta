package me.zhanghai.android.files.viewer.video

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.viewpager2.widget.ViewPager2
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.videolan.libvlc.interfaces.IMedia

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], qualifiers = "night")
class VideoAutoLandscapeTest {
    class Host : AppActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(false)
    }

    @After
    fun tearDown() { Settings.VIDEO_AUTO_LANDSCAPE.putValue(false) }

    @Test
    fun onlyDisplayedLandscapeDimensionsCountIncludingRotationAndPixelAspectRatio() {
        assertTrue(isLandscapeVideo(1920, 1080))
        assertFalse(isLandscapeVideo(1080, 1920))
        assertFalse(isLandscapeVideo(1080, 1080))
        assertFalse(isLandscapeVideo(0, 1080))
        assertFalse(isLandscapeVideo(1920, -1))
        assertFalse(isLandscapeVideo(1920, 1080, orientation = IMedia.VideoTrack.Orientation.LeftTop))
        assertTrue(isLandscapeVideo(1080, 1920, orientation = IMedia.VideoTrack.Orientation.RightBottom))
        assertTrue(isLandscapeVideo(720, 720, sarNum = 2, sarDen = 1))
        assertFalse(isLandscapeVideo(720, 480, sarNum = 1, sarDen = 2))
    }

    @Test
    fun wideVideoDoesNotChangeOrientationUntilOptedInAndOptOutRestoresIt() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
            val view = VideoPlaybackView(host)
            try {
                view.setActive(true)
                deliverTrack(view, 1920, 1080)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, host.requestedOrientation)
                Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, host.requestedOrientation)
                Settings.VIDEO_AUTO_LANDSCAPE.putValue(false)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, host.requestedOrientation)
            } finally {
                view.clearSource()
                assertFalse("Clearing the player must remove its preference observer",
                    Settings.VIDEO_AUTO_LANDSCAPE.hasObservers())
            }
        }
    }

    @Test
    fun portraitSquareAudioAndInactivePagesCannotForceLandscape() {
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val view = VideoPlaybackView(host)
            try {
                deliverTrack(view, 1920, 1080)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
                deliverTrack(view, 1080, 1920)
                view.setActive(true)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
                deliverTrack(view, 1080, 1080)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
                setField(view, "isAudioMode", true)
                deliverTrack(view, 1920, 1080)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
            } finally {
                view.clearSource()
            }
        }
    }

    @Test
    fun outgoingVideoCannotUndoTheCurrentVideoAndPortraitRestoresNormalPolicy() {
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
            val old = VideoPlaybackView(host)
            val next = VideoPlaybackView(host)
            try {
                old.setActive(true)
                deliverTrack(old, 1920, 1080)
                old.setActive(false)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, host.requestedOrientation)
                next.setActive(true)
                deliverTrack(next, 1920, 1080)
                old.clearSource()
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, host.requestedOrientation)
                deliverTrack(next, 1080, 1920)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, host.requestedOrientation)
            } finally {
                old.clearSource()
                next.clearSource()
            }
        }
    }

    @Test
    fun activityRecreationKeepsTheOverrideAndTheOriginalPolicyForLaterRestoration() {
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            controller.get().requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
            val old = VideoPlaybackView(controller.get())
            var restored: VideoPlaybackView? = null
            try {
                old.setActive(true)
                deliverTrack(old, 1920, 1080)
                old.setActive(false)
                controller.recreate()
                restored = VideoPlaybackView(controller.get()).also { it.setActive(true) }
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
                    controller.get().requestedOrientation)
                deliverTrack(restored, 1080, 1920)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, controller.get().requestedOrientation)
            } finally {
                old.clearSource()
                restored?.clearSource()
            }
        }
    }

    @Test
    fun rotationButtonOverridesAutoOrientationAcrossVideoPagesAndRecreation() {
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            host.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
            val view = VideoPlaybackView(host)
            var next: VideoPlaybackView? = null
            try {
                view.setActive(true)
                deliverTrack(view, 1920, 1080)
                clickRotate(view)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, host.requestedOrientation)
                view.setActive(false)
                controller.recreate()
                val recreated = controller.get()
                val player = VideoPlaybackView(recreated).also { next = it; it.setActive(true) }
                deliverTrack(player, 1920, 1080)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, recreated.requestedOrientation)
                clickRotate(player)
                deliverTrack(player, 1080, 1920)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, recreated.requestedOrientation)
                player.clearSource()
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, recreated.requestedOrientation)
            } finally {
                view.clearSource()
                next?.clearSource()
            }
        }
    }

    private fun clickRotate(view: VideoPlaybackView) {
        val button = VideoPlaybackView::class.java.getDeclaredField("rotateButton")
            .apply { isAccessible = true }.get(view) as android.view.View
        assertTrue(button.performClick())
    }

    @Test
    fun selectingAnImageRemovesTheVideoOrientationOverride() {
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
        val application = RuntimeEnvironment.getApplication()
        val paths = listOf(Paths.get("/movies/wide.mp4"), Paths.get("/movies/photo.jpg"))
        val intent = Intent(application, ImageViewerActivity::class.java).apply {
            ImageViewerActivity.putExtras(this, paths, 0)
        }
        Robolectric.buildActivity(ImageViewerActivity::class.java, intent)
            .create().start().resume().use { controller ->
                val host = controller.get()
                val view = VideoPlaybackView(host)
                try {
                    view.setActive(true)
                    deliverTrack(view, 1920, 1080)
                    assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, host.requestedOrientation)
                    host.findViewById<ViewPager2>(R.id.viewPager).setCurrentItem(1, false)
                    assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
                } finally {
                    view.clearSource()
                }
            }
    }

    @Test
    fun aPlaybackFailureReleasesTheAutomaticOrientation() {
        Settings.VIDEO_AUTO_LANDSCAPE.putValue(true)
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val view = VideoPlaybackView(host)
            try {
                view.setActive(true)
                deliverTrack(view, 1920, 1080)
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, host.requestedOrientation)
                VideoPlaybackView::class.java.getDeclaredMethod("showPlaybackError", Throwable::class.java)
                    .apply { isAccessible = true }.invoke(view, java.io.IOException("decoder fixture"))
                assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, host.requestedOrientation)
            } finally {
                view.clearSource()
            }
        }
    }

    private fun deliverTrack(view: VideoPlaybackView, width: Int, height: Int) {
        val track = IMedia.VideoTrack("h264", "h264", 0, 0, 0, 0, 0, "", "",
            height, width, 1, 1, 30, 1, IMedia.VideoTrack.Orientation.TopLeft, 0)
        VideoPlaybackView::class.java.getDeclaredMethod("updateVideoTrack", IMedia.VideoTrack::class.java)
            .apply { isAccessible = true }.invoke(view, track)
    }

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
}
