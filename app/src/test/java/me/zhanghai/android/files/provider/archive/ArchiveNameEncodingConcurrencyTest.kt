/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.provider.archive

import android.app.Application
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Lock
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchiveNameEncodingConcurrencyTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun statusRemainsAvailableWhileAnArchiveReadIsBlocked() = withBlockedRead { root, executor ->
        val status = executor.submit<ArchiveNameEncodingState> { root.archiveNameEncodingState }
            .get(2, TimeUnit.SECONDS)
        assertEquals(ArchiveNameEncodingPolicy.AUTOMATIC, status.policy)
    }

    @Test fun uiApplyReturnsWithoutWaitingForABlockedArchiveRead() = withBlockedRead { root, executor ->
        val changed = executor.submit<ArchiveNameEncodingChange?> {
            root.archiveTryApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT, 0)
        }.get(2, TimeUnit.SECONDS)
        assertNull("A busy reader must leave the pending UI choice unchanged", changed)
    }

    /** Hold the same serialization section as a slow network/index read, without native I/O. */
    private fun withBlockedRead(block: (Path, java.util.concurrent.ExecutorService) -> Unit) {
        val root = Paths.get("/tmp/${UUID.randomUUID()}.zip").createArchiveRootPath() as ArchivePath
        val lock = ArchiveFileSystem::class.java.getDeclaredField("lock")
            .apply { isAccessible = true }.get(root.fileSystem)
        val executor = Executors.newFixedThreadPool(2)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val reader = executor.submit {
            val await: () -> Unit = { entered.countDown(); release.await(10, TimeUnit.SECONDS); Unit }
            if (lock is Lock) {
                lock.lock()
                try { await() } finally { lock.unlock() }
            } else synchronized(lock) { await() }
        }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            block(root, executor)
        } finally {
            release.countDown()
            reader.get(3, TimeUnit.SECONDS)
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(3, TimeUnit.SECONDS))
        }
    }
}
