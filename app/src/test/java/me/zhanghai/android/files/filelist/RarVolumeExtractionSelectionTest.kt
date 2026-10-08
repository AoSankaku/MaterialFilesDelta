/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import java.net.URI
import java.text.Collator
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class RarVolumeExtractionSelectionTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test
    fun keepsLowestSelectedVolumePerFamilyAndLeavesOtherArchivesAlone() {
        val selected = listOf(
            file("/one/MOVIE.part02.rar"),
            file("/one/movie.PART1.RAR"),
            file("/one/other.part2.rar"),
            file("/two/movie.part1.rar"),
            file("/one/movie.rar"),
            file("/one/movie.part02.zip"),
            file("/one/movie.part01.zip")
        )

        assertEquals(
            listOf(
                "/one/movie.PART1.RAR",
                "/one/other.part2.rar",
                "/two/movie.part1.rar",
                "/one/movie.rar",
                "/one/movie.part02.zip",
                "/one/movie.part01.zip"
            ),
            selected.selectRarVolumesForExtraction().map { it.path.toString() }
        )
    }

    private fun file(path: String): FileItem {
        val itemPath: Path = LinuxFileSystemProvider.getPath(URI.create("file://$path"))
        val name = itemPath.fileName.toString()
        return FileItem(
            itemPath, Collator.getInstance().getCollationKeyForFileName(name),
            mock(BasicFileAttributes::class.java), null, null, false, MimeType.GENERIC
        )
    }
}
