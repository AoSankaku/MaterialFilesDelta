package me.zhanghai.android.files.provider.archive

import android.test.InstrumentationTestCase
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.provider.archive.archiver.ArchiveReader
import me.zhanghai.android.files.provider.archive.archiver.ReadArchive
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Verifies the Android JNI reader, including entries whose data spans several RAR volumes. */
class MultipartRarDeviceTest : InstrumentationTestCase() {
    private lateinit var fixture: File
    private lateinit var previousRootStrategy: RootStrategy
    private val archiveRoots = mutableListOf<Path>()

    override fun setUp() {
        super.setUp()
        fixture = File(instrumentation.targetContext.cacheDir, "multipart-rar-${UUID.randomUUID()}")
        assertTrue(fixture.mkdir())
        instrumentation.runOnMainSync {
            previousRootStrategy = Settings.ROOT_STRATEGY.valueCompat
            Settings.ROOT_STRATEGY.putValue(RootStrategy.NEVER)
        }
    }

    override fun tearDown() {
        try {
            archiveRoots.forEach { it.fileSystem.close() }
            fixture.deleteRecursively()
        } finally {
            instrumentation.runOnMainSync {
                Settings.ROOT_STRATEGY.putValue(previousRootStrategy)
            }
            super.tearDown()
        }
    }

    fun testRar4PaddedMixedCaseNamesAndReopenFromLaterPart() {
        copyRar4(listOf("example.PART001.RAR", "example.part002.rar", "example.Part003.Rar"))
        val selected = Paths.get(File(fixture, "example.part002.rar").absolutePath)
        val entries = readEntries(selected)
        val entry = entries.single { !it.isDirectory }
        assertEquals("LibarchiveAddingTest.html", entry.name)
        repeat(2) { attempt ->
            val data = if (attempt == 0) readData(selected, entry) else readDataWithOffset(selected, entry)
            assertEquals(20111, data.size)
            assertEquals(0x5E05A663L, crc(data))
        }
    }

    fun testLegacyRarVolumesFromR00() {
        copyRar4(listOf("legacy.rar", "legacy.r00", "legacy.r01"))
        val selected = Paths.get(File(fixture, "legacy.r00").absolutePath)
        val entry = readEntries(selected).single { !it.isDirectory }
        assertEquals(0x5E05A663L, crc(readData(selected, entry)))
    }

    fun testRar5CompressedMultipartListingAndBothEntries() {
        copyRar5()
        val selected = Paths.get(File(fixture, "compressed.part01.rar").absolutePath)
        val entries = readEntries(selected).filterNot { it.isDirectory }
        assertEquals(2, entries.size)
        val expectedCrc = mapOf("bsdcat_test" to 0x35277473L, "bsdtar_test" to 0xE59665F8L)
        for (entry in entries) {
            assertEquals(expectedCrc[entry.name.substringAfterLast('/')], crc(readData(selected, entry)))
        }
    }

    fun testMissingFinalVolumeDoesNotReturnSuccessfulTruncatedData() {
        copyRar4(listOf("incomplete.part1.rar", "incomplete.part2.rar"))
        val selected = Paths.get(File(fixture, "incomplete.part1.rar").absolutePath)
        assertIOException {
            val entry = readEntries(selected).single { !it.isDirectory }
            readData(selected, entry)
        }
    }

    fun testStreamOnlyVolumesExtractAndCloseOnSuccessAndFailure() {
        copyRar4(listOf("stream.part1.rar", "stream.part2.rar", "stream.part3.rar"))
        val provider = StreamOnlyVolumeFileSystem()
        val volumes = (1..3).map {
            provider.wrap(Paths.get(File(fixture, "stream.part$it.rar").absolutePath))
        }
        ReadArchive(volumes, emptyList()).use { archive ->
            val entry = archive.readEntry(Charsets.UTF_8)!!
            assertEquals("LibarchiveAddingTest.html", entry.name)
            assertEquals(0x5E05A663L, crc(archive.newDataInputStream().readBytes()))
            assertNull(archive.readEntry(Charsets.UTF_8))
        }
        assertEquals(0, provider.openStreams)
        assertEquals("Only the active volume stays open", 1, provider.maxOpenStreams)
        ReadArchive(volumes, emptyList()).use { archive ->
            assertNotNull(archive.readEntry(Charsets.UTF_8))
            assertNull("Skipping data still crosses every volume", archive.readEntry(Charsets.UTF_8))
        }
        assertEquals(0, provider.openStreams)
        assertIOException {
            ReadArchive(volumes.take(2), emptyList()).use { archive ->
                archive.readEntry(Charsets.UTF_8)
                archive.newDataInputStream().readBytes()
            }
        }
        assertEquals("Failure closes the active volume", 0, provider.openStreams)
    }

