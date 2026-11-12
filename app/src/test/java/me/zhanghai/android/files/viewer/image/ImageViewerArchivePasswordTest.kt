package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import java.io.IOException
import java8.nio.file.Paths
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.provider.archive.ArchivePasswordRequiredException
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ImageViewerArchivePasswordTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun passwordRequestRetriesTheSameImageInsteadOfDisplayingAnError() = runBlocking {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val path = Paths.get("/archive.zip").createArchiveRootPath().resolve("photo.jpg")
            val passwordError = ArchivePasswordRequiredException(path, "Passphrase required")
            val cache = mock(ImageViewerFileCache::class.java)
            var reads = 0
            doAnswer {
                ++reads
                // A separate later error stops the retry before any decoder/native IO is used.
                if (reads == 1) throw passwordError else throw IOException("decoder fixture")
            }.`when`(cache).resolve(path)
            var requests = 0
            val adapter = ImageViewerAdapter(host, cache, mapOf(path to "image/jpeg".asMimeType()),
                {}, {}, {}, 0, { error ->
                    assertSame(passwordError, error)
                    ++requests
                    true
                })
            try {
                adapter.replace(listOf(path))
                adapter.setForeground(true)
                val holder = spy(adapter.onCreateViewHolder(FrameLayout(host), 0))
                doReturn(0).`when`(holder).bindingAdapterPosition
                adapter.onBindViewHolder(holder, 0)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, requests)
                assertEquals(2, reads)
            } finally {
                adapter.close()
            }
        }
    }

    @Test
    fun preloadedPageWaitsUntilSelectedAndCancellationDoesNotDisplayAnError() = runBlocking {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val path = Paths.get("/archive.zip").createArchiveRootPath().resolve("photo.jpg")
            val cache = mock(ImageViewerFileCache::class.java)
            doAnswer { throw ArchivePasswordRequiredException(path, "Passphrase required") }
                .`when`(cache).resolve(path)
            var requests = 0
            val adapter = ImageViewerAdapter(host, cache, mapOf(path to "image/jpeg".asMimeType()),
                {}, {}, {}, 0, { ++requests; false })
            try {
                adapter.replace(listOf(path, path))
                adapter.setForeground(true)
                val holder = spy(adapter.onCreateViewHolder(FrameLayout(host), 0))
                doReturn(1).`when`(holder).bindingAdapterPosition
                adapter.onBindViewHolder(holder, 1)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(0, requests)
                assertEquals(View.GONE, holder.binding.errorText.visibility)
                adapter.setCurrentPosition(1)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1, requests)
                assertEquals(View.GONE, holder.binding.errorText.visibility)
            } finally {
                adapter.close()
            }
        }
    }
}
