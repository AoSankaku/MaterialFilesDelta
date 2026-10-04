/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncPlannerTest {
    @Test
    fun initialTwoWayRunMergesDisjointAndEqualEntriesButPausesDifferentFiles() {
        val left = mapOf("left.txt" to file("left"), "same.txt" to file("same"))
        val right = mapOf("right.txt" to file("right"), "same.txt" to file("same"))

        val plan = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, emptyMap())

        assertTrue(plan.conflicts.isEmpty())
        assertEquals(setOf("left.txt", "right.txt"), plan.operations.map { it.relativePath }.toSet())
        assertEquals(
            setOf(SyncSide.LEFT, SyncSide.RIGHT),
            plan.operations.map { it.sourceSide }.toSet()
        )

        val conflicting = SyncPlanner.plan(
            SyncMode.TWO_WAY,
            left + ("shared.txt" to file("left version")),
            right + ("shared.txt" to file("right version")),
            emptyMap()
        )
        assertEquals(listOf("shared.txt"), conflicting.conflicts)
    }

    @Test
    fun oneWayPreservesUntrackedDestinationExtrasAndPropagatesTrackedChanges() {
        val old = file("old")
        val changed = file("changed")
        val plan = SyncPlanner.plan(
            SyncMode.ONE_WAY,
            mapOf("tracked.txt" to changed),
            mapOf("tracked.txt" to old, "extra.txt" to file("extra")),
            mapOf("tracked.txt" to old)
        )

        assertEquals(1, plan.operations.size)
        assertEquals(SyncOperationKind.COPY, plan.operations.single().kind)
        assertEquals("tracked.txt", plan.operations.single().relativePath)
        assertEquals(SyncSide.LEFT, plan.operations.single().sourceSide)

        val deletion = SyncPlanner.plan(
            SyncMode.ONE_WAY, emptyMap(), mapOf("tracked.txt" to old), mapOf("tracked.txt" to old)
        )
        assertEquals(SyncOperationKind.DELETE, deletion.operations.single().kind)
        assertEquals(SyncSide.RIGHT, deletion.operations.single().side)

        val destinationEdited = SyncPlanner.plan(
            SyncMode.ONE_WAY,
            mapOf("tracked.txt" to old),
            mapOf("tracked.txt" to changed),
            mapOf("tracked.txt" to old)
        )
        assertEquals(listOf("tracked.txt"), destinationEdited.conflicts)
        assertTrue(destinationEdited.operations.isEmpty())
    }

    @Test
    fun twoWayPropagatesSingleSideChangesAndFlagsConcurrentOrDeleteEditChanges() {
        val old = file("old")
        val leftEdit = file("left edit")
        val rightEdit = file("right edit")
        val baseline = mapOf("item.txt" to old)

        val propagated = SyncPlanner.plan(
            SyncMode.TWO_WAY, mapOf("item.txt" to leftEdit), baseline, baseline
        )
        assertEquals(SyncSide.LEFT, propagated.operations.single().sourceSide)

        val concurrent = SyncPlanner.plan(
            SyncMode.TWO_WAY,
            mapOf("item.txt" to leftEdit),
            mapOf("item.txt" to rightEdit),
            baseline
        )
        assertEquals(listOf("item.txt"), concurrent.conflicts)

        val deleteEdit = SyncPlanner.plan(
            SyncMode.TWO_WAY,
            emptyMap(),
            mapOf("item.txt" to rightEdit),
            baseline
        )
        assertEquals(listOf("item.txt"), deleteEdit.conflicts)

        val bothDeleted = SyncPlanner.plan(SyncMode.TWO_WAY, emptyMap(), emptyMap(), baseline)
        assertTrue(bothDeleted.conflicts.isEmpty())
        assertTrue(bothDeleted.operations.isEmpty())
    }

    @Test
    fun directoryDeletionAndChangedDescendantsConflictWithoutParentDeleteChildCreatePlan() {
        val baseline = mapOf(
            "folder" to SyncEntry(directory = true),
            "folder/old.txt" to file("old")
        )
        val left = emptyMap<String, SyncEntry>()
        val right = mapOf(
            "folder" to SyncEntry(directory = true),
            "folder/old.txt" to file("old"),
            "folder/new.txt" to file("new")
        )

        val plan = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, baseline)

        assertTrue(plan.conflicts.contains("folder"))
        assertTrue(plan.conflicts.contains("folder/new.txt"))
        assertFalse(plan.operations.any {
            it.kind == SyncOperationKind.DELETE && it.relativePath == "folder" ||
                it.kind != SyncOperationKind.DELETE && it.relativePath.startsWith("folder/")
        })
    }

    @Test
    fun deletionReviewFingerprintCoversSnapshotsBaselineAndIdentity() {
        val baseline = (0 until 10).associate { "file-$it" to file("content-$it") }
        val plan = SyncPlanner.plan(SyncMode.ONE_WAY, emptyMap(), baseline, baseline, "roots")
        assertTrue(plan.requiresDeletionApproval)
        assertEquals(
            plan.fingerprint,
            SyncPlanner.plan(SyncMode.ONE_WAY, emptyMap(), baseline, baseline, "roots").fingerprint
        )

        val changedRight = baseline + ("file-0" to file("changed"))
        val changedPlan = SyncPlanner.plan(
            SyncMode.ONE_WAY, emptyMap(), changedRight, baseline, "roots"
        )
        assertNotEquals(plan.fingerprint, changedPlan.fingerprint)

        val otherIdentity = SyncPlanner.plan(
            SyncMode.ONE_WAY, emptyMap(), baseline, baseline, "different roots"
        )
        assertNotEquals(plan.fingerprint, otherIdentity.fingerprint)
    }

    @Test
    fun emptyDeletionPlansAndSuppressedDirectoryDeletesDoNotRequestApproval() {
        val oldFile = file("old")
        val bothDeleted = SyncPlanner.plan(
            SyncMode.TWO_WAY,
            emptyMap(),
            emptyMap(),
            mapOf("tracked.txt" to oldFile)
        )
        assertTrue(bothDeleted.operations.isEmpty())
        assertFalse(bothDeleted.requiresDeletionApproval)

        val directoryOnly = mapOf("folder" to SyncEntry(directory = true))
        val preservedExtra = SyncPlanner.plan(
            SyncMode.ONE_WAY,
            emptyMap(),
            directoryOnly + ("folder/extra.txt" to file("extra")),
            directoryOnly
        )
        assertTrue(preservedExtra.operations.isEmpty())
        assertFalse(preservedExtra.requiresDeletionApproval)
    }

    @Test
    fun unsafeRelativePathsAndFileAncestorsAreRejected() {
        listOf("/absolute", "../escape", "a/../escape", "a\\b", "a//b", "a/.").forEach { path ->
            assertThrows(IllegalArgumentException::class.java) {
                SyncPlanner.validateRelativePath(path)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            SyncPlanner.plan(
                SyncMode.ONE_WAY,
                mapOf("file" to file("x"), "file/child" to file("y")),
                emptyMap(), emptyMap()
            )
        }
    }

    private fun file(content: String): SyncEntry {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return SyncEntry(directory = false, size = bytes.size.toLong(), digest = digest)
    }
}
