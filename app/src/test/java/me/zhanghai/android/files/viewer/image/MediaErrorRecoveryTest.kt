package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.ui.ErrorContext
import me.zhanghai.android.files.ui.ErrorViewActionTest
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class MediaErrorRecoveryTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun chooserUsesReadOnlyContentUrisAndExcludesTheFailedViewer() {
        checkChooser(legacy = false)
    }

    @Test @Config(sdk = [23]) fun legacyChooserOffersOnlyExplicitExternalApps() {
        checkChooser(legacy = true)
    }

    private fun checkChooser(legacy: Boolean) {
        val context = RuntimeEnvironment.getApplication()
        val path = Paths.get("/pictures/写真 100%+#.avif")
        val base = Intent(Intent.ACTION_VIEW).setDataAndType(path.fileProviderUri, "image/avif")
        for ((pkg, name) in listOf(context.packageName to ImageViewerActivity::class.java.name,
            "org.example.viewer" to "org.example.viewer.ImageActivity")) {
            shadowOf(context.packageManager).addResolveInfoForIntent(base, ResolveInfo().apply {
                activityInfo = ActivityInfo().apply { packageName = pkg; this.name = name; exported = true }
            })
        }
        val chooser = createMediaOpenWithIntent(context, path, "image/avif".asMimeType())!!
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val target = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)!!
        assertEquals(Intent.ACTION_VIEW, target.action)
        assertEquals(path.fileProviderUri, target.data)
        assertEquals("image/avif", target.type)
        for (intent in listOf(chooser, target)) {
            assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            assertEquals(path.fileProviderUri, intent.clipData!!.getItemAt(0).uri)
        }
        if (legacy) {
            assertEquals("org.example.viewer", target.component!!.packageName)
        } else {
            assertTrue(chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS)!!
                .contains(ComponentName(context, ImageViewerActivity::class.java)))
        }
    }

    @Test fun aChooserWithOnlyTheFailedViewerIsNotOffered() {
        val context = RuntimeEnvironment.getApplication()
        assertNull(createMediaOpenWithIntent(context, Paths.get("/no-handler.avif"), "image/avif".asMimeType()))
    }

    @Test fun errorActionUsesTheOriginalPathAndCannotSurviveRecycling() {
        Robolectric.buildActivity(ErrorViewActionTest.Host::class.java).setup().use { controller ->
            val host = controller.get()
            val original = Paths.get("/books.zip").createArchiveRootPath().resolve("写真.jpg")
            var opened: java8.nio.file.Path? = null
            val adapter = ImageViewerAdapter(host, ImageViewerFileCache(host), emptyMap(), {}, {}, {}, 0,
                onOpenWith = { opened = it })
            val holder = adapter.onCreateViewHolder(FrameLayout(host), 0)
            holder.path = original
            adapter.showError(holder, IllegalStateException("decode failed"))
            val button = holder.binding.errorText.findViewById<View>(R.id.error_action)
            assertEquals(View.VISIBLE, button.visibility)
            button.performClick()
            assertEquals(original, opened)
            opened = null
            adapter.onViewRecycled(holder)
            button.performClick()
            assertNull(opened)
            assertEquals(View.GONE, button.visibility)
        }
    }

    @Test fun errorInsetsLeaveActualImagesFullBleed() {
        Robolectric.buildActivity(ErrorViewActionTest.Host::class.java).setup().use { controller ->
            val host = controller.get()
            val adapter = ImageViewerAdapter(host, ImageViewerFileCache(host), emptyMap(), {}, {}, {}, 0)
            adapter.setErrorInsets(Rect(12, 104, 20, 32))
            val holder = adapter.onCreateViewHolder(FrameLayout(host), 0)
            val error = holder.binding.errorText.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals(Rect(12, 104, 20, 32), Rect(error.leftMargin, error.topMargin, error.rightMargin, error.bottomMargin))
            val image = holder.binding.image.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals(0, image.topMargin)
            assertEquals(0, image.bottomMargin)
        }
    }

    @Test fun aPooledHolderGetsNewInsetsWhenItIsBoundAgain() {
        Robolectric.buildActivity(ErrorViewActionTest.Host::class.java).setup().use { controller ->
            val host = controller.get()
            val owner = object : androidx.lifecycle.LifecycleOwner {
                val registry = androidx.lifecycle.LifecycleRegistry(this)
                override val lifecycle: androidx.lifecycle.Lifecycle get() = registry
            }
            owner.registry.currentState = androidx.lifecycle.Lifecycle.State.CREATED
            owner.registry.currentState = androidx.lifecycle.Lifecycle.State.DESTROYED
            val adapter = ImageViewerAdapter(owner, ImageViewerFileCache(host), emptyMap(), {}, {}, {}, 0)
            adapter.replace(listOf(Paths.get("/pictures/one.jpg")))
            val holder = adapter.onCreateViewHolder(FrameLayout(host), 0)
            adapter.onBindViewHolder(holder, 0)
            adapter.onViewRecycled(holder)
            adapter.setErrorInsets(Rect(16, 112, 24, 32))
            adapter.onBindViewHolder(holder, 0)
            val margins = holder.binding.errorText.layoutParams as ViewGroup.MarginLayoutParams
            assertEquals(Rect(16, 112, 24, 32), Rect(margins.leftMargin, margins.topMargin,
                margins.rightMargin, margins.bottomMargin))
            adapter.onViewRecycled(holder)
            adapter.close()
        }
    }

    @Test fun erroredVideoDoesNotRestartBehindTheRecoveryScreenOnForegroundReturn() {
        Robolectric.buildActivity(ErrorViewActionTest.Host::class.java).setup().use { controller ->
            val host = controller.get()
            val path = Paths.get("/movies/broken.mp4")
            val adapter = ImageViewerAdapter(host, ImageViewerFileCache(host), emptyMap(), {}, {}, {}, 0)
            adapter.replace(listOf(path))
            val holder = spy(adapter.onCreateViewHolder(FrameLayout(host), 0))
            doReturn(0).`when`(holder).bindingAdapterPosition
            holder.path = path
            val player = mock(VideoPlaybackView::class.java)
            holder.videoPlayer = player
            @Suppress("UNCHECKED_CAST")
            val holders = ImageViewerAdapter::class.java.getDeclaredField("boundHolders")
                .apply { isAccessible = true }.get(adapter) as MutableSet<ImageViewerAdapter.ViewHolder>
            holders += holder
            adapter.showError(holder, IllegalStateException("video failed"), ErrorContext.VIDEO)
            adapter.setForeground(false)
            adapter.setForeground(true)
            verify(player, never()).setActive(true)
            assertEquals(View.GONE, holder.binding.videoContainer.visibility)
            assertEquals(View.VISIBLE, holder.binding.errorText.visibility)
            adapter.close()
        }
    }
}
