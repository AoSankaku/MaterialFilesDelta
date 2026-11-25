package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.graphics.Bitmap;

import org.deltavault.core.RemoteStore;

import java.io.IOException;
import java.util.function.Consumer;

/** Secure, isolated preview for one decrypted vault image. */
public final class SecureImagePreview implements AutoCloseable {
    private final DocumentPreview preview;

    public SecureImagePreview(Activity activity, RemoteStore.Reader reader, String filename,
                              Consumer<Bitmap> decodedImage, Runnable failure) throws IOException {
        preview = new DocumentPreview(activity, new SecureViews(activity), reader, filename,
                decodedImage, failure);
    }

    public static void wipe(Bitmap bitmap) { PreviewImageDecoder.wipe(bitmap); }

    @Override public void close() { preview.close(); }
}
