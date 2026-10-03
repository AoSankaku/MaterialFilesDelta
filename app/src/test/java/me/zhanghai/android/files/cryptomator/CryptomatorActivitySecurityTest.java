package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import org.cryptomator.cryptolib.api.Cryptor;
import org.cryptomator.cryptolib.api.CryptorProvider;
import org.cryptomator.cryptolib.api.Masterkey;
import org.deltavault.core.LocalStore;
import org.deltavault.core.RemoteStore;
import org.deltavault.core.VaultSession;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.shadows.ShadowLooper;
import android.widget.TextView;
import org.robolectric.shadows.ShadowContentResolver;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.nio.channels.ReadableByteChannel;
import java.security.SecureRandom;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import java8.nio.file.Path;
import java8.nio.file.Paths;
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider;
import me.zhanghai.android.files.util.IntentPathExtensionsKt;
import me.zhanghai.android.files.app.AppProviderKt;
import me.zhanghai.android.files.TestFileSystemProvider;
import me.zhanghai.android.files.theme.custom.CustomThemeHelper;
import me.zhanghai.android.files.theme.night.NightModeHelper;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 28, qualifiers = "night")
public class CryptomatorActivitySecurityTest {
    private static final String ROOT = "/storage/emulated/0/Documents/secret-vault";
    private static Application initializedHelpersApplication;

    @Before public void installDefaultPathProvider() throws Exception {
        TestFileSystemProvider.INSTANCE.install();
        Application application = RuntimeEnvironment.getApplication();
        Field applicationField = AppProviderKt.class.getDeclaredField("application");
        applicationField.setAccessible(true);
        applicationField.set(null, application);
        if (initializedHelpersApplication != application) {
            CustomThemeHelper.INSTANCE.initialize(application);
            NightModeHelper.INSTANCE.initialize(application);
            initializedHelpersApplication = application;
        }
    }

    @Test public void localVaultRequestsExactTreeBeforeShowingPasswordAndUsesThemePalette() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            assertNotEquals(0, activity.getWindow().getAttributes().flags &
                    android.view.WindowManager.LayoutParams.FLAG_SECURE);

            SecureViews palette = (SecureViews) field(activity, "views");
            android.content.res.TypedArray themeColors = activity.obtainStyledAttributes(new int[] {
                    android.R.attr.textColorPrimary, android.R.attr.colorAccent, android.R.attr.textColorSecondary
            });
            try {
                assertEquals(themeColors.getColor(0, 0), palette.INK);
                assertEquals(themeColors.getColor(1, 0), palette.ACCENT);
                assertEquals(themeColors.getColor(2, 0), palette.MUTED);
            } finally {
                themeColors.recycle();
            }

