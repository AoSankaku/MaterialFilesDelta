package me.zhanghai.android.files.filejob

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FileJobTaskTest {
    @Test fun successAndFailureBothReleaseProtection() {
        for (fail in listOf(false, true)) {
            val finished = AtomicInteger()
            val task = FileJobTask({ if (fail) error("I/O failed") }, { finished.incrementAndGet() })
            task.run()
            assertTrue(task.isDone)
            assertEquals(1, finished.get())
        }
    }

    @Test fun canceledQueuedTaskReleasesWithoutStartingIo() {
        val finished = AtomicInteger()
        val task = FileJobTask({ fail("Canceled I/O ran") }, { finished.incrementAndGet() })
        task.cancel(true)
        assertEquals(0, finished.get())
        task.run()
        assertEquals(1, finished.get())
    }

    @Test fun cancellationWaitsForWorkerCleanupEvenWhenFutureIsAlreadyDone() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val allowCleanup = CountDownLatch(1)
        val finished = AtomicInteger()
        val task = FileJobTask({
            started.countDown()
            try {
                allowCleanup.await()
            } catch (_: InterruptedException) {
                interrupted.countDown()
                allowCleanup.await()
            }
        }, { finished.incrementAndGet() })
        val worker = Thread(task)
        try {
            worker.start()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            task.cancel(true)
            assertTrue(interrupted.await(2, TimeUnit.SECONDS))
            assertTrue(task.isDone)
            assertEquals(0, finished.get())
        } finally {
            allowCleanup.countDown()
            worker.join(2_000)
        }
        assertFalse(worker.isAlive)
        assertEquals(1, finished.get())
    }
}
