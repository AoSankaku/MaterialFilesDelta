package me.zhanghai.android.files.viewer.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.PointF
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.isVisible
import com.davemorrissey.labs.subscaleview.ImageSource
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.ImageViewerItemBinding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [28])
class ImagePanLayoutTest {
    @Test
    fun zoomedPhotoPansAndKeepsItsGestureUntilItEnds() {
        val (pager, binding) = createPage()
        val image = binding.image
        image.setImageBitmap(Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888))
        image.isVisible = true
        pager.layoutPage()
        image.setScale(2f, false)
        val initialCenter = image.displayRect.centerX()

        val down = SystemClock.uptimeMillis()
        pager.touch(down, 0, MotionEvent.ACTION_DOWN, 160f)
        image.parent.requestDisallowInterceptTouchEvent(false)
        pager.touch(down, 20, MotionEvent.ACTION_MOVE, 100f)
        pager.touch(down, 40, MotionEvent.ACTION_MOVE, 65f)
        assertEquals(0, pager.interceptedMoves)
        assertTrue(image.displayRect.centerX() < initialCenter)
        pager.touch(down, 60, MotionEvent.ACTION_UP, 65f)

        image.setScale(image.minimumScale, false)
        val nextDown = down + 400
        pager.touch(nextDown, 0, MotionEvent.ACTION_DOWN, 160f)
        image.parent.requestDisallowInterceptTouchEvent(false)
        pager.touch(nextDown, 20, MotionEvent.ACTION_MOVE, 65f)
        assertEquals(1, pager.interceptedMoves)
        pager.touch(nextDown, 40, MotionEvent.ACTION_UP, 65f)
    }

    @Test
    fun zoomedLargeImageKeepsItsGestureAndReleasesOnCancellation() {
        val (pager, binding) = createPage()
        val image = binding.largeImage
        image.setImage(ImageSource.bitmap(Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)))
        image.isVisible = true
        pager.layoutPage()
        assertTrue(image.isReady)
        image.setScaleAndCenter(image.minScale * 2f, PointF(320f, 240f))
        pager.layoutPage()
        assertTrue(image.scale > image.minScale)

        val down = SystemClock.uptimeMillis()
        pager.touch(down, 0, MotionEvent.ACTION_DOWN, 160f)
        image.parent.requestDisallowInterceptTouchEvent(false)
        pager.touch(down, 20, MotionEvent.ACTION_MOVE, 100f)
        assertEquals(0, pager.interceptedMoves)
        pager.touch(down, 40, MotionEvent.ACTION_CANCEL, 100f)

        image.setScaleAndCenter(image.minScale, PointF(320f, 240f))
        pager.layoutPage()
        val nextDown = down + 400
        pager.touch(nextDown, 0, MotionEvent.ACTION_DOWN, 160f)
        image.parent.requestDisallowInterceptTouchEvent(false)
        pager.touch(nextDown, 20, MotionEvent.ACTION_MOVE, 100f)
        assertEquals(1, pager.interceptedMoves)
        pager.touch(nextDown, 40, MotionEvent.ACTION_UP, 100f)
    }

    private fun createPage(): Pair<SwipeParent, ImageViewerItemBinding> {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles_Immersive
        )
        val pager = SwipeParent(context)
        val binding = ImageViewerItemBinding.inflate(LayoutInflater.from(context), pager, true)
        return pager to binding
    }

    private class SwipeParent(context: Context) : FrameLayout(context) {
        var interceptedMoves = 0
            private set

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked != MotionEvent.ACTION_MOVE) return false
            ++interceptedMoves
            return true
        }

        override fun onTouchEvent(event: MotionEvent): Boolean = true

        fun layoutPage() {
            val size = View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY)
            measure(size, size)
            layout(0, 0, 320, 320)
            val bitmap = Bitmap.createBitmap(320, 320, Bitmap.Config.ARGB_8888)
            draw(Canvas(bitmap))
            bitmap.recycle()
        }

        fun touch(downTime: Long, offset: Long, action: Int, x: Float) {
            val event = MotionEvent.obtain(downTime, downTime + offset, action, x, 160f, 0)
            try {
                dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }
}
