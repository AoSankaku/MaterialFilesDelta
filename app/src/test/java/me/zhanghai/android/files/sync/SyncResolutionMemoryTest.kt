/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import org.junit.Assert.*
import org.junit.Test

class SyncResolutionMemoryTest {
    @Test fun draftUsesCurrentComparisonButDoesNotBindUnrelatedFiles() {
        val comparison = comparison()
        val memory = capture(comparison)
        val fresh = comparison.copy(originalPlanFingerprint = "new-global-plan",
            left = comparison.left + ("elsewhere.txt" to file('e')),
            right = comparison.right + ("elsewhere.txt" to file('e')))

        assertEquals(mapOf("album/song.mp3" to SyncSide.LEFT),
            SyncResolutionMemory.restore(SyncMode.TWO_WAY, fresh, memory))
        assertTrue(SyncResolutionMemory.restore(SyncMode.ONE_WAY, fresh, memory).isEmpty())
        assertTrue(SyncResolutionMemory.restore(SyncMode.TWO_WAY,
            fresh.copy(identity = "different-roots"), memory).isEmpty())
    }

    @Test fun ancestorEvidenceIncludesUnknownHistoryAndMissingEntries() {
        val comparison = comparison()
        val memory = capture(comparison)
        val changedAncestors = listOf(
            comparison.copy(left = comparison.left - "album"),
            comparison.copy(right = comparison.right + ("album" to file('f'))),
            comparison.copy(baseline = mapOf("album" to SyncEntry.UNKNOWN_HISTORY))
        )
        for (changed in changedAncestors) {
            assertTrue("Ancestor changes must invalidate the saved draft",
                SyncResolutionMemory.restore(SyncMode.TWO_WAY, changed, memory).isEmpty())
        }
    }

    @Test fun deletedSideMustRemainAbsentToRestoreItsChoice() {
        val comparison = comparison().let {
            it.copy(right = it.right - "album/song.mp3",
                baseline = mapOf("album/song.mp3" to file('b')))
        }
        val resolution = SyncResolution(comparison.originalPlanFingerprint,
            mapOf("album/song.mp3" to SyncSide.RIGHT))
        val memory = SyncResolutionMemory.capture(SyncMode.TWO_WAY, comparison, resolution)
        assertEquals(mapOf("album/song.mp3" to SyncSide.RIGHT),
            SyncResolutionMemory.restore(SyncMode.TWO_WAY, comparison, memory))
        assertTrue(SyncResolutionMemory.restore(SyncMode.TWO_WAY,
            comparison.copy(right = comparison.right + ("album/song.mp3" to file('c'))), memory).isEmpty())
    }

    private fun capture(comparison: SyncComparison) = SyncResolutionMemory.capture(
        SyncMode.TWO_WAY, comparison,
        SyncResolution(comparison.originalPlanFingerprint, mapOf("album/song.mp3" to SyncSide.LEFT)))

    private fun comparison() = SyncComparison(
        mapOf("album" to SyncEntry(true), "album/song.mp3" to file('a')),
        mapOf("album" to SyncEntry(true), "album/song.mp3" to file('b')),
        emptyMap(), "original-plan", "left\u0000right", listOf("album/song.mp3"))

    private fun file(digest: Char) = SyncEntry(false, 4, digest.toString().repeat(64))
}
