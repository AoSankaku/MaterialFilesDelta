package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.widget.LinearLayout;

import org.deltavault.core.VaultSession;
import org.deltavault.core.VaultStream;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@RunWith(org.robolectric.RobolectricTestRunner.class)
@Config(sdk = 28)
public class DocumentPreviewConstructionTest {
    @Test public void proxyDescriptorFailureWipesSourceAndQuitsHandlerThread() throws Exception {
        Context context = mock(Context.class);
        StorageManager manager = mock(StorageManager.class);
        when(context.getSystemService(StorageManager.class)).thenReturn(manager);
        AtomicReference<Thread> worker = new AtomicReference<>();
        AtomicReference<ProxyFileDescriptorCallback> callback = new AtomicReference<>();
        doAnswer(invocation -> {
            callback.set(invocation.getArgument(1));
            Handler handler = invocation.getArgument(2);
            worker.set(handler.getLooper().getThread());
            throw new IOException("injected proxy descriptor failure");
        }).when(manager).openProxyFileDescriptor(eq(ParcelFileDescriptor.MODE_READ_ONLY), any(), any());

        byte[] cleartext = { 9, 8, 7, 6 };
        VaultSession.ReadFile image = readFile(cleartext);
        assertThrows(IOException.class, () -> new PreviewSource(context, image));

        assertArrayEquals(new byte[cleartext.length], cleartext);
        assertNotNull(callback.get());
        assertTrue(((AtomicBoolean) field(callback.get(), "closed")).get());
        assertNotNull(worker.get());
        worker.get().join(2_000);
        assertFalse("failed source left its HandlerThread alive", worker.get().isAlive());
    }

    @Test public void viewConstructionFailureClosesAlreadyOpenedSource() throws Exception {
        try (ActivityController<Activity> controller = Robolectric.buildActivity(Activity.class).setup()) {
            Activity activity = controller.get();
            byte[] cleartext = { 4, 3, 2, 1 };
            VaultSession.ReadFile image = readFile(cleartext);
            PreviewSource source = fakeSource(image);
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            pipe[1].close();
            setField(source, "descriptor", pipe[0]);

            SecureViews failedViews = new SecureViews(activity) {
                @Override LinearLayout column() { throw new IllegalStateException("injected view failure"); }
            };
            Constructor<DocumentPreview> constructor = DocumentPreview.class.getDeclaredConstructor(
                    Activity.class, SecureViews.class, DocumentPreview.SourceFactory.class,
                    String.class, String.class, Runnable.class);
            constructor.setAccessible(true);
            InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                    () -> constructor.newInstance(activity, failedViews, (DocumentPreview.SourceFactory) () -> source,
                            "png", "photo.png", null));
            assertTrue(thrown.getCause() instanceof IllegalStateException);

            assertArrayEquals(new byte[cleartext.length], cleartext);
            assertFalse("failed viewer retained its proxy descriptor", pipe[0].getFileDescriptor().valid());
            HandlerThread thread = (HandlerThread) field(source, "thread");
            thread.join(2_000);
            assertFalse("failed viewer left its HandlerThread alive", thread.isAlive());
        }
    }

    private static PreviewSource fakeSource(VaultSession.ReadFile image) throws Exception {
        PreviewSource source = (PreviewSource) allocate(PreviewSource.class);
        HandlerThread thread = new HandlerThread("test-preview-construction");
        thread.start();
        Class<?> type = Class.forName("me.zhanghai.android.files.cryptomator.PreviewSource$ReadCallback");
        Constructor<?> constructor = type.getDeclaredConstructor(VaultStream.class, VaultSession.ReadFile.class, long.class);
        constructor.setAccessible(true);
        Object callback = constructor.newInstance(null, image, (long) image.bytes.length);
        setField(source, "thread", thread);
        setField(source, "callback", callback);
        return source;
    }

    private static VaultSession.ReadFile readFile(byte[] bytes) throws Exception {
        Constructor<VaultSession.ReadFile> constructor = VaultSession.ReadFile.class
                .getDeclaredConstructor(byte[].class, String.class);
        constructor.setAccessible(true);
        return constructor.newInstance(bytes, "\"test-etag\"");
    }

    private static Object allocate(Class<?> type) throws Exception {
        Class<?> unsafeType = Class.forName("sun.misc.Unsafe");
        Field unsafeField = unsafeType.getDeclaredField("theUnsafe");
        unsafeField.setAccessible(true);
        Object unsafe = unsafeField.get(null);
        Method allocate = unsafeType.getMethod("allocateInstance", Class.class);
        return allocate.invoke(unsafe, type);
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
}
