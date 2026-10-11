/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.InterruptedIOException

/** Throttles expensive run-policy checks while keeping cancellation signals immediately visible. */
internal class SyncCancellationCheck(
    private val isImmediatelyCancelled: () -> Boolean,
    private val checkPolicy: () -> Unit,
    private val nanoTime: () -> Long = System::nanoTime,
    private val policyIntervalNanos: Long = POLICY_INTERVAL_NANOS
) {
    private val policyLock = Any()
    @Volatile private var lastSuccessfulPolicyCheckNanos = NO_POLICY_CHECK

    init {
        require(policyIntervalNanos >= 0)
    }

    fun check() {
        checkImmediate()
        if (isPolicyCheckDue(nanoTime(), lastSuccessfulPolicyCheckNanos)) {
            synchronized(policyLock) {
                checkImmediate()
                if (isPolicyCheckDue(nanoTime(), lastSuccessfulPolicyCheckNanos)) {
                    checkPolicy()
                    // Policy callbacks may be slow. Start the next interval after they complete.
                    checkImmediate()
                    lastSuccessfulPolicyCheckNanos = nanoTime()
                }
                checkImmediate()
            }
        }
        checkImmediate()
    }

    private fun isPolicyCheckDue(nowNanos: Long, lastCheckNanos: Long): Boolean =
        lastCheckNanos == NO_POLICY_CHECK || nowNanos - lastCheckNanos >= policyIntervalNanos

    /** Checks cancellation without acquiring the policy lock; safe while holding the manager lock. */
    fun checkImmediate() {
        if (isImmediatelyCancelled()) throw InterruptedIOException()
    }

    private companion object {
        const val POLICY_INTERVAL_NANOS = 250_000_000L
        const val NO_POLICY_CHECK = Long.MIN_VALUE
    }
}
