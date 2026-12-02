package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;

import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;

import java8.nio.file.Path;
import java8.nio.file.Paths;
import me.zhanghai.android.files.file.FileProviderKt;
import me.zhanghai.android.files.filelist.FileListActivity;
import me.zhanghai.android.files.filelist.FilePaneNavigation;
import me.zhanghai.android.files.util.IntentPathExtensionsKt;
import me.zhanghai.android.files.viewer.image.ImageViewerActivity;
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity;
import org.deltavault.core.LocalStore;
import org.deltavault.core.VaultSession;
import org.junit.Assert;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Exercises vault retention against real Activity callbacks and platform media Activities. */
public final class NativeSessionScenario {
    private static final long INTERNAL_TRANSITION_WAIT_MILLIS = 850;
    private static final long VIDEO_PREPARE_TIMEOUT_MILLIS = 12_000;
    private static final long ACTIVITY_STOP_TIMEOUT_MILLIS = 10_000;
    private static final String VIDEO_MIME_EXTRA = "me.zhanghai.android.files.extra.VIDEO_MIME_TYPE";

    private NativeSessionScenario() { }

    /**
     * The caller owns the fixture parent and its SAF grant. This helper owns only the Activities,
     * LocalStore, VaultSession, and session Entry it creates.
     */
    public static void run(Instrumentation instrumentation, Uri parentGrant, Path parentPath,
                           Path vaultPath, String vaultDocumentId, char[] password) throws Exception {
        Assert.assertNotNull(instrumentation);
        Assert.assertNotNull(parentGrant);
        Assert.assertNotNull(parentPath);
        Assert.assertNotNull(vaultPath);
        Assert.assertNotNull(vaultDocumentId);
        Assert.assertNotNull(password);

        Context targetContext = instrumentation.getTargetContext();
        Context testContext = instrumentation.getContext();
        List<Activity> ownedActivities = new ArrayList<>();
        AtomicReference<LocalStore> storeRef = new AtomicReference<>();
        AtomicReference<VaultSession> sessionRef = new AtomicReference<>();
        AtomicReference<CryptomatorSessions.Entry> entryRef = new AtomicReference<>();
        AtomicReference<CryptomatorSessions> sessionsRef = new AtomicReference<>();
        runOnMain(instrumentation, () -> sessionsRef.set(CryptomatorSessions.get(
                (Application) targetContext.getApplicationContext())));
        CryptomatorSessions sessions = sessionsRef.get();
        char[] unlockPassword = Arrays.copyOf(password, password.length);

        try {
            Path imagePath = copyAsset(testContext, parentPath, "image.png", "native-session-image.png");
            Path videoPath = copyAsset(testContext, parentPath, "outside-preview.mp4", "native-session-video.mp4");
            Assert.assertEquals("Previews must be siblings of, not children of, the vault",
                    parentPath.toAbsolutePath().normalize(), imagePath.getParent().toAbsolutePath().normalize());
            Assert.assertEquals("Previews must be siblings of, not children of, the vault",
                    parentPath.toAbsolutePath().normalize(), videoPath.getParent().toAbsolutePath().normalize());
            Assert.assertEquals("The converted vault must be in the fixture parent",
                    parentPath.toAbsolutePath().normalize(), vaultPath.getParent().toAbsolutePath().normalize());

            Intent fileListIntent = new Intent(targetContext, FileListActivity.class)
                    .setAction(Intent.ACTION_VIEW)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            IntentPathExtensionsKt.setExtraPath(fileListIntent, parentPath);
            Activity baseActivity = launchFrom(instrumentation, targetContext, fileListIntent, FileListActivity.class);
            ownedActivities.add(baseActivity);
            instrumentation.waitForIdleSync();

            Intent vaultIntent = CryptomatorActivity.createIntent(targetContext, vaultPath);
            CryptomatorActivity vaultActivity = (CryptomatorActivity) launchFrom(
                    instrumentation, baseActivity, vaultIntent, CryptomatorActivity.class);
            ownedActivities.add(vaultActivity);

            LocalStore store = new LocalStore(new SafDocumentTree(
                    targetContext.getContentResolver(), parentGrant, vaultDocumentId));
            storeRef.set(store);
            VaultSession session;
            try {
                session = VaultSession.unlock(store, unlockPassword);
            } finally {
                Arrays.fill(unlockPassword, '\0');
            }
            sessionRef.set(session);
            Assert.assertFalse("The converted fixture must authenticate before attaching its session",
                    session.list("").isEmpty());

            AtomicReference<CryptomatorSessions.Entry> createdEntry = new AtomicReference<>();
            runOnMain(instrumentation, () -> {
                setField(vaultActivity, "selectedTreeUri", parentGrant);
                setField(vaultActivity, "selectedRootId", vaultDocumentId);
                setField(vaultActivity, "busy", false);
                CryptomatorSessions.Entry entry = sessions.create(vaultPath, session, store,
                        AutoLockSettings.NO_BACKGROUND_TIMEOUT, vaultActivity);
                Assert.assertNotNull("A freshly unlocked fixture should have a unique session Entry", entry);
                createdEntry.set(entry);
                setField(vaultActivity, "sessionEntry", entry);
                setField(vaultActivity, "store", store);
                setField(vaultActivity, "session", session);
            });
            entryRef.set(createdEntry.get());

            runOnMain(instrumentation, () -> vaultActivity.getOnBackPressedDispatcher().onBackPressed());
            instrumentation.waitForIdleSync();
            AtomicBoolean vaultActivityFinishing = new AtomicBoolean();
            runOnMain(instrumentation, () -> vaultActivityFinishing.set(vaultActivity.isFinishing()));
            Assert.assertTrue("Root Back should return to the existing file pane", vaultActivityFinishing.get());
            assertUnlocked(instrumentation, targetContext, "Root Back");
            assertSessionReadable(session, "Root Back");

            runOnMain(instrumentation, () -> {
                invoke(baseActivity, "addPane", new Class<?>[0]);
                Object panes = getField(baseActivity, "panes");
                Assert.assertTrue(panes instanceof FilePaneNavigation);
                long addedId = ((FilePaneNavigation) panes).getSelectedId();
                Assert.assertTrue("The new pane should have a distinct stable id", addedId != 0L);
                invoke(baseActivity, "selectPane", new Class<?>[]{long.class}, 0L);
                invoke(baseActivity, "selectPane", new Class<?>[]{long.class}, addedId);
            });
            instrumentation.waitForIdleSync();
            assertUnlocked(instrumentation, targetContext, "Pane add and selection");
            assertSessionReadable(session, "Pane add and selection");

            Intent imageIntent = new Intent(targetContext, ImageViewerActivity.class)
                    .setAction(Intent.ACTION_VIEW)
                    .setDataAndType(FileProviderKt.getFileProviderUri(imagePath), "image/png")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            IntentPathExtensionsKt.setExtraPath(imageIntent, imagePath);
            ImageViewerActivity.Companion.putExtras(imageIntent, Collections.singletonList(imagePath), 0);
            Activity imageActivity = launchFrom(instrumentation, baseActivity, imageIntent, ImageViewerActivity.class);
            ownedActivities.add(imageActivity);
            SystemClock.sleep(INTERNAL_TRANSITION_WAIT_MILLIS);
            assertUnlocked(instrumentation, targetContext, "Outside image preview after >700 ms");
            assertSessionReadable(session, "Outside image preview");
            finishActivity(instrumentation, imageActivity);
            instrumentation.waitForIdleSync();

            Intent videoIntent = new Intent(targetContext, VideoPreviewActivity.class)
                    .setAction(Intent.ACTION_VIEW)
                    .setDataAndType(FileProviderKt.getFileProviderUri(videoPath), "video/mp4")
                    .putExtra(VIDEO_MIME_EXTRA, "video/mp4")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            IntentPathExtensionsKt.setExtraPath(videoIntent, videoPath);
            Activity videoActivity = launchFrom(instrumentation, baseActivity, videoIntent, VideoPreviewActivity.class);
            ownedActivities.add(videoActivity);
            Assert.assertTrue("Outside video fixture did not prepare and start playback",
                    awaitVideoPlayback(instrumentation, videoActivity));
            SystemClock.sleep(INTERNAL_TRANSITION_WAIT_MILLIS);
            assertUnlocked(instrumentation, targetContext, "Outside video preview after >700 ms");
            assertSessionReadable(session, "Outside video preview");
            finishActivity(instrumentation, videoActivity);
            instrumentation.waitForIdleSync();

            Intent homeIntent = new Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            runOnMain(instrumentation, () -> targetContext.startActivity(homeIntent));
            awaitStopped(instrumentation, (LifecycleOwner) baseActivity);
            // Wait past the old immediate-lock threshold after the activity stopped.
            SystemClock.sleep(1_500);
            assertUnlocked(instrumentation, targetContext, "returning to Home");
            assertSessionReadable(session, "returning to Home");
            runOnMain(instrumentation, sessions::onTaskRemoved);
            Assert.assertTrue("Task removal did not revoke the vault session", entryRef.get().revoked);
            try {
                session.list("");
                Assert.fail("Task removal left the vault readable");
            } catch (IOException expected) {
                // Task removal closed the retained LocalStore and key session.
            }
        } finally {
            Arrays.fill(unlockPassword, '\0');
            LocalStore store = storeRef.get();
            VaultSession session = sessionRef.get();
            CryptomatorSessions.Entry entry = entryRef.get();
            runOnMain(instrumentation, () -> {
                if (entry != null) sessions.revoke(entry, false);
                else {
                    if (store != null) store.close();
                    if (session != null) session.close();
                }
                for (int i = ownedActivities.size() - 1; i >= 0; i--) {
                    Activity activity = ownedActivities.get(i);
                    if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) activity.finish();
                }
            });
            instrumentation.waitForIdleSync();
        }
    }

    private static Path copyAsset(Context testContext, Path parentPath, String assetName, String destinationName)
            throws IOException {
        File destination = new File(parentPath.toString(), destinationName);
        byte[] buffer = new byte[8192];
        try (InputStream input = testContext.getAssets().open(assetName);
             FileOutputStream output = new FileOutputStream(destination)) {
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
        } finally {
            Arrays.fill(buffer, (byte) 0);
        }
        return Paths.get(destination.getAbsolutePath());
    }

    private static Activity launchFrom(Instrumentation instrumentation, Context source, Intent intent,
                                       Class<? extends Activity> activityClass) throws Exception {
        Instrumentation.ActivityMonitor monitor = instrumentation.addMonitor(activityClass.getName(), null, false);
        try {
            runOnMain(instrumentation, () -> source.startActivity(intent));
            Activity activity = monitor.waitForActivityWithTimeout(15_000);
            Assert.assertNotNull("Activity did not launch: " + activityClass.getSimpleName(), activity);
            instrumentation.waitForIdleSync();
            return activity;
        } finally {
            instrumentation.removeMonitor(monitor);
        }
    }

    private static boolean awaitVideoPlayback(Instrumentation instrumentation, Activity activity) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + VIDEO_PREPARE_TIMEOUT_MILLIS;
        AtomicBoolean observedPlayback = new AtomicBoolean();
        while (SystemClock.elapsedRealtime() < deadline) {
            runOnMain(instrumentation, () -> {
                Object video = getField(activity, "playerView");
                if (video instanceof me.zhanghai.android.files.viewer.video.VideoPlaybackView
                        && ((me.zhanghai.android.files.viewer.video.VideoPlaybackView) video).isPlaying()) {
                    observedPlayback.set(true);
                }
            });
            if (observedPlayback.get()) return true;
            SystemClock.sleep(40);
        }
        return false;
    }

    private static void assertUnlocked(Instrumentation instrumentation, Context context, String step) throws Exception {
        AtomicBoolean unlocked = new AtomicBoolean();
        runOnMain(instrumentation, () -> unlocked.set(CryptomatorSessions.hasUnlockedSessions(
                (android.app.Application) context.getApplicationContext())));
        Assert.assertTrue("The vault session was lost during " + step, unlocked.get());
    }

    private static void awaitStopped(Instrumentation instrumentation, LifecycleOwner activity) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + ACTIVITY_STOP_TIMEOUT_MILLIS;
        AtomicBoolean stopped = new AtomicBoolean();
        while (SystemClock.elapsedRealtime() < deadline) {
            runOnMain(instrumentation, () -> stopped.set(
                    !activity.getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)));
            if (stopped.get()) return;
            SystemClock.sleep(50);
        }
        Assert.fail("The file list did not stop after returning to Home");
    }

    private static void assertSessionReadable(VaultSession session, String step) throws IOException {
        try {
            Assert.assertFalse("The fixture should remain readable after " + step, session.list("").isEmpty());
        } catch (IOException e) {
            throw new AssertionError("Vault session was revoked during " + step, e);
        }
    }

    private static void finishActivity(Instrumentation instrumentation, Activity activity) throws Exception {
        runOnMain(instrumentation, activity::finish);
    }

    private static void runOnMain(Instrumentation instrumentation, Action action) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        instrumentation.runOnMainSync(() -> {
            try {
                action.run();
            } catch (Throwable throwable) {
                failure.set(throwable);
            }
        });
        Throwable throwable = failure.get();
        if (throwable instanceof Exception) throw (Exception) throwable;
        if (throwable instanceof Error) throw (Error) throwable;
        if (throwable != null) throw new AssertionError(throwable);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object invoke(Object target, String name, Class<?>[] parameterTypes, Object... arguments)
            throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        return method.invoke(target, arguments);
    }

    @FunctionalInterface
    private interface Action {
        void run() throws Exception;
    }
}
