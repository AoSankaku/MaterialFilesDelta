package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;

import androidx.annotation.Nullable;


import org.cryptomator.cryptolib.api.Cryptor;
import org.cryptomator.cryptolib.api.CryptorProvider;
import org.cryptomator.cryptolib.api.Masterkey;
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
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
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
import java8.nio.file.spi.FileSystemProvider;
import java8.nio.file.Paths;
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider;
import me.zhanghai.android.files.util.IntentPathExtensionsKt;

import static org.junit.Assert.*;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 28, qualifiers = "night")
public class CryptomatorActivitySecurityTest {
    private static final String ROOT = "/storage/emulated/0/Documents/secret-vault";
    private static boolean pathProviderInstalled;

    @Before public void installDefaultPathProvider() {
        if (!pathProviderInstalled) {
            FileSystemProvider.installDefaultProvider(LinuxFileSystemProvider.INSTANCE);
            pathProviderInstalled = true;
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

    @Test public void imagePreviewUsesMutableBitmapAndWipesItWhenDismissed() throws Exception {
        try (ActivityController<CryptomatorActivity> controller = newActivity()) {
            CryptomatorActivity activity = controller.get();
            Fixture fixture = fixture();
            setField(activity, "session", fixture.vault);
            byte[] png = onePixelPng();
            VaultSession.ReadFile clear = readFile(png);
            VaultSession.Node node = fileNode(fixture.vault, "photo.png");

            invoke(activity, "preview", new Class<?>[]{VaultSession.Node.class, VaultSession.ReadFile.class}, node, clear);

            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());
            ImageView image = findImage(dialog.getWindow().getDecorView());
            assertNotNull(image);
            Bitmap bitmap = ((BitmapDrawable) image.getDrawable()).getBitmap();
            assertTrue("decoded plaintext bitmap must be erasable", bitmap.isMutable());
            assertArrayEquals(new byte[png.length], png);

            dialog.dismiss();
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            assertTrue("dismiss must erase and recycle the decrypted bitmap", bitmap.isRecycled());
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

            invoke(activity, "lock", new Class<?>[]{boolean.class}, false);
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
            invoke(activity, "lock", new Class<?>[]{boolean.class}, false);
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
            setField(activity, "session", old.vault);
            ((AutoLockSettings) field(activity, "autoLockSettings")).setSeconds(0);

            invoke(activity, "chooseImport", new Class<?>[0]);
            controller.pause().stop(); // A zero-second background deadline locks while the picker is open.
            assertNull(field(activity, "session"));
            assertTrue(old.key.isDestroyed());
            controller.start().resume();
            activity.onActivityResult(100, Activity.RESULT_OK, new Intent().setData(importUri));

            assertEquals("selected-directory", field(activity, "pendingImportDestination"));
            assertEquals(0, old.store.putCount.get());
            assertEquals("保管庫を解除", ((ShadowAlertDialog) Shadow.extract(ShadowAlertDialog.getLatestAlertDialog())).getTitle());

            Fixture fresh = fixture();
            setField(activity, "session", fresh.vault); // Model a successful fresh password unlock.
            ShadowAlertDialog.getLatestAlertDialog().dismiss();
            setField(activity, "dialog", null);
            invoke(activity, "resumePendingImport", new Class<?>[0]);

            ExecutorService io = (ExecutorService) field(activity, "io");
            io.submit(() -> { }).get(5, TimeUnit.SECONDS);
            ((ShadowLooper) Shadow.extract(Looper.getMainLooper())).idle();
            assertEquals("the selected file is imported once after re-unlock", 1, fresh.store.putCount.get());
            assertTrue("import must use the directory selected before re-unlock",
                    fresh.store.lastPutPath.startsWith(dataDirectoryPath(fresh.vault, "selected-directory") + "/"));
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

    private static byte[] onePixelPng() {
        Bitmap bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        bitmap.setPixel(0, 0, 0xff336699);
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
        bitmap.recycle();
        return output.toByteArray();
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

    @Nullable private static ImageView findImage(View root) {
        if (root instanceof ImageView image && image.getDrawable() instanceof BitmapDrawable) return image;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                ImageView image = findImage(group.getChildAt(i));
                if (image != null) return image;
            }
        }
        return null;
    }

    private record Fixture(VaultSession vault, TrackingStore store, Masterkey key) { }

    private static final class TrackingStore implements RemoteStore {
        final AtomicInteger putCount = new AtomicInteger();
        volatile String lastPutPath;
        volatile boolean closed;
        @Override public Blob get(String path, int maxBytes) throws IOException { throw new IOException("No test object"); }
        @Override public List<Entry> list(String path) throws IOException { return Collections.emptyList(); }
        @Override public void put(String path, byte[] bytes, String expectedEtag, boolean createOnly) throws IOException {
            if (closed) throw new IOException("Closed");
            lastPutPath = path;
            putCount.incrementAndGet();
        }
        @Override public void mkdir(String path) { }
        @Override public void move(String source, String destination) { }
        @Override public void close() { closed = true; }
    }

    public static final class ImportProvider extends ContentProvider {
        private final File source;
        ImportProvider(File source) { this.source = source; }
        @Override public boolean onCreate() { return true; }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
            MatrixCursor cursor = new MatrixCursor(new String[]{OpenableColumns.DISPLAY_NAME});
            cursor.addRow(new Object[]{"import.txt"});
            return cursor;
        }
        @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
            return ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY);
        }
        @Override public String getType(Uri uri) { return "text/plain"; }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { throw new UnsupportedOperationException(); }
    }
}
