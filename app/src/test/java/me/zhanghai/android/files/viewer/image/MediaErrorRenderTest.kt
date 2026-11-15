package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import java.io.File
import java.util.concurrent.TimeUnit
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.databinding.ImageViewerFragmentBinding
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native Skia in the headless JVM: no visible emulator/browser/desktop window. */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MediaErrorRenderTest {
    @Test fun errorTitleAndRecoveryActionStayBelowTheToolbarInBothOrientations() {
        for ((width, height, night) in listOf(Triple(360, 640, false), Triple(640, 360, true))) {
            RuntimeEnvironment.setQualifiers("ja-w${width}dp-h${height}dp-${if (width > height) "land" else "port"}-${if (night) "night" else "notnight"}-mdpi")
            val application = RuntimeEnvironment.getApplication()
            val config = Configuration(application.resources.configuration).apply { fontScale = 1.3f }
            application.resources.updateConfiguration(config, application.resources.displayMetrics)
            TestFileSystemProvider.install()
            Class.forName("me.zhanghai.android.files.app.AppProviderKt")
                .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
            Robolectric.buildActivity(ImageViewerAdapterPlaybackTest.Host::class.java).setup().use { controller ->
                val host = controller.get()
                val binding = ImageViewerFragmentBinding.inflate(host.layoutInflater)
                binding.viewPager.visibility = View.GONE
                binding.appBarLayout.setPadding(0, 24, 0, 0)
                binding.toolbar.title = "長い日本語の画像名・6464×6464.avif"
                host.setContentView(binding.root)
                fun layout() {
                    shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS)
                    binding.root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    binding.root.layout(0, 0, width, height)
                }
                layout()
                val adapter = ImageViewerAdapter(host, ImageViewerFileCache(host), emptyMap(), {}, {}, {}, 0)
                adapter.setErrorInsets(Rect(if (night) 24 else 0, binding.appBarLayout.height, 0, 24))
                val holder = adapter.onCreateViewHolder(binding.root as FrameLayout, 0)
                holder.path = Paths.get("/pictures/6464.avif")
                binding.root.addView(holder.binding.root, 0)
                adapter.showError(holder, java.io.IOException("AVIF source dimensions exceed supported bounds"))
                layout()
                val title = holder.binding.errorText.findViewById<View>(R.id.error_title)
                val action = holder.binding.errorText.findViewById<View>(R.id.error_action)
                val barLocation = IntArray(2).also { binding.appBarLayout.getLocationOnScreen(it) }
                val titleLocation = IntArray(2).also { title.getLocationOnScreen(it) }
                assertTrue("Error title overlaps toolbar", titleLocation[1] >= barLocation[1] + binding.appBarLayout.height)
                val visibleAction = Rect()
                assertTrue(action.getGlobalVisibleRect(visibleAction))
                assertEquals(action.height, visibleAction.height())
                assertTrue(action.height >= 48)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                binding.root.draw(Canvas(bitmap))
                val directory = File("build/media-error-ui").apply { mkdirs() }
                File(directory, "error-${width}x${height}.png").outputStream().use {
                    bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                bitmap.recycle()
                adapter.onViewRecycled(holder)
                adapter.close()
            }
        }
    }
}
