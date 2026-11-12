package me.zhanghai.android.files.viewer.image

import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java8.nio.file.Paths
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.viewer.video.VideoPlaybackSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ImageViewerAdapterPlaybackTest {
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
    fun recyclingArchiveVideoRestoresItsOwnStateWithoutApplyingItToAnotherFile() = runBlocking {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val path = Paths.get("/archive.zip").createArchiveRootPath().resolve("video.mp4")
            val cachedPath = Paths.get("/cache/video.mp4")
            val otherPath = Paths.get("/movies/other.mp4")
            val snapshot = VideoPlaybackSnapshot(36_000, 1.5f, false)
            val snapshots = mutableMapOf(path to snapshot)
            val cache = mock(ImageViewerFileCache::class.java)
            doReturn(cachedPath).`when`(cache).resolve(path)
            doReturn(otherPath).`when`(cache).resolve(otherPath)
            val adapter = ImageViewerAdapter(host, cache, emptyMap(), {}, {}, {}, 0,
                playbackSnapshots = snapshots)
            try {
                adapter.replace(listOf(path, otherPath))
                val holder = adapter.onCreateViewHolder(FrameLayout(host), 0)
                adapter.onBindViewHolder(holder, 0)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(snapshot, holder.videoPlayer!!.getPlaybackSnapshot())

                val advanced = snapshot.copy(positionMs = 61_000)
                holder.videoPlayer!!.open(cachedPath, "video/mp4".asMimeType(), advanced)
                adapter.onViewRecycled(holder)
                assertEquals(advanced, snapshots[path])
                assertFalse("Playback must be keyed by the original archive entry",
                    snapshots.containsKey(cachedPath))

                adapter.onBindViewHolder(holder, 1)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(VideoPlaybackSnapshot.DEFAULT, holder.videoPlayer!!.getPlaybackSnapshot())
                adapter.onViewRecycled(holder)
                adapter.onBindViewHolder(holder, 0)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(advanced, holder.videoPlayer!!.getPlaybackSnapshot())
            } finally {
                adapter.close()
            }
        }
    }

    @Test
    fun closingAnUnresolvedSourceDoesNotOverwriteItsResumePosition() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            // A canceled lifecycle keeps the source-resolution coroutine from opening a source.
            val owner = object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply {
                    currentState = Lifecycle.State.CREATED
                    currentState = Lifecycle.State.DESTROYED
                }
            }
            val path = Paths.get("/movies/video.mp4")
            val snapshot = VideoPlaybackSnapshot(42_000, 1.5f, false)
            val snapshots = mutableMapOf(path to snapshot)
            val adapter = ImageViewerAdapter(owner, ImageViewerFileCache(host), emptyMap(),
                {}, {}, {}, 0, playbackSnapshots = snapshots)
            try {
                adapter.replace(listOf(path))
                adapter.onBindViewHolder(adapter.onCreateViewHolder(FrameLayout(host), 0), 0)
            } finally {
                adapter.close()
            }
            assertEquals(snapshot, snapshots[path])
        }
    }
}
