package me.zhanghai.android.files.cryptomator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.*;

/** Ordinary preview bounds are independent of the strict vault decoder. */
public class AvifPreviewBoundsTest {
    @Test public void realSynthetic6464SquareFixturePassesThePreviewPreflight() throws Exception {
        try (java.io.InputStream input = getClass().getResourceAsStream("/avif/square-6464x6464.avif")) {
            assertNotNull(input);
            List<AvifBounds.Size> sizes = AvifBounds.inspectForPreview(input.readAllBytes());
            assertTrue(sizes.stream().anyMatch(size -> size.width == 6464 && size.height == 6464));
        }
    }
    @Test public void reported6464SquareImageIsAcceptedByOrdinaryPreviewOnly() throws Exception {
        byte[] image = avif(6464, 6464);
        List<AvifBounds.Size> sizes = AvifBounds.inspectForPreview(image);
        AvifBounds.validatePreviewDimensions(sizes, 6464, 6464);
        assertThrows(IOException.class, () -> AvifBounds.inspect(image));
        assertThrows(IOException.class, () -> AvifBounds.validateDecodedDimensions(sizes, 6464, 6464));
    }
    @Test public void ordinaryPreviewAcceptsLongImagesWithinTheExistingPixelBudget() throws Exception {
        byte[] image = avif(1000, 24_000);
        List<AvifBounds.Size> sizes = AvifBounds.inspectForPreview(image);
        assertEquals(1000, sizes.get(0).width);
        assertEquals(24_000, sizes.get(0).height);
        AvifBounds.validatePreviewDimensions(sizes, 1000, 24_000);
        assertThrows(IOException.class, () -> AvifBounds.inspect(image));
        assertThrows(IOException.class, () -> AvifBounds.validateDecodedDimensions(sizes, 1000, 24_000));
        assertEquals(16_384, AvifBounds.MAX_DIMENSION);
    }

    @Test public void previewStillRejectsExcessiveDimensionsAndPixelCounts() throws Exception {
        assertEquals(1, AvifBounds.inspectForPreview(avif(32_768, 1)).size());
        assertEquals(1, AvifBounds.inspectForPreview(avif(1000, 32_000)).size());
        for (int[] size : new int[][] {{32_769, 1}, {1, 32_769}, {8000, 6001}, {0, 100}, {-1, 100}}) {
            assertThrows(IOException.class, () -> AvifBounds.inspectForPreview(avif(size[0], size[1])));
        }
        List<AvifBounds.Size> sizes = AvifBounds.inspectForPreview(avif(1000, 24_000));
        assertThrows(IOException.class, () -> AvifBounds.validatePreviewDimensions(sizes, 32_769, 1));
        assertThrows(IOException.class, () -> AvifBounds.validatePreviewDimensions(sizes, 8000, 6001));
    }

    private static byte[] avif(int width, int height) {
        ByteBuffer b = ByteBuffer.allocate(68).order(ByteOrder.BIG_ENDIAN);
        box(b, "ftyp", 20); b.put("avif".getBytes(StandardCharsets.US_ASCII)).putInt(0);
        b.put("mif1".getBytes(StandardCharsets.US_ASCII));
        box(b, "meta", 48); b.putInt(0);
        box(b, "iprp", 36); box(b, "ipco", 28); box(b, "ispe", 20);
        b.putInt(0).putInt(width).putInt(height);
        return b.array();
    }
    private static void box(ByteBuffer b, String type, int size) {
        b.putInt(size).put(type.getBytes(StandardCharsets.US_ASCII));
    }
}
