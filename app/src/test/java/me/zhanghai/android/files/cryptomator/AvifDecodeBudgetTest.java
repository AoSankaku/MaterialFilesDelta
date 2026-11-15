package me.zhanghai.android.files.cryptomator;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = android.app.Application.class)
public class AvifDecodeBudgetTest {
    @Test public void largePreviewReducesOutputAndAdmitsTheReportedOpaqueImage() throws Exception {
        long pixels = 6464L * 6464;
        assertEquals(4096, AvifBitmapDecoder.previewOutputLimit(32_000_000L));
        assertEquals(2048, AvifBitmapDecoder.previewOutputLimit(pixels));
        for (int depth : new int[] {8, 10, 12}) {
            AvifBitmapDecoder.validatePreviewDecodeBudget(pixels, depth, false, 2048, 2048, 780 * 1024);
        }
        assertThrows(IOException.class, () -> AvifBitmapDecoder.validatePreviewDecodeBudget(
                pixels, 10, true, 2048, 2048, 780 * 1024));
        assertThrows(IOException.class, () -> AvifBitmapDecoder.validatePreviewDecodeBudget(
                pixels, 16, false, 2048, 2048, 780 * 1024));
    }

    @Test public void nativeDecodeAdmissionIsSerializedAndInterruptedWaitsDoNotLeakPermits() throws Exception {
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch waiting = new CountDownLatch(1);
        AtomicReference<Throwable> firstFailure = new AtomicReference<>();
        AtomicReference<Throwable> secondFailure = new AtomicReference<>();
        Thread first = new Thread(() -> {
            try {
                AvifBitmapDecoder.withDecodePermit(() -> {
                    firstEntered.countDown();
                    try { releaseFirst.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { throw new InterruptedIOException(); }
                    return null;
                });
            } catch (Throwable e) { firstFailure.set(e); }
        });
        Thread second = new Thread(() -> {
            waiting.countDown();
            try {
                AvifBitmapDecoder.withDecodePermit(() -> { fail("Concurrent decode admitted"); return null; });
            } catch (Throwable e) { secondFailure.set(e); }
        });
        try {
            first.start();
            assertTrue(firstEntered.await(3, TimeUnit.SECONDS));
            second.start();
            assertTrue(waiting.await(3, TimeUnit.SECONDS));
            second.interrupt();
            second.join(3000);
            assertFalse(second.isAlive());
            assertTrue(secondFailure.get() instanceof InterruptedIOException);
        } finally {
            releaseFirst.countDown();
            first.join(3000);
            second.interrupt();
            second.join(3000);
        }
        assertFalse(first.isAlive());
        assertNull(firstFailure.get());
        assertEquals("next", AvifBitmapDecoder.withDecodePermit(() -> "next"));
    }

    @Test public void aFailedDecodeReleasesAdmissionForTheNextRequest() throws Exception {
        assertThrows(IOException.class, () -> AvifBitmapDecoder.withDecodePermit(() -> {
            throw new IOException("decode failed");
        }));
        assertTrue(AvifBitmapDecoder.withDecodePermit(() -> true));
    }
}
