package me.zhanghai.android.files.cryptomator;

import android.content.Context;
import android.os.ParcelFileDescriptor;

import org.deltavault.core.VaultStream;

import java.io.IOException;

import java8.nio.file.Path;

/** Private seekable plaintext descriptor for in-process vault video playback. */
public final class SecureVideoSource implements AutoCloseable {
    private static final long MAX_VIDEO_BYTES = Long.MAX_VALUE;
    private final PreviewSource source;

    public SecureVideoSource(Context context, VaultStream stream) throws IOException {
        source = new PreviewSource(context, stream, MAX_VIDEO_BYTES, "Video");
    }

    public static SecureVideoSource open(Context context, Path path) throws IOException {
        return new SecureVideoSource(new PreviewSource(context,
                CryptomatorFileSystemProvider.INSTANCE.openMountedReader(path), MAX_VIDEO_BYTES, "Video"));
    }

    private SecureVideoSource(PreviewSource source) { this.source = source; }

    public ParcelFileDescriptor getDescriptor() { return source.descriptor(); }

    @Override public void close() { source.close(); }
}
