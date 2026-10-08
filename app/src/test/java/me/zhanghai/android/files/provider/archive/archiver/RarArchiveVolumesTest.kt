/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive.archiver

import java.io.IOException
import java.io.InterruptedIOException
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.spi.FileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import org.mockito.Mockito.*

class RarArchiveVolumesTest {
    @Test
    fun partVolumesAreOrderedNumericallyAndKeepActualNames() {
        val volumeNames = buildList {
            add("FILM.part10.RAR")
            add("film.part02.rar")
            add("Film.PART1.RAR")
            for (number in 3..9) add("film.part$number.rar")
        }
        assertEquals(
            listOf("Film.PART1.RAR", "film.part02.rar") +
                (3..9).map { "film.part$it.rar" } + "FILM.part10.RAR",
            RarArchiveVolumes.resolveNames(
                "FILM.PART10.RAR",
                volumeNames
            )
        )
    }

    @Test
    fun legacyVolumesContinueFromR99ToS00() {
        val names = buildList {
            add("movie.rar")
            for (letter in 'r'..'s') {
                val end = if (letter == 'r') 100 else 2
                for (number in 0 until end) {
                    add("movie.$letter${number.toString().padStart(2, '0')}")
                }
            }
        }
        val resolved = RarArchiveVolumes.resolveNames("movie.S01", names)
        assertEquals(103, resolved.size)
        assertEquals(listOf("movie.r98", "movie.r99", "movie.s00", "movie.s01"), resolved.takeLast(4))
        assertEquals(900, RarArchiveVolumes.parseName("movie.z99")?.number)
    }

    @Test
    fun missingFirstAndInteriorPartVolumesAreReported() {
        assertMissing("movie.part1.rar") {
            RarArchiveVolumes.resolveNames("movie.part2.rar", listOf("movie.part2.rar"))
        }
        assertMissing("movie.part2.rar") {
            RarArchiveVolumes.resolveNames(
                "movie.part3.rar", listOf("movie.part1.rar", "movie.part3.rar")
            )
        }
        assertMissing("movie.rar") {
            RarArchiveVolumes.resolveNames("movie.r00", listOf("movie.r00"))
        }
        assertMissing("movie.r01") {
            RarArchiveVolumes.resolveNames(
                "movie.r02", listOf("movie.rar", "movie.r00", "movie.r02")
            )
        }
    }

    @Test
    fun sameNumberWithDifferentPaddingOrCaseIsAmbiguous() {
        try {
            RarArchiveVolumes.resolveNames(
                "movie.part01.rar", listOf("movie.part01.rar", "MOVIE.PART1.RAR")
            )
            throw AssertionError("Expected duplicate-volume IOException")
        } catch (e: IOException) {
            assertEquals(true, e.message!!.contains("Ambiguous RAR volumes"))
        }
    }

    @Test
    fun singleArchiveAndUnrelatedNamesRemainSingle() {
        assertEquals(
            listOf("backup.rar"),
            RarArchiveVolumes.resolveNames("backup.rar", listOf("notes.txt", "backup.old.rar"))
        )
        assertEquals(listOf("archive.zip"), RarArchiveVolumes.resolveNames("archive.zip", emptyList()))
        assertNull(RarArchiveVolumes.parseName("archive.r100"))
    }

    @Test
    fun wrappedDirectoryIterationCancellationIsPreservedAndStreamIsClosed() {
        val (file, parent, provider) = path("movie.part1.rar")
        val stream = mock(DirectoryStream::class.java) as DirectoryStream<Path>
        val cancellation = InterruptedIOException("cancelled")
        `when`(provider.newDirectoryStream(eq(parent), any())).thenReturn(stream)
        `when`(stream.iterator()).thenThrow(DirectoryIteratorException(cancellation))

        try {
            RarArchiveVolumes.resolve(file)
            fail("Expected the wrapped cancellation to be propagated")
        } catch (e: InterruptedIOException) {
            assertSame(cancellation, e)
        }
        verify(stream).close()
    }

    @Test
    fun listingFailureFallsBackForFirstVolumeButPropagatesForLaterPart() {
        val (firstFile, firstParent, firstProvider) = path("movie.part1.rar")
        val firstListingFailure = IOException("cannot list parent")
        `when`(firstProvider.newDirectoryStream(eq(firstParent), any()))
            .thenThrow(firstListingFailure)
        assertEquals(listOf(firstFile), RarArchiveVolumes.resolve(firstFile))

        val (laterFile, laterParent, laterProvider) = path("movie.part2.rar")
        val laterListingFailure = IOException("cannot list parent")
        `when`(laterProvider.newDirectoryStream(eq(laterParent), any()))
            .thenThrow(laterListingFailure)
        try {
            RarArchiveVolumes.resolve(laterFile)
            fail("Expected listing failure for a later volume")
        } catch (e: IOException) {
            assertSame(laterListingFailure, e)
        }
    }

    private fun path(name: String): Triple<Path, Path, FileSystemProvider> {
        val parent = mock(Path::class.java)
        val fileName = mock(Path::class.java)
        val file = mock(Path::class.java)
        val fileSystem = mock(FileSystem::class.java)
        val provider = mock(FileSystemProvider::class.java)
        `when`(fileName.toString()).thenReturn(name)
        `when`(file.fileName).thenReturn(fileName)
        `when`(file.parent).thenReturn(parent)
        `when`(parent.fileSystem).thenReturn(fileSystem)
        `when`(fileSystem.provider()).thenReturn(provider)
        return Triple(file, parent, provider)
    }

    private fun assertMissing(expectedName: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected missing-volume IOException")
        } catch (e: IOException) {
            assertEquals(true, e.message!!.contains(expectedName))
            assertEquals(true, e.message!!.contains("Missing RAR volume"))
        }
    }
}
