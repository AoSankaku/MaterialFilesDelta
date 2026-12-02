package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder;
import me.zhanghai.android.files.viewer.image.ImageViewerActivity;
import me.zhanghai.android.files.viewer.text.TextEditorActivity;
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity;

import org.deltavault.core.LocalStore;
import org.deltavault.core.VaultSession;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;

import java.net.URI;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadow.api.Shadow;

import java8.nio.file.Path;

import static me.zhanghai.android.files.cryptomator.AutoLockSettings.NO_BACKGROUND_TIMEOUT;
import static org.junit.Assert.*;
import static org.mockito.Mockito.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 28)
public class CryptomatorSessionsTest {
    @Test public void bootRetentionIsPerVaultAndEndsOnManualLock() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path retainedRoot = root("/vault");
        Path normalRoot = root("/other.sec");
        CryptomatorSessions.Entry retained = sessions.create(retainedRoot,
                mock(VaultSession.class), mock(LocalStore.class), 15, null);
        CryptomatorSessions.Entry normal = sessions.createSolid(normalRoot,
                mock(SolidExplorerFolder.class), NO_BACKGROUND_TIMEOUT);
        sessions.setUnlockCredential(retained, "saved-device-session", true);
        sessions.onScreenOff();
        assertSame(retained, sessions.find(retainedRoot));
        assertTrue(normal.revoked);

