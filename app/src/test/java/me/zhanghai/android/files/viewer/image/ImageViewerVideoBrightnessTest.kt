package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java.net.URI
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.Before
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.spy
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ImageViewerVideoBrightnessTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun nextAndPreviousControlsKeepBrightnessAcrossVideosAndRestoreItOnExit() = withGallery {
        adjustBrightness(firstPlayer)
        assertBrightness(0.7f)
        button(firstPlayer, "nextButton").performClick()
        assertBrightness(0.7f)
        adjustBrightness(lastPlayer)
        assertBrightness(0.95f)
        // The first holder activates before the outgoing last holder deactivates.
        button(lastPlayer, "previousButton").performClick()
        assertBrightness(0.95f)
        adapter.close()
        assertBrightness(0.45f)
    }

    @Test
    fun recyclingAnOldPageKeepsBrightnessForNewPages() = withGallery {
        adjustBrightness(firstPlayer)
        button(firstPlayer, "nextButton").performClick()
        adapter.onViewRecycled(firstHolder)
        assertBrightness(0.7f)
        firstHolder = bind(0)
        button(lastPlayer, "previousButton").performClick()
        assertBrightness(0.7f)
    }

    @Test
    fun backgroundAndImagePagesRestoreTheWindowWithoutLosingVideoBrightness() = withGallery {
        adjustBrightness(firstPlayer)
        adapter.setForeground(false)
        assertBrightness(0.45f)
        adapter.setForeground(true)
        assertBrightness(0.7f)
        adapter.setCurrentPosition(1)
        assertBrightness(0.45f)
        adapter.setCurrentPosition(2)
        assertBrightness(0.7f)
    }

    @Test
    fun canceledGestureOnNextVideoRestoresThePreviousSessionBrightness() = withGallery {
        adjustBrightness(firstPlayer)
        button(firstPlayer, "nextButton").performClick()
        adjustBrightness(lastPlayer, cancel = true)
        assertBrightness(0.7f)
        button(lastPlayer, "previousButton").performClick()
        assertBrightness(0.7f)
    }

    @Test
    fun releasingTheDecoderKeepsBrightnessWhileTheVideoPageIsActive() = withGallery {
        adjustBrightness(firstPlayer)
        firstPlayer.releasePlayback()
        assertBrightness(0.7f)
    }

    @Test
    fun canceledFirstGestureAndNewViewerKeepTheOriginalWindowBrightness() = withGallery {
        adjustBrightness(firstPlayer, cancel = true)
        assertBrightness(0.45f)
        button(firstPlayer, "nextButton").performClick()
        assertBrightness(0.45f)
        adjustBrightness(lastPlayer)
        adapter.close()
        assertBrightness(0.45f)
        Gallery(host).use { nextGallery ->
            nextGallery.assertBrightness(0.45f)
        }
    }

    @Test
    fun exitingRestoresSystemBrightnessInsteadOfLeavingAnExplicitOverride() = withGallery(-1f) {
        adjustBrightness(firstPlayer, cancel = true)
        assertBrightness(-1f)
        adjustBrightness(firstPlayer)
        val adjusted = host.window.attributes.screenBrightness
        button(firstPlayer, "nextButton").performClick()
        assertBrightness(adjusted)
        adapter.close()
        assertBrightness(-1f)
    }

    private fun withGallery(initialBrightness: Float = 0.45f, block: Gallery.() -> Unit) {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            Gallery(controller.get(), initialBrightness).use { gallery -> gallery.block() }
        }
    }

    private class Gallery(val host: Host, initialBrightness: Float = 0.45f) : AutoCloseable {
        // Decoder/file loading is irrelevant to these real view and adapter lifecycle checks.
        // A destroyed owner cancels source-opening jobs before they can touch native libVLC.
        private val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply {
                currentState = Lifecycle.State.CREATED
                currentState = Lifecycle.State.DESTROYED
            }
        }
        private val paths = listOf("first.mp4", "image.jpg", "last.mp4").map {
            LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/$it"))
        }
        val adapter: ImageViewerAdapter = ImageViewerAdapter(
            owner, ImageViewerFileCache(host),
            paths.associateWith {
                (if (it.toString().endsWith(".mp4")) "video/mp4" else "image/jpeg").asMimeType()
            }, {}, { position -> adapter.setCurrentPosition(position) }, {}, 0
        )
        var firstHolder: ImageViewerAdapter.ViewHolder
        private val lastHolder: ImageViewerAdapter.ViewHolder
        val firstPlayer: VideoPlaybackView get() = firstHolder.videoPlayer!!
        val lastPlayer: VideoPlaybackView get() = lastHolder.videoPlayer!!

        init {
            host.window.attributes = host.window.attributes.apply { screenBrightness = initialBrightness }
            adapter.replace(paths)
            firstHolder = bind(0)
            lastHolder = bind(2)
            adapter.setForeground(true)
        }

        fun bind(position: Int): ImageViewerAdapter.ViewHolder {
            val holder = spy(adapter.onCreateViewHolder(FrameLayout(host), 0))
            doReturn(position).`when`(holder).bindingAdapterPosition
            adapter.onBindViewHolder(holder, position)
            return holder
        }

        fun assertBrightness(expected: Float) {
            assertEquals(expected, host.window.attributes.screenBrightness, 0.0001f)
        }

        override fun close() = adapter.close()
    }

    private fun button(player: VideoPlaybackView, name: String): View =
        VideoPlaybackView::class.java.getDeclaredField(name).apply { isAccessible = true }
            .get(player) as View

    private fun adjustBrightness(player: VideoPlaybackView, cancel: Boolean = false) {
        val size = View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY)
        player.measure(size, size)
        player.layout(0, 0, 1000, 1000)
        val surface = button(player, "gestureSurface")
        listOf(
            MotionEvent.ACTION_DOWN to 500f,
            MotionEvent.ACTION_MOVE to 250f,
            (if (cancel) MotionEvent.ACTION_CANCEL else MotionEvent.ACTION_UP) to 250f
        ).forEachIndexed { index, (action, y) ->
            val event = MotionEvent.obtain(0, index * 100L, action, 250f, y, 0)
            try {
                surface.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
        }
    }
}
