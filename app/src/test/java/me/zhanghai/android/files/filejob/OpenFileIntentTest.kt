/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob


import android.app.Application
import android.content.Intent
import java.net.URI
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class OpenFileIntentTest {

    @Before
    fun installPathProvider() {
        TestFileSystemProvider.install()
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

    private fun path(uri: String): Path = Mockito.mock(Path::class.java).apply {
        Mockito.`when`(toUri()).thenReturn(URI.create(uri))
    }
}
