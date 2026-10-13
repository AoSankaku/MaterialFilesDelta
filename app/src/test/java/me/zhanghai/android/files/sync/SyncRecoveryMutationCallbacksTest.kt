package me.zhanghai.android.files.sync

import java.io.InterruptedIOException
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncRecoveryMutationCallbacksTest {
    @Test fun journalAndMutationCheckpointStillRejectsAfterProviderConsumesInterrupt() {
        val stopSignal = SyncRecoveryStopSignal()
        val callbacks = SyncRecoveryMutationCallbacks(
            cancellationCheck = stopSignal::check,
            progressCallback = { _, _, _, _, _ -> },
            journalCallback = {},
            finishedCallback = {}
        )

        stopSignal.stop()
        Thread.currentThread().interrupt()
        try {
            assertTrue("The test must clear the interrupt like a provider that consumed it",
                Thread.interrupted())
            try {
                callbacks.checkCancelled()
                fail("A later recovery journal/mutation checkpoint must observe the sticky stop")
            } catch (_: InterruptedIOException) {
                // The service stop remains visible even though the worker interrupt was consumed.
            }
        } finally {
            Thread.interrupted()
        }
    }
}
