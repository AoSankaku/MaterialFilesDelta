package me.zhanghai.android.files.cryptomator;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Locale;

/** Bounded still-image decoder. It accepts one frame and never writes plaintext to storage. */
final class PreviewImageDecoder {
    static final int OUTPUT_LIMIT = 2048;
    static final int SOURCE_DIMENSION_LIMIT = AvifBounds.MAX_DIMENSION;
    static final long SOURCE_PIXEL_LIMIT = AvifBounds.MAX_PIXELS;
    private static final long MAX_STREAMED_IMAGE_BYTES = 128L * 1024 * 1024;
    // Skia's WebP decoder can retain the entire encoded stream in native memory.
    private static final long MAX_WEBP_BYTES = 32L * 1024 * 1024;
    private static final int SIGNATURE_BYTES = 12;

    private PreviewImageDecoder() { }

    static String expectedKind(String filename) {
        if (filename == null) return null;
        String lower = filename.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".png")) return "png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "jpeg";
        if (lower.endsWith(".webp")) return "webp";
        if (lower.endsWith(".avif")) return "avif";
        return null;
    }

    static boolean isKind(String kind) {
        return "png".equals(kind) || "jpeg".equals(kind) || "webp".equals(kind) || "avif".equals(kind);
    }

    static long maxEncodedBytes(String kind) {
        return switch (kind) {
            case "jpeg", "png" -> MAX_STREAMED_IMAGE_BYTES;
            case "webp" -> MAX_WEBP_BYTES;
            case "avif" -> AvifBitmapDecoder.MAX_VAULT_PREVIEW_ENCODED_BYTES;
            default -> throw new IllegalArgumentException("Unsupported image kind");
        };
    }

    static String bitmapFactoryKind(byte[] bytes, long length) throws IOException {
        if ((bytes[0] & 0xff) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G'
                && bytes[4] == 0x0d && bytes[5] == 0x0a && bytes[6] == 0x1a && bytes[7] == 0x0a) return "png";
        if ((bytes[0] & 0xff) == 0xff && (bytes[1] & 0xff) == 0xd8 && (bytes[2] & 0xff) == 0xff) return "jpeg";
        if (bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            long riffSize = Integer.toUnsignedLong((bytes[4] & 0xff) | ((bytes[5] & 0xff) << 8)
                    | ((bytes[6] & 0xff) << 16) | ((bytes[7] & 0xff) << 24));
            if (riffSize + 8L != length) throw new IOException("Malformed WebP container length");
            return "webp";
        }
        return null;
    }

    static Bitmap decode(ParcelFileDescriptor source, String expectedKind) throws IOException {
        if (source == null || !isKind(expectedKind)) throw new IOException("Missing image input");
        FileDescriptor descriptor = source.getFileDescriptor();
        long size;
        try { size = Os.fstat(descriptor).st_size; }
        catch (ErrnoException e) { throw new IOException("Unable to read image descriptor", e); }
        if (size < SIGNATURE_BYTES) throw new IOException("Unsupported image data");
        if (size > maxEncodedBytes(expectedKind)) throw new IOException("Image exceeds the preview size limit");
        byte[] prefix = new byte[SIGNATURE_BYTES];
        String detected;
        try {
            readFully(descriptor, ByteBuffer.wrap(prefix));
            detected = bitmapFactoryKind(prefix, size);
        } finally {
            Arrays.fill(prefix, (byte) 0);
        }
        if (detected == null && "avif".equals(expectedKind)) {
            // libavif needs contiguous input. Fill its direct buffer from the proxy descriptor
            // without also holding an encoded copy on the Java heap.
            ByteBuffer encoded = ByteBuffer.allocateDirect((int) size);
            try {
                readFully(descriptor, encoded);
                encoded.flip();
                return AvifBitmapDecoder.decodeVaultPreview(encoded, OUTPUT_LIMIT, OUTPUT_LIMIT).bitmap;
            } finally {
                AvifBitmapDecoder.wipeEncodedBuffer(encoded);
            }
        }
        if (!expectedKind.equals(detected)) throw new IOException("Image content does not match its filename extension");
        return decodeBitmapFactory(descriptor);
    }

    private static void readFully(FileDescriptor source, ByteBuffer destination) throws IOException {
        try {
            while (destination.hasRemaining()) {
                int count = Os.pread(source, destination, destination.position());
                if (count <= 0) throw new IOException("Unexpected end of image input");
            }
        } catch (ErrnoException e) { throw new IOException("Unable to read image input", e); }
    }

    private static Bitmap decodeBitmapFactory(FileDescriptor descriptor) throws IOException {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFileDescriptor(descriptor, null, bounds);
        validateSourceSize(bounds.outWidth, bounds.outHeight);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inMutable = true;
        options.inScaled = false;
        options.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight);
        Bitmap decoded = BitmapFactory.decodeFileDescriptor(descriptor, null, options);
        return validateOutput(decoded);
    }

    static void validateSourceSize(int width, int height) throws IOException {
        if (width <= 0 || height <= 0 || width > SOURCE_DIMENSION_LIMIT || height > SOURCE_DIMENSION_LIMIT
                || (long) width * height > SOURCE_PIXEL_LIMIT) throw new IOException("Image dimensions exceed supported bounds");
    }

    static int sampleSize(int width, int height) {
        if (width <= 0 || height <= 0) return 1;
        int sample = 1;
        while ((width + (long) sample - 1) / sample > OUTPUT_LIMIT
                || (height + (long) sample - 1) / sample > OUTPUT_LIMIT) {
            if (sample > (1 << 28)) break;
            sample <<= 1;
        }
        return sample;
    }

    private static Bitmap validateOutput(Bitmap bitmap) throws IOException {
        if (bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || bitmap.getConfig() != Bitmap.Config.ARGB_8888
                || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0
                || bitmap.getWidth() > OUTPUT_LIMIT || bitmap.getHeight() > OUTPUT_LIMIT
                || (long) bitmap.getWidth() * bitmap.getHeight() > (long) OUTPUT_LIMIT * OUTPUT_LIMIT) {
            wipe(bitmap);
            throw new IOException("Decoded image exceeds display bounds");
        }
        return bitmap;
    }

    static void wipe(Bitmap bitmap) {
        if (bitmap == null) return;
        try { if (!bitmap.isRecycled() && bitmap.isMutable()) bitmap.eraseColor(android.graphics.Color.TRANSPARENT); }
        catch (RuntimeException ignored) { }
        try { if (!bitmap.isRecycled()) bitmap.recycle(); }
        catch (RuntimeException ignored) { }
    }
}
