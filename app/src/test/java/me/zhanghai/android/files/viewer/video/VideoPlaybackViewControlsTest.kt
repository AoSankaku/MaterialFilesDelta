package me.zhanghai.android.files.viewer.video

import android.app.Application
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.SeekBar
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.slider.Slider
import com.google.android.material.button.MaterialButton
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.ui.ErrorView
import org.mockito.Mockito.mock
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class VideoPlaybackViewControlsTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        val appField = Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application")
        appField.isAccessible = true
        appField.set(null, RuntimeEnvironment.getApplication())
        Settings.EXPAND_ERROR_DETAILS.putValue(false)
    }

    @Test
    fun navigationButtonsFitSmallPhoneWithFixedTouchTargets() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = VideoPlaybackView(controller.get())
            try {
                view.onPreviousVideo = { }
                view.onNextVideo = { }
                view.setActive(true)
                val width = (320 * view.resources.displayMetrics.density).toInt()
                val height = (480 * view.resources.displayMetrics.density).toInt()
                fun layoutControls() {
                    view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    view.layout(0, 0, width, height)
                }
                layoutControls()
                val row = field(view, "buttonRow") as ViewGroup
                assertEquals(5, row.childCount)
                for (index in 0 until row.childCount) {
                    val button = row.getChildAt(index)
                    val minimumSize = (48 * view.resources.displayMetrics.density + 0.5f).toInt()
                    assertTrue("button $index was ${button.width}px wide; expected at least ${minimumSize}px",
                        button.width >= minimumSize)
                    assertEquals(button.width, button.height)
                    assertTrue(button.right <= row.width)
                }
                val originalLefts = (0 until row.childCount).map { row.getChildAt(it).left }
                val play = field(view, "playPauseButton") as View
                assertTrue(kotlin.math.abs(play.left + play.right - row.width) <= 1)
                for ((hasPrevious, hasNext) in listOf(false to true, true to false, false to false)) {
                    view.onPreviousVideo = if (hasPrevious) ({ }) else null
                    view.onNextVideo = if (hasNext) ({ }) else null
                    layoutControls()
                    assertEquals(originalLefts, (0 until row.childCount).map { row.getChildAt(it).left })
                    assertEquals(if (hasPrevious) View.VISIBLE else View.INVISIBLE, row.getChildAt(0).visibility)
                    assertEquals(if (hasNext) View.VISIBLE else View.INVISIBLE, row.getChildAt(4).visibility)
                }
                val rotate = field(view, "rotateButton") as View
                assertEquals((rotate.parent as View).width, rotate.right)
                assertEquals(controller.get().getString(R.string.video_controls_rotate), rotate.contentDescription)
                val seekBar = field(view, "seekBar") as SeekBar
                val maximumTrackHeight = (2 * view.resources.displayMetrics.density + 0.5f).toInt()
                val trackHeight = seekBar.progressDrawable.bounds.height()
                assertTrue("seek track was ${trackHeight}px high; expected at most ${maximumTrackHeight}px",
                    trackHeight in 1..maximumTrackHeight)
            } finally {
                view.clearSource()
            }
        }
    }

    @Test
    fun sliderChangesSpeedAndBothResetAndDeactivationWork() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            host.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            val view = VideoPlaybackView(ContextThemeWrapper(host, R.style.Theme_MaterialFiles_Immersive))
            try {
                view.setActive(true)
                (field(view, "speedButton") as View).performClick()
                val dialog = field(view, "speedDialog") as AlertDialog
                assertTrue(dialog.isShowing)
                assertTrue(dialog.window!!.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                val slider = descendants(dialog.window!!.decorView).filterIsInstance<Slider>().single()
                slider.value = 1.5f
                assertEquals(1.5f, field(view, "playbackRate") as Float, 0.0001f)
                val reset = field(view, "resetSpeedButton") as ImageButton
                assertEquals(View.VISIBLE, reset.visibility)
                descendants(dialog.window!!.decorView).filterIsInstance<MaterialButton>()
                    .first { it.text == host.getString(R.string.video_controls_reset_speed_dialog) }
                    .performClick()
                assertEquals(1f, field(view, "playbackRate") as Float, 0.0001f)
                assertEquals(View.GONE, reset.visibility)
                view.setActive(false)
                assertFalse(dialog.isShowing)
            } finally {
                view.clearSource()
            }
        }
    }

    @Test
    fun audioModeShowsFileIdentityAndRestoresPlaybackState() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = VideoPlaybackView(controller.get())
            val snapshot = VideoPlaybackSnapshot(positionMs = 42_000, playbackRate = 1.5f, shouldPlay = false)
            try {
                view.open(Paths.get("/music/voice-note.mp3"), "audio/mpeg".asMimeType(), snapshot)

                assertEquals(View.VISIBLE, (field(view, "audioIdentity") as View).visibility)
                assertEquals("voice-note.mp3", (field(view, "audioTitle") as android.widget.TextView).text)
                assertTrue(view.areControlsVisible)
                assertEquals(snapshot, view.getPlaybackSnapshot())
                assertTrue((field(view, "playPauseButton") as ImageButton).isEnabled)
                assertTrue((field(view, "seekBar") as SeekBar).isEnabled)
                assertTrue((field(view, "speedButton") as View).isEnabled)
                assertEquals(View.GONE, (field(view, "rotateButton") as View).visibility)
            } finally {
                view.clearSource()
            }
        }
    }

    @Test
    fun snapshotPrefersPendingSeekOverPlayersUninitializedPosition() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = VideoPlaybackView(controller.get())
            val snapshot = VideoPlaybackSnapshot(positionMs = 60_000, playbackRate = 1f, shouldPlay = true)
            try {
                view.open(Paths.get("/music/voice-note.mp3"), "audio/mpeg".asMimeType(), snapshot)
                val player = mock(org.videolan.libvlc.MediaPlayer::class.java)
                setField(view, "mediaPlayer", player)
                setField(view, "savedPositionMs", 2_000L)

                // MediaPlayer.time is native and uninitialized in this test. Returning the pending
                // seek proves the snapshot doesn't query that value before VLC has applied it.
                assertEquals(60_000L, view.getPlaybackSnapshot().positionMs)
            } finally {
                setField(view, "mediaPlayer", null)
                view.clearSource()
            }
        }
    }

    @Test
    fun playbackFailureStaysInPlayerAndRetryClearsItsError() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val view = VideoPlaybackView(controller.get())
            val error = IllegalStateException("decoder failed")
            var observedError: Throwable? = null
            view.onPlaybackError = { observedError = it }
            try {
                invoke(view, "showPlaybackError", error)

                val errorView = field(view, "playbackErrorView") as ErrorView
                assertEquals(View.VISIBLE, errorView.visibility)
                assertSame(error, observedError)
                assertFalse((field(view, "gestureSurface") as View).isEnabled)

                invoke(view, "resetErrorForPlaybackAttempt")

                assertEquals(View.GONE, errorView.visibility)
                assertTrue((field(view, "gestureSurface") as View).isEnabled)
            } finally {
                view.clearSource()
            }
        }
    }

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun invoke(target: Any, name: String, vararg args: Any?) {
        target.javaClass.declaredMethods.single {
            it.name == name && it.parameterTypes.size == args.size
        }.apply {
            isAccessible = true
            invoke(target, *args)
        }
    }

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else {
        emptyList()
    }
}
