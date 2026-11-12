/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob


import android.app.Application
import android.content.Intent
import android.os.Parcel
import java.net.URI
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.provider.archive.ArchiveFileSystemProvider
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class OpenFileIntentTest {

    @Before
    fun installPathProvider() {
        TestFileSystemProvider.install()
        if (FileSystemProvider.installedProviders().none { it.scheme == "archive" }) {
            FileSystemProvider.installProvider(ArchiveFileSystemProvider)
        }
    }

    @Test
    fun preservesArchiveImagePagesAndExtractedTargetInViewIntent() {
        val archiveImages = listOf(
            path("archive:/file:/tmp/pictures.zip?album/01.png"),
            path("archive:/file:/tmp/pictures.zip?album/02.png"),
            path("archive:/file:/tmp/pictures.zip?album/03.png")
        )
        val viewerExtras = Intent().apply {
            ImageViewerActivity.putExtras(this, archiveImages, 2)
        }.extras!!
        val extractedImage = Paths.get(URI.create("file:///tmp/open_cache/03.png"))

        val intent = createOpenFileIntent(extractedImage, MimeType("image/png"), viewerExtras)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(extractedImage.fileProviderUri, intent.data)
        assertEquals(extractedImage, intent.extraPath)
        val imageUris = intent.extras!!.getSerializable(
            "${BuildConfig.APPLICATION_ID}.extra.PATH_URI_LIST"
        ) as List<URI>
        assertEquals(archiveImages.map { it.toUri() }, imageUris)
        assertEquals(2, ImageViewerActivity.positionFrom(intent))
        assertTrue(imageUris.all { it.scheme == "archive" })
    }

    @Test
    fun preservesJapaneseArchiveVideoPagesInViewerIntent() {
        val archiveRoot = Paths.get("/tmp/動画集 100%+#.zip").createArchiveRootPath()
        val archiveVideos = listOf("動画 100%+#.mp4", "フ\u3099ァイル🎬.webm").map {
            archiveRoot.resolve("日本語フォルダー").resolve(it)
        }
        val intent = Intent().apply {
            extraPath = archiveVideos[1]
            ImageViewerActivity.putExtras(this, archiveVideos, 1, listOf("video/mp4", "video/webm"))
        }

        assertEquals(archiveVideos, intent.extraPathList)
        assertEquals(archiveVideos[1], intent.extraPath)
        assertEquals(1, ImageViewerActivity.positionFrom(intent))
        assertEquals(listOf("video/mp4", "video/webm"), ImageViewerActivity.mimeTypesFrom(intent))
    }

    @Test
    fun preservesExtractedJapaneseVideoPathInViewIntent() {
        val extractedVideo = Paths.get("/tmp/open_cache/動画 100%+#🎬.mp4")

        val intent = createOpenFileIntent(extractedVideo, MimeType("video/mp4"), null)

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("video/mp4", intent.type)
        assertEquals(extractedVideo, intent.extraPath)
        assertEquals(listOf(extractedVideo), intent.extraPathList)
        assertEquals(extractedVideo.fileName, intent.extraPath!!.fileName)
    }

    private fun path(uri: String): Path = Mockito.mock(Path::class.java).apply {
        Mockito.`when`(toUri()).thenReturn(URI.create(uri))
    }

    @Test
    fun reportedArchiveJpegNameSurvivesParcelingAndDoesNotFinishTheViewerOnStartup() {
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
        val source = Paths.get("/tmp/images.zip").createArchiveRootPath().resolve("�T���l.jpg")
        val intent = Intent(application, ImageViewerActivity::class.java).setType("image/jpeg").apply {
            extraPath = source
            ImageViewerActivity.putExtras(this, listOf(source), 0, listOf("image/jpeg"))
        }
        val parcel = Parcel.obtain()
        val restored = try {
            intent.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            Intent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
        assertEquals(source, restored.extraPath)
        assertEquals(listOf(source), restored.extraPathList)
        Robolectric.buildActivity(ImageViewerActivity::class.java, restored)
            .create().start().resume().use { controller ->
                assertFalse(controller.get().isFinishing)
                assertEquals("�T���l.jpg", controller.get().title.toString())
            }
    }
}
