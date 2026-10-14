/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import android.app.Application
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.common.asByteStringListPath
import me.zhanghai.android.files.provider.common.getPath
import me.zhanghai.android.files.provider.common.toByteString
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchiveExtractionFileNameTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test
    fun removesPartSuffixFromAnyRecognizedRarVolume() {
        val names = listOf(
            "movie.part1.rar", "movie.part01.rar", "movie.PART002.RAR", "movie.part10.rar"
        )
        for (name in names) {
            assertTargetName("movie", name)
        }
        assertTargetName("映画集🎬.2026", "映画集🎬.2026.part001.rar")
        assertTargetName("movie.part1", "movie.part1.part02.rar")
    }

    @Test
    fun preservesOtherArchiveNamesAndInvalidPartSuffixes() {
        val names = mapOf(
            "movie.rar" to "movie",
            "movie.r00" to "movie",
            "movie.s01" to "movie",
            "movie.part1.zip" to "movie.part1",
            "movie.tar.gz" to "movie",
            "movie.part0.rar" to "movie.part0",
            "movie.part-1.rar" to "movie.part-1",
            "movie.part2147483648.rar" to "movie.part2147483648",
            "movie.part1.backup.rar" to "movie.part1.backup",
            ".part1.rar" to ".part1"
        )
        for ((name, expected) in names) {
            assertTargetName(expected, name)
        }
    }

    @Test
    fun keepsPartSuffixWhenRemovingItWouldProduceDotPath() {
        assertTargetName("..part1", "..part1.rar")
        assertTargetName("...part1", "...part1.rar")
    }

    @Test
    fun preservesRawFilenameBytes() {
        val baseName = byteArrayOf(0x66, 0x80.toByte(), 0xFF.toByte()).toByteString()
        val fileSystem = Paths.get("/tmp").fileSystem
        val archiveFile = fileSystem.getPath(baseName + ".part01.rar".toByteString())

        assertEquals(
            baseName,
            getTargetFileName(archiveFile.createArchiveRootPath())
                .asByteStringListPath().fileNameByteString
        )
    }

    @Test
    fun preservesArchiveEntryAndOrdinaryFileNames() {
        val archiveRoot = Paths.get("/tmp/movie.part1.rar").createArchiveRootPath()
        val entry = archiveRoot.resolve("album").resolve("clip.part1.rar")
        assertEquals(entry.fileName, getTargetFileName(entry))
        val ordinaryFile = Paths.get("/tmp/movie.part1.rar")
        assertEquals(ordinaryFile.fileName, getTargetFileName(ordinaryFile))
    }

    private fun assertTargetName(expected: String, archiveName: String) {
        val archiveRoot = Paths.get("/tmp/$archiveName").createArchiveRootPath()
        assertEquals(archiveName, expected, getTargetFileName(archiveRoot).toString())
    }
}
