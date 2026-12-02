package me.zhanghai.android.files.cryptomator;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.ProxyFileDescriptorCallback;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.OsConstants;

import org.deltavault.core.RemoteStore;
import org.deltavault.core.VaultSession;
import org.deltavault.core.VaultStream;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/** Private seekable plaintext FD for the isolated renderer. It creates no plaintext files. */
final class PreviewSource implements AutoCloseable {
    private static final int MAX_BUFFERED_IMAGE_BYTES = 16 * 1024 * 1024;
    static final long MAX_PDF_BYTES = 256L * 1024 * 1024;
    private HandlerThread thread;
    private final ReadCallback callback;
    private ParcelFileDescriptor descriptor;

    /** Takes ownership of a read-only descriptor for an ordinary file. */
    PreviewSource(ParcelFileDescriptor descriptor) {
        callback = null;
        this.descriptor = descriptor;
    }

    PreviewSource(Context context, VaultStream stream) throws IOException {
        this(context, stream, MAX_PDF_BYTES, "PDF");
    }

    PreviewSource(Context context, VaultStream stream, long maxBytes, String description) throws IOException {
        if (stream == null) throw new IOException("Missing " + description + " stream");
        long length;
        try { length = stream.size(); }
        catch (IOException | RuntimeException | LinkageError | OutOfMemoryError e) { stream.close(); throw e; }
        callback = forStream(length, maxBytes, description, stream::read, stream::close);
        open(context);
    }

    PreviewSource(Context context, RemoteStore.Reader reader, long maxBytes, String description) throws IOException {
        long length;
        try { length = reader.size(); }
        catch (RuntimeException | LinkageError | OutOfMemoryError e) { reader.close(); throw e; }
        callback = forStream(length, maxBytes, description, (position, data, offset, amount) -> {
            reader.readFully(position, data, offset, amount);
            return amount;
        }, reader::close);
        open(context);
    }

    PreviewSource(Context context, VaultSession.ReadFile image) throws IOException {
        if (image == null || image.bytes == null || image.bytes.length > MAX_BUFFERED_IMAGE_BYTES) {
            if (image != null) image.close();
            throw new IOException("Image exceeds the preview size limit");
        }
        ReadCallback created;
        try {
            created = new ReadCallback((position, data, offset, amount) -> {
                System.arraycopy(image.bytes, Math.toIntExact(position), data, offset, amount);
                return amount;
            }, image::close, image.bytes.length);
        }
        catch (OutOfMemoryError e) { image.close(); throw e; }
        callback = created;
        open(context);
    }

    ParcelFileDescriptor descriptor() {
        ParcelFileDescriptor current = descriptor;
        if (current == null) throw new IllegalStateException("Preview source is closed");
        return current;
    }

    boolean hasReadFailure() { return callback != null && callback.readFailed; }

    private void open(Context context) throws IOException {
        try {
            thread = new HandlerThread("vault-preview-read");
            thread.start();
            StorageManager manager = context.getSystemService(StorageManager.class);
            if (manager == null) throw new IOException("Unable to create a private preview descriptor");
            descriptor = manager.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY, callback, new Handler(thread.getLooper()));
        } catch (IOException | RuntimeException | LinkageError | OutOfMemoryError e) {
            try { close(); } catch (RuntimeException | LinkageError | OutOfMemoryError ignored) { }
            if (e instanceof IOException io) throw io;
            if (e instanceof LinkageError error) throw error;
            if (e instanceof OutOfMemoryError error) throw error;
            throw new IOException("Unable to create a private preview descriptor", e);
        }
    }

    @Override public void close() {
        try { if (callback != null) callback.close(); }
        finally {
            ParcelFileDescriptor current = descriptor;
            descriptor = null;
            try { if (current != null) current.close(); }
            catch (IOException ignored) { }
            finally { if (thread != null) thread.quitSafely(); }
        }
    }

    private static ReadCallback forStream(long length, long maxBytes, String description,
                                          RangeRead read, Runnable release) throws IOException {
        if (length < 0 || length > maxBytes) {
            release.run();
            throw new IOException(description + " exceeds the preview size limit");
        }
        try { return new ReadCallback(read, release, length); }
        catch (OutOfMemoryError e) { release.run(); throw e; }
    }

    interface RangeRead {
        int read(long position, byte[] data, int offset, int amount) throws IOException;
    }

    private static final class ReadCallback extends ProxyFileDescriptorCallback implements AutoCloseable {
        private final RangeRead read;
        private final Runnable release;
        private final long length;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Object gate = new Object();
        private volatile boolean readFailed;
        private byte[] lastBuffer;

        ReadCallback(RangeRead read, Runnable release, long length) {
            this.read = read;
            this.release = release;
            this.length = length;
        }

        @Override public long onGetSize() throws ErrnoException {
            if (closed.get()) throw new ErrnoException("preview", OsConstants.EBADF);
            return length;
        }

        @Override public int onRead(long offset, int size, byte[] data) throws ErrnoException {
            if (data == null || size < 0 || size > data.length || offset < 0) throw new ErrnoException("preview", OsConstants.EINVAL);
            synchronized (gate) {
                if (closed.get()) { Arrays.fill(data, (byte) 0); throw new ErrnoException("preview", OsConstants.EBADF); }
                if (lastBuffer != null && lastBuffer != data) Arrays.fill(lastBuffer, (byte) 0);
                lastBuffer = data;
            }
            try {
                if (offset >= length || size == 0) { Arrays.fill(data, (byte) 0); return 0; }
                int wanted = (int) Math.min((long) size, length - offset);
                int copied = 0;
                while (copied < wanted) {
                    if (closed.get()) throw new IOException("Preview source closed");
                    int amount = Math.min(wanted - copied, RemoteStore.MAX_RANGE_BYTES);
                    int count = read.read(offset + copied, data, copied, amount);
                    if (count <= 0) throw new IOException("Unexpected end of preview stream");
                    copied += count;
                }
                synchronized (gate) {
                    if (closed.get()) { Arrays.fill(data, (byte) 0); throw new IOException("Preview source closed"); }
                    Arrays.fill(data, copied, data.length, (byte) 0);
                }
                return copied;
            } catch (IOException | RuntimeException e) {
                readFailed = true;
                Arrays.fill(data, (byte) 0);
                close();
                throw new ErrnoException("preview", OsConstants.EIO);
            }
        }

        @Override public void onRelease() { close(); }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            try { release.run(); }
            catch (RuntimeException ignored) { }
            finally {
                synchronized (gate) {
                    if (lastBuffer != null) Arrays.fill(lastBuffer, (byte) 0);
                    lastBuffer = null;
                }
            }
        }
    }
}
