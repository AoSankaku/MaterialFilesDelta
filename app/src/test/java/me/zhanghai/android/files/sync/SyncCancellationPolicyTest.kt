package me.zhanghai.android.files.sync

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class SyncCancellationPolicyTest {
    @Test fun userPauseSurvivesLaterSchedulerStopAndConsentWithdrawal() {
        val policy = SyncCancellationPolicy()
        policy.cancel(retryAllowed = false)
        policy.cancel(retryAllowed = true)
        policy.cancel(retryAllowed = true)
        assertFalse(policy.retryAllowed)
    }

    @Test fun userPauseAfterSchedulerStopDisablesAutomaticRetry() {
        val policy = SyncCancellationPolicy()
        policy.cancel(retryAllowed = true)
        assertTrue(policy.retryAllowed)
        policy.cancel(retryAllowed = false)
        assertFalse(policy.retryAllowed)
    }

    @Test fun concurrentUserPauseAndLifecycleCancellationNeverReenableRetry() {
        val policy = SyncCancellationPolicy()
        val latch = CountDownLatch(1)
        val user = Thread { latch.await(); policy.cancel(retryAllowed = false) }
        val scheduler = Thread { latch.await(); policy.cancel(retryAllowed = true) }
        user.start(); scheduler.start(); latch.countDown()
        user.join(); scheduler.join()
        assertFalse(policy.retryAllowed)
    }
}
