/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.sync

import android.app.Application
import android.content.Intent
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SyncPreviewIntentsTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt").getDeclaredField("application")
            .apply { isAccessible = true }.set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun audioAndVideoExplicitlyOpenTheInternalPlayerWithTheChosenPath() {
        for (name in listOf("left/song.mp3", "right/song.wav", "right/movie.mp4")) {
            val path = Paths.get("/comparison/$name")
            val intent = SyncPreviewIntents.create(RuntimeEnvironment.getApplication(), path, false)
            assertEquals(VideoPreviewActivity::class.java.name, intent.component!!.className)
            assertEquals(path, intent.extraPath)
            assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
    }

    @Test fun recoveryArtifactUsesTheMappedOriginalFileMimeType() {
        val stage = Paths.get("/comparison/right/.materialfiles-sync-abc.stage")
        val intent = SyncPreviewIntents.create(
            RuntimeEnvironment.getApplication(), stage, false, MimeType("audio/mpeg")
        )
        assertEquals(VideoPreviewActivity::class.java.name, intent.component!!.className)
        assertEquals(stage, intent.extraPath)
        assertEquals("audio/mpeg", intent.type)
    }

    @Test fun imagesAreLimitedToTheChosenFileAndUseReadOnlyPreview() {
        val path = Paths.get("/comparison/right/image.png")
        val intent = SyncPreviewIntents.create(RuntimeEnvironment.getApplication(), path, false)
        assertEquals(ImageViewerActivity::class.java.name, intent.component!!.className)
        assertEquals(listOf(path), intent.extraPathList)
        assertTrue(intent.getBooleanExtra(ImageViewerActivity.EXTRA_READ_ONLY_PREVIEW, false))
        assertEquals("image/png", intent.type)
        assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    @Test fun otherFilesOnlyGrantReadAccessToTheExternalViewer() {
        val path = Paths.get("/comparison/file.pdf")
        val intent = SyncPreviewIntents.create(RuntimeEnvironment.getApplication(), path, false)
        assertNull(intent.component)
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, intent.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
    }
}
