/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import android.app.Application
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files as JavaFiles
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class DownloadedZipHandoffTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test
    fun derivesOnlySafeZipNamesAndHandlesFirefoxRandomName() {
        assertEquals(listOf("download.zip"), DownloadZipNames.completedNames("download.zip.crdownload"))
        assertEquals(listOf("download.zip"), DownloadZipNames.completedNames("download.zip.part"))
        assertEquals(listOf("REPORT.ZIP"), DownloadZipNames.completedNames("REPORT.ZIP.CrDownload"))
        assertEquals(listOf("REPORT.ZIP"), DownloadZipNames.completedNames("REPORT.ZIP.PART"))
        assertEquals(
            listOf("backup.Abc12_3-.tar.ZIP", "backup.tar.ZIP"),
            DownloadZipNames.completedNames("backup.Abc12_3-.tar.ZIP.part")
        )
        assertEquals(
            listOf("download.Abc1234.tar.zip"),
            DownloadZipNames.completedNames("download.Abc1234.tar.zip.part")
        )
        assertEquals(
            listOf("download.Abc12345.tar.zip", "download.tar.zip"),
            DownloadZipNames.completedNames("download.Abc12345.tar.zip.part")
        )

        for (name in listOf(
            "download.txt.crdownload", "download.zip.crdownloadx", "download.zip.partx",
            "../download.zip.crdownload", "folder\\download.zip.part", "/download.zip.part",
        )) {
            assertTrue("Unexpected names for $name", DownloadZipNames.completedNames(name).isEmpty())
        }
    }

    @Test
    fun acceptsOnlyACompletedRenameOfTheCapturedFileAndRechecksEachCall() {
        withDirectory { directory ->
            val completeBytes = zip()
            val partialBytes = completeBytes.copyOf(completeBytes.size - 22)
            val source = directory.file("download.zip.crdownload")
            val candidate = directory.file("download.zip")
            source.writeBytes(partialBytes)

            val handoff = DownloadedZipHandoff.capture(directory.path(source))
            assertNotNull(handoff)
            assertNull(handoff!!.completedPath()) // The source still exists.

            FileOutputStream(source, true).use {
                it.write(completeBytes, partialBytes.size, completeBytes.size - partialBytes.size)
            }
            assertTrue(source.renameTo(candidate))
            assertEquals(directory.path(candidate), handoff.completedPath())
            assertEquals(directory.path(candidate), handoff.completedPath()) // No stale cached result.

            source.writeBytes(partialBytes)
            assertNull(handoff.completedPath()) // A later file at the source name is not the handoff.
        }
    }

    @Test
    fun rejectsIncompleteAndDifferentFileCandidatesEvenWhenTheirNamesMatch() {
        withDirectory { directory ->
            val completeBytes = zip()
            val partialBytes = completeBytes.copyOf(completeBytes.size - 22)

            val incompleteSource = directory.file("incomplete.zip.crdownload")
            val incompleteCandidate = directory.file("incomplete.zip")
            incompleteSource.writeBytes(partialBytes)
            val incompleteHandoff = DownloadedZipHandoff.capture(directory.path(incompleteSource))!!
            assertTrue(incompleteSource.renameTo(incompleteCandidate))
            assertNull(incompleteHandoff.completedPath())

            val differentSource = directory.file("different.zip.crdownload")
            val differentCandidate = directory.file("different.zip")
            differentCandidate.writeBytes(completeBytes)
            differentSource.writeBytes(partialBytes)
            val differentHandoff = DownloadedZipHandoff.capture(directory.path(differentSource))!!
            assertTrue(differentSource.delete())
            assertNull(differentHandoff.completedPath())

            val missingSource = directory.file("missing-after-capture.zip.crdownload")
            missingSource.writeBytes(partialBytes)
            val missingHandoff = DownloadedZipHandoff.capture(directory.path(missingSource))!!
            assertTrue(missingSource.delete())
            assertNull(missingHandoff.completedPath())
        }
    }

    @Test
    fun rejectsMissingFilesAndSymbolicLinks() {
        withDirectory { directory ->
            val missing = directory.file("missing.zip.crdownload")
            assertNull(DownloadedZipHandoff.capture(directory.path(missing)))

            val target = directory.file("target")
            val sourceLink = directory.file("linked.zip.crdownload")
            target.writeBytes(zip())
            JavaFiles.createSymbolicLink(sourceLink.toPath(), target.toPath())
            assertNull(DownloadedZipHandoff.capture(directory.path(sourceLink)))

            val source = directory.file("candidate-link.zip.crdownload")
            val candidateLink = directory.file("candidate-link.zip")
            source.writeBytes(zip())
            val handoff = DownloadedZipHandoff.capture(directory.path(source))!!
            assertTrue(source.delete())
            JavaFiles.createSymbolicLink(candidateLink.toPath(), target.toPath())
            assertNull(handoff.completedPath())
        }
    }

    @Test
    fun rejectsAmbiguousFirefoxCompletionNames() {
        withDirectory { directory ->
            val source = directory.file("backup.Abc123_-.zip.part")
            val direct = directory.file("backup.Abc123_-.zip")
            val normalized = directory.file("backup.zip")
            source.writeBytes(zip())

            val handoff = DownloadedZipHandoff.capture(directory.path(source))!!
            assertTrue(source.renameTo(direct))
            JavaFiles.createLink(normalized.toPath(), direct.toPath())

            assertNull(handoff.completedPath())
        }
    }

    @Test
    fun refusesCaptureWithoutStableIdentityAndTreatsPermissionErrorsAsUnknown() {
        val provider = Mockito.mock(FileSystemProvider::class.java)
        val fileSystem = Mockito.mock(FileSystem::class.java)
        val source = Mockito.mock(Path::class.java)
        val fileName = Mockito.mock(Path::class.java)
        Mockito.`when`(source.fileSystem).thenReturn(fileSystem)
        Mockito.`when`(fileSystem.provider()).thenReturn(provider)
        Mockito.`when`(source.fileName).thenReturn(fileName)
        Mockito.`when`(fileName.toString()).thenReturn("download.zip.crdownload")

        val attributes = Mockito.mock(BasicFileAttributes::class.java)
        Mockito.`when`(attributes.isRegularFile).thenReturn(true)
        Mockito.`when`(attributes.isSymbolicLink).thenReturn(false)
        Mockito.`when`(attributes.size()).thenReturn(4L)
        Mockito.`when`(attributes.fileKey()).thenReturn(null)
        Mockito.`when`(provider.readAttributes(
            source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )).thenReturn(attributes)

        assertNull(DownloadedZipHandoff.capture(source))

        Mockito.`when`(provider.readAttributes(
            source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )).thenThrow(IOException("permission denied"))
        assertNull(DownloadedZipHandoff.capture(source))
    }

    private fun zip(): ByteArray = java.io.ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            output.putNextEntry(ZipEntry("file.txt"))
            output.write("payload".toByteArray())
            output.closeEntry()
        }
    }.toByteArray()

    private inline fun withDirectory(block: (TempDirectory) -> Unit) {
        TempDirectory().use(block)
    }

    private class TempDirectory : AutoCloseable {
        private val directory = File(
            System.getProperty("java.io.tmpdir"), "downloaded-zip-${UUID.randomUUID()}"
        ).apply { check(mkdirs()) }

        fun file(name: String): File = File(directory, name)

        fun path(file: File): Path = Paths.get(file.path)

        override fun close() {
            check(directory.deleteRecursively())
        }
    }
}
