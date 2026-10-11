/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncCancellationCheckTest {
    @Test fun checksExpensivePolicyOnlyOnceForManyCallsWithinInterval() {
        val calls = AtomicInteger()
        val check = SyncCancellationCheck(
            isImmediatelyCancelled = { false },
            checkPolicy = { calls.incrementAndGet() },
            nanoTime = { 10L }
        )

        repeat(100_000) { check.check() }

        assertEquals(1, calls.get())
    }

    @Test fun checksPolicyAgainAtExactIntervalBoundary() {
        val calls = AtomicInteger()
        var now = 0L
        val check = SyncCancellationCheck(
            isImmediatelyCancelled = { false },
            checkPolicy = { calls.incrementAndGet() },
            nanoTime = { now }
        )

        check.check()
        now = 249_999_999L
        check.check()
        assertEquals(1, calls.get())
        now = 250_000_000L
        check.check()
        assertEquals(2, calls.get())
    }

    @Test fun retriesPolicyImmediatelyAfterFailure() {
        val calls = AtomicInteger()
        val check = SyncCancellationCheck(
            isImmediatelyCancelled = { false },
            checkPolicy = {
                if (calls.incrementAndGet() == 1) throw InterruptedIOException()
            },
            nanoTime = { 0L }
        )

        assertInterrupted { check.check() }
        check.check()
        check.check()

        assertEquals(2, calls.get())
    }

    @Test fun cancellationArrivingDuringPolicyIsObservedBeforeReturning() {
        val cancelled = AtomicBoolean()
        val policyCalls = AtomicInteger()
        val policyStarted = CountDownLatch(1)
        val releasePolicy = CountDownLatch(1)
        val check = SyncCancellationCheck(
            isImmediatelyCancelled = { cancelled.get() },
            checkPolicy = {
                policyCalls.incrementAndGet()
                policyStarted.countDown()
                if (!releasePolicy.await(5, TimeUnit.SECONDS)) throw AssertionError("Policy gate timed out")
            },
            nanoTime = { 0L }
        )
        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            try {
                check.check()
            } catch (throwable: Throwable) {
                failure.set(throwable)
            }
        }

        thread.start()
        assertTrue("Policy check did not start", policyStarted.await(5, TimeUnit.SECONDS))
        cancelled.set(true)
        releasePolicy.countDown()
        thread.join(5_000)
        assertTrue("Cancellation check did not finish", !thread.isAlive)
        assertTrue(failure.get() is InterruptedIOException)

        cancelled.set(false)
        check.check()
        assertEquals("Cancelled policy check must not advance the interval", 2, policyCalls.get())
    }

    @Test fun concurrentFirstCallsShareOnePolicyCheck() {
        val count = 6
        val calls = AtomicInteger()
        val ready = CountDownLatch(count)
        val start = CountDownLatch(1)
        val policyStarted = CountDownLatch(1)
        val releasePolicy = CountDownLatch(1)
        val failures = AtomicReference<Throwable?>()
        val check = SyncCancellationCheck(
            isImmediatelyCancelled = { false },
            checkPolicy = {
                calls.incrementAndGet()
                policyStarted.countDown()
                if (!releasePolicy.await(5, TimeUnit.SECONDS)) throw AssertionError("Policy gate timed out")
            },
            nanoTime = { 0L }
        )
        val threads = List(count) {
            Thread {
                ready.countDown()
                start.await()
                try {
                    check.check()
                } catch (throwable: Throwable) {
                    failures.compareAndSet(null, throwable)
                }
            }
        }

        threads.forEach(Thread::start)
        assertTrue("Workers did not become ready", ready.await(5, TimeUnit.SECONDS))
        start.countDown()
        assertTrue("Policy check did not start", policyStarted.await(5, TimeUnit.SECONDS))
        releasePolicy.countDown()
        threads.forEach { it.join(5_000) }

        assertTrue("A worker did not finish", threads.none(Thread::isAlive))
        assertEquals(null, failures.get())
        assertEquals(1, calls.get())
    }

    @Test fun cancellationAndThreadInterruptionBypassThrottledPolicy() {
        val cancelled = AtomicBoolean()
        val calls = AtomicInteger()
        val check = SyncCancellationCheck(
            isImmediatelyCancelled = { cancelled.get() || Thread.currentThread().isInterrupted },
            checkPolicy = { calls.incrementAndGet() },
            nanoTime = { 0L }
        )
        check.check()

        cancelled.set(true)
        assertInterrupted { check.check() }
        cancelled.set(false)

        val failure = AtomicReference<Throwable?>()
        val thread = Thread {
            Thread.currentThread().interrupt()
            try {
                check.check()
            } catch (throwable: Throwable) {
                failure.set(throwable)
            }
        }
        thread.start()
        thread.join(5_000)

        assertTrue("Interrupted worker did not finish", !thread.isAlive)
        assertTrue(failure.get() is InterruptedIOException)
        assertEquals(1, calls.get())
    }

    private fun assertInterrupted(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected InterruptedIOException")
        } catch (_: InterruptedIOException) {
            // Expected cancellation signal.
        }
    }
}
