package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.MutableLiveData
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Job
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ArchiveDownloadMonitorTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
    }

    @Before
    fun setUp() = TestFileSystemProvider.install()

    @Test
    fun completionIsDetectedAutomaticallyOffMainAndDeliveredOnMain() {
        val owner = Owner()
        val source = Paths.get("/downloads/book.zip.crdownload")
        val completed = Paths.get("/downloads/book.zip")
        val paths = MutableLiveData(source.createArchiveRootPath().resolve("chapter"))
        var delivered: Pair<Path, Path>? = null
        val job = owner.monitorArchiveDownloads(paths, { checked ->
            assertNotEquals(Looper.getMainLooper(), Looper.myLooper())
            assertEquals(source, checked)
            completed
        }, { old, new ->
            assertEquals(Looper.getMainLooper(), Looper.myLooper())
            delivered = old to new
            paths.value = new.createArchiveRootPath().resolve("chapter")
        })
        try {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            awaitMain { delivered != null }
            assertEquals(source to completed, delivered)
        } finally {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            job.cancel()
        }
    }

    @Test
    fun navigationDuringACheckCannotJumpBackIntoTheOldArchive() {
        val owner = Owner()
        val source = Paths.get("/downloads/book.zip.part")
        val paths = MutableLiveData(source.createArchiveRootPath().resolve("chapter"))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var delivered = false
        val job = owner.monitorArchiveDownloads(paths, {
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            Paths.get("/downloads/book.zip")
        }, { _, _ -> delivered = true })
        try {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            paths.value = Paths.get("/elsewhere")
            shadowOf(Looper.getMainLooper()).idle()
            release.countDown()
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(delivered)
            assertEquals(Paths.get("/elsewhere"), paths.value)
        } finally {
            release.countDown()
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            job.cancel()
        }
    }

    @Test
    fun monitoringWaitsForForegroundAndStopsWithTheViewLifecycle() {
        val owner = Owner()
        val path = Paths.get("/downloads/book.zip.part").createArchiveRootPath()
        val calls = AtomicInteger()
        val paths = MutableLiveData(path)
        val job = owner.monitorArchiveDownloads(paths, { calls.incrementAndGet(); null }, { _, _ -> })
        try {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertEquals(0, calls.get())
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            awaitMain { calls.get() > 0 }
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            shadowOf(Looper.getMainLooper()).idle()
            val stopped = calls.get()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertEquals(stopped, calls.get())
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            awaitMain { calls.get() > stopped }
        } finally {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            job.cancel()
        }
    }

    @Test
    fun ordinaryArchivesAndNonZipPartialFilesDoNotStartPolling() {
        val owner = Owner()
        val calls = AtomicInteger()
        val paths = MutableLiveData(Paths.get("/downloads/book.zip").createArchiveRootPath())
        val job: Job = owner.monitorArchiveDownloads(paths,
            { calls.incrementAndGet(); null }, { _, _ -> })
        try {
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            paths.value = Paths.get("/downloads/movie.mp4.part").createArchiveRootPath()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
            assertEquals(0, calls.get())
        } finally {
            owner.lifecycle.currentState = Lifecycle.State.DESTROYED
            job.cancel()
        }
    }

    private fun awaitMain(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Timed out waiting for archive monitoring", condition())
    }
}