            invoke(activity, "requestUnlock", new Class<?>[0]);
            Intent picker = ((ShadowActivity) Shadow.extract(activity)).getNextStartedActivity();
            assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, picker.getAction());
            Uri expected = LocalVaultAccess.expectedTree(Paths.get(ROOT));
            assertEquals(DocumentsContract.buildDocumentUri(
                    expected.getAuthority(), DocumentsContract.getTreeDocumentId(expected)),
                    picker.getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI));
            assertNull("password dialog must wait for the exact folder grant", ShadowAlertDialog.getLatestAlertDialog());
        }
    }

    @Test public void imagePreviewUsesDocumentViewerAndLockWipesItsSource() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            setField(activity, "session", fixture.vault);
            byte[] encoded = { 1, 2, 3, 4, 5, 6 };
            VaultSession.ReadFile clear = readFile(encoded);
            VaultSession.Node node = fileNode(fixture.vault, "photo.webp");

            invoke(activity, "preview", new Class<?>[]{VaultSession.Node.class, VaultSession.ReadFile.class}, node, clear);
            DocumentViewer viewer = (DocumentViewer) field(activity, "document");
            if (viewer != null) assertTrue("image preview must use the isolated document viewer", viewer instanceof DocumentPreview);

            // Robolectric does not provide the production proxy-FD renderer. Either source
            // construction fails closed or lock revokes a viewer that was successfully created.
            invoke(activity, "lock", new Class<?>[]{boolean.class, boolean.class}, false, false);
            assertArrayEquals("image source must be wiped on construction failure or lock", new byte[encoded.length], encoded);
            assertNull(field(activity, "document"));
        }
    }

    @Test public void pdfOpenUsesBoundedStreamWithoutReadingFileIntoMemory() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            setField(activity, "session", fixture.vault);
            VaultSession.Node node = fileNode(fixture.vault, "large.pdf");

            invoke(activity, "open", new Class<?>[]{VaultSession.Node.class}, node);
            ExecutorService io = (ExecutorService) field(activity, "io");
            io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();

            assertEquals("PDF preview must use the seekable bounded stream path", 1, fixture.store.openReaderCount.get());
            assertEquals("PDF preview must not allocate a ReadFile", 0, fixture.store.getCount.get());
            assertNull("failed test reader must not leave a preview attached", field(activity, "document"));
        }
    }

    @Test public void documentViewerFollowsActivityForegroundAndClosesOnLock() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            RecordingViewer viewer = new RecordingViewer();
            setField(activity, "document", viewer);

            controller.pause().stop();
            assertEquals(List.of(false), viewer.foregroundEvents);
            controller.start().resume();
            assertEquals(List.of(false, true), viewer.foregroundEvents);
            invoke(activity, "lock", new Class<?>[]{boolean.class, boolean.class}, false, false);
            assertEquals(1, viewer.closeCalls);
        }
    }

    @Test public void systemBackPopsUnlockedParentThenDetachesAtVaultRoot() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            CryptomatorSessions sessions = (CryptomatorSessions) field(activity, "sessionOwner");
            Path root = Paths.get(ROOT);
            LocalStore localStore = mock(LocalStore.class);
            int timeout = ((AutoLockSettings) field(activity, "autoLockSettings")).seconds();
            CryptomatorSessions.Entry entry = sessions.create(root, fixture.vault, localStore, timeout, activity);
            assertNotNull(entry);
            setField(activity, "sessionEntry", entry);
            setField(activity, "session", fixture.vault);
            setField(activity, "store", localStore);
            setField(activity, "currentDirectoryId", "selected-directory");
            @SuppressWarnings("unchecked")
            List<String> parents = (List<String>) field(activity, "parents");
            parents.add("");

            try {
                activity.getOnBackPressedDispatcher().onBackPressed();
                assertEquals("parent back should navigate to the vault root", "", field(activity, "currentDirectoryId"));
                assertSame("navigating to a parent must keep the session unlocked", fixture.vault, field(activity, "session"));
                assertFalse(fixture.key.isDestroyed());

                ExecutorService io = (ExecutorService) field(activity, "io");
                io.submit(() -> { }).get(5, TimeUnit.SECONDS);
                ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
                activity.getOnBackPressedDispatcher().onBackPressed();
                assertNull("pane return must drop decrypted Activity state", field(activity, "session"));
                assertTrue("pane return finishes the vault Activity", activity.isFinishing());
                assertFalse("pane return retains the in-memory key", fixture.key.isDestroyed());
                assertSame(entry, sessions.find(root));
                assertEquals("", entry.currentDirectoryId());
                assertTrue(entry.parents().isEmpty());

                CryptomatorSessions.Listener reopenedOwner = ignored -> fail("unexpected revoke");
                assertSame("opening the same vault root restores its session", entry, sessions.attach(root, reopenedOwner));
                assertEquals("", entry.currentDirectoryId());
                sessions.detach(entry, reopenedOwner);
            } finally {
                sessions.revoke(entry, false);
            }
            assertTrue(fixture.key.isDestroyed());
        }
    }

    @Test public void paneReturnWithoutRegisteredEntryFailsClosed() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            LocalStore store = mock(LocalStore.class);
            setField(activity, "session", fixture.vault);
            setField(activity, "store", store);

            invoke(activity, "returnToFileBrowser", new Class<?>[0]);

            assertNull(field(activity, "session"));
            assertTrue(fixture.key.isDestroyed());
            assertTrue(activity.isFinishing());
            verify(store).close();
        }
    }

    @Test public void explicitLockRevokesEveryUnlockedVaultAndNotifiesOtherOwners() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture current = fixture();
            CryptomatorSessions sessions = (CryptomatorSessions) field(activity, "sessionOwner");
            Path currentRoot = Paths.get(ROOT);
            LocalStore currentStore = mock(LocalStore.class);
            int timeout = ((AutoLockSettings) field(activity, "autoLockSettings")).seconds();
            CryptomatorSessions.Entry currentEntry = sessions.create(
                    currentRoot, current.vault, currentStore, timeout, activity);
            setField(activity, "sessionEntry", currentEntry);
            setField(activity, "session", current.vault);
            setField(activity, "store", currentStore);

            VaultSession otherSession = mock(VaultSession.class);
            LocalStore otherStore = mock(LocalStore.class);
            AtomicInteger notifications = new AtomicInteger();
            CryptomatorSessions.Listener otherOwner = ignored -> notifications.incrementAndGet();
            Path otherRoot = Paths.get(ROOT + "/second-vault");
            CryptomatorSessions.Entry otherEntry = sessions.create(
                    otherRoot, otherSession, otherStore, timeout, otherOwner);

            invoke(activity, "lockVisible", new Class<?>[0]);

            assertTrue(current.key.isDestroyed());
            assertNull(sessions.find(currentRoot));
            assertNull(sessions.find(otherRoot));
            assertEquals(1, notifications.get());
            verify(otherStore).close();
            verify(otherSession).close();
            assertNotNull(otherEntry);
        }
    }

    @Test public void viewerCleanupFailureCannotPreventSessionRevocation() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            RecordingViewer viewer = new RecordingViewer();
            viewer.throwOnClose = true;
            setField(activity, "session", fixture.vault);
            setField(activity, "document", viewer);
            setField(activity, "dialog", new AlertDialog(activity) {
                @Override public void dismiss() { throw new IllegalStateException("simulated dialog cleanup failure"); }
            });

            invoke(activity, "lock", new Class<?>[]{boolean.class, boolean.class}, false, false);
            assertTrue("store must close even when preview cleanup fails", fixture.store.closed);
            assertTrue("session key must be destroyed even when UI cleanup fails", fixture.key.isDestroyed());
            assertNull(field(activity, "session"));
            assertNull(field(activity, "document"));
        }
    }

    @Test public void staleDocumentFailureCannotDismissOrCloseNewViewer() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            RecordingViewer current = new RecordingViewer();
            RecordingViewer stale = new RecordingViewer();
            AlertDialog currentDialog = new AlertDialog.Builder(activity).setTitle("current").create();
            AlertDialog staleDialog = new AlertDialog.Builder(activity).setTitle("stale").create();
            currentDialog.show();
            setField(activity, "document", current);
            setField(activity, "documentDialog", currentDialog);
            setField(activity, "dialog", currentDialog);
            int generation = ((java.util.concurrent.atomic.AtomicInteger) field(activity, "epoch")).get();

            invoke(activity, "failDocumentPreview", new Class<?>[]{int.class, DocumentViewer.class, AlertDialog.class},
                    generation, stale, staleDialog);

            assertTrue("late callback must not dismiss the new preview", currentDialog.isShowing());
            assertSame(current, field(activity, "document"));
            assertEquals(0, current.closeCalls);
            assertEquals(0, stale.closeCalls);
            invoke(activity, "lock", new Class<?>[]{boolean.class, boolean.class}, false, false);
        }
    }

    @Test public void unsupportedBinaryPreviewClosesAndWipesPlaintext() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            setField(activity, "session", fixture.vault);
            byte[] bytes = { 7, 8, 9 };
            VaultSession.ReadFile clear = readFile(bytes);
            VaultSession.Node node = fileNode(fixture.vault, "payload.bin");

            invoke(activity, "preview", new Class<?>[]{VaultSession.Node.class, VaultSession.ReadFile.class}, node, clear);

            assertArrayEquals(new byte[bytes.length], bytes);
            assertNull(ShadowAlertDialog.getLatestAlertDialog());
        }
    }

    @Test public void lockWipesQueuedEditBufferAndWorkerCannotWriteAfterLock() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            setField(activity, "session", fixture.vault);
            ExecutorService io = (ExecutorService) field(activity, "io");
            CountDownLatch workerStarted = new CountDownLatch(1);
            CountDownLatch releaseWorker = new CountDownLatch(1);
            io.execute(() -> {
                workerStarted.countDown();
                try { releaseWorker.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));

            invoke(activity, "edit", new Class<?>[]{VaultSession.Node.class, VaultSession.ReadFile.class}, null, null);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            AlertDialog editor = ShadowAlertDialog.getLatestAlertDialog();
            List<EditText> inputs = findInputs(editor.getWindow().getDecorView());
            assertEquals(2, inputs.size());
            inputs.get(0).setText("secret.txt");
            inputs.get(1).setText("queued plaintext");
            editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();

            @SuppressWarnings("unchecked")
            Set<byte[]> ownedBuffers = (Set<byte[]>) field(activity, "trackedPlaintext");
            assertEquals(1, ownedBuffers.size());
            byte[] queuedPlaintext = ownedBuffers.iterator().next();
            assertArrayEquals("queued plaintext".getBytes(StandardCharsets.UTF_8), queuedPlaintext);

            invoke(activity, "lock", new Class<?>[]{boolean.class, boolean.class}, false, false);
            assertArrayEquals(new byte[queuedPlaintext.length], queuedPlaintext);
            assertTrue(fixture.store.closed);
            assertTrue(fixture.key.isDestroyed());

            releaseWorker.countDown();
            io.submit(() -> { }).get(3, TimeUnit.SECONDS);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            assertEquals("stale queued editor work must not reach storage", 0, fixture.store.putCount.get());
        }
    }

    @Test public void lockWipesPasswordOwnedByQueuedUnlockBeforeWorkerCanStart() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            ExecutorService io = (ExecutorService) field(activity, "io");
            CountDownLatch workerStarted = new CountDownLatch(1);
            CountDownLatch releaseWorker = new CountDownLatch(1);
            io.execute(() -> {
                workerStarted.countDown();
                try { releaseWorker.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            assertTrue(workerStarted.await(3, TimeUnit.SECONDS));

            char[] password = "never-retain-this".toCharArray();
            invoke(activity, "unlock", new Class<?>[]{char[].class}, password);
            @SuppressWarnings("unchecked")
            Set<char[]> ownedPasswords = (Set<char[]>) field(activity, "trackedPasswords");
            assertEquals(1, ownedPasswords.size());
            invoke(activity, "lock", new Class<?>[]{boolean.class, boolean.class}, false, false);
            assertArrayEquals(new char[password.length], password);

            releaseWorker.countDown();
            io.submit(() -> { }).get(3, TimeUnit.SECONDS);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            assertTrue(ownedPasswords.isEmpty());
        }
    }

    @Test public void importReturnedAfterImmediateLockWaitsForFreshSessionAndKeepsDestination() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File source = File.createTempFile("vault-import-", ".txt", context.getCacheDir());
        java.nio.file.Files.write(source.toPath(), "encrypted after unlock".getBytes(StandardCharsets.UTF_8));
        ImportProvider provider = new ImportProvider(source);
        ProviderInfo info = new ProviderInfo();
        info.authority = "me.zhanghai.android.files.test.import";
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        Uri importUri = Uri.parse("content://" + info.authority + "/input");

        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Uri grantedTree = DocumentsContract.buildTreeDocumentUri(
                    "com.android.externalstorage.documents", "primary:Documents/secret-vault");
            setField(activity, "selectedTreeUri", grantedTree);
            setField(activity, "selectedRootId", DocumentsContract.getTreeDocumentId(grantedTree));
            setField(activity, "currentDirectoryId", "selected-directory");
            Fixture old = fixture();
            CryptomatorSessions sessions = (CryptomatorSessions) field(activity, "sessionOwner");
            try {
            sessions.onActivityStarted(activity);
            LocalStore retainedStore = mock(LocalStore.class);
            AutoLockSettings settings = (AutoLockSettings) field(activity, "autoLockSettings");
            settings.setSeconds(0);
            CryptomatorSessions.Entry entry = sessions.create(
                    Paths.get(ROOT), old.vault, retainedStore, settings.seconds(), activity);
            setField(activity, "sessionEntry", entry);
            setField(activity, "session", old.vault);
            setField(activity, "store", retainedStore);
            invoke(activity, "chooseImport", new Class<?>[0]);
            controller.pause().stop();
            sessions.onActivityStopped(activity);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idleFor(0, TimeUnit.MILLISECONDS);
            assertNull("the real app background callback locks at zero seconds", field(activity, "session"));
            assertTrue(old.key.isDestroyed());
            // Both the process owner and Activity cleanup may close the same idempotent store.
            verify(retainedStore, org.mockito.Mockito.atLeastOnce()).close();
            controller.start().resume();
            sessions.onActivityStarted(activity);
            activity.onActivityResult(100, Activity.RESULT_OK, new Intent().setData(importUri));

            assertEquals("selected-directory", field(activity, "pendingImportDestination"));
            assertEquals(0, old.store.putCount.get());
            assertEquals("the old vault session must not receive a streamed import", 0, old.store.putStreamCount.get());
            assertEquals("保管庫を解除", ((ShadowAlertDialog) Shadow.extract(ShadowAlertDialog.getLatestAlertDialog())).getTitle());

            Fixture fresh = fixture();
            setField(activity, "session", fresh.vault); // Model a successful fresh password unlock.
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            setField(activity, "dialog", null);
            invoke(activity, "resumePendingImport", new Class<?>[0]);

            ExecutorService io = (ExecutorService) field(activity, "io");
            io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            assertEquals("the selected file is imported once after re-unlock", 1, fresh.store.putStreamCount.get());
            assertTrue("import must use the directory selected before re-unlock",
                    fresh.store.lastPutPath.startsWith(dataDirectoryPath(fresh.vault, "selected-directory") + "/"));
            } finally {
                sessions.onActivityDestroyed(activity);
            }
        } finally {
            source.delete();
        }
    }

    @Test public void pickerImportStreamsFilesLargerThanSixteenMiBIntoVault() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File source = File.createTempFile("vault-import-large-", ".bin", context.getCacheDir());
        long sourceSize = 16L * 1024 * 1024 + 123;
        byte[] block = new byte[8192];
        for (int i = 0; i < block.length; i++) block[i] = (byte) (i * 17);
        try (FileOutputStream output = new FileOutputStream(source)) {
            long remaining = sourceSize;
            while (remaining > 0) {
                int count = (int) Math.min(block.length, remaining);
                output.write(block, 0, count);
                remaining -= count;
            }
        }
        ImportProvider provider = new ImportProvider(source);
        ProviderInfo info = new ProviderInfo();
        info.authority = "me.zhanghai.android.files.test.largeimport";
        provider.attachInfo(context, info);
        ShadowContentResolver.registerProviderInternal(info.authority, provider);
        Uri importUri = Uri.parse("content://" + info.authority + "/input");

        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Uri grantedTree = DocumentsContract.buildTreeDocumentUri(
                    "com.android.externalstorage.documents", "primary:Documents/secret-vault");
            setField(activity, "selectedTreeUri", grantedTree);
            setField(activity, "selectedRootId", DocumentsContract.getTreeDocumentId(grantedTree));
            Fixture fixture = fixture();
            CryptomatorSessions sessions = (CryptomatorSessions) field(activity, "sessionOwner");
            try {
            sessions.onActivityStarted(activity);
            LocalStore retainedStore = mock(LocalStore.class);
            AutoLockSettings settings = (AutoLockSettings) field(activity, "autoLockSettings");
            settings.setSeconds(0);
            CryptomatorSessions.Entry entry = sessions.create(
                    Paths.get(ROOT), fixture.vault, retainedStore, settings.seconds(), activity);
            setField(activity, "sessionEntry", entry);
            setField(activity, "session", fixture.vault);
            setField(activity, "store", retainedStore);

            invoke(activity, "chooseImport", new Class<?>[0]);
            activity.onActivityResult(100, Activity.RESULT_OK, new Intent().setData(importUri));
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            ExecutorService io = (ExecutorService) field(activity, "io");
            io.submit(() -> { }).get(10, TimeUnit.SECONDS);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();

            assertEquals("the selected regular descriptor is opened once", 1, provider.openCount.get());
            assertEquals("the import is published through streaming storage", 1, fixture.store.putStreamCount.get());
            assertTrue("captured ciphertext includes the Cryptomator header and exceeds plaintext size",
                    fixture.store.lastPutStreamSize > sourceSize);
            assertNotNull("streamed ciphertext was consumed", fixture.store.lastPutStreamDigest);
            byte[] plaintextPrefix = new byte[16];
            for (int i = 0; i < plaintextPrefix.length; i++) plaintextPrefix[i] = block[i];
            assertFalse("stored bytes are ciphertext, not the selected file's plaintext prefix",
                    Arrays.equals(plaintextPrefix, fixture.store.lastPutStreamPrefix));
            assertTrue("streamed ciphertext targets the selected vault directory",
                    fixture.store.lastPutPath.startsWith(dataDirectoryPath(fixture.vault, "") + "/"));
            } finally {
                sessions.onActivityDestroyed(activity);
            }
        } finally {
            source.delete();
        }
    }

    private static ActivityController<CryptomatorActivity> newActivity() {
        Context context = RuntimeEnvironment.getApplication();
        Intent intent = new Intent(context, CryptomatorActivity.class);
        IntentPathExtensionsKt.setExtraPath(intent, Paths.get(ROOT));
        return Robolectric.buildActivity(CryptomatorActivity.class, intent).setup();
    }

    private static Fixture fixture() throws Exception {
        TrackingStore store = new TrackingStore();
        Masterkey key = Masterkey.generate(new SecureRandom());
        Cryptor cryptor = CryptorProvider.forScheme(CryptorProvider.Scheme.SIV_GCM).provide(key, new SecureRandom());
        Constructor<VaultSession> constructor = VaultSession.class.getDeclaredConstructor(
                RemoteStore.class, Masterkey.class, Cryptor.class, int.class);
        constructor.setAccessible(true);
        return new Fixture(constructor.newInstance(store, key, cryptor, 220), store, key);
    }

    private static String dataDirectoryPath(VaultSession owner, String directoryId) throws Exception {
        Method method = VaultSession.class.getDeclaredMethod("dataDirectoryPath", String.class);
        method.setAccessible(true);
        return (String) method.invoke(owner, directoryId);
    }

    private static VaultSession.Node fileNode(VaultSession owner, String name) throws Exception {
        Constructor<VaultSession.Node> constructor = VaultSession.Node.class.getDeclaredConstructor(
                VaultSession.class, String.class, String.class, boolean.class, String.class,
                String.class, String.class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(owner, name, name, false, null, "d/ciphertext.c9r", "", "ciphertext.c9r");
    }

    private static VaultSession.ReadFile readFile(byte[] bytes) throws Exception {
        Constructor<VaultSession.ReadFile> constructor = VaultSession.ReadFile.class.getDeclaredConstructor(byte[].class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(bytes, "\"sha256-test\"");
    }

    private static Object field(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void invoke(Object target, String name, Class<?>[] parameterTypes, Object... arguments) throws Exception {
        Method method = target.getClass().getDeclaredMethod(name, parameterTypes);
        method.setAccessible(true);
        method.invoke(target, arguments);
    }

    private static List<EditText> findInputs(View root) {
        List<EditText> result = new ArrayList<>();
        if (root instanceof EditText) result.add((EditText) root);
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) result.addAll(findInputs(group.getChildAt(i)));
        }
        return result;
    }

    private record Fixture(VaultSession vault, TrackingStore store, Masterkey key) { }

    private static final class RecordingViewer implements DocumentViewer {
        final List<Boolean> foregroundEvents = new ArrayList<>();
        boolean foreground = true;
        int closeCalls;
        boolean throwOnClose;
        @Override public void setForeground(boolean foreground) {
            if (this.foreground == foreground) return;
            this.foreground = foreground;
            foregroundEvents.add(foreground);
        }
        @Override public void close() {
            closeCalls++;
            if (throwOnClose) throw new IllegalStateException("simulated preview cleanup failure");
        }
    }

    private static final class TrackingStore implements RemoteStore {
        final AtomicInteger putCount = new AtomicInteger();
        final AtomicInteger getCount = new AtomicInteger();
        final AtomicInteger openReaderCount = new AtomicInteger();
        final AtomicInteger putStreamCount = new AtomicInteger();
        volatile long lastPutStreamSize;
        volatile String lastPutStreamDigest;
        volatile byte[] lastPutStreamPrefix = new byte[0];
        volatile String lastPutPath;
        volatile boolean closed;
        @Override public Blob get(String path, int maxBytes) throws IOException {
            getCount.incrementAndGet();
            throw new IOException("No test object");
        }
        @Override public Reader openReader(String path) throws IOException {
            openReaderCount.incrementAndGet();
            throw new IOException("No test reader");
        }
        @Override public List<Entry> list(String path) throws IOException { return Collections.emptyList(); }
        @Override public void put(String path, byte[] bytes, String expectedEtag, boolean createOnly) throws IOException {
            if (closed) throw new IOException("Closed");
            lastPutPath = path;
            putCount.incrementAndGet();
        }
        @Override public void putStream(String path, ReadableByteChannel ciphertext, long ciphertextSize) throws IOException {
            if (closed) throw new IOException("Closed");
            ByteBuffer buffer = ByteBuffer.allocate(8192);
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new AssertionError(impossible);
            }
            byte[] prefix = new byte[16];
            int prefixSize = 0;
            long consumed = 0;
            int zeroReads = 0;
            while (consumed < ciphertextSize) {
                buffer.clear();
                buffer.limit((int) Math.min(buffer.capacity(), ciphertextSize - consumed));
                int count = ciphertext.read(buffer);
                if (count < 0) throw new IOException("Ciphertext ended early");
                if (count == 0) {
                    if (++zeroReads > 64) throw new IOException("Ciphertext made no progress");
                    continue;
                }
                zeroReads = 0;
                buffer.flip();
                digest.update(buffer.duplicate());
                while (buffer.hasRemaining() && prefixSize < prefix.length) {
                    prefix[prefixSize++] = buffer.get();
                }
                consumed += count;
            }
            buffer.clear();
            buffer.limit(1);
            if (ciphertext.read(buffer) != -1) throw new IOException("Ciphertext exceeded its declared size");
            lastPutPath = path;
            lastPutStreamSize = consumed;
            lastPutStreamDigest = hex(digest.digest());
            lastPutStreamPrefix = Arrays.copyOf(prefix, prefixSize);
            putStreamCount.incrementAndGet();
        }
        @Override public void mkdir(String path) { }
        @Override public void move(String source, String destination) { }
        @Override public void close() { closed = true; }

        private static String hex(byte[] bytes) {
            StringBuilder result = new StringBuilder(bytes.length * 2);
            for (byte value : bytes) result.append(String.format("%02x", value & 0xff));
            return result.toString();
        }
    }

    public static final class ImportProvider extends ContentProvider {
        private final File source;
        final AtomicInteger openCount = new AtomicInteger();
        ImportProvider(File source) { this.source = source; }
        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME});
            cursor.addRow(new Object[]{"import.txt"});
            return cursor;
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            openCount.incrementAndGet();
            return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        @Override public String getType(Uri uri) { return "text/plain"; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    }
}