    fun testStreamOnlyRar5SkipsFirstEntryAndExtractsSecond() {
        copyRar5()
        val provider = StreamOnlyVolumeFileSystem()
        val localVolumes = (1..8).map {
            val suffix = it.toString().padStart(2, '0')
            Paths.get(File(fixture, "compressed.part$suffix.rar").absolutePath)
        }
        for (volumes in listOf(localVolumes, localVolumes.map(provider::wrap))) {
            ReadArchive(volumes, emptyList()).use { archive ->
                assertTrue(archive.readEntry(Charsets.UTF_8)!!.name.endsWith("bsdcat_test"))
                assertTrue(archive.readEntry(Charsets.UTF_8)!!.name.endsWith("bsdtar_test"))
                assertEquals(0xE59665F8L, crc(archive.newDataInputStream().readBytes()))
                assertNull(archive.readEntry(Charsets.UTF_8))
            }
            ReadArchive(volumes, emptyList()).use { archive ->
                assertTrue(archive.readEntry(Charsets.UTF_8)!!.name.endsWith("bsdcat_test"))
                assertEquals(0x35277473L, crc(archive.newDataInputStream().readBytes()))
                assertTrue(archive.readEntry(Charsets.UTF_8)!!.name.endsWith("bsdtar_test"))
                assertEquals(0xE59665F8L, crc(archive.newDataInputStream().readBytes()))
                assertNull(archive.readEntry(Charsets.UTF_8))
            }
        }
        assertEquals(0, provider.openStreams)
        assertEquals(1, provider.maxOpenStreams)
    }

    fun testSingleZipStillListsAndExtracts() {
        val file = File(fixture, "ordinary.zip")
        val expected = "single archive regression".toByteArray()
        ZipOutputStream(file.outputStream()).use {
            it.putNextEntry(ZipEntry("hello.txt"))
            it.write(expected)
            it.closeEntry()
        }
        val selected = Paths.get(file.absolutePath)
        val entry = readEntries(selected).single { !it.isDirectory }
        assertTrue(expected.contentEquals(readData(selected, entry)))
    }

    private fun readEntries(selected: Path): List<ReadArchive.Entry> {
        val root = selected.createArchiveRootPath()
        archiveRoots.add(root)
        return ArchiveReader.readEntries(selected, emptyList(), root).first.values.toList()
    }

    private fun readData(selected: Path, entry: ReadArchive.Entry): ByteArray =
        ArchiveReader.newInputStream(selected, emptyList(), entry)!!.use { it.readBytes() }

    private fun readDataWithOffset(selected: Path, entry: ReadArchive.Entry): ByteArray =
        ArchiveReader.newInputStream(selected, emptyList(), entry)!!.use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(1038)
            val firstByte = input.read()
            assertTrue(firstByte >= 0)
            output.write(firstByte)
            assertEquals(0, input.read(buffer, 7, 0))
            while (true) {
                buffer.fill(0x5A)
                val count = input.read(buffer, 7, 1024)
                assertTrue("Read preserves prefix", buffer.take(7).all { it == 0x5A.toByte() })
                assertTrue("Read preserves suffix", buffer.takeLast(7).all { it == 0x5A.toByte() })
                if (count == -1) break
                assertTrue(count in 1..1024)
                output.write(buffer, 7, count)
            }
            output.toByteArray()
        }

    private fun copyRar4(names: List<String>) {
        names.forEachIndexed { index, name ->
            copyAsset("test_rar_multivolume_single_file.part${index + 1}.rar", name)
        }
    }

    private fun copyRar5() {
        for (number in 1..8) {
            val suffix = number.toString().padStart(2, '0')
            copyAsset("test_read_format_rar5_multiarchive.part$suffix.rar", "compressed.part$suffix.rar")
        }
    }

    private fun copyAsset(asset: String, name: String) {
        instrumentation.context.assets.open("rar/$asset").use { input ->
            File(fixture, name).outputStream().use { output -> input.copyTo(output) }
        }
    }

    private fun crc(data: ByteArray): Long = CRC32().apply { update(data) }.value

    private fun assertIOException(block: () -> Unit) {
        try {
            block()
            fail("Expected an IOException for an incomplete archive")
        } catch (_: IOException) {
            // Expected; never accept a partial extraction as a successful one.
        }
    }
}
