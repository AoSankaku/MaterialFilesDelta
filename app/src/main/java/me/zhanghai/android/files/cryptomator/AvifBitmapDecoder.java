package me.zhanghai.android.files.cryptomator;

import android.graphics.Bitmap;
import android.graphics.Color;

import org.aomedia.avif.android.AvifDecoder;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.Semaphore;

/** Shared bounded AVIF decoder for previews, Coil images, and in-memory vault thumbnails. */
public final class AvifBitmapDecoder {
    public static final int MAX_ENCODED_BYTES = 16 * 1024 * 1024;
    // The isolated vault viewer reads directly into this buffer, with no heap copy.
    static final int MAX_VAULT_PREVIEW_ENCODED_BYTES = 2 * MAX_ENCODED_BYTES;
    public static final int MAX_OUTPUT_DIMENSION = 4096;
    private static final int MAX_SNIFF_BYTES = 4096;
    private static final int LARGE_PREVIEW_OUTPUT_DIMENSION = 2048;
    private static final long LARGE_PREVIEW_WORKING_SET_ESTIMATE_LIMIT = 512L * 1024 * 1024;
    private static final Semaphore DECODE_PERMIT = new Semaphore(1, true);

    private AvifBitmapDecoder() { }

    /** Check top-level ftyp major and compatible brands using at most a bounded header prefix. */
    public static boolean hasAvifBrand(byte[] bytes) {
        if (bytes == null) return false;
        int end = Math.min(bytes.length, MAX_SNIFF_BYTES);
        int offset = 0;
        while (offset + 8 <= end) {
            long boxSize = unsignedInt(bytes, offset);
            int headerSize = 8;
            long actualSize = boxSize;
            if (boxSize == 1) {
                if (offset + 16 > end || (bytes[offset + 8] & 0x80) != 0) return false;
                headerSize = 16;
                actualSize = 0;
                for (int index = 0; index < 8; index++) {
                    actualSize = (actualSize << 8) | (bytes[offset + 8 + index] & 0xffL);
                }
            } else if (boxSize == 0) {
                actualSize = end - (long) offset;
            }
            if (actualSize < headerSize || actualSize > end - (long) offset) return false;
            if (isBrand(bytes, offset + 4, "ftyp")) {
                int payloadSize = (int) actualSize - headerSize;
                if (payloadSize < 8 || (payloadSize - 8) % 4 != 0) return false;
                int payload = offset + headerSize;
                if (isAvifBrand(bytes, payload)) return true;
                for (int brandOffset = payload + 8; brandOffset + 4 <= payload + payloadSize; brandOffset += 4) {
                    if (isAvifBrand(bytes, brandOffset)) return true;
                }
                return false;
            }
            offset += (int) actualSize;
        }
        return false;
    }

