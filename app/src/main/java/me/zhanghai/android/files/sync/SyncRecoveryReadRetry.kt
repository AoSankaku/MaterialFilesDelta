/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import at.bitfire.dav4jvm.exception.HttpException
import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.CancellationException
import javax.net.ssl.SSLException

/** Retries transient network failures during read-only sync verification and recovery inspection. */
internal object SyncRecoveryReadRetry {
    private val retryDelaysMillis = longArrayOf(2_000, 10_000)

    internal fun <T> run(
        callbacks: SyncCallbacks,
        waitMillis: (Long) -> Unit = { Thread.sleep(it) },
        read: () -> T
    ): T {
        var retryIndex = 0
        while (true) {
            checkCancelled(callbacks)
            val result = try {
                read()
            } catch (exception: Exception) {
                checkCancelled(callbacks)
                if (!isTransientNetworkReadFailure(exception) || retryIndex >= retryDelaysMillis.size) {
                    throw exception
                }
                try {
                    waitMillis(retryDelaysMillis[retryIndex])
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw InterruptedIOException("Interrupted while waiting to retry recovery read").apply {
                        initCause(interrupted)
                    }
                }
                checkCancelled(callbacks)
                retryIndex++
                continue
            }
            checkCancelled(callbacks)
            return result
        }
    }

    internal fun isTransientNetworkReadFailure(exception: Throwable): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = exception
        var foundNetworkFailure = false
        while (current != null && seen.add(current)) {
            when (current) {
                is CancellationException,
                is SSLException,
                is HttpException,
                is SyncRecoveryException,
                is StaleSyncPlanException,
                is SyncCallbackFailure -> return false
                is InterruptedIOException -> if (current !is SocketTimeoutException) return false
            }
            if (current is UnknownHostException || current is ConnectException ||
                current is NoRouteToHostException || current is SocketTimeoutException ||
                current is ProtocolException || current is EOFException || current is SocketException
            ) {
                foundNetworkFailure = true
            }
            current = current.cause
        }
        return foundNetworkFailure
    }

    private fun checkCancelled(callbacks: SyncCallbacks) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Recovery read interrupted")
        callbacks.checkCancelled()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Recovery read interrupted")
    }
}
