package me.zhanghai.android.files.coil

import android.app.Application
import coil.request.CachePolicy
import coil.request.ImageRequest
import java.net.URI
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorThumbnailTest {
    @Before
    fun installApplicationAndPathProvider() {
        val appField = Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application")
        appField.isAccessible = true
        appField.set(null, RuntimeEnvironment.getApplication())
        TestFileSystemProvider.install()
    }

    @Test
    fun vaultThumbnailRequestDisablesBothCoilCaches() {
        val path = CryptomatorFileSystemProvider.restorePath(
            Paths.get(URI.create("file:///tmp/vault")), UUID.randomUUID().toString(), null
        ).resolve("private.avif")

        val request = ImageRequest.Builder(RuntimeEnvironment.getApplication())
            .data(path to "metadata")
            .disableCryptomatorThumbnailCaching(path)
            .build()

        assertEquals(CachePolicy.DISABLED, request.memoryCachePolicy)
        assertEquals(CachePolicy.DISABLED, request.diskCachePolicy)
    }

    @Test
    fun oversizedEncodedInputIsRejectedBeforeBitmapDecoding() {
        assertNull(decodeEncodedCryptomatorThumbnail(ByteArray(8 * 1024 * 1024 + 1), 128, 96))
    }

    @Test
    fun avifIsAnAllowedStillImageThumbnailType() {
        assertTrue(cryptomatorThumbnailMimeTypes.contains("image/avif"))
    }
}
