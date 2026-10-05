/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class SyncBandwidthLimiterTest {
    @Test fun eightyMegabitsPacesTenMillionBytesForOneSecond() {
        var now = 0L
        val limiter = SyncBandwidthLimiter({ 80 }, {}, { now }, { now += it })
        repeat(100) { limiter.acquire(100_000) }
        assertEquals(1_000_000_000L, now)
    }

    @Test fun idleTimeDoesNotGrantBurstCreditAndChangingLimitResetsBudget() {
        var now = 0L
        var limit = 80
        val limiter = SyncBandwidthLimiter({ limit }, {}, { now }, { now += it })
        limiter.acquire(100_000)
        now += 20_000_000_000L
        val before = now
        limiter.acquire(100_000)
        assertEquals(10_000_000L, now - before)
        limit = 8
        limiter.acquire(100_000)
        assertEquals(100_000_000L, now - before - 10_000_000L)
        limit = 0
        val unlimitedStart = now
        limiter.acquire(Int.MAX_VALUE)
        assertEquals(unlimitedStart, now)
    }

    @Test fun waitsCheckCancellationAtLeastEveryHundredMilliseconds() {
        var now = 0L
        var cancelled = false
        val limiter = SyncBandwidthLimiter({ 1 }, { if (cancelled) throw InterruptedIOException() },
            { now }, { assertTrue(it <= 100_000_000); now += it; cancelled = true })
        try { limiter.acquire(1_000_000); fail("Cancellation must stop waiting") }
        catch (_: InterruptedIOException) { assertEquals(100_000_000L, now) }
    }

    @Test fun uploaderAndDownloaderShareOneConcurrentBudget() {
        val slept = CountDownLatch(2)
        val deadlines = java.util.Collections.synchronizedList(mutableListOf<Long>())
        val limiter = SyncBandwidthLimiter({ 80 }, {}, { 0 }, {
            deadlines += it
            slept.countDown()
            throw InterruptedException()
        })
        val executor = Executors.newFixedThreadPool(2)
        try {
            val jobs = List(2) { executor.submit { runCatching { limiter.acquire(100_000) } } }
            assertTrue(slept.await(2, TimeUnit.SECONDS))
            jobs.forEach { it.get(2, TimeUnit.SECONDS) }
            assertEquals(listOf(10_000_000L, 20_000_000L), deadlines.sorted())
        } finally { executor.shutdownNow() }
    }
}
