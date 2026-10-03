package me.zhanghai.android.files.storageanalysis

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class StorageAnalysisSafetyTest {
    @Test
    fun duplicateCandidateIsDiscardedIfSizeOrModificationTimeChanges() {
        assertTrue(isStableDuplicateCandidate(20, 100, 20, 100, true, false))
        assertFalse(isStableDuplicateCandidate(20, 100, 21, 100, true, false))
        assertFalse(isStableDuplicateCandidate(20, 100, 20, 101, true, false))
        assertFalse(isStableDuplicateCandidate(20, 100, 20, 100, false, false))
        assertFalse(isStableDuplicateCandidate(20, 100, 20, 100, true, true))
    }

    @Test
    fun cancellationClosesOpenScannerResourcesImmediatelyAndOnlyOnce() {
        val cancellation = ScanCancellation()
        val closed = AtomicBoolean()
        var closeCount = 0
        val registration = cancellation.track(Closeable {
            closeCount++
            closed.set(true)
        })

        cancellation.cancel()
        registration.close()

        assertTrue(closed.get())
        assertEquals(1, closeCount)
        assertThrows(CancellationException::class.java) { cancellation.check() }
    }

    @Test
    fun closingRegistrationReleasesResourceBeforeCancellation() {
        val cancellation = ScanCancellation()
        val closed = AtomicBoolean()
        val registration = cancellation.track(Closeable { closed.set(true) })

        registration.close()
        cancellation.cancel()

        assertTrue(closed.get())
    }

    @Test
    fun cancellationClosesBothStreamAndRawDescriptorExactlyOnce() {
        val cancellation = ScanCancellation()
        var streamCloseCount = 0
        var descriptorCloseCount = 0
        val ownedResources = compositeCloseable(
            Closeable { streamCloseCount++ },
            Closeable { descriptorCloseCount++ }
        )
        val registration = cancellation.track(ownedResources)

        cancellation.cancel()
        registration.close()
        ownedResources.close()

        assertEquals(1, streamCloseCount)
        assertEquals(1, descriptorCloseCount)
    }

    @Test
    fun compositeCloseStillClosesDescriptorWhenStreamCloseThrows() {
        val expected = IOException("stream close failed")
        var descriptorClosed = false
        val resources = compositeCloseable(Closeable { throw expected }, Closeable { descriptorClosed = true })

        assertSame(expected, assertThrows(IOException::class.java) { resources.close() })
        assertTrue(descriptorClosed)
    }
}
