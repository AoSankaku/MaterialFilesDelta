/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import me.zhanghai.android.files.R
import org.junit.Assert.*
import org.junit.Test

class SyncResolutionSelectionTest {
    @Test fun noImplicitWinnerAndFolderChoiceDoesNotAffectSimilarlyNamedFolder() {
        val comparison = comparison(listOf("photos/a", "photos/nested/b", "photos-other/c"))
        val selection = SyncResolutionSelection(comparison)
        assertNull(selection.resolution())
        selection.chooseFolder("photos", SyncSide.LEFT)
        assertEquals(mapOf("photos/a" to SyncSide.LEFT, "photos/nested/b" to SyncSide.LEFT), selection.choices)
        assertNull(selection.resolution())
        selection.choose("photos-other/c", SyncSide.RIGHT)
        assertEquals(SyncSide.RIGHT, selection.resolution()!!.choices["photos-other/c"])
        selection.choose("photos/nested/b", SyncSide.RIGHT)
        assertEquals(SyncSide.RIGHT, selection.resolution()!!.choices["photos/nested/b"])
    }

    @Test fun mirrorIncludesNoStalePerFileChoicesAndSwitchingBackKeepsDraft() {
        val selection = SyncResolutionSelection(comparison(listOf("file")))
        selection.choose("file", SyncSide.RIGHT)
        selection.setMirror(SyncSide.LEFT)
        assertEquals(SyncSide.LEFT, selection.resolution()!!.mirrorSide)
        assertTrue(selection.resolution()!!.choices.isEmpty())
        selection.setMirror(null)
        assertEquals(mapOf("file" to SyncSide.RIGHT), selection.resolution()!!.choices)
    }

    @Test fun selectionsAreNotReusedForAnotherComparison() {
        val selection = SyncResolutionSelection(comparison(listOf("file")),
            SyncResolution("old-comparison", mapOf("file" to SyncSide.LEFT), SyncSide.LEFT))
        assertTrue(selection.choices.isEmpty())
        assertNull(selection.mirrorSide)
        assertNull(selection.resolution())
    }

    @Test fun nestedConflictIsChosenAsPartOfItsConflictingDirectory() {
        val selection = SyncResolutionSelection(comparison(listOf("folder", "folder/new", "other")))
        assertEquals(listOf("folder", "other"), selection.roots)
        assertThrows(IllegalArgumentException::class.java) { selection.choose("folder/new", SyncSide.RIGHT) }
        selection.chooseFolder("", SyncSide.LEFT)
        assertEquals(setOf("folder", "other"), selection.resolution()!!.choices.keys)
    }

    @Test fun comparisonIncludesExtrasAndFolderCountsAndChangesIncludeDescendants() {
        val directory = SyncEntry(true)
        val old = SyncEntry(false, 10, "old")
        val changed = SyncEntry(false, 10, "new")
        val left = mapOf("folder" to directory, "folder/a" to changed, "folder/nested/b" to old)
        val right = mapOf("folder" to directory, "folder/a" to old, "folder-extra/c" to old)
        val presentation = SyncComparisonPresentation(SyncComparison(left, right,
            mapOf("folder" to directory, "folder/a" to old), "fingerprint", "roots", listOf("folder/a")))
        assertEquals(listOf("folder-extra/c", "folder/a", "folder/nested/b"), presentation.differingPaths)
        assertEquals(listOf("folder/a", "folder/nested/b"), presentation.differencesUnder("folder"))
        assertEquals(2, presentation.folderSize("folder", SyncSide.LEFT).files)
        assertEquals(20L, presentation.folderSize("folder", SyncSide.LEFT).bytes)
        assertTrue(presentation.hasChangedChildren("folder", SyncSide.LEFT))
        assertFalse(presentation.hasChangedChildren("folder", SyncSide.RIGHT))
        assertEquals(R.string.sync_resolution_same_size_differs, SyncComparisonAdapter.differenceLabel(changed, old))
        assertEquals(R.string.sync_resolution_changed, SyncComparisonAdapter.changeLabel(changed, old))
        assertEquals(R.string.sync_resolution_deleted, SyncComparisonAdapter.changeLabel(null, old))
        assertEquals(R.string.sync_history_needs_review,
            SyncComparisonAdapter.changeLabel(changed, SyncEntry.UNKNOWN_HISTORY))
    }

    private fun comparison(conflicts: List<String>) = SyncComparison(emptyMap(), emptyMap(), emptyMap(),
        "fingerprint", "roots", conflicts)
}
