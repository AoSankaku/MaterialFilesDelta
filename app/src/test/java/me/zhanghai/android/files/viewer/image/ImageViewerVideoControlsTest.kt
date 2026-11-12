package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.menu.MenuBuilder
import java.net.URI
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.ImageViewerFragmentBinding
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.systemuihelper.SystemUiHelper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ImageViewerVideoControlsTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun videoMenuReplacesDeleteWithDetailsWhileImageMenuKeepsDelete() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val previewIntent = Intent()
            val fragment = ImageViewerFragment().putArgs(ImageViewerFragment.Args(previewIntent, 0))
            val binding = ImageViewerFragmentBinding.inflate(host.layoutInflater)
            setField(fragment, "binding", binding)
            val path = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/video.mp4"))
            setField(fragment, "paths", mutableListOf(path))
            setField(fragment, "mimeTypesByPath", mapOf(path to "video/mp4".asMimeType()))
            val menu = MenuBuilder(host)
            host.menuInflater.inflate(R.menu.image_viewer, menu)
            fragment.onPrepareOptionsMenu(menu)
            assertFalse(menu.findItem(R.id.action_delete).isVisible)
            assertTrue(menu.findItem(R.id.action_video_details).isVisible)
            assertFalse(menu.findItem(R.id.action_image_auto_scroll).isVisible)
            setField(fragment, "mimeTypesByPath", mapOf(path to "image/jpeg".asMimeType()))
            fragment.onPrepareOptionsMenu(menu)
            assertTrue(menu.findItem(R.id.action_delete).isVisible)
            assertFalse(menu.findItem(R.id.action_video_details).isVisible)
            assertTrue(menu.findItem(R.id.action_image_auto_scroll).isVisible)
            previewIntent.putExtra(ImageViewerActivity.EXTRA_READ_ONLY_PREVIEW, true)
            fragment.onPrepareOptionsMenu(menu)
            assertFalse(menu.findItem(R.id.action_delete).isVisible)
            assertTrue(menu.findItem(R.id.action_image_auto_scroll).isVisible)
        }
    }

    @Test
    fun hidingVideoControlsAlsoHidesTheTitleBarAndItsTouchTargets() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val fragment = ImageViewerFragment()
            val binding = ImageViewerFragmentBinding.inflate(host.layoutInflater)
            setField(fragment, "binding", binding)
            val path = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/video.mp4"))
            setField(fragment, "paths", mutableListOf(path))
            setField(fragment, "mimeTypesByPath", mapOf(path to "video/mp4".asMimeType()))
            setField(fragment, "systemUiHelper", SystemUiHelper(
                host, SystemUiHelper.LEVEL_IMMERSIVE, SystemUiHelper.FLAG_IMMERSIVE_STICKY
            ) { })
            val callback = ImageViewerFragment::class.java.getDeclaredMethod(
                "onVideoControlsVisibilityChanged", Boolean::class.javaPrimitiveType
            ).apply { isAccessible = true }
            callback.invoke(fragment, false)
            assertEquals(View.INVISIBLE, binding.appBarLayout.visibility)
            callback.invoke(fragment, true)
            assertEquals(View.VISIBLE, binding.appBarLayout.visibility)
            assertEquals(1f, binding.appBarLayout.alpha)
        }
    }

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
}
