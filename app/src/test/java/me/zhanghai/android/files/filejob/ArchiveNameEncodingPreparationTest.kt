/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import android.app.Application
import java.io.IOException
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchiveNameEncodingPreparationTest {
    @Before fun setUp() = TestFileSystemProvider.install()

    @Test fun repairOrExplicitSkipRetriesPreparationBeforeAnyDestinationWrite() {
        var scans = 0
        var choices = 0
        val result = prepareWithArchiveNameEncodingDecision(
            request = { choices++; assertEquals(1, scans); true }
        ) {
            scans++
            if (scans == 1) throw request()
            listOf("日本語/写真.jpg")
        }
        assertEquals(listOf("日本語/写真.jpg"), result)
        assertEquals(2, scans)
        assertEquals(1, choices)
    }

    @Test fun cancellationStopsBeforeCopying() {
        var scans = 0
        val result = prepareWithArchiveNameEncodingDecision(request = { false }) {
            scans++
            throw request()
            @Suppress("UNREACHABLE_CODE") listOf("must not copy")
        }
        assertNull(result)
        assertEquals(1, scans)
    }

    @Test fun unrelatedErrorsAreNotRetriedOrConvertedIntoNamePrompts() {
        val failure = IOException("disk failure")
        val actual = assertThrows(IOException::class.java) {
            prepareWithArchiveNameEncodingDecision(request = { error("Unexpected prompt") }) {
                throw failure
                @Suppress("UNREACHABLE_CODE") true
            }
        }
        assertSame(failure, actual)
    }

    private fun request() = ArchiveNameEncodingRequiredException(
        Paths.get("/tmp/images.zip").createArchiveRootPath(),
        ArchiveNameEncodingSuggestion("windows-31j", "�T���l.jpg", "写真.jpg")
    )
}