        sessions.onAppBackgrounded();
        clock.now = 360_000;
        idleCurrentTurn();
        sessions.onTaskRemoved();
        assertSame(retained, sessions.find(retainedRoot));
        try (CryptomatorSessions.FileOperation operation = sessions.beginFileOperation()) {
            sessions.lockAll();
            assertFalse(sessions.canConfigureUnlock(retained));
        }
        assertTrue(retained.revoked);
    }

    @Test public void restrictingASavedUnlockOnlyLocksTheMatchingVaultAndCancelsInFlightUnlocks() {
        CryptomatorSessions sessions = sessions(new FakeClock());
        Path target = root("/target.sec");
        Path other = root("/other");
        CryptomatorSessions.Entry targetEntry = sessions.createSolid(target, mock(SolidExplorerFolder.class), 60);
        CryptomatorSessions.Entry otherEntry = sessions.create(other,
                mock(VaultSession.class), mock(LocalStore.class), 60, null);
        sessions.setUnlockCredential(targetEntry, "target-record", true);
        sessions.setUnlockCredential(otherEntry, "other-record", true);
        long before = sessions.screenLockEpoch();
        try (CryptomatorSessions.FileOperation operation = sessions.beginFileOperation()) {
            assertTrue(sessions.onSavedUnlockRestricted("target-record"));
            assertFalse(sessions.canConfigureUnlock(targetEntry));
            assertSame(otherEntry, sessions.find(other));
            assertEquals(before + 1, sessions.screenLockEpoch());
        }
        assertTrue(targetEntry.revoked);
        assertSame(otherEntry, sessions.find(other));
        sessions.revokeAll(false);
    }

    @Test public void screenOffRevokesBothFormatsImmediatelyAndCanBeDisabled() {
        AtomicBoolean enabled = new AtomicBoolean(true);
        AtomicBoolean interactive = new AtomicBoolean(true);
        CryptomatorSessions sessions = new CryptomatorSessions(
                new Handler(Looper.getMainLooper()), new FakeClock(), () -> { },
                enabled::get, interactive::get);
        Path vaultRoot = root("/vault");
        Path solidRoot = root("/solid.sec");
        VaultSession vault = mock(VaultSession.class);
        SolidExplorerFolder solid = mock(SolidExplorerFolder.class);
        CryptomatorSessions.Entry first = sessions.create(vaultRoot, vault, mock(LocalStore.class), 60, null);
        CryptomatorSessions.Entry second = sessions.createSolid(solidRoot, solid, 60);
        long before = sessions.screenLockEpoch();

        try (CryptomatorSessions.FileOperation operation = sessions.beginFileOperation()) {
            interactive.set(false);
            sessions.onScreenOff();
            assertTrue(first.revoked);
            assertTrue(second.revoked);
            assertEquals(CryptomatorSessions.LockReason.SCREEN_OFF, first.getLockReason());
            assertEquals(CryptomatorSessions.LockReason.SCREEN_OFF, second.getLockReason());
            assertFalse(sessions.hasUnlockedSessions());
            assertEquals(before + 1, sessions.screenLockEpoch());
            assertNull(sessions.create(vaultRoot, mock(VaultSession.class), mock(LocalStore.class), 60, null));
            verify(vault).close();
            verify(solid).close();
        }

        interactive.set(true);
        CryptomatorSessions.Entry reopened = sessions.create(
                vaultRoot, mock(VaultSession.class), mock(LocalStore.class), 60, null);
        enabled.set(false);
        interactive.set(false);
        sessions.onScreenOff();
        assertSame(reopened, sessions.find(vaultRoot));
        assertEquals(before + 1, sessions.screenLockEpoch());
        sessions.revokeAll(false);
    }

    @Test public void changedStorageInvalidatesOnlyItsOwnSessionEvenWhileFileWorkIsActive() {
        CryptomatorSessions sessions = sessions(new FakeClock());
        Path changedRoot = root("/changed");
        Path otherRoot = root("/other");
        CryptomatorSessions.Entry changed = sessions.create(changedRoot,
                mock(VaultSession.class), mock(LocalStore.class), 60, null);
        CryptomatorSessions.Entry other = sessions.create(otherRoot,
                mock(VaultSession.class), mock(LocalStore.class), 60, null);
        try (CryptomatorSessions.FileOperation operation = sessions.beginFileOperation()) {
            changed.notifyStorageChange();
            assertNull(sessions.find(changedRoot));
            assertEquals(CryptomatorSessions.LockReason.STORAGE_CHANGED, changed.getLockReason());
            idleCurrentTurn();
            assertTrue(changed.revoked);
            assertSame(other, sessions.find(otherRoot));
        }
        sessions.revoke(other, false);
    }

    @Test public void backupReservationPreventsUnlockUntilReleased() throws Exception {
        CryptomatorSessions sessions = sessions(new FakeClock());
        Path root = root("/backup-source");
        VaultSession vault = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);

        AutoCloseable reservation = sessions.reserveLockedRoot(root);
        assertNotNull(reservation);
        assertTrue(sessions.isRootReserved(root));
        assertNull(sessions.reserveLockedRoot(root));
        assertNull(sessions.create(root, vault, store, 60, null));
        reservation.close();

        try (AutoCloseable next = sessions.reserveLockedRoot(root)) {
            assertNotNull(next);
            reservation.close();
            assertNull(sessions.create(root, vault, store, 60, null));
        }
        assertFalse(sessions.isRootReserved(root));
        CryptomatorSessions.Entry opened = sessions.create(root, vault, store, 60, null);
        assertNotNull(opened);
        assertNull(sessions.reserveLockedRoot(root));
        sessions.revoke(opened, false);
    }

    @Test public void detachedSessionAndNavigationAreRestoredByVaultRoot() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/vault");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener firstListener = entry -> fail("Detached owner was called");
        CryptomatorSessions.Listener nextListener = entry -> revoked.incrementAndGet();

        CryptomatorSessions.Entry entry = sessions.create(root, session, store, 60, firstListener);
        sessions.updateNavigation(entry, "decrypted-child", Arrays.asList("", "decrypted-parent"));
        sessions.detach(entry, firstListener);

        CryptomatorSessions.Entry reopened = sessions.attach(root, nextListener);
        assertSame(entry, reopened);
        assertSame(session, reopened.session);
        assertSame(store, reopened.store);
        assertEquals("decrypted-child", reopened.currentDirectoryId());
        assertEquals(Arrays.asList("", "decrypted-parent"), reopened.parents());
        assertTrue(sessions.hasUnlockedSessions());

        sessions.revoke(reopened, false);
        assertFalse(sessions.hasUnlockedSessions());
        assertEquals(0, revoked.get());
        verify(store).close();
        verify(session).close();
    }

    @Test public void inAppMediaAndTextPreviewsDoNotCountTowardTheDefaultThirtySecondTimeout() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/vault");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener listener = ignored -> revoked.incrementAndGet();
        int timeoutSeconds = AutoLockSettings.DEFAULT_SECONDS;
        assertEquals(30, timeoutSeconds);
        CryptomatorSessions.Entry entry = sessions.create(root, session, store, timeoutSeconds, listener);
        Activity fileList = mock(Activity.class);

        sessions.onActivityStarted(fileList);
        sessions.onActivityStarted(fileList); // Duplicate callbacks cannot inflate the started count.
        for (Activity preview : List.of(mock(ImageViewerActivity.class), mock(VideoPreviewActivity.class),
                mock(TextEditorActivity.class), mock(VaultTextEditorActivity.class))) {
            sessions.onActivityStopped(mock(Activity.class));
            sessions.onActivityStopped(fileList);
            clock.now += 500; // A viewer handoff can span several main-loop turns.
            idleFor(500);
            sessions.onActivityStarted(preview);
            clock.now += 31_000;
            idleFor(31_000);
            assertTrue(sessions.hasUnlockedSessions());
            sessions.onActivityStarted(fileList);
            sessions.onActivityStopped(preview);
            assertSame(entry, sessions.find(root));
        }
        assertEquals(0, revoked.get());
        verifyNoInteractions(store, session);

        // The deadline begins once the app is backgrounded.
        sessions.onActivityStopped(fileList);
        clock.now += 1_000;
        idleFor(1_000);
        clock.now += 28_999;
        idleFor(28_999);
        assertSame(entry, sessions.find(root));
        clock.now++;
        idleFor(1);
        assertNull(sessions.find(root));
        assertEquals(1, revoked.get());
        verify(store).close();
        verify(session).close();
    }

    @Test public void confirmedBackgroundDeadlineUsesLastStopTimeAndExpiresBeforeForegroundCancel() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/stop-timestamp");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener listener = ignored -> revoked.incrementAndGet();
        CryptomatorSessions.Entry entry = sessions.create(root, session, store, 15, listener);
        Activity activity = mock(Activity.class);
        sessions.onActivityStarted(activity);

        clock.now = 5_000;
        sessions.onActivityStopped(activity);
        clock.now = 6_000;
        idleFor(1_000); // Confirmation still establishes the deadline from the stop at 5,000 ms.
        clock.now = 19_999;
        assertSame(entry, sessions.find(root));

        // A quick callback after the elapsed deadline must expire before canceling its Handler.
        clock.now = 20_000;
        sessions.onActivityStarted(activity);
        assertNull(sessions.find(root));
        assertEquals(1, revoked.get());
        verify(store).close();
        verify(session).close();
    }

    @Test public void pendingBackgroundTimeExpiresBeforeQueuedConfirmationAndActivityStart() {
        assertPendingBackgroundExpiry(false);
    }

    @Test public void pendingBackgroundTimeExpiresBeforeVaultAttachment() {
        assertPendingBackgroundExpiry(true);
    }

    private void assertPendingBackgroundExpiry(boolean attachFirst) {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/pending-background");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener listener = ignored -> revoked.incrementAndGet();
        sessions.create(root, session, store, 15, listener);
        Activity activity = mock(Activity.class);
        sessions.onActivityStarted(activity);
        clock.now = 1_000;
        sessions.onActivityStopped(activity);
        // Deliberately do not idle the Looper. Its confirmation callback is still queued.
        clock.now = 16_000;
        if (attachFirst) assertNull(sessions.attach(root, listener));
        else sessions.onActivityStarted(activity);
        assertNull(sessions.find(root));
        assertEquals(1, revoked.get());
        verify(store).close();
        verify(session).close();
        idleCurrentTurn();
        assertFalse(sessions.hasUnlockedSessions());
    }

    @Test public void elapsedBackgroundDeadlineRevokesBeforeSessionCanBeRestored() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/vault");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener listener = entry -> revoked.incrementAndGet();
        CryptomatorSessions.Entry entry = sessions.create(root, session, store, 15, listener);
        sessions.detach(entry, listener);

        sessions.onAppBackgrounded();
        clock.now += 15_000;
        assertNull(sessions.attach(root, ignored -> fail("Expired session was restored")));

        assertEquals("A detached Activity listener must not be retained or notified", 0, revoked.get());
        assertFalse(sessions.hasUnlockedSessions());
        verify(store).close();
        verify(session).close();
    }

    @Test public void reopeningAfterElapsedDeadlineRevokesBeforeReturningDecryptedState() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/elapsed-before-handler");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener listener = entry -> revoked.incrementAndGet();
        CryptomatorSessions.Entry entry = sessions.create(root, session, store, 15, listener);
        sessions.detach(entry, listener);
        sessions.onAppBackgrounded();

        // The main Handler is not advanced: restoration itself must enforce elapsedRealtime.
        clock.now += 15_000;
        assertNull(sessions.attach(root, ignored -> fail("Expired directory state was exposed")));
        assertEquals("A detached Activity listener must not be retained or notified", 0, revoked.get());
        verify(store).close();
        verify(session).close();
    }

    @Test public void noBackgroundTimerKeepsVaultUnlockedUntilScreenOff() {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/no-background-timeout");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        AtomicInteger revoked = new AtomicInteger();
        CryptomatorSessions.Listener listener = entry -> revoked.incrementAndGet();
        CryptomatorSessions.Entry entry = sessions.create(
                root, session, store, NO_BACKGROUND_TIMEOUT, listener);
        Activity activity = mock(Activity.class);
        sessions.onActivityStarted(activity);
        sessions.onActivityStopped(activity);
        clock.now = 360_000;
        assertSame(entry, sessions.attach(root, listener)); // Confirmation is still queued.
        idleFor(1_000);
        assertTrue(sessions.hasUnlockedSessions());
        sessions.onActivityStarted(activity);
        assertSame(entry, sessions.find(root));
        assertEquals(0, revoked.get());
        verifyNoInteractions(session, store);

        sessions.onScreenOff();
        assertFalse(sessions.hasUnlockedSessions());
        assertEquals(1, revoked.get());
        assertEquals(CryptomatorSessions.LockReason.SCREEN_OFF, entry.getLockReason());
        verify(store).close();
        verify(session).close();
    }

    @Test public void noBackgroundTimerStillLocksOnTaskRemoval() {
        CryptomatorSessions sessions = sessions(new FakeClock());
        Path root = root("/task-removal");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        sessions.create(root, session, store, NO_BACKGROUND_TIMEOUT, null);
        sessions.onAppBackgrounded();
        assertTrue(sessions.hasUnlockedSessions());
        sessions.onTaskRemoved();
        assertNull(sessions.find(root));
        verify(session).close();
        verify(store).close();
    }

    @Test public void changingAutoLockChoiceOnlyAppliesToNextUnlockedSession() throws Exception {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/settings");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        CryptomatorSessions.Listener listener = ignored -> {};
        CryptomatorSessions.Entry entry = sessions.create(root, session, store, 300, listener);
        sessions.detach(entry, listener);

        AutoLockSettings settings = new AutoLockSettings(org.robolectric.RuntimeEnvironment.getApplication());
        settings.setSeconds(NO_BACKGROUND_TIMEOUT);
        assertEquals(300, entry.timeoutSeconds);
        sessions.onAppBackgrounded();
        assertTrue(sessions.hasUnlockedSessions());
        clock.now += 300_000;
        assertFalse(sessions.hasUnlockedSessions());
        sessions.onAppForegrounded();
        CryptomatorSessions.Entry next = sessions.create(root, mock(VaultSession.class), mock(LocalStore.class),
                new AutoLockSettings(org.robolectric.RuntimeEnvironment.getApplication()).seconds(), listener);
        assertEquals(NO_BACKGROUND_TIMEOUT, next.timeoutSeconds);
        sessions.onAppBackgrounded();
        clock.now += 360_000;
        assertTrue(sessions.hasUnlockedSessions());
        sessions.onTaskRemoved();
        verify(store).close();
        verify(session).close();
    }

    @Test public void changingTimeoutWhileBackgroundedPreservesExistingDeadline() throws Exception {
        FakeClock clock = new FakeClock();
        CryptomatorSessions sessions = sessions(clock);
        Path root = root("/deadline-not-extended");
        VaultSession session = mock(VaultSession.class);
        LocalStore store = mock(LocalStore.class);
        CryptomatorSessions.Listener listener = ignored -> {};
        CryptomatorSessions.Entry entry = sessions.create(root, session, store, 15, listener);
        sessions.detach(entry, listener);
        sessions.onAppBackgrounded();
        clock.now += 5_000;

        new AutoLockSettings(org.robolectric.RuntimeEnvironment.getApplication()).setSeconds(300);
        assertEquals(15, entry.timeoutSeconds);
        clock.now += 10_000;
        assertNull(sessions.attach(root, ignored -> fail("Existing deadline was extended")));
        verify(store).close();
        verify(session).close();
    }

    @Test public void sessionStateDoesNotSurviveAProcessOwnerRecreation() {
        CryptomatorSessions firstProcess = sessions(new FakeClock());
        Path root = root("/vault");
        CryptomatorSessions.Entry entry = firstProcess.create(
                root, mock(VaultSession.class), mock(LocalStore.class), 60, ignored -> {});

        CryptomatorSessions afterProcessDeath = sessions(new FakeClock());
        assertNull(afterProcessDeath.find(root));
        assertFalse(afterProcessDeath.hasUnlockedSessions());
        firstProcess.revoke(entry, false);
    }

    private static void idleCurrentTurn() {
        idleFor(0);
    }

    private static void idleFor(long millis) {
        ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idleFor(millis, TimeUnit.MILLISECONDS);
    }

    private static CryptomatorSessions sessions(FakeClock clock) {
        return new CryptomatorSessions(new Handler(Looper.getMainLooper()), clock);
    }

    private static Path root(String path) {
        Path root = mock(Path.class);
        when(root.toAbsolutePath()).thenReturn(root);
        when(root.normalize()).thenReturn(root);
        when(root.toUri()).thenReturn(URI.create("file:///storage/emulated/0" + path));
        return root;
    }

    private static final class FakeClock implements java.util.function.LongSupplier {
        long now;
        @Override public long getAsLong() { return now; }
    }
}
