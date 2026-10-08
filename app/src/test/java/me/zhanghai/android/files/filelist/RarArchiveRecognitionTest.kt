/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isSupportedArchive
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class RarArchiveRecognitionTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test
    fun rarNamesAreRecognizedWithGenericProviderMimeTypes() {
        assertTrue(Paths.get("/tmp/movie.PART03.RAR").isArchiveFile(MimeType.GENERIC))
        assertTrue(Paths.get("/tmp/movie.r00").isArchiveFile(MimeType.GENERIC))
        assertFalse(Paths.get("/tmp/movie.txt").isArchiveFile(MimeType.GENERIC))
        assertTrue(MimeType("application/x-rar-compressed").isSupportedArchive)
    }

    @Test
    fun directoriesWithRarNamesRemainDirectories() {
        assertFalse(Paths.get("/tmp/backups.rar").isArchiveFile(MimeType.DIRECTORY))
        assertFalse(Paths.get("/tmp/movie.part1.rar").isArchiveFile(MimeType.DIRECTORY))
        assertFalse(Paths.get("/tmp/movie.r00").isArchiveFile(MimeType.DIRECTORY))
    }
}
