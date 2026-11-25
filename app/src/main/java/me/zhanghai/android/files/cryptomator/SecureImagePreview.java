package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.widget.ImageView;

import org.deltavault.core.RemoteStore;

import java.io.IOException;

/** Secure, isolated preview for one decrypted vault image. */
public final class SecureImagePreview implements AutoCloseable {
    private final DocumentPreview preview;

    public SecureImagePreview(Activity activity, RemoteStore.Reader reader, String filename,
                              ImageView image, Runnable loaded, Runnable failure) throws IOException {
        preview = new DocumentPreview(activity, new SecureViews(activity), reader, filename,
                image, loaded, failure);
    }

    @Override public void close() { preview.close(); }
}
