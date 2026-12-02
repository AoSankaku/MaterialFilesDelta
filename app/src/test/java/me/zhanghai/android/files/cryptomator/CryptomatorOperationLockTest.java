package me.zhanghai.android.files.cryptomator;

import android.os.Handler;
import android.os.Looper;

import org.deltavault.core.LocalStore;
import org.deltavault.core.VaultSession;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowLooper;

import java.net.URI;
import java.util.concurrent.atomic.AtomicInteger;

import java8.nio.file.Path;

import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
public class CryptomatorOperationLockTest {
    private long now;
    private final AtomicInteger changes = new AtomicInteger();
    private final CryptomatorSessions owner = new CryptomatorSessions(
            new Handler(Looper.getMainLooper()), () -> now, changes::incrementAndGet);

    @Test public void taskRemovalOrNotificationLockRevokesEveryIdleVault() {
        CryptomatorSessions.Entry first = create("first", 300);
        CryptomatorSessions.Entry second = create("second", 300);
        AtomicInteger locks = new AtomicInteger();
        owner.addLockListener(locks::incrementAndGet);
        owner.lockAll();
        assertEquals(0, owner.getUnlockedSessionCount());
        assertFalse(owner.isLockPending());
        assertEquals(2, locks.get());
        verify(first.session).close();
        verify(second.store).close();
    }

    @Test public void lockWaitsForLastOperationAndSurvivesForegroundReturn() {
        CryptomatorSessions.Entry entry = create("move", 300);
        CryptomatorSessions.FileOperation first = owner.beginFileOperation();
        CryptomatorSessions.FileOperation second = owner.beginFileOperation();
        owner.lockAll();
        owner.lockAll();
        owner.onAppForegrounded();
        assertTrue(owner.isLockPending());
        assertEquals(1, owner.getUnlockedSessionCount());
        first.close();
        first.close();
        verifyNoInteractions(entry.session, entry.store);
        second.close();
        assertFalse(owner.hasUnlockedSessions());
        assertFalse(owner.isLockPending());
        verify(entry.session).close();
        verify(entry.store).close();
        assertEquals("unlock, lock pending, locked", 3, changes.get());
    }

    @Test public void elapsedBackgroundTimeoutAlsoWaitsForFileOperation() {
        CryptomatorSessions.Entry entry = create("background", 15);
        CryptomatorSessions.FileOperation operation = owner.beginFileOperation();
        owner.onAppBackgrounded();
        now = 15_000;
        assertTrue(owner.hasUnlockedSessions());
        assertTrue(owner.isLockPending());
        verifyNoInteractions(entry.store, entry.session);
        operation.close();
        assertTrue(entry.revoked);
        verify(entry.session).close();
    }

    @Test public void deferredLockClosesAllVaultsAfterTheLastOperation() {
        CryptomatorSessions.Entry first = create("deferred-first", 300);
        CryptomatorSessions.Entry second = create("deferred-second", 300);
        CryptomatorSessions.FileOperation operation = owner.beginFileOperation();
        owner.lockAll();
        operation.close();
        assertEquals(0, owner.getUnlockedSessionCount());
        verify(first.store).close();
        verify(second.store).close();
    }

    @Test public void elapsedDeadlineIsEnforcedWhenWorkerFinishesBeforeTimerRuns() {
        CryptomatorSessions.Entry entry = create("deadline", 15);
        CryptomatorSessions.FileOperation operation = owner.beginFileOperation();
        owner.onAppBackgrounded();
        now = 15_000;
        operation.close();
        assertTrue(entry.revoked);
        assertEquals(0, owner.getUnlockedSessionCount());
        verify(entry.store).close();
    }

    @Test public void workerReleasePostsLockBackToMainThread() throws Exception {
        CryptomatorSessions.Entry entry = create("thread", 300);
        CryptomatorSessions.FileOperation operation = owner.beginFileOperation();
        owner.lockAll();
        Thread worker = new Thread(operation::close);
        worker.start();
        worker.join(2_000);
        assertFalse(worker.isAlive());
        verifyNoInteractions(entry.store, entry.session);
        ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
        assertTrue(entry.revoked);
        verify(entry.session).close();
    }

    @Test public void queuedOperationProtectsVaultUnlockedAfterItWasSubmitted() {
        CryptomatorSessions.FileOperation operation = owner.beginFileOperation();
        CryptomatorSessions.Entry entry = create("queued", 300);
        owner.lockAll();
        verifyNoInteractions(entry.store, entry.session);
        operation.close();
        assertTrue(entry.revoked);
    }

    private CryptomatorSessions.Entry create(String name, int timeout) {
        Path root = mock(Path.class);
        when(root.toAbsolutePath()).thenReturn(root);
        when(root.normalize()).thenReturn(root);
        when(root.toUri()).thenReturn(URI.create("file:///storage/emulated/0/" + name));
        return owner.create(root, mock(VaultSession.class), mock(LocalStore.class), timeout, null);
    }
}
