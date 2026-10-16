/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import at.bitfire.dav4jvm.exception.HttpException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRecoveryReadRetryTest {
    @Test
    fun retriesOnlyTransientNetworkCausesWithBoundedDelaysAndKeepsLastCause() {
        val networkFailures = listOf(
            UnknownHostException("dns"), ConnectException("connect"),
            NoRouteToHostException("route"), SocketTimeoutException("timeout"),
            ProtocolException("unexpected end of stream"), EOFException("truncated body"),
            SocketException("connection reset")
        )
        for (networkFailure in networkFailures) {
            val calls = mutableListOf<Int>()
            val delays = mutableListOf<Long>()
            var finalFailure: IOException? = null

            val thrown = assertThrows(IOException::class.java) {
                SyncRecoveryReadRetry.run(callbacks(), waitMillis = { delays += it }) {
                    calls += 1
                    IOException("read failed ${calls.size}", networkFailure).also {
                        finalFailure = it
                        throw it
                    }
                }
            }

            assertEquals(3, calls.size)
            assertEquals(listOf(2_000L, 10_000L), delays)
            assertSame(finalFailure, thrown)
            assertTrue(SyncRecoveryReadRetry.isTransientNetworkReadFailure(requireNotNull(finalFailure)))
            assertTrue(causeChainContains(thrown, networkFailure.javaClass))
        }
    }

    @Test
    fun transientFailureRetriesThenReturnsFreshReadResult() {
        var calls = 0
        val delays = mutableListOf<Long>()

        val result = SyncRecoveryReadRetry.run(callbacks(), waitMillis = { delays += it }) {
            calls++
            if (calls == 1) throw IOException("wrapped DNS failure", UnknownHostException("dns"))
            "fresh comparison"
        }

        assertEquals("fresh comparison", result)
        assertEquals(2, calls)
        assertEquals(listOf(2_000L), delays)
    }

    @Test
    fun cancellationInterruptedIoHttpSslAndStaleFailuresAreNotRetried() {
        val unknownHost = UnknownHostException("nested transient cause")
        val failures = listOf(
            IOException("Recovery file changed during comparison"),
            SyncRecoveryException(IOException("wrapped DNS failure", unknownHost)),
            StaleSyncPlanException().apply { initCause(unknownHost) },
            SyncCallbackFailure(IOException("callback failed", unknownHost)),
            InterruptedIOException("cancelled read").apply { initCause(unknownHost) },
            SSLException("TLS verification failed").apply { initCause(unknownHost) },
            HttpException(403, "Forbidden"),
            CancellationException("cancelled")
        )
        for (failure in failures) {
            var calls = 0
            val delays = mutableListOf<Long>()

            val thrown = assertThrows(Exception::class.java) {
                SyncRecoveryReadRetry.run(callbacks(), waitMillis = { delays += it }) {
                    calls++
                    throw failure
                }
            }

            assertSame(failure, thrown)
            assertEquals(1, calls)
            assertTrue(delays.isEmpty())
        }
    }

    @Test
    fun interruptionDuringWaitStopsBeforeAnotherRead() {
        val originalInterruptState = Thread.currentThread().isInterrupted
        var calls = 0
        val delays = mutableListOf<Long>()
        try {
            val thrown = assertThrows(InterruptedIOException::class.java) {
                SyncRecoveryReadRetry.run(callbacks(), waitMillis = { delay ->
                    delays += delay
                    Thread.currentThread().interrupt()
                }) {
                    calls++
                    throw UnknownHostException("dns")
                }
            }

            assertEquals("Recovery read interrupted", thrown.message)
            assertEquals(1, calls)
            assertEquals(listOf(2_000L), delays)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            if (!originalInterruptState) Thread.interrupted()
        }
    }

    @Test
    fun cancellationAfterWaitStopsBeforeAnotherRead() {
        var cancellationChecks = 0
        var reads = 0
        val delays = mutableListOf<Long>()
        val cancellation = CancellationException("cancelled during retry wait")
        val callbacks = object : SyncCallbacks {
            override fun checkCancelled() {
                cancellationChecks++
                if (cancellationChecks == 3) throw cancellation
            }
            override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
            override fun onOperation(operation: SyncOperation) = Unit
            override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        }

        val thrown = assertThrows(CancellationException::class.java) {
            SyncRecoveryReadRetry.run(callbacks, waitMillis = { delays += it }) {
                reads++
                throw UnknownHostException("dns")
            }
        }

        assertSame(cancellation, thrown)
        assertEquals(1, reads)
        assertEquals(listOf(2_000L), delays)
    }

    private fun callbacks() = object : SyncCallbacks {
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }

    private fun causeChainContains(throwable: Throwable, type: Class<out Throwable>): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            if (type.isInstance(current)) return true
            current = current.cause
        }
        return false
    }
}