    private static long unsignedInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xffL) << 24) | ((bytes[offset + 1] & 0xffL) << 16)
                | ((bytes[offset + 2] & 0xffL) << 8) | (bytes[offset + 3] & 0xffL);
    }

    private static boolean isAvifBrand(byte[] bytes, int offset) {
        return isBrand(bytes, offset, "avif") || isBrand(bytes, offset, "avis");
    }

    private static boolean isBrand(byte[] bytes, int offset, String value) {
        if (offset < 0 || offset + 4 > bytes.length) return false;
        for (int index = 0; index < 4; index++) if (bytes[offset + index] != value.charAt(index)) return false;
        return true;
    }

    /** The caller retains ownership of {@code encodedImage} and must wipe it when appropriate. */
    public static Result decode(byte[] encodedImage, int maxWidth, int maxHeight) throws IOException {
        return decode(encodedImage, maxWidth, maxHeight, false);
    }

    /** Decode using the requested Coil scale while keeping native output within the global cap. */
    public static Result decode(byte[] encodedImage, int maxWidth, int maxHeight, boolean fill)
            throws IOException {
        return decodeInternal(encodedImage, maxWidth, maxHeight, fill, false);
    }

    /** Ordinary previews allow longer axes without increasing the source pixel budget. */
    public static Result decodePreview(byte[] encodedImage, int maxWidth, int maxHeight, boolean fill)
            throws IOException {
        return decodeInternal(encodedImage, maxWidth, maxHeight, fill, true);
    }

    private static Result decodeInternal(byte[] encodedImage, int maxWidth, int maxHeight,
            boolean fill, boolean ordinaryPreview) throws IOException {
        // Adjacent pages and thumbnails can load concurrently. Only one native AVIF
        // decoder may own full-resolution planes at a time, including vault callers.
        return withDecodePermit(() -> decodeBounded(encodedImage, maxWidth, maxHeight, fill, ordinaryPreview));
    }

    private static Result decodeBounded(byte[] encodedImage, int maxWidth, int maxHeight,
            boolean fill, boolean ordinaryPreview) throws IOException {
        if (encodedImage == null || encodedImage.length == 0 || encodedImage.length > MAX_ENCODED_BYTES) {
            throw new IOException("AVIF image exceeds the encoded size limit");
        }
        // Bound encoded dimensions and container traversal before calling into native code.
        List<AvifBounds.Size> preflight = ordinaryPreview
                ? AvifBounds.inspectForPreview(encodedImage) : AvifBounds.inspect(encodedImage);
        ByteBuffer direct = ByteBuffer.allocateDirect(encodedImage.length);
        try {
            direct.put(encodedImage).flip();
            return decodeDirect(direct, preflight, maxWidth, maxHeight, fill, ordinaryPreview);
        } finally {
            wipeEncodedBuffer(direct);
        }
    }

    /** The isolated caller owns the direct input buffer and wipes it after decoding. */
    static Result decodeVaultPreview(ByteBuffer encoded, int maxWidth, int maxHeight) throws IOException {
        if (!encoded.isDirect() || encoded.position() != 0 || !encoded.hasRemaining()
                || encoded.remaining() > MAX_VAULT_PREVIEW_ENCODED_BYTES) {
            throw new IOException("AVIF image exceeds the encoded size limit");
        }
        return withDecodePermit(() ->
                decodeDirect(encoded, AvifBounds.inspect(encoded), maxWidth, maxHeight, false, false));
    }

    private static Result decodeDirect(ByteBuffer direct, List<AvifBounds.Size> preflight, int maxWidth,
            int maxHeight, boolean fill, boolean ordinaryPreview) throws IOException {
        if (maxWidth <= 0 || maxHeight <= 0) throw new IOException("Invalid AVIF output dimensions");
        maxWidth = Math.min(maxWidth, MAX_OUTPUT_DIMENSION);
        maxHeight = Math.min(maxHeight, MAX_OUTPUT_DIMENSION);
        int encodedLength = direct.limit();
        Bitmap bitmap = null;
        try {
            if (!AvifDecoder.isAvifImage(direct)) throw new IOException("Unsupported AVIF container");
            AvifDecoder.Info info = new AvifDecoder.Info();
            if (!AvifDecoder.getInfo(direct, encodedLength, info)) {
                throw new IOException("Unable to read AVIF image dimensions");
            }
            if (ordinaryPreview) {
                AvifBounds.validatePreviewDimensions(preflight, info.width, info.height);
            } else {
                AvifBounds.validateDecodedDimensions(preflight, info.width, info.height);
            }
            long sourcePixels = Math.max(largestSourcePixels(preflight), (long) info.width * info.height);
            int outputLimit = ordinaryPreview ? previewOutputLimit(sourcePixels) : MAX_OUTPUT_DIMENSION;
            maxWidth = Math.min(maxWidth, outputLimit);
            maxHeight = Math.min(maxHeight, outputLimit);

            double requestedScale = fill
                    ? Math.max(maxWidth / (double) info.width, maxHeight / (double) info.height)
                    : Math.min(maxWidth / (double) info.width, maxHeight / (double) info.height);
            double globalScale = Math.min(
                    outputLimit / (double) info.width,
                    outputLimit / (double) info.height);
            double scale = Math.min(1.0, Math.min(requestedScale, globalScale));
            int width = Math.min(maxWidth, Math.max(1, (int) Math.round(info.width * scale)));
            int height = Math.min(maxHeight, Math.max(1, (int) Math.round(info.height * scale)));
            if (fill) {
                width = Math.min(outputLimit, Math.max(1, (int) Math.round(info.width * scale)));
                height = Math.min(outputLimit, Math.max(1, (int) Math.round(info.height * scale)));
            }
            if (ordinaryPreview) {
                validatePreviewDecodeBudget(sourcePixels, info.depth, info.alphaPresent,
                        width, height, encodedLength);
            }
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            // libavif scales into the requested bitmap dimensions. Decode one frame on one native thread.
            if (!AvifDecoder.decode(direct, encodedLength, bitmap, 1)) {
                throw new IOException("Unable to decode AVIF image");
            }
            validateOutput(bitmap, maxWidth, maxHeight, fill);
            Result result = new Result(bitmap, width < info.width || height < info.height);
            bitmap = null;
            return result;
        } catch (IOException | RuntimeException | LinkageError e) {
            wipe(bitmap);
            if (e instanceof IOException io) throw io;
            throw new IOException("Unable to decode AVIF image", e);
        } catch (OutOfMemoryError e) {
            wipe(bitmap);
            throw e;
        }
    }

    static void wipeEncodedBuffer(ByteBuffer buffer) {
        buffer.clear();
        for (int index = 0; index < buffer.capacity(); index++) buffer.put(index, (byte) 0);
    }

    static int previewOutputLimit(long sourcePixels) {
        return sourcePixels > AvifBounds.MAX_PIXELS
                ? LARGE_PREVIEW_OUTPUT_DIMENSION : MAX_OUTPUT_DIMENSION;
    }

    static void validatePreviewDecodeBudget(long pixels, int depth, boolean alpha,
            int outputWidth, int outputHeight, int encodedBytes) throws IOException {
        if (pixels <= AvifBounds.MAX_PIXELS) return;
        if (depth != 8 && depth != 10 && depth != 12) {
            throw new IOException("Unsupported AVIF pixel depth");
        }
        // Assume 4:4:4 even for subsampled sources. JNI may copy full YUV/alpha
        // planes before scaling; include both copies, encoded buffers and output.
        // This is a conservative estimate, not a guarantee about codec scratch memory.
        int sampleBytes = depth == 8 ? 1 : 2;
        long estimate = pixels * (alpha ? 4L : 3L) * sampleBytes * 2
                + (long) outputWidth * outputHeight * 4 + (long) encodedBytes * 2;
        if (estimate > LARGE_PREVIEW_WORKING_SET_ESTIMATE_LIMIT) {
            throw new IOException("AVIF preview exceeds the decode memory budget");
        }
    }

    private static long largestSourcePixels(List<AvifBounds.Size> sizes) {
        long pixels = 0;
        for (AvifBounds.Size size : sizes) pixels = Math.max(pixels, (long) size.width * size.height);
        return pixels;
    }

    @FunctionalInterface
    interface DecodeOperation<T> { T run() throws IOException; }

    static <T> T withDecodePermit(DecodeOperation<T> operation) throws IOException {
        try {
            DECODE_PERMIT.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            InterruptedIOException cancelled = new InterruptedIOException("AVIF decoding was interrupted");
            cancelled.initCause(e);
            throw cancelled;
        }
        try {
            return operation.run();
        } finally {
            DECODE_PERMIT.release();
        }
    }

    private static void validateOutput(Bitmap bitmap, int maxWidth, int maxHeight, boolean fill)
            throws IOException {
        if (bitmap == null || bitmap.isRecycled() || !bitmap.isMutable()
                || bitmap.getConfig() != Bitmap.Config.ARGB_8888
                || bitmap.getWidth() <= 0 || bitmap.getHeight() <= 0
                || (!fill && (bitmap.getWidth() > maxWidth || bitmap.getHeight() > maxHeight))
                || bitmap.getWidth() > MAX_OUTPUT_DIMENSION || bitmap.getHeight() > MAX_OUTPUT_DIMENSION) {
            throw new IOException("Decoded AVIF image exceeds display bounds");
        }
    }

    private static void wipe(Bitmap bitmap) {
        if (bitmap == null) return;
        try {
            if (!bitmap.isRecycled() && bitmap.isMutable()) bitmap.eraseColor(Color.TRANSPARENT);
        } catch (RuntimeException ignored) { }
        try {
            if (!bitmap.isRecycled()) bitmap.recycle();
        } catch (RuntimeException ignored) { }
    }

    public static final class Result {
        public final Bitmap bitmap;
        public final boolean isSampled;

        private Result(Bitmap bitmap, boolean isSampled) {
            this.bitmap = bitmap;
            this.isSampled = isSampled;
        }
    }
}
