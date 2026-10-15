package me.zhanghai.android.files.provider.archive.archiver

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertThrows
import org.junit.Test

class ArchiveReaderSecurityTest {
    @Test fun rejectsDeclaredExpansionBeyondEntryLimit() {
        val budget = ArchiveMetadataBudget()
        assertThrows(IOException::class.java) {
            budget.accept("payload.bin", ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE + 1)
        }
    }

    @Test fun rejectsDeclaredAggregateExpansion() {
        val budget = ArchiveMetadataBudget()
        repeat(8) { budget.accept("$it.bin", ArchiveLimits.MAX_ENTRY_EXPANDED_SIZE) }
        assertThrows(IOException::class.java) { budget.accept("last.bin", 1) }
    }

    @Test fun rejectsDeepEntryPath() {
        val name = (1..ArchiveLimits.MAX_PATH_DEPTH).joinToString("/") { "d" } + "/file"
        assertThrows(IOException::class.java) { ArchiveMetadataBudget().accept(name, 0) }
    }

    @Test fun rejectsActualZipExpansionEvenWhenMetadataUnderstatesIt() {
        val compressed = ByteArrayOutputStream().also { bytes ->
            ZipOutputStream(bytes).use { output ->
                output.putNextEntry(ZipEntry("payload.bin"))
                output.write(ByteArray(1024 * 1024) { 'x'.code.toByte() })
                output.closeEntry()
            }
        }.toByteArray()
        val input = ZipInputStream(ByteArrayInputStream(compressed))
        input.nextEntry
        assertThrows(IOException::class.java) {
            ExpandedSizeLimitedInputStream(input, 64 * 1024).use { it.readBytes() }
        }
    }

    @Test fun limitsTotalExpansionAcrossStreams() {
        val budget = ArchiveExpansionBudget(128)
        ExpandedSizeLimitedInputStream(ByteArrayInputStream(ByteArray(96)), 128, budget)
            .use { it.readBytes() }
        assertThrows(IOException::class.java) {
            ExpandedSizeLimitedInputStream(ByteArrayInputStream(ByteArray(64)), 128, budget)
                .use { it.readBytes() }
        }
    }
}
