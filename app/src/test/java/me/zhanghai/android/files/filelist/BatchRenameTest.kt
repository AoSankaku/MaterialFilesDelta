/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class BatchRenameTest {
    private fun names(vararg names: String) = names.map { BatchRenameItem(it) }

    @Test
    fun shortTokensUseOriginalNamesAndOneBasedPaddedCounters() {
        val options = BatchRenameOptions(mode = BatchRenameMode.TEMPLATE,
            replacement = "[name]_[n]")
        assertEquals(listOf("photo_001.jpg", "notes_002.txt"),
            previewBatchRename(names("photo.jpg", "notes.txt"), options).map { it.name })
        assertEquals("photo.jpg_001", previewBatchRename(names("photo.jpg"),
            options.copy(keepExtension = false)).single().name)
    }

    @Test
    fun shortTokensSupportDatesTimesEscapingAndLiteralFileNameText() {
        val previousZone = TimeZone.getDefault()
        val previousLocale = Locale.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Locale.setDefault(Locale.US)
            val calendar = Calendar.getInstance().apply {
                clear()
                set(2024, Calendar.FEBRUARY, 3, 14, 5, 6)
            }
            val options = BatchRenameOptions(mode = BatchRenameMode.TEMPLATE,
                replacement = "[date]_[time]_[name]_[[n]]_[unknown]")
            assertEquals("2024-02-03_14-05-06_[n]_[n]_[unknown].txt",
                previewBatchRename(listOf(BatchRenameItem("[n].txt",
                    dateMillis = calendar.timeInMillis)), options).single().name)
        } finally {
            TimeZone.setDefault(previousZone)
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun shortCounterWorksInReplacementModeWithoutConsumingUnmatchedItems() {
        assertEquals(listOf("other.txt", "001001.txt", "002.txt"),
            previewBatchRename(names("other.txt", "aa.txt", "a.txt"),
                BatchRenameOptions(search = "a", replacement = "[n]")).map { it.name })
    }

    @Test
    fun literalReplacementPreservesExtensionsAndHonorsCaseAndOccurrenceOptions() {
        val items = names("Cat_cat.tar.gz", "cat.txt", "other.txt")
        val options = BatchRenameOptions(search = "cat", replacement = "dog", matchCase = false,
            matchAll = false)
        assertEquals(listOf("dog_cat.tar.gz", "dog.txt", "other.txt"),
            previewBatchRename(items, options).map { it.name })
        assertEquals("dog_dog.tar.gz", previewBatchRename(items.take(1),
            options.copy(matchAll = true)).single().name)
    }

    @Test
    fun regexGroupsAndVariablesAreExpandedWithoutReinterpretingFileNameText() {
        val options = BatchRenameOptions(search = "^(.*)-(\\d+)$",
            replacement = "\$2_\$1_\${start=10;padding=4;increment=2}", useRegex = true)
        assertEquals(listOf("12_photo_0010.jpg", "34_\$YYYY_0012.jpg"),
            previewBatchRename(names("photo-12.jpg", "\$YYYY-34.jpg"), options).map { it.name })
    }

    @Test
    fun countersFollowInputOrderAndReorderingChangesTheirAssignment() {
        val options = BatchRenameOptions(mode = BatchRenameMode.TEMPLATE,
            replacement = "Image_\${start=1;padding=3}")
        val files = names("z.png", "a.jpg", "b.txt")
        assertEquals(listOf("Image_001.png", "Image_002.jpg", "Image_003.txt"),
            previewBatchRename(files, options).map { it.name })
        assertEquals(listOf("Image_001.txt", "Image_002.png", "Image_003.jpg"),
            previewBatchRename(listOf(files[2], files[0], files[1]), options).map { it.name })
    }

    @Test
    fun onlyMatchingItemsConsumeCountersAndAllMatchesOfAFileUseSameCounter() {
        val options = BatchRenameOptions(search = "a", replacement = "\${}")
        assertEquals(listOf("other.txt", "00.txt", "1.txt"),
            previewBatchRename(names("other.txt", "aa.txt", "a.txt"), options).map { it.name })
    }

    @Test
    fun multipleCountersNegativeIncrementAndLiteralDollarAreSupported() {
        val options = BatchRenameOptions(mode = BatchRenameMode.TEMPLATE,
            replacement = "\${start=3;increment=-2;padding=3}_\${}_\$\$YYYY")
        assertEquals(listOf("003_0_\$YYYY.txt", "001_1_\$YYYY.txt", "-001_2_\$YYYY.txt"),
            previewBatchRename(names("a.txt", "b.txt", "c.txt"), options).map { it.name })
    }

    @Test
    fun dateVariablesUseFileTimestampAndDistinguishMonthsAndMinutes() {
        val previousZone = TimeZone.getDefault()
        val previousLocale = Locale.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Locale.setDefault(Locale.US)
            val calendar = Calendar.getInstance().apply {
                clear()
                set(2024, Calendar.FEBRUARY, 3, 14, 5, 6)
                set(Calendar.MILLISECOND, 789)
            }
            val options = BatchRenameOptions(mode = BatchRenameMode.TEMPLATE,
                replacement = "\$YYYY-\$YY-\$Y_\$MMMM-\$MMM-\$MM-\$M_\$DDDD-\$DDD-\$DD-\$D_" +
                    "\$hh-\$h_\$mm-\$m_\$ss-\$s_\$fff-\$ff-\$f")
            assertEquals("2024-24-4_February-Feb-02-2_Saturday-Sat-03-3_14-14_05-5_06-6_789-78-7.txt",
                previewBatchRename(listOf(BatchRenameItem("file.txt", dateMillis = calendar.timeInMillis)),
                    options).single().name)
        } finally {
            TimeZone.setDefault(previousZone)
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun dotFilesDirectoriesAndFullNameModeHavePredictableExtensions() {
        val options = BatchRenameOptions(mode = BatchRenameMode.TEMPLATE, replacement = "new_\${}")
        assertEquals(listOf("new_0", "new_1", "new_2.tar.gz"),
            previewBatchRename(listOf(BatchRenameItem(".nomedia"),
                BatchRenameItem("dir.txt", true), BatchRenameItem("a.tar.gz")), options).map { it.name })
        assertEquals("new_0", previewBatchRename(names("a.txt"),
            options.copy(keepExtension = false)).single().name)
    }

    @Test
    fun invalidInputsAreReportedBeforeExecution() {
        assertEquals(BatchRenameError.INVALID_REGEX, assertThrows(BatchRenameException::class.java) {
            previewBatchRename(names("a"), BatchRenameOptions(search = "[", useRegex = true))
        }.error)
        for (pattern in listOf("\${padding=999}", "\${start=no}", "\${unknown=1}", "\${start=1", "\${increment=0}")) {
            assertEquals(BatchRenameError.INVALID_COUNTER, assertThrows(BatchRenameException::class.java) {
                previewBatchRename(names("a"), BatchRenameOptions(mode = BatchRenameMode.TEMPLATE,
                    replacement = pattern))
            }.error)
        }
        assertEquals(BatchRenameError.INVALID_REPLACEMENT, assertThrows(BatchRenameException::class.java) {
            previewBatchRename(names("a"), BatchRenameOptions(search = "(a)", replacement = "\$2", useRegex = true))
        }.error)
    }

    @Test
    fun invalidAndDuplicateNamesAndExternalCollisionsAreMarked() {
        for (name in listOf("", ".", "..", "a/b", "a\u0000b")) {
            assertEquals(BatchRenameError.INVALID_NAME, previewBatchRename(names("a"),
                BatchRenameOptions(mode = BatchRenameMode.TEMPLATE, replacement = name)).single().error)
        }
        val duplicate = previewBatchRename(names("a.txt", "b.txt"),
            BatchRenameOptions(mode = BatchRenameMode.TEMPLATE, replacement = "same"))
        assertEquals(listOf(BatchRenameError.DUPLICATE_NAME, BatchRenameError.DUPLICATE_NAME),
            duplicate.map { it.error })
        assertEquals(BatchRenameError.NAME_EXISTS, previewBatchRename(names("a.txt"),
            BatchRenameOptions(search = "a", replacement = "b"), setOf("a.txt", "b.txt")).single().error)
        assertNull(previewBatchRename(names("a.txt", "b.txt"),
            BatchRenameOptions(search = "a", replacement = "c"), setOf("a.txt", "b.txt"))[0].error)
    }
}
