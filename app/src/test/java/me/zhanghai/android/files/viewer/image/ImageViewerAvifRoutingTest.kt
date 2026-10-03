package me.zhanghai.android.files.viewer.image

import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeType
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class ImageViewerAvifRoutingTest {
    @Test
    fun largeAvifUsesBoundedCoilPreviewEvenWhenPlatformReportsLargeDimensions() {
        assertFalse(shouldUseLargeImageView(20_000, 1000, "image/avif".asMimeType()))
        assertTrue(shouldUseLargeImageView(20_000, 1000, "image/png".asMimeType()))
        assertTrue(shouldUseLargeImageView(Int.MAX_VALUE, Int.MAX_VALUE, "image/png".asMimeType()))
    }

    @Test
    fun gifStillUsesTheRegularAnimatedImagePath() {
        assertFalse(shouldUseLargeImageView(20_000, 1000, MimeType.IMAGE_GIF))
    }
}
