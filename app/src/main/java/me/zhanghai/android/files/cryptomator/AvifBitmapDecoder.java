package me.zhanghai.android.files.cryptomator;

import android.graphics.Bitmap;
import android.graphics.Color;

import org.aomedia.avif.android.AvifDecoder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/** Shared bounded AVIF decoder for previews, Coil images, and in-memory vault thumbnails. */
public final class AvifBitmapDecoder {
    public static final int MAX_ENCODED_BYTES = 16 * 1024 * 1024;
    public static final int MAX_OUTPUT_DIMENSION = 4096;
    private static final int MAX_SNIFF_BYTES = 4096;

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
        if (encodedImage == null || encodedImage.length == 0 || encodedImage.length > MAX_ENCODED_BYTES) {
            throw new IOException("AVIF image exceeds the encoded size limit");
        }
        if (maxWidth <= 0 || maxHeight <= 0) throw new IOException("Invalid AVIF output dimensions");
        maxWidth = Math.min(maxWidth, MAX_OUTPUT_DIMENSION);
        maxHeight = Math.min(maxHeight, MAX_OUTPUT_DIMENSION);

        // Bound encoded dimensions and container traversal before calling into native code.
        List<AvifBounds.Size> preflight = AvifBounds.inspect(encodedImage);
        ByteBuffer direct = ByteBuffer.allocateDirect(encodedImage.length);
        Bitmap bitmap = null;
        try {
            direct.put(encodedImage).position(0);
            if (!AvifDecoder.isAvifImage(direct)) throw new IOException("Unsupported AVIF container");
            AvifDecoder.Info info = new AvifDecoder.Info();
            if (!AvifDecoder.getInfo(direct, encodedImage.length, info)) {
                throw new IOException("Unable to read AVIF image dimensions");
            }
            AvifBounds.validateDecodedDimensions(preflight, info.width, info.height);

            double requestedScale = fill
                    ? Math.max(maxWidth / (double) info.width, maxHeight / (double) info.height)
                    : Math.min(maxWidth / (double) info.width, maxHeight / (double) info.height);
            double globalScale = Math.min(
                    MAX_OUTPUT_DIMENSION / (double) info.width,
                    MAX_OUTPUT_DIMENSION / (double) info.height);
            double scale = Math.min(1.0, Math.min(requestedScale, globalScale));
            int width = Math.min(maxWidth, Math.max(1, (int) Math.round(info.width * scale)));
            int height = Math.min(maxHeight, Math.max(1, (int) Math.round(info.height * scale)));
            if (fill) {
                width = Math.min(MAX_OUTPUT_DIMENSION, Math.max(1, (int) Math.round(info.width * scale)));
                height = Math.min(MAX_OUTPUT_DIMENSION, Math.max(1, (int) Math.round(info.height * scale)));
            }
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            // libavif scales into the requested bitmap dimensions. Decode one frame on one native thread.
            if (!AvifDecoder.decode(direct, encodedImage.length, bitmap, 1)) {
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
        } finally {
            for (int i = 0; i < direct.capacity(); i++) direct.put(i, (byte) 0);
            direct.clear();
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
