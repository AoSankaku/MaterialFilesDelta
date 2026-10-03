package me.zhanghai.android.files.coil

import java.nio.ByteBuffer
import java.nio.ByteOrder
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AvifDecoderTest {
    @Test
    fun sniffsMajorAndLaterCompatibleBrandWithoutConsumingSource() {
        val majorBrand = ftyp("avif", "mif1")
        val compatibleBrand = ftyp("mif1", "mif1", "avif")
        for (encoded in listOf(majorBrand, compatibleBrand)) {
            val source = Buffer().write(encoded)

            assertTrue(isAvifSource(source, null))
            assertArrayEquals(encoded, source.readByteArray())
        }
    }

    @Test
    fun rejectsMalformedAndUnrelatedBrandsButHonorsAvifMimeType() {
        assertFalse(isAvifSource(Buffer().write(ftyp("heic", "mif1")), null))
        val malformed = ftyp("avif", "mif1").also {
            ByteBuffer.wrap(it).order(ByteOrder.BIG_ENDIAN).putInt(0, 4096)
        }
        assertFalse(isAvifSource(Buffer().write(malformed), null))
        assertTrue(isAvifSource(Buffer().write(byteArrayOf(1, 2, 3)), "image/avif; charset=binary"))
    }

    @Test
    fun sniffingStopsAtTheBoundedHeaderPrefix() {
        val laterBoxOffset = 5000
        val encoded = ByteArray(laterBoxOffset + 20)
        ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN)
            .putInt(0, laterBoxOffset)
            .apply { position(4) }.put("free".toByteArray(Charsets.US_ASCII))
        ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN)
            .apply { position(laterBoxOffset) }
            .putInt(20).put("ftyp".toByteArray(Charsets.US_ASCII))
            .put("avif".toByteArray(Charsets.US_ASCII)).putInt(0)
            .put("mif1".toByteArray(Charsets.US_ASCII))
        val source = Buffer().write(encoded)

        assertFalse(isAvifSource(source, null))
        assertArrayEquals(encoded, source.readByteArray())
    }

    private fun ftyp(vararg brands: String): ByteArray {
        val size = 8 + 8 + 4 * (brands.size - 1)
        return ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
            .putInt(size).put("ftyp".toByteArray(Charsets.US_ASCII))
            .put(brands.first().toByteArray(Charsets.US_ASCII)).putInt(0)
            .apply { brands.drop(1).forEach { put(it.toByteArray(Charsets.US_ASCII)) } }
            .array()
    }
}
