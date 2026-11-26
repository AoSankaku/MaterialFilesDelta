/*
 * Copyright (c) 2026 Cryptomator vault integration contributors.
 */
package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import me.zhanghai.android.files.R;
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder;
import org.deltavault.core.RemoteStore;
import android.os.SystemClock;
import android.os.Bundle;

import androidx.annotation.MainThread;
import androidx.preference.PreferenceManager;

import org.deltavault.core.VaultSession;

import java8.nio.file.Path;

import java.lang.ref.WeakReference;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Process-memory owner for unlocked vaults that must survive in-app Activity transitions. */
public final class CryptomatorSessions implements Application.ActivityLifecycleCallbacks {
    public enum LockReason { MANUAL, BACKGROUND_TIMEOUT, SCREEN_OFF, STORAGE_CHANGED }

    interface Listener {
        void onSessionRevoked(Entry entry);
    }

    private static final long NO_BACKGROUND = -1L;
    // A blocked main loop must not turn a deferred internal transition into unlimited retention.
    private static final long MAX_UNCONFIRMED_TRANSITION_MILLIS = 1_000L;
    private static volatile CryptomatorSessions instance;

    public static synchronized void initialize(Application application) {
        if (instance != null) return;
        String key = application.getString(R.string.pref_key_vault_lock_on_screen_off);
        PowerManager power = (PowerManager) application.getSystemService(Context.POWER_SERVICE);
        CryptomatorSessions sessions = new CryptomatorSessions(
                new Handler(Looper.getMainLooper()), SystemClock::elapsedRealtime,
                () -> CryptomatorSessionService.update(application),
                () -> PreferenceManager.getDefaultSharedPreferences(application).getBoolean(key, true),
                () -> power != null && power.isInteractive());
        sessions.unlockCredentials = new VaultUnlockCredentials(application);
        // ACTION_SCREEN_OFF is a protected system-only broadcast.
        application.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) sessions.onScreenOff();
            }
        }, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        application.registerActivityLifecycleCallbacks(sessions);
        instance = sessions;
    }

    static synchronized CryptomatorSessions get(Application application) {
        initialize(application);
        return instance;
    }

    public static boolean hasUnlockedSessions(Application application) {
        return get(application).hasUnlockedSessions();
    }

    public boolean hasLockableVaults() {
        return hasUnlockedSessions() || (unlockCredentials != null && unlockCredentials.hasArmedBoot());
    }

    private final Handler handler;
    private final LongSupplier elapsedClock;
    private final Runnable stateChanged;
    private final BooleanSupplier screenOffLockEnabled;
    private final BooleanSupplier screenInteractive;
    private long screenLockEpoch;
    private VaultUnlockCredentials unlockCredentials;
    private final Map<String, Entry> entries = new HashMap<>();
    private final Map<String, Object> lockedRootReservations = new HashMap<>();
    private final Map<Entry, Boolean> pendingLocks = new IdentityHashMap<>();
    private final Set<Activity> startedActivities = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<Runnable> lockListeners = new java.util.HashSet<>();
    private final Runnable confirmBackground = this::confirmBackground;
    private boolean foreground;
    private long pendingBackgroundAt = NO_BACKGROUND;
    private int fileOperationCount;

    CryptomatorSessions(Handler handler, LongSupplier elapsedClock) {
        this(handler, elapsedClock, () -> { });
    }

    CryptomatorSessions(Handler handler, LongSupplier elapsedClock, Runnable stateChanged) {
        this(handler, elapsedClock, stateChanged, () -> true, () -> true);
    }

    CryptomatorSessions(Handler handler, LongSupplier elapsedClock, Runnable stateChanged,
                        BooleanSupplier screenOffLockEnabled, BooleanSupplier screenInteractive) {
        this.handler = handler;
        this.elapsedClock = elapsedClock;
        this.stateChanged = stateChanged;
        this.screenOffLockEnabled = screenOffLockEnabled;
        this.screenInteractive = screenInteractive;
    }

    @MainThread
    void onScreenOff() {
        revokeIneligibleBootRetentions();
        if (!screenOffLockEnabled.getAsBoolean()) return;
        ++screenLockEpoch;
        for (Entry entry : snapshot()) {
            if (entry.bootCredentialId != null) continue;
            entry.lockReason = LockReason.SCREEN_OFF;
            revoke(entry, true);
        }
    }

    @MainThread
    long screenLockEpoch() {
        return screenLockEpoch;
    }

    @MainThread
    boolean blocksUnlock() {
        return screenOffLockEnabled.getAsBoolean() && !screenInteractive.getAsBoolean();
    }

    @Override public void onActivityStarted(Activity activity) {
        expirePendingDeadlines();
        if (!startedActivities.add(activity)) return;
        if (startedActivities.size() != 1) return;

        // Activity-to-Activity transitions can report the old stop before the new start.
        // Expire any previously established deadline before canceling it on foreground return.
        if (pendingBackgroundAt != NO_BACKGROUND) {
            revokeIneligibleBootRetentions();
            pendingBackgroundAt = NO_BACKGROUND;
            handler.removeCallbacks(confirmBackground);
            foreground = true;
            return;
        }
        onAppForegrounded();
    }

    @Override public void onActivityStopped(Activity activity) {
        if (!startedActivities.remove(activity)) return;
        if (startedActivities.isEmpty()) scheduleBackgroundConfirmation();
    }

    @Override public void onActivityDestroyed(Activity activity) {
        // Defensive cleanup for test hosts or unusual lifecycle paths that omit onStop.
        if (startedActivities.remove(activity) && startedActivities.isEmpty()) {
            scheduleBackgroundConfirmation();
        }
    }

    @Override public void onActivityCreated(Activity activity, Bundle state) { }
    @Override public void onActivityResumed(Activity activity) { }
    @Override public void onActivityPaused(Activity activity) { }
    @Override public void onActivitySaveInstanceState(Activity activity, Bundle outState) { }

    private void scheduleBackgroundConfirmation() {
        pendingBackgroundAt = elapsedClock.getAsLong();
        handler.removeCallbacks(confirmBackground);
        // Defer to the end of this main-loop turn so an in-app Activity transition can start.
        handler.post(confirmBackground);
    }

    /** Positive deadlines remain authoritative even if the end-of-loop callback has not run. */
    private void expirePendingDeadlines() {
        if (pendingBackgroundAt == NO_BACKGROUND || !startedActivities.isEmpty()) return;
        long now = elapsedClock.getAsLong();
        for (Entry entry : snapshot()) {
            if (entry.bootCredentialId != null) continue;
            long delay = entry.timeoutSeconds * 1000L;
            // Zero seconds normally locks in confirmBackground() at the end of this turn.
            // If that callback is stalled, only a bounded internal transition remains eligible.
            long pendingLimit = delay == 0 ? MAX_UNCONFIRMED_TRANSITION_MILLIS : delay;
            if (now >= pendingBackgroundAt && now - pendingBackgroundAt >= pendingLimit) {
                requestLock(entry, true, LockReason.BACKGROUND_TIMEOUT);
            }
        }
    }

    private void confirmBackground() {
        if (pendingBackgroundAt == NO_BACKGROUND || !startedActivities.isEmpty()) return;
        long stoppedAt = pendingBackgroundAt;
        pendingBackgroundAt = NO_BACKGROUND;
        foreground = false;
        for (Entry entry : snapshot()) {
            if (entry.bootCredentialId == null) {
                entry.autoLock.leaveAppAt(stoppedAt, entry.timeoutSeconds * 1000L);
            }
        }
    }

    /** Test hook modeling a confirmed app background event at the current elapsed time. */
    @MainThread
    void onAppBackgrounded() {
        pendingBackgroundAt = NO_BACKGROUND;
        handler.removeCallbacks(confirmBackground);
        foreground = false;
        long stoppedAt = elapsedClock.getAsLong();
        for (Entry entry : snapshot()) {
            if (entry.bootCredentialId == null) {
                entry.autoLock.leaveAppAt(stoppedAt, entry.timeoutSeconds * 1000L);
            }
        }
    }

    /** Test hook and Activity callback path for returning from a confirmed background state. */
    @MainThread
    void onAppForegrounded() {
        revokeIneligibleBootRetentions();
        expirePendingDeadlines();
        foreground = true;
        pendingBackgroundAt = NO_BACKGROUND;
        handler.removeCallbacks(confirmBackground);
        for (Entry entry : snapshot()) {
            entry.autoLock.returnToApp();
        }
    }

    @MainThread
    Entry attach(Path root, Listener listener) {
        expirePendingDeadlines();
        Entry entry = find(root);
        if (entry == null || entry.revoked) return null;
        // Check elapsed time before exposing decrypted directory state to a new Activity.
        entry.autoLock.expireIfDue();
        if (entry.revoked || entry.isAttachedToOther(listener)) return null;
        entry.attach(listener);
        if (foreground) entry.autoLock.returnToApp();
        return entry.revoked ? null : entry;
    }

    @MainThread
    Entry create(Path root, VaultSession session, RemoteStore store, int timeoutSeconds, Listener listener) {
        return create(root, session, store, null, timeoutSeconds, listener);
    }

    @MainThread
    Entry createSolid(Path root, SolidExplorerFolder folder, int timeoutSeconds) {
        return create(root, null, null, folder, timeoutSeconds, null);
    }

    private Entry create(Path root, VaultSession session, RemoteStore store,
                         SolidExplorerFolder folder, int timeoutSeconds, Listener listener) {
        if (!isSupportedTimeout(timeoutSeconds)) throw new IllegalArgumentException("Unsupported timeout");
        if (blocksUnlock()) return null;
        Entry parent = CryptomatorFileSystemKt.mountedVaultEntry(root);
        if (CryptomatorFileSystemKt.isCryptomatorPath(root) && !canConfigureUnlock(parent)) return null;
        String key = key(root);
        String backupKey = backupKey(root);
        Entry entry;
        synchronized (entries) {
            if (entries.containsKey(key) || lockedRootReservations.containsKey(backupKey)) return null;
            entry = new Entry(key, backupKey, session, store, folder, parent, timeoutSeconds, handler, elapsedClock,
                    timedOut -> requestLock(timedOut, true, LockReason.BACKGROUND_TIMEOUT),
                    changed -> revoke(changed, true));
            entry.attach(listener);
            entries.put(key, entry);
        }
        stateChanged.run();
        return entry.revoked ? null : entry;
    }

    /** Prevents this process from unlocking the same root during a ciphertext backup. */
    AutoCloseable reserveLockedRoot(Path root) {
        String rootKey = backupKey(root);
        Object reservation = new Object();
        synchronized (entries) {
            if (lockedRootReservations.containsKey(rootKey)) return null;
            for (Entry entry : entries.values()) {
                if (entry.backupKey.equals(rootKey)) return null;
            }
            lockedRootReservations.put(rootKey, reservation);
        }
        return () -> {
            synchronized (entries) {
                lockedRootReservations.remove(rootKey, reservation);
            }
        };
    }

    boolean isRootReserved(Path root) {
        String rootKey = backupKey(root);
        synchronized (entries) {
            return lockedRootReservations.containsKey(rootKey);
        }
    }

    @MainThread
    void detach(Entry entry, Listener listener) {
        if (entry == null) return;
        synchronized (entries) {
            if (entries.get(entry.key) == entry) entry.detach(listener);
        }
    }

    @MainThread
    void revoke(Entry entry, boolean notifyListener) {
        if (entry == null) return;
        Listener listener;
        synchronized (entries) {
            if (entries.get(entry.key) != entry || entry.revoked) return;
            entries.remove(entry.key);
            pendingLocks.remove(entry);
            listener = notifyListener ? entry.listener() : null;
            entry.markRevoked();
        }
        if (entry.getLockReason() == LockReason.STORAGE_CHANGED) disarmBootTree(entry);
        for (Entry child : snapshot()) {
            if (child.parent == entry) {
                child.lockReason = entry.getLockReason();
                revoke(child, notifyListener);
            }
        }
        entry.closeResources();
        CryptomatorFileSystemProvider.INSTANCE.unmount(entry);
        VaultFileItemParceler.INSTANCE.clearLocked();
        try {
            if (listener != null) listener.onSessionRevoked(entry);
            for (Runnable callback : new ArrayList<>(lockListeners)) callback.run();
        } finally {
            stateChanged.run();
        }
    }

    @MainThread
    void revokeAll(boolean notifyListeners) {
        for (Entry entry : snapshot()) revoke(entry, notifyListeners);
    }

    @MainThread
    public void lockAll() {
        if (unlockCredentials != null) unlockCredentials.disarmAllBoot();
        lockActiveForSafety();
    }

    @MainThread
    void lockActiveForSafety() {
        ++screenLockEpoch;
        for (Entry entry : snapshot()) requestLock(entry, true);
    }

    @MainThread
    void onTaskRemoved() {
        revokeIneligibleBootRetentions();
        ++screenLockEpoch;
        for (Entry entry : snapshot()) {
            if (entry.bootCredentialId == null) requestLock(entry, true, LockReason.MANUAL);
        }
    }

    @MainThread
    void lockOnExit(Entry entry) {
        ++screenLockEpoch;
        requestLock(entry, true);
    }

    @MainThread
    private void requestLock(Entry entry, boolean notifyListener) {
        disarmBootTree(entry);
        requestLock(entry, notifyListener, LockReason.MANUAL);
    }

    @MainThread
    void setUnlockCredential(Entry entry, String id, boolean keepUntilRestart) {
        if (!canConfigureUnlock(entry)) return;
        entry.savedCredentialId = id;
        entry.bootCredentialId = keepUntilRestart ? id : null;
        if (entry.bootCredentialId != null) entry.autoLock.cancel();
    }

    @MainThread
    boolean onSavedUnlockRestricted(String id) {
        ++screenLockEpoch;
        boolean waiting = false;
        for (Entry entry : snapshot()) {
            if (!id.equals(entry.savedCredentialId)) continue;
            entry.savedCredentialId = null;
            entry.bootCredentialId = null;
            requestLock(entry, true, LockReason.MANUAL);
            waiting |= pendingLocks.containsKey(entry);
        }
        return waiting;
    }

    @MainThread
    boolean canConfigureUnlock(Entry entry) {
        if (entry == null) return false;
        for (Entry current = entry; current != null; current = current.parent) {
            if (!current.isUsable() || pendingLocks.containsKey(current)) return false;
        }
        return true;
    }

    private void revokeIneligibleBootRetentions() {
        if (unlockCredentials == null) return;
        List<Entry> retained = snapshot();
        retained.removeIf(entry -> entry.bootCredentialId == null);
        if (retained.isEmpty() || unlockCredentials.canKeepUntilRestart()) return;
        for (Entry entry : retained) {
            disarmBootTree(entry);
            entry.lockReason = LockReason.SCREEN_OFF;
            revoke(entry, true);
        }
    }

    private void disarmBootTree(Entry entry) {
        String id = entry.bootCredentialId;
        entry.bootCredentialId = null;
        if (id != null && unlockCredentials != null) unlockCredentials.disarmBoot(id);
        for (Entry child : snapshot()) if (child.parent == entry) disarmBootTree(child);
    }

    @MainThread
    private void requestLock(Entry entry, boolean notifyListener, LockReason reason) {
        if (entry.revoked) return;
        if (entry.lockReason == LockReason.MANUAL) entry.lockReason = reason;
        if (fileOperationCount == 0) {
            revoke(entry, notifyListener);
            return;
        }
        // A timeout or notification action must not close streams underneath a file operation.
        // Keep the request even if an Activity returns before that operation has finished.
        boolean alreadyPending = pendingLocks.containsKey(entry);
        pendingLocks.put(entry, notifyListener || Boolean.TRUE.equals(pendingLocks.get(entry)));
        entry.autoLock.cancel();
        if (!alreadyPending) stateChanged.run();
    }

    /** Includes queued jobs, and remains held until a canceled worker has actually returned. */
    @MainThread
    public FileOperation beginFileOperation() {
        hasUnlockedSessions();
        ++fileOperationCount;
        return new FileOperation();
    }

    public final class FileOperation implements AutoCloseable {
        private final AtomicBoolean closed = new AtomicBoolean();

        private FileOperation() { }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            if (Looper.myLooper() == handler.getLooper()) finishFileOperation();
            else handler.post(CryptomatorSessions.this::finishFileOperation);
        }
    }

    @MainThread
    private void finishFileOperation() {
        if (--fileOperationCount != 0) return;
        // Closing a worker may race a due timer on the main loop. Enforce elapsed time first.
        hasUnlockedSessions();
        for (Map.Entry<Entry, Boolean> lock : new IdentityHashMap<>(pendingLocks).entrySet()) {
            revoke(lock.getKey(), lock.getValue());
        }
    }

    /** Raw state for the foreground service; does not recursively run timeout callbacks. */
    @MainThread
    public int getUnlockedSessionCount() {
        synchronized (entries) {
            return entries.size();
        }
    }

    @MainThread
    public boolean isLockPending() {
        return !pendingLocks.isEmpty();
    }

    @MainThread
    public void addLockListener(Runnable listener) {
        lockListeners.add(listener);
    }

    @MainThread
    public void removeLockListener(Runnable listener) {
        lockListeners.remove(listener);
    }

    public static CryptomatorSessions forApplication(Application application) {
        return get(application);
    }

    @MainThread
    void updateNavigation(Entry entry, String directoryId, List<String> parents) {
        if (entry == null || entry.revoked) return;
        entry.setNavigation(directoryId, parents);
    }

    @MainThread
    public boolean hasUnlockedSessions() {
        expirePendingDeadlines();
        for (Entry entry : snapshot()) entry.autoLock.expireIfDue();
        synchronized (entries) {
            return !entries.isEmpty();
        }
    }

    @MainThread
    Entry find(Path root) {
        synchronized (entries) {
            Entry entry = entries.get(key(root));
            return entry != null && entry.isUsable() ? entry : null;
        }
    }

    private List<Entry> snapshot() {
        synchronized (entries) {
            return new ArrayList<>(entries.values());
        }
    }

    private static boolean isSupportedTimeout(int timeoutSeconds) {
        for (int seconds : AutoLockSettings.choices()) {
            if (seconds == timeoutSeconds) return true;
        }
        return false;
    }

    private static String key(Path root) {
        if (root == null) throw new IllegalArgumentException("Vault root is required");
        URI uri = root.toAbsolutePath().normalize().toUri().normalize();
        return uri.toString();
    }

    private static String backupKey(Path root) {
        String sharedStorage = LocalVaultAccess.backupIdentity(root);
        return sharedStorage != null ? sharedStorage : key(root);
    }

    public static final class Entry {
        final String key;
        final String backupKey;
        final VaultSession session;
        final RemoteStore store;
        final SolidExplorerFolder solidFolder;
        final Entry parent;
        final int timeoutSeconds;
        final BackgroundAutoLock autoLock;
        private WeakReference<Listener> listener = new WeakReference<>(null);
        private String currentDirectoryId = "";
        private List<String> parents = Collections.emptyList();
        volatile boolean revoked;
        private String bootCredentialId;
        private String savedCredentialId;
        private final AtomicBoolean storageChanged = new AtomicBoolean();
        private volatile LockReason lockReason = LockReason.MANUAL;
        private final Handler handler;
        private final java.util.function.Consumer<Entry> onStorageChanged;
        private final Runnable onTimeout;

        Entry(String key, String backupKey, VaultSession session, RemoteStore store, SolidExplorerFolder solidFolder, Entry parent,
              int timeoutSeconds,
              Handler handler, LongSupplier elapsedClock, java.util.function.Consumer<Entry> timeout,
              java.util.function.Consumer<Entry> onStorageChanged) {
            this.key = key;
            this.backupKey = backupKey;
            this.session = session;
            this.store = store;
            this.solidFolder = solidFolder;
            this.parent = parent;
            this.timeoutSeconds = timeoutSeconds;
            this.handler = handler;
            this.onStorageChanged = onStorageChanged;
            onTimeout = () -> timeout.accept(this);
            autoLock = new BackgroundAutoLock(handler, elapsedClock, onTimeout);
        }

        boolean isUsable() {
            return !revoked && !storageChanged.get();
        }

        LockReason getLockReason() {
            return storageChanged.get() ? LockReason.STORAGE_CHANGED : lockReason;
        }

        public void notifyStorageChange() {
            if (!revoked && storageChanged.compareAndSet(false, true)) {
                handler.post(() -> onStorageChanged.accept(this));
            }
        }

        synchronized boolean isAttachedToOther(Listener candidate) {
            Listener attached = listener.get();
            return attached != null && attached != candidate;
        }

        synchronized void attach(Listener value) {
            listener = new WeakReference<>(value);
        }

        synchronized void detach(Listener value) {
            if (listener.get() == value) listener.clear();
        }

        synchronized Listener listener() {
            return listener.get();
        }

        synchronized String currentDirectoryId() {
            return currentDirectoryId;
        }

        synchronized List<String> parents() {
            return new ArrayList<>(parents);
        }

        synchronized void setNavigation(String directoryId, List<String> parentIds) {
            currentDirectoryId = directoryId == null ? "" : directoryId;
            parents = new ArrayList<>(parentIds);
        }

        synchronized void markRevoked() {
            revoked = true;
            listener.clear();
            autoLock.cancel();
            currentDirectoryId = "";
            parents = Collections.emptyList();
        }

        void closeResources() {
            try { if (solidFolder != null) solidFolder.close(); } catch (RuntimeException | LinkageError | OutOfMemoryError ignored) { }
            try { if (store != null) store.close(); } catch (RuntimeException | LinkageError | OutOfMemoryError ignored) { }
            try { if (session != null) session.close(); } catch (RuntimeException | LinkageError | OutOfMemoryError ignored) { }
        }
    }
}
