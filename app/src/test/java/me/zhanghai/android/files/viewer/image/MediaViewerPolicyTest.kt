package me.zhanghai.android.files.viewer.image

import android.app.Application
import java.net.URI
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class MediaViewerPolicyTest {
    @Before
    fun installPathProvider() {
        TestFileSystemProvider.install()
    }

    @Test
    fun separatesImageAndVideoByDefault() {
        assertTrue(MediaViewerPolicy.includes(MimeType("image/jpeg"), MimeType("image/png"), false))
        assertTrue(MediaViewerPolicy.includes(MimeType("video/mp4"), MimeType("video/webm"), false))
        assertFalse(MediaViewerPolicy.includes(MimeType("video/mp4"), MimeType("image/jpeg"), false))
        assertFalse(MediaViewerPolicy.includes(MimeType("image/jpeg"), MimeType("video/mp4"), false))
    }

    @Test
    fun combinesSupportedImagesAndVideosWhenEnabled() {
        assertTrue(MediaViewerPolicy.includes(MimeType("video/mp4"), MimeType("image/jpeg"), true))
        assertTrue(MediaViewerPolicy.includes(MimeType("image/png"), MimeType("video/webm"), true))
        assertFalse(MediaViewerPolicy.includes(MimeType("audio/mpeg"), MimeType("image/jpeg"), true))
    }

    @Test
    fun resolvesListedMimeTypesAndFallsBackForExtensionlessMedia() {
        val extensionlessVideo = Paths.get(URI.create("file:///tmp/extensionless"))
        val invalidListedType = Paths.get(URI.create("file:///tmp/selected.mp4"))
        val guessedImage = Paths.get(URI.create("file:///tmp/photo.png"))

        val mimeTypes = MediaViewerPolicy.mimeTypes(
            listOf(extensionlessVideo, invalidListedType, guessedImage),
            listOf("video/mp4", "not-a-mime", "application/octet-stream"),
            selectedPosition = 1,
            openedMimeType = "video/webm"
        )

        assertTrue(mimeTypes[extensionlessVideo]!!.isVideo)
        assertTrue(mimeTypes[invalidListedType]!!.isVideo)
        assertTrue(mimeTypes[invalidListedType]!!.value == "video/webm")
        assertTrue(mimeTypes[guessedImage]!!.isImage)
    }
}
