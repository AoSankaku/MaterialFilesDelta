package me.zhanghai.android.files.cryptomator;

import android.app.Activity;
import android.view.View;

import org.deltavault.core.VaultSession;

import java.io.IOException;

/** Secure, isolated preview for one decrypted vault image. */
public final class SecureImagePreview implements AutoCloseable {
    private final DocumentPreview preview;

    public SecureImagePreview(Activity activity, VaultSession.ReadFile image, String filename,
                              Runnable failure) throws IOException {
        preview = new DocumentPreview(activity, new SecureViews(activity), image, filename, failure);
    }

    public View getView() { return preview.view; }

    public void setForeground(boolean foreground) { preview.setForeground(foreground); }

    @Override public void close() { preview.close(); }
}
