/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.archive

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java8.nio.channels.SeekableByteChannel
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.spi.FileSystemProvider
import org.apache.commons.compress.utils.SeekableInMemoryByteChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anySet
import org.mockito.Mockito
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class DownloadedZipHandoffTest {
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
            "../download.zip.crdownload", "folder\\download.zip.part", "/download.zip.part"
        )) {
            assertTrue("Unexpected names for $name", DownloadZipNames.completedNames(name).isEmpty())
        }
    }

    @Test
    fun acceptsOnlyACompletedRenameOfTheCapturedFileAndRechecksEachCall() {
        withFixture { fixture ->
            val completeBytes = zip()
            val partialBytes = completeBytes.copyOf(completeBytes.size - 22)
            fixture.put("download.zip.crdownload", partialBytes)

            val handoff = DownloadedZipHandoff.capture(fixture.path("download.zip.crdownload"))
            assertNotNull(handoff)
            assertNull(handoff!!.completedPath()) // The source still exists.

            fixture.append("download.zip.crdownload", completeBytes.copyOfRange(partialBytes.size, completeBytes.size))
            fixture.rename("download.zip.crdownload", "download.zip")
            assertEquals(fixture.path("download.zip"), handoff.completedPath())
            assertEquals(fixture.path("download.zip"), handoff.completedPath()) // No stale cached result.

            fixture.put("download.zip.crdownload", partialBytes)
            assertNull(handoff.completedPath()) // A later file at the source name is not the handoff.
        }
    }

    @Test
    fun rejectsIncompleteAndDifferentFileCandidatesEvenWhenTheirNamesMatch() {
        withFixture { fixture ->
            val completeBytes = zip()
            val partialBytes = completeBytes.copyOf(completeBytes.size - 22)

            fixture.put("incomplete.zip.crdownload", partialBytes)
            val incompleteHandoff = DownloadedZipHandoff.capture(
                fixture.path("incomplete.zip.crdownload")
            )!!
            fixture.rename("incomplete.zip.crdownload", "incomplete.zip")
            assertNull(incompleteHandoff.completedPath())

            fixture.put("different.zip", completeBytes)
            fixture.put("different.zip.crdownload", partialBytes)
            val differentHandoff = DownloadedZipHandoff.capture(
                fixture.path("different.zip.crdownload")
            )!!
            fixture.remove("different.zip.crdownload")
            assertNull(differentHandoff.completedPath())

            fixture.put("missing-after-capture.zip.crdownload", partialBytes)
            val missingHandoff = DownloadedZipHandoff.capture(
                fixture.path("missing-after-capture.zip.crdownload")
            )!!
            fixture.remove("missing-after-capture.zip.crdownload")
            assertNull(missingHandoff.completedPath())
        }
    }

    @Test
    fun rejectsMissingFilesAndSymbolicLinks() {
        withFixture { fixture ->
            assertNull(DownloadedZipHandoff.capture(fixture.path("missing.zip.crdownload")))

            fixture.put("target", zip())
            fixture.put("linked.zip.crdownload", zip(), regular = false, symbolicLink = true)
            assertNull(DownloadedZipHandoff.capture(fixture.path("linked.zip.crdownload")))

            fixture.put("candidate-link.zip.crdownload", zip())
            val handoff = DownloadedZipHandoff.capture(
                fixture.path("candidate-link.zip.crdownload")
            )!!
            fixture.remove("candidate-link.zip.crdownload")
            fixture.put("candidate-link.zip", zip(), regular = false, symbolicLink = true)
            assertNull(handoff.completedPath())
        }
    }

    @Test
    fun rejectsAmbiguousFirefoxCompletionNames() {
        withFixture { fixture ->
            fixture.put("backup.Abc123_-.zip.part", zip())
            val handoff = DownloadedZipHandoff.capture(fixture.path("backup.Abc123_-.zip.part"))!!
            fixture.rename("backup.Abc123_-.zip.part", "backup.Abc123_-.zip")
            fixture.link("backup.Abc123_-.zip", "backup.zip")

            assertNull(handoff.completedPath())
        }
    }

    @Test
    fun findsFirefoxNormalizedCandidateAlongsideAnUnrelatedDirectName() {
        withFixture { fixture ->
            val bytes = zip()
            fixture.put("backup.Abc12345.zip", bytes)
            fixture.put("backup.Abc12345.zip.part", bytes)
            val handoff = DownloadedZipHandoff.capture(fixture.path("backup.Abc12345.zip.part"))!!
            fixture.rename("backup.Abc12345.zip.part", "backup.zip")

            assertEquals(fixture.path("backup.zip"), handoff.completedPath())
        }
    }

    @Test
    fun refusesCaptureWithoutStableIdentityAndTreatsPermissionErrorsAsUnknown() {
        withFixture { fixture ->
            fixture.put("download.zip.crdownload", zip(), fileKey = null)
            assertNull(DownloadedZipHandoff.capture(fixture.path("download.zip.crdownload")))

            fixture.put("download.zip.crdownload", zip(), unreadable = true)
            assertNull(DownloadedZipHandoff.capture(fixture.path("download.zip.crdownload")))
        }
    }

    private fun zip(): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipOutputStream(bytes).use { output ->
            output.putNextEntry(ZipEntry("file.txt"))
            output.write("payload".toByteArray())
            output.closeEntry()
        }
    }.toByteArray()

    private inline fun withFixture(block: (FileFixture) -> Unit) {
        FileFixture().use(block)
    }

    private class FileFixture : AutoCloseable {
        private val provider = Mockito.mock(FileSystemProvider::class.java)
        private val fileSystem = Mockito.mock(FileSystem::class.java)
        private val paths = HashMap<String, Path>()
        private val files = HashMap<String, Entry>()

        init {
            Mockito.`when`(fileSystem.provider()).thenReturn(provider)
            Mockito.doAnswer { invocation ->
                val path = invocation.getArgument<Path>(0)
                val entry = files[path.fileName.toString()] ?: throw NoSuchFileException(path.toString())
                if (entry.unreadable) throw IOException("permission denied")
                val attributes = Mockito.mock(BasicFileAttributes::class.java)
                Mockito.`when`(attributes.isRegularFile).thenReturn(entry.regular)
                Mockito.`when`(attributes.isSymbolicLink).thenReturn(entry.symbolicLink)
                Mockito.`when`(attributes.size()).thenReturn(entry.bytes.size.toLong())
                Mockito.`when`(attributes.fileKey()).thenReturn(entry.fileKey)
                attributes
            }.`when`(provider).readAttributes(
                Mockito.any(Path::class.java), Mockito.eq(BasicFileAttributes::class.java),
                Mockito.eq(LinkOption.NOFOLLOW_LINKS)
            )
            Mockito.doAnswer { invocation ->
                val path = invocation.getArgument<Path>(0)
                val entry = files[path.fileName.toString()] ?: throw NoSuchFileException(path.toString())
                MemoryChannel(entry.bytes)
            }.`when`(provider).newByteChannel(Mockito.any(Path::class.java), anySet())
        }

        fun path(name: String): Path = paths.getOrPut(name) {
            val path = Mockito.mock(Path::class.java)
            val fileName = Mockito.mock(Path::class.java)
            Mockito.`when`(path.fileSystem).thenReturn(fileSystem)
            Mockito.`when`(path.fileName).thenReturn(fileName)
            Mockito.`when`(path.toString()).thenReturn(name)
            Mockito.`when`(fileName.toString()).thenReturn(name)
            Mockito.doAnswer { invocation -> path(invocation.getArgument<String>(0)) }.`when`(path)
                .resolveSibling(Mockito.anyString())
            path
        }

        fun put(
            name: String,
            bytes: ByteArray,
            fileKey: Any? = Any(),
            regular: Boolean = true,
            symbolicLink: Boolean = false,
            unreadable: Boolean = false
        ) {
            files[name] = Entry(bytes.copyOf(), fileKey, regular, symbolicLink, unreadable)
        }

        fun append(name: String, bytes: ByteArray) {
            val entry = files.getValue(name)
            entry.bytes += bytes
        }

        fun remove(name: String) {
            files.remove(name)
        }

        fun rename(from: String, to: String) {
            files[to] = files.remove(from)!!
        }

        fun link(from: String, to: String) {
            files[to] = files.getValue(from)
        }

        override fun close() = Unit

        private data class Entry(
            var bytes: ByteArray,
            val fileKey: Any?,
            val regular: Boolean,
            val symbolicLink: Boolean,
            val unreadable: Boolean
        )
    }

    private class MemoryChannel(bytes: ByteArray) : SeekableByteChannel {
        private val channel = SeekableInMemoryByteChannel(bytes)

        override fun read(dst: ByteBuffer): Int = channel.read(dst)
        override fun write(src: ByteBuffer): Int = channel.write(src)
        override fun position(): Long = channel.position()
        override fun position(newPosition: Long): MemoryChannel = apply { channel.position(newPosition) }
        override fun size(): Long = channel.size()
        override fun truncate(size: Long): MemoryChannel = apply { channel.truncate(size) }
        override fun isOpen(): Boolean = channel.isOpen
        override fun close() = channel.close()
    }
}
