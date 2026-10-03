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
import me.zhanghai.android.files.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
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
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, height)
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

    private fun field(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup) {
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
    } else {
        emptyList()
    }
}
