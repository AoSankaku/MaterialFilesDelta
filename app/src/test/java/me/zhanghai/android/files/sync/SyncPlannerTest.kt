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
    fun unknownHistoryConflictsWhenSidesDifferAndNeverBecomesAnOperationProof() {
        val unknown = SyncEntry.UNKNOWN_HISTORY
        val left = mapOf("legacy.txt" to file("left"))
        val right = mapOf("legacy.txt" to file("right"))
        val baseline = mapOf("legacy.txt" to unknown)

        for (mode in SyncMode.entries) {
            val plan = SyncPlanner.plan(mode, left, right, baseline)
            assertEquals(listOf("legacy.txt"), plan.conflicts)
            assertTrue(plan.operations.isEmpty())

            val resolution = SyncResolution(plan.fingerprint, mapOf("legacy.txt" to SyncSide.LEFT))
            val resolved = SyncPlanner.resolve(mode, left, right, baseline, resolution)
            assertTrue(resolved.operations.isNotEmpty())
            assertTrue(resolved.operations.none { operation ->
                operation.expectedSource?.isUnknownHistory == true ||
                    operation.expectedTarget?.isUnknownHistory == true
            })
        }

        val same = mapOf("legacy.txt" to file("same"))
        val agreed = SyncPlanner.plan(SyncMode.TWO_WAY, same, same, baseline)
        assertTrue(agreed.conflicts.isEmpty())
        assertTrue(agreed.operations.isEmpty())
    }

    @Test
    fun unknownHistoryOnlyChangesFingerprintsWhenUnknownPathsExist() {
        val left = mapOf("same.txt" to file("same"))
        val baseline = mapOf("same.txt" to file("same"))
        val ordinary = SyncPlanner.plan(SyncMode.TWO_WAY, left, left, baseline, "roots")
        // Golden value from the existing v2 wire format, before unknown-history support.
        assertEquals("3d98bfa6bec4f18871cbfd637e65f9d7b226d7012f64d9d18e634deb1a906aac",
            ordinary.fingerprint)

        val uncertain = SyncPlanner.plan(SyncMode.TWO_WAY, left, left,
            mapOf("same.txt" to SyncEntry.UNKNOWN_HISTORY), "roots")
        assertNotEquals(ordinary.fingerprint, uncertain.fingerprint)
        val flaglessMarker = SyncPlanner.plan(SyncMode.TWO_WAY, left, left,
            mapOf("same.txt" to SyncEntry.UNKNOWN_HISTORY.copy(historyUncertain = false)), "roots")
        assertEquals(uncertain.fingerprint, flaglessMarker.fingerprint)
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

    @Test
    fun resolutionAppliesOppositePerFileChoicesAndRetainsUnrelatedOperations() {
        val old = file("old")
        val left = mapOf("a.txt" to file("left"), "b.txt" to file("left b"), "left-only.txt" to file("left only"))
        val right = mapOf("a.txt" to file("right"), "b.txt" to file("right b"), "right-only.txt" to file("right only"))
        val baseline = mapOf("a.txt" to old, "b.txt" to old)
        val normal = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, baseline, "roots")
        val resolution = SyncResolution(normal.fingerprint, mapOf(
            "a.txt" to SyncSide.LEFT, "b.txt" to SyncSide.RIGHT
        ))

        val plan = SyncPlanner.resolve(SyncMode.TWO_WAY, left, right, baseline, resolution, "roots")

        assertTrue(plan.conflicts.isEmpty())
        assertEquals(setOf("a.txt", "b.txt", "left-only.txt", "right-only.txt"),
            plan.operations.map { it.relativePath }.toSet())
        assertEquals(SyncSide.LEFT, plan.operations.single { it.relativePath == "a.txt" }.sourceSide)
        assertEquals(SyncSide.RIGHT, plan.operations.single { it.relativePath == "b.txt" }.sourceSide)
        assertTrue(plan.operations.any { it.relativePath == "left-only.txt" && it.sourceSide == SyncSide.LEFT })
        assertTrue(plan.operations.any { it.relativePath == "right-only.txt" && it.sourceSide == SyncSide.RIGHT })
    }

    @Test
    fun choosingDirectoryRootResolvesItsWholeDeletionVsEditSubtree() {
        val baseline = mapOf("folder" to SyncEntry(true), "folder/old.txt" to file("old"))
        val left = emptyMap<String, SyncEntry>()
        val right = mapOf("folder" to SyncEntry(true), "folder/old.txt" to file("edited"),
            "folder/new.txt" to file("new"))
        val normal = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, baseline)
        assertEquals("folder", SyncPlanner.conflictRoots(normal.conflicts).single())

        val plan = SyncPlanner.resolve(SyncMode.TWO_WAY, left, right, baseline,
            SyncResolution(normal.fingerprint, mapOf("folder" to SyncSide.RIGHT)))

        assertTrue(plan.operations.any { it.kind == SyncOperationKind.CREATE_DIRECTORY && it.relativePath == "folder" })
        assertTrue(plan.operations.any { it.kind == SyncOperationKind.COPY && it.relativePath == "folder/old.txt" })
        assertTrue(plan.operations.any { it.kind == SyncOperationKind.COPY && it.relativePath == "folder/new.txt" })
        assertFalse(plan.requiresDeletionApproval)
    }

    @Test
    fun resolvingConflictsPreservesUntrackedDestinationExtrasButMirrorDeletesThem() {
        val old = file("old")
        val left = mapOf("tracked.txt" to old)
        val right = mapOf("tracked.txt" to file("edited"), "extra.txt" to file("extra"))
        val baseline = mapOf("tracked.txt" to old)
        val normal = SyncPlanner.plan(SyncMode.ONE_WAY, left, right, baseline)
        val keepExtra = SyncPlanner.resolve(SyncMode.ONE_WAY, left, right, baseline,
            SyncResolution(normal.fingerprint, mapOf("tracked.txt" to SyncSide.LEFT)))
        assertFalse(keepExtra.operations.any { it.kind == SyncOperationKind.DELETE && it.relativePath == "extra.txt" })

        val conflictLeft = mapOf("conflict.txt" to file("left"), "left-extra.txt" to file("left extra"))
        val conflictRight = mapOf("conflict.txt" to file("right"), "right-extra.txt" to file("right extra"))
        val mirrorNormal = SyncPlanner.plan(SyncMode.TWO_WAY, conflictLeft, conflictRight, emptyMap())
        val mirrorLeft = SyncPlanner.resolve(SyncMode.TWO_WAY, conflictLeft, conflictRight, emptyMap(),
            SyncResolution(mirrorNormal.fingerprint, mirrorSide = SyncSide.LEFT))

        assertTrue(mirrorLeft.operations.any {
            it.kind == SyncOperationKind.DELETE && it.side == SyncSide.RIGHT && it.relativePath == "right-extra.txt"
        })
        assertTrue(mirrorLeft.operations.any {
            it.kind == SyncOperationKind.COPY && it.side == SyncSide.RIGHT && it.relativePath == "left-extra.txt"
        })
        assertTrue(mirrorLeft.requiresDeletionApproval)
    }

    @Test
    fun fileDirectoryReplacementsDeleteBeforeCreatingAndCarrySourceGuard() {
        val fileAtRoot = mapOf("item" to file("content"))
        val directoryAtRoot = mapOf("item" to SyncEntry(true), "item/child.txt" to file("child"))
        val leftFile = SyncPlanner.plan(SyncMode.TWO_WAY, fileAtRoot, directoryAtRoot, emptyMap())
        val fileChoice = SyncPlanner.resolve(SyncMode.TWO_WAY, fileAtRoot, directoryAtRoot, emptyMap(),
            SyncResolution(leftFile.fingerprint, mapOf("item" to SyncSide.LEFT)))
        val guardedFileDelete = fileChoice.operations.single {
            it.kind == SyncOperationKind.DELETE && it.relativePath == "item"
        }
        assertEquals("item", guardedFileDelete.replacementSourcePath)
        assertEquals(file("content"), guardedFileDelete.expectedSource)
        assertTrue(fileChoice.operations.indexOf(guardedFileDelete) < fileChoice.operations.indexOfFirst {
            it.kind == SyncOperationKind.COPY && it.relativePath == "item"
        })

        val rightFile = SyncPlanner.plan(SyncMode.TWO_WAY, directoryAtRoot, fileAtRoot, emptyMap())
        val directoryChoice = SyncPlanner.resolve(SyncMode.TWO_WAY, directoryAtRoot, fileAtRoot, emptyMap(),
            SyncResolution(rightFile.fingerprint, mapOf("item" to SyncSide.LEFT)))
        val deleteIndexes = fileChoice.operations.withIndex().filter { it.value.kind == SyncOperationKind.DELETE }
        assertTrue(deleteIndexes.any { it.value.relativePath == "item/child.txt" })
        assertTrue(deleteIndexes.first { it.value.relativePath == "item/child.txt" }.index <
            deleteIndexes.first { it.value.relativePath == "item" }.index)
        assertTrue(directoryChoice.operations.indexOfFirst { it.kind == SyncOperationKind.DELETE } <
            directoryChoice.operations.indexOfFirst { it.kind == SyncOperationKind.CREATE_DIRECTORY })
    }

    @Test
    fun resolutionRejectsStaleAndIncompleteOrUnsafeChoices() {
        val left = mapOf("a.txt" to file("left"), "b.txt" to file("left b"))
        val right = mapOf("a.txt" to file("right"), "b.txt" to file("right b"))
        val normal = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, emptyMap())
        fun resolve(choices: Map<String, SyncSide>, fingerprint: String = normal.fingerprint) =
            SyncPlanner.resolve(SyncMode.TWO_WAY, left, right, emptyMap(), SyncResolution(fingerprint, choices))

        assertThrows(IllegalArgumentException::class.java) {
            resolve(mapOf("a.txt" to SyncSide.LEFT))
        }
        assertThrows(IllegalArgumentException::class.java) {
            resolve(mapOf("a.txt" to SyncSide.LEFT, "b.txt" to SyncSide.RIGHT, "../escape" to SyncSide.LEFT))
        }
        assertThrows(IllegalArgumentException::class.java) {
            resolve(mapOf("a.txt" to SyncSide.LEFT, "b.txt" to SyncSide.RIGHT), "stale")
        }
    }

    private fun file(content: String): SyncEntry {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        return SyncEntry(directory = false, size = bytes.size.toLong(), digest = digest)
    }
}
