/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.net.Uri
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.document.DocumentFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.Protocol
import org.mockito.Mockito
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Assume.assumeNoException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRunnerTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun scanProgressCallbackFailuresAreReportedAsCallbackErrors() {
        val fixture = roots()
        try {
            val callbacks = object : Callbacks() {
                override fun onScanProgress(progress: SyncScanProgress) {
                    throw IllegalStateException("progress observer failed")
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks)

            assertEquals(SyncStatus.ERROR, result.status)
            assertEquals("callback_error", result.detail)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun recoveryJournalFailureStopsCopyBeforeAnyPutOrMoveEvenWhenLogsAreDisabled() {
        val fixture = roots()
        try {
            fixture.left.resolve("photo.txt").writeText("new content")
            fixture.right.resolve("photo.txt").writeText("old content")
            val callbacks = object : Callbacks() {
                override val loggingEnabled: Boolean get() = false
                override fun onRecoveryJournal(journal: SyncRecoveryJournal) {
                    assertEquals(SyncRecoveryPhase.PREPARED, journal.phase)
                    assertTrue(fixture.requests.none { it.method == "PUT" || it.method == "MOVE" })
                    throw IOException("durable journal unavailable")
                }
            }

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, callbacks
            )

            assertEquals(SyncStatus.ERROR, result.status)
            assertEquals("callback_error", result.detail)
            assertEquals("old content", fixture.right.resolve("photo.txt").readText())
            assertTrue(fixture.requests.none { it.method == "PUT" || it.method == "MOVE" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun initialTwoWayMergeThenTrackedEditsAndDeletesConverge() {
        val fixture = roots()
        try {
            fixture.left.resolve("left.txt").writeText("left")
            fixture.left.resolve("shared.txt").writeText("same")
            fixture.right.resolve("right.txt").writeText("right")
            fixture.right.resolve("shared.txt").writeText("same")

            val first = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY, emptyMap(), null, Callbacks()
            )

            assertEquals(SyncStatus.COMPLETE, first.status)
            assertEquals("right", fixture.left.resolve("right.txt").readText())
            assertEquals("left", fixture.right.resolve("left.txt").readText())
            assertEquals(setOf("left.txt", "right.txt", "shared.txt"), first.baseline.keys)

            fixture.left.resolve("left.txt").writeText("edited on left")
            fixture.refresh(fixture.leftPath.resolve("left.txt"))
            fixture.delete(fixture.rightPath.resolve("right.txt"))
            val second = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY, first.baseline, null, Callbacks()
            )

            assertEquals(SyncStatus.COMPLETE, second.status)
            assertEquals("edited on left", fixture.right.resolve("left.txt").readText())
            assertFalse(fixture.left.resolve("right.txt").exists())
            assertFalse(fixture.right.resolve("right.txt").exists())
            assertEquals(setOf("left.txt", "shared.txt"), second.baseline.keys)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun oneWayPreservesDestinationExtrasAndConflictsNeverMutate() {
        val fixture = roots()
        try {
            fixture.left.resolve("source.txt").writeText("source")
            fixture.right.resolve("extra.txt").writeText("extra")
            val first = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )
            assertEquals(SyncStatus.COMPLETE, first.status)
            assertEquals("extra", fixture.right.resolve("extra.txt").readText())

            fixture.left.resolve("source.txt").writeText("left edit")
            fixture.right.resolve("source.txt").writeText("right edit")
            fixture.refresh(fixture.leftPath.resolve("source.txt"))
            fixture.refresh(fixture.rightPath.resolve("source.txt"))
            val conflict = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY, first.baseline, null, Callbacks()
            )
            assertEquals(SyncStatus.CONFLICT, conflict.status)
            assertTrue(conflict.plan.conflicts.contains("source.txt"))
            assertEquals("left edit", fixture.left.resolve("source.txt").readText())
            assertEquals("right edit", fixture.right.resolve("source.txt").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun previewBuildsInitialAndOverwritePlanWithoutMutatingEitherFolderOrBaseline() {
        val fixture = roots()
        try {
            fixture.left.resolve("new-folder").mkdir()
            fixture.left.resolve("new-folder/new.txt").writeText("new content")
            fixture.left.resolve("update.txt").writeText("updated content")
            fixture.right.resolve("update.txt").writeText("old content")
            fixture.right.resolve("destination-only.txt").writeText("keep this")
            fixture.right.resolve("previously-synced.txt").writeText("would delete")
            val baseline = mapOf(
                "update.txt" to entry("old content"),
                "previously-synced.txt" to entry("would delete")
            )
            val callbacks = Callbacks()

            val preview = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline, null, callbacks,
                previewOnly = true
            )

            assertEquals(SyncStatus.COMPLETE, preview.status)
            assertEquals("preview", preview.detail)
            assertTrue(preview.plan.operations.any {
                it.kind == SyncOperationKind.CREATE_DIRECTORY && it.relativePath == "new-folder"
            })
            assertTrue(preview.plan.operations.any {
                it.kind == SyncOperationKind.COPY && it.relativePath == "new-folder/new.txt" &&
                    it.expectedTarget == null
            })
            assertTrue(preview.plan.operations.any {
                it.kind == SyncOperationKind.COPY && it.relativePath == "update.txt" &&
                    it.expectedTarget != null
            })
            assertTrue(preview.plan.operations.any {
                it.kind == SyncOperationKind.DELETE && it.relativePath == "previously-synced.txt"
            })
            assertEquals("old content", fixture.right.resolve("update.txt").readText())
            assertEquals("keep this", fixture.right.resolve("destination-only.txt").readText())
            assertEquals("would delete", fixture.right.resolve("previously-synced.txt").readText())
            assertFalse(fixture.right.resolve("new-folder").exists())
            assertTrue(callbacks.checkpoints.isEmpty())
            assertTrue(fixture.requests.none { it.method in setOf("PUT", "MOVE", "DELETE", "MKCOL") })
            assertEquals(entry("old content"), baseline["update.txt"])
            assertEquals(entry("would delete"), baseline["previously-synced.txt"])
        } finally {
            fixture.close()
        }
    }

    @Test
    fun conflictComparisonCanBeResolvedWithFreshRunnerPlan() {
        val fixture = roots()
        try {
            fixture.left.resolve("shared.txt").writeText("left")
            fixture.right.resolve("shared.txt").writeText("right")
            val baseline = mapOf("shared.txt" to entry("old"))
            val conflict = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, null, Callbacks())
            val comparison = conflict.comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("shared.txt" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, preview.fingerprint, Callbacks(), resolution = resolution)

            assertEquals(SyncStatus.COMPLETE, result.status)
            assertEquals("left", fixture.right.resolve("shared.txt").readText())
            assertEquals(entry("left"), result.baseline.getValue("shared.txt"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun wholeFolderMirrorUsesTheChosenSideIncludingExtrasAndTypeReplacements() {
        val fixture = roots()
        try {
            fixture.left.resolve("shared.txt").writeText("left edit")
            fixture.right.resolve("shared.txt").writeText("right edit")
            fixture.left.resolve("left-only.txt").writeText("discarded by mirror")
            fixture.right.resolve("right-only/nested.txt").apply { parentFile!!.mkdirs(); writeText("kept") }
            fixture.left.resolve("item/old.txt").apply { parentFile!!.mkdirs(); writeText("old child") }
            fixture.right.resolve("item").writeText("chosen file")
            val comparison = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), null, Callbacks()).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint, mirrorSide = SyncSide.RIGHT)
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, Callbacks(), resolution = resolution)

            assertEquals(SyncStatus.COMPLETE, result.status)
            assertEquals("right edit", fixture.left.resolve("shared.txt").readText())
            assertFalse(fixture.left.resolve("left-only.txt").exists())
            assertEquals("kept", fixture.left.resolve("right-only/nested.txt").readText())
            assertTrue(fixture.left.resolve("item").isFile)
            assertEquals("chosen file", fixture.left.resolve("item").readText())
            assertEquals(comparison.right, result.baseline)
            assertEquals(comparison.right,
                SyncScanner.scan(fixture.rightPath, Callbacks(), SyncSide.RIGHT))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun staleResolutionIgnoresWarmDigestCacheAndDoesNotApplyOldChoice() {
        val fixture = roots()
        try {
            val left = fixture.left.resolve("shared.txt")
            val right = fixture.right.resolve("shared.txt")
            left.writeText("left")
            right.writeText("right")
            assertTrue(left.setLastModified(1_700_000_000_000L))
            assertTrue(right.setLastModified(1_700_000_000_000L))
            val baseline = mapOf("shared.txt" to entry("old!"))
            val warmed = Callbacks()
            SyncScanner.scan(fixture.leftPath, warmed, SyncSide.LEFT, SyncDigestCache(fixture.leftPath, null))
            SyncScanner.scan(fixture.rightPath, warmed, SyncSide.RIGHT, SyncDigestCache(fixture.rightPath, null))
            val comparison = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, null, Callbacks(), warmed.cacheStates.toMap()).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("shared.txt" to SyncSide.LEFT))

            left.writeText("edit")
            assertTrue(left.setLastModified(1_700_000_000_000L))
            fixture.refresh(fixture.leftPath.resolve("shared.txt"))
            val callbacks = Callbacks()
            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, "approved-old-plan", callbacks, warmed.cacheStates.toMap(), resolution)

            assertEquals(SyncStatus.CONFLICT, result.status)
            assertEquals("resolution_stale", result.detail)
            assertNotEquals(comparison.originalPlanFingerprint, result.comparison?.originalPlanFingerprint)
            assertEquals("edit", left.readText())
            assertEquals("right", right.readText())
            // Keep the freshly verified digest for a later ordinary run, while the changed
            // contents above must still reject this approval despite matching old metadata.
            assertEquals(entry("edit").digest,
                callbacks.cacheStates.getValue(SyncSide.LEFT).files.getValue("shared.txt").digest)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun directoryReplacementRejectsUnexpectedSourceChildAfterTargetCapture() {
        val fixture = roots()
        try {
            fixture.left.resolve("item/expected.txt").apply { parentFile!!.mkdirs(); writeText("expected") }
            fixture.right.resolve("item").writeText("old file")
            val comparison = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), null, Callbacks()).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("item" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)
            var injected = false
            fixture.onRequest = { request ->
                if (!injected && request.method == "MOVE" && request.path == "/right/item") {
                    fixture.left.resolve("item/unexpected.txt").writeText("outside change")
                    injected = true
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, Callbacks(), resolution = resolution)

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertTrue(injected)
            assertEquals("old file", fixture.right.resolve("item").readText())
            assertEquals("outside change", fixture.left.resolve("item/unexpected.txt").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun explicitResolutionDeletionRequiresExactApprovalBeforeChangingTheTree() {
        val fixture = roots()
        try {
            fixture.right.resolve("folder/old.txt").apply { parentFile!!.mkdirs(); writeText("edited") }
            fixture.right.resolve("folder/new.txt").writeText("new")
            val baseline = mapOf("folder" to SyncEntry(true), "folder/old.txt" to entry("old"))
            val comparison = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, null, Callbacks()).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("folder" to SyncSide.LEFT))

            val review = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, null, Callbacks(), resolution = resolution)

            assertEquals(SyncStatus.DELETION_REVIEW, review.status)
            assertTrue(review.plan.requiresDeletionApproval)
            assertTrue(fixture.right.resolve("folder/old.txt").exists())
            assertTrue(fixture.right.resolve("folder/new.txt").exists())

            val approved = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, review.plan.fingerprint, Callbacks(), resolution = resolution)

            assertEquals(SyncStatus.COMPLETE, approved.status)
            assertFalse(fixture.right.resolve("folder").exists())
            assertTrue(approved.baseline.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun interruptedTypeReplacementCheckpointsCompletedPreparationDeletes() {
        val fixture = roots()
        try {
            fixture.left.resolve("item").writeText("chosen file")
            fixture.right.resolve("item/child.txt").apply { parentFile!!.mkdirs(); writeText("old child") }
            val baseline = mapOf("item" to SyncEntry(true), "item/child.txt" to entry("old child"))
            val comparison = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, null, Callbacks()).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("item" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)
            var cancelled = false
            val callbacks = Callbacks().apply {
                onProgressAction = { status, completed, _, _, _ ->
                    if (!cancelled && status == SyncStatus.SYNCING && completed == 1) {
                        cancelled = true
                        throw CancellationException()
                    }
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                baseline, preview.fingerprint, callbacks, resolution = resolution)

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("cancelled", result.detail)
            assertTrue(cancelled)
            assertTrue(fixture.right.resolve("item").isDirectory)
            assertFalse(fixture.right.resolve("item/child.txt").exists())
            assertEquals(mapOf("item" to SyncEntry(true)), callbacks.checkpoints.last())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun replacementGuardRejectsSourceRootReplacedBySymlinkAfterScan() {
        val root = File.createTempFile("sync-root-guard", "").apply { delete(); mkdir() }
        val left = File(root, "left").apply { mkdir() }
        val right = File(root, "right").apply { mkdir() }
        val movedLeft = File(root, "left-original")
        try {
            val probeTarget = File(root, "symlink-probe-target").apply { mkdir() }
            val probeLink = File(root, "symlink-probe-link")
            try {
                java.nio.file.Files.createSymbolicLink(probeLink.toPath(), probeTarget.toPath())
                java.nio.file.Files.delete(probeLink.toPath())
            } catch (exception: Exception) {
                assumeNoException(exception)
            }

            File(left, "item/child.txt").apply { parentFile!!.mkdirs(); writeText("chosen child") }
            File(right, "item").writeText("existing file")
            val leftPath = Paths.get(left.toURI())
            val rightPath = Paths.get(right.toURI())
            val comparison = SyncRunner.run(leftPath, rightPath, SyncMode.TWO_WAY,
                emptyMap(), null, Callbacks()).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("item" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left, comparison.right,
                comparison.baseline, resolution, comparison.identity)
            var rootReplaced = false
            val callbacks = Callbacks().apply {
                onProgressAction = { status, completed, _, _, _ ->
                    if (!rootReplaced && status == SyncStatus.SYNCING && completed == 0) {
                        assertTrue(left.renameTo(movedLeft))
                        java.nio.file.Files.createSymbolicLink(left.toPath(), movedLeft.toPath())
                        rootReplaced = true
                    }
                }
            }

            val result = SyncRunner.run(leftPath, rightPath, SyncMode.TWO_WAY, emptyMap(),
                preview.fingerprint, callbacks, resolution = resolution)

            assertTrue(rootReplaced)
            assertEquals(SyncStatus.ERROR, result.status)
            assertEquals("existing file", File(right, "item").readText())
        } finally {
            if (java.nio.file.Files.isSymbolicLink(left.toPath())) {
                java.nio.file.Files.deleteIfExists(left.toPath())
            }
            root.deleteRecursively()
        }
    }

    @Test
    fun addingNestedFileWhileHashingLastCapturedChildInvalidatesInventory() {
        SyncDavTestServer().use { fixture ->
            val nested = File(fixture.left, "nested").apply { mkdir() }
            File(nested, "captured.txt").writeText("captured content")
            val addedFile = File(nested, "added-during-check.txt")
            val nestedPath = fixture.leftPath.resolve("nested")
            assertTrue(nested.setLastModified(1_700_000_000_000L))
            var added = false
            val progress = mutableListOf<SyncScanProgress>()
            val callbacks = object : Callbacks() {
                override fun onScanProgress(value: SyncScanProgress) {
                    progress += value
                }

                override fun onProgress(
                    status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long
                ) {
                    if (!added && status == SyncStatus.SCANNING && bytes > 0) {
                        addedFile.writeText("new content")
                        assertTrue(nested.setLastModified(1_800_000_000_000L))
                        fixture.refresh(nestedPath)
                        added = true
                    }
                }
            }

            try {
                SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT)
                throw AssertionError("Expected the changed directory inventory to be rejected")
            } catch (exception: SyncPathFailure) {
                // The post-children directory check must detect entries added during hashing.
                assertEquals("nested", exception.relativePath)
            }

            assertTrue(added)
            assertTrue(addedFile.exists())
            assertTrue(progress.none { it.finished })
        }
    }

    @Test
    fun nestedParentReplacedBySymlinkAfterFirstSiblingIsRejectedBeforeCachedRead() {
        val root = File.createTempFile("sync-scan-parent-guard", "").apply { delete(); mkdir() }
        val left = File(root, "left").apply { mkdir() }
        val right = File(root, "right").apply { mkdir() }
        val outer = File(left, "outer").apply { mkdir() }
        val nested = File(outer, "nested").apply { mkdir() }
        val movedNested = File(root, "nested-original")
        val target = File(root, "symlink-target").apply { mkdir() }
        try {
            val probeLink = File(root, "symlink-probe")
            try {
                java.nio.file.Files.createSymbolicLink(probeLink.toPath(), target.toPath())
                java.nio.file.Files.delete(probeLink.toPath())
            } catch (exception: Exception) {
                assumeNoException(exception)
            }

            val firstBytes = "first cached file".toByteArray()
            val secondBytes = "second cached file".toByteArray()
            File(nested, "a-first.bin").writeBytes(firstBytes)
            File(nested, "z-second.bin").writeBytes(secondBytes)
            val rightOuter = File(right, "outer").apply { mkdir() }
            val rightNested = File(rightOuter, "nested").apply { mkdir() }
            File(rightNested, "a-first.bin").writeBytes(firstBytes)
            File(rightNested, "z-second.bin").writeBytes(secondBytes)

            val leftPath = Paths.get(left.toURI())
            val rightPath = Paths.get(right.toURI())
            val warmCallbacks = Callbacks()
            SyncScanner.scan(leftPath, warmCallbacks, SyncSide.LEFT, SyncDigestCache(leftPath, null))
            val leftCache = warmCallbacks.cacheStates.getValue(SyncSide.LEFT)
            var replaced = false
            val progress = mutableListOf<SyncScanProgress>()
            val callbacks = object : Callbacks() {
                override fun onScanProgress(value: SyncScanProgress) {
                    progress += value
                    if (!replaced && !value.finalCheck && value.stage == SyncScanStage.CHECKING &&
                        value.side == SyncSide.LEFT && value.completedEntries == 3
                    ) {
                        assertTrue(nested.renameTo(movedNested))
                        java.nio.file.Files.createSymbolicLink(nested.toPath(), movedNested.toPath())
                        replaced = true
                    }
                }
            }

            val result = SyncRunner.run(leftPath, rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks, mapOf(SyncSide.LEFT to leftCache))

            assertTrue(replaced)
            assertEquals(SyncStatus.ERROR, result.status)
            assertEquals(SyncSide.LEFT, result.failure?.side)
            assertEquals("scan_left", result.failure?.stage)
            val lastProgress = progress.last { !it.finalCheck && it.stage == SyncScanStage.CHECKING }
            assertEquals(firstBytes.size.toLong(), lastProgress.checkedBytes)
            assertEquals(3, lastProgress.completedEntries)
            assertTrue(lastProgress.completedEntries < lastProgress.totalEntries!!)
        } finally {
            if (java.nio.file.Files.isSymbolicLink(nested.toPath())) {
                java.nio.file.Files.deleteIfExists(nested.toPath())
            }
            root.deleteRecursively()
        }
    }

    @Test
    fun deletionReviewRequiresExactFreshFingerprintAndPreservesEmptyRoot() {
        val fixture = roots()
        try {
            val baseline = (0 until 10).associate { index ->
                val name = "item-$index.txt"
                fixture.right.resolve(name).writeText("content-$index")
                name to entry("content-$index")
            }

            val review = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline, null, Callbacks()
            )
            assertEquals(SyncStatus.DELETION_REVIEW, review.status)
            assertEquals(10, review.plan.operations.size)
            assertTrue(fixture.right.listFiles()!!.isNotEmpty())

            fixture.right.resolve("extra.txt").writeText("unmanaged extra")
            val staleApproval = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline,
                review.plan.fingerprint, Callbacks()
            )
            assertEquals(SyncStatus.PAUSED, staleApproval.status)
            assertEquals("plan_changed", staleApproval.detail)
            assertTrue(review.plan.fingerprint != staleApproval.plan.fingerprint)
            assertTrue(fixture.right.listFiles()!!.isNotEmpty())

            val freshReview = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline, null, Callbacks()
            )
            assertEquals(SyncStatus.DELETION_REVIEW, freshReview.status)
            val approved = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline,
                freshReview.plan.fingerprint, Callbacks()
            )
            assertEquals(SyncStatus.COMPLETE, approved.status)
            assertEquals(listOf("extra.txt"), fixture.right.listFiles()!!.map { it.name })
            assertTrue(approved.baseline.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun staleDeletionApprovalCannotAuthorizeAPlanBelowTheReviewThreshold() {
        val fixture = roots()
        try {
            val baseline = (0 until 10).associate { index ->
                val name = "tracked-$index.txt"
                fixture.right.resolve(name).writeText("content-$index")
                name to entry("content-$index")
            }
            val review = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline, null, Callbacks()
            )
            assertEquals(SyncStatus.DELETION_REVIEW, review.status)

            (1 until 10).forEach { fixture.delete(fixture.rightPath.resolve("tracked-$it.txt")) }
            fixture.left.resolve("new-source.txt").writeText("new")
            val changedPlan = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline,
                review.plan.fingerprint, Callbacks()
            )

            assertEquals(SyncStatus.PAUSED, changedPlan.status)
            assertEquals("plan_changed", changedPlan.detail)
            assertFalse(changedPlan.plan.requiresDeletionApproval)
            assertTrue(fixture.right.resolve("tracked-0.txt").exists())
            assertFalse(fixture.right.resolve("new-source.txt").exists())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun deletionRechecksTheMissingOriginImmediatelyBeforeCapture() {
        val fixture = roots()
        try {
            val baseline = mapOf("tracked.txt" to entry("old"))
            fixture.right.resolve("tracked.txt").writeText("old")
            fixture.left.resolve("keep.txt").writeText("keep")
            var recreated = false
            val callbacks = Callbacks().apply {
                onProgressAction = { status, completed, _, _, _ ->
                    if (status == SyncStatus.SYNCING && completed == 0 && !recreated) {
                        fixture.left.resolve("tracked.txt").writeText("recreated")
                        recreated = true
                    }
                }
            }

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                baseline, null, callbacks
            )

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals("old", fixture.right.resolve("tracked.txt").readText())
            assertEquals("recreated", fixture.left.resolve("tracked.txt").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun changedTargetCapturedForDeletionIsRestoredInsteadOfDeleted() {
        val fixture = roots()
        try {
            val relative = "tracked.txt"
            val target = fixture.right.resolve(relative)
            target.writeText("")
            val baseline = mapOf(relative to entry(""))
            val plan = SyncPlanner.plan(
                SyncMode.ONE_WAY, emptyMap(), baseline, baseline,
                "${fixture.leftPath.toUri()}\u0000${fixture.rightPath.toUri()}"
            )
            var armed = false
            var checksAfterPlan = 0
            val callbacks = Callbacks().apply {
                onProgressAction = { status, _, _, _, _ ->
                    if (status == SyncStatus.SYNCING) armed = true
                }
                onCheckCancelledAction = {
                    if (armed && ++checksAfterPlan == 6) target.writeText("external update")
                }
            }

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                baseline, plan.fingerprint, callbacks
            )

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals("external update", target.readText())
            assertFalse(fixture.right.listFiles()!!.any { it.name.startsWith(".materialfiles-sync-") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun externalTargetCreatedAfterDeleteCaptureIsPreservedWithCapturedBackup() {
        val fixture = roots()
        try {
            val relative = "tracked.txt"
            val target = fixture.right.resolve(relative)
            fixture.left.resolve("keep.txt").writeText("keep")
            target.writeText("original")
            val callbacks = Callbacks().apply {
                onCheckCancelledAction = {
                    val backupExists = fixture.right.listFiles()!!.any {
                        it.name.startsWith(".materialfiles-sync-")
                    }
                    if (backupExists && !target.exists()) target.writeText("external replacement")
                }
            }

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                mapOf(relative to entry("original")), null, callbacks
            )

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals("external replacement", target.readText())
            val backup = fixture.right.listFiles()!!.single { it.name.startsWith(".materialfiles-sync-") }
            assertEquals("original", backup.readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun documentRootsUseTheirTreeUriAndRejectAmbiguousLocalAliases() {
        val firstFileSystem = DocumentFileSystemProvider.getOrNewFileSystem(
            Uri.parse("content://example.documents/tree/primary%3AFolder")
        )
        val secondFileSystem = DocumentFileSystemProvider.getOrNewFileSystem(
            Uri.parse("content://example.documents/tree/primary%3AOther")
        )
        val davFileSystem = WebDavFileSystemProvider.getOrNewFileSystem(
            Authority(Protocol.DAVS, "sync.example", 443, "user")
        )
        val fixture = roots()
        try {
            val parent = firstFileSystem.getPath("/shared folder")
            val child = firstFileSystem.getPath("/shared folder/child")
            val sibling = firstFileSystem.getPath("/shared folder-other")
            val localPath = Paths.get(URI.create("file:///sync-local-root"))
            assertTrue(parent.toUri().rawQuery != parent.toUri().query)
            assertTrue(SyncRunner.rootsOverlap(parent, child))
            assertFalse(SyncRunner.rootsOverlap(parent, sibling))

            assertTrue(SyncRunner.rootsOverlap(parent, secondFileSystem.rootDirectory))
            assertTrue(SyncRunner.rootsOverlap(parent, localPath))
            assertFalse(SyncRunner.rootsOverlap(parent, fixture.leftPath))
            assertFalse(SyncRunner.rootsOverlap(parent, davFileSystem.getPath("/remote")))
        } finally {
            fixture.close()
            firstFileSystem.close()
            secondFileSystem.close()
            davFileSystem.close()
        }
    }

    @Test
    fun inaccessibleOverlappingAndSymlinkRootsAreRejected() {
        val fixture = roots()
        try {
            File(fixture.left, "child").mkdir()
            assertThrowsIOException { SyncRunner.validateRoots(fixture.leftPath, fixture.path("/left/child")) }

            fixture.forbiddenPaths += "/left"
            val failed = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )
            assertEquals(SyncStatus.ERROR, failed.status)

            val symbolicLinkAttributes = Mockito.mock(BasicFileAttributes::class.java)
            Mockito.`when`(symbolicLinkAttributes.isSymbolicLink).thenReturn(true)
            Mockito.`when`(symbolicLinkAttributes.isOther).thenReturn(false)
            Mockito.`when`(symbolicLinkAttributes.isDirectory).thenReturn(false)
            Mockito.`when`(symbolicLinkAttributes.isRegularFile).thenReturn(false)
            assertThrowsIOException {
                SyncScanner.requireSafeAttributes(fixture.leftPath, symbolicLinkAttributes)
            }
            assertTrue(fixture.right.listFiles()!!.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun davForbiddenEntryRetainsStageSidePathAndHttpStatus() {
        val fixture = roots()
        try {
            val segments = (0 until 7).joinToString("/") { "segment-$it-" + "x".repeat(75) }
            val file = fixture.left.resolve("$segments/secret.txt")
            file.parentFile.mkdirs()
            file.writeText("hidden")
            fixture.forbiddenPaths += "/left/$segments/secret.txt"

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )

            assertEquals(SyncStatus.ERROR, result.status)
            assertEquals("scan_left", result.failure?.stage)
            assertEquals(SyncSide.LEFT, result.failure?.side)
            assertEquals("$segments/secret.txt", result.failure?.relativePath)
            assertEquals(403, result.failure?.httpStatus)
            assertEquals("permission_denied", result.failure?.reason)
            val bounded = JSONObject(SyncLogData.boundedJson(result.failure!!.toJson(), 1536))
            assertEquals(403, bounded.getInt("httpStatus"))
            assertEquals("permission_denied", bounded.getString("reason"))
            assertTrue(bounded.getJSONArray("exceptionTypes").length() > 0)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun sourceReadForbiddenDuringCopyKeepsDirectionAndUnknownFailingSide() {
        val fixture = roots()
        try {
            fixture.left.resolve("source.txt").writeText("source content")
            val sourceRequestPath = "/left/source.txt"
            var sourceGets = 0
            fixture.onRequest = { request ->
                if (request.method == "GET" && request.path == sourceRequestPath && ++sourceGets == 4) {
                    // Initial scan, operation revalidation, and transfer open succeed. The
                    // post-transfer source verification fails after a stage file exists.
                    fixture.forbiddenPaths += sourceRequestPath
                }
            }

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            val failure = result.failure ?: throw AssertionError("Expected failure diagnostic")
            assertNull(failure.side)
            assertEquals("applying", failure.stage)
            assertEquals("source.txt", failure.relativePath)
            assertEquals(SyncSide.LEFT, failure.sourceSide)
            assertEquals(SyncSide.RIGHT, failure.targetSide)
            assertEquals(403, failure.httpStatus)
            assertEquals("recovery_required", failure.reason)
            val diagnostic = JSONObject(failure.toJson())
            assertEquals("LEFT", diagnostic.getString("failureSourceSide"))
            assertEquals("RIGHT", diagnostic.getString("failureTargetSide"))
            val formatted = SyncLogFormatter.formatAll(
                RuntimeEnvironment.getApplication(),
                listOf(SyncLog(1L, "FAILURE", failure.relativePath, failure.toJson()))
            )
            assertTrue(formatted.contains("Direction:"))
            assertTrue(formatted.contains("Failing side unknown"))
            assertTrue(fixture.right.listFiles()!!.any { it.name.startsWith(".materialfiles-sync-") })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun finalLeftOnlyMismatchIsReportedAsLeftRecheck() {
        val fixture = roots()
        try {
            fixture.left.resolve("source.txt").writeText("source content")
            var added = false
            val callbacks = Callbacks().apply {
                onLogAction = { event, _, details, _ ->
                    val json = JSONObject(details)
                    if (!added && event == "PHASE" && json.optString("stage") == "recheck_left" &&
                        json.optString("state") == "started"
                    ) {
                        val lateFile = fixture.leftPath.resolve("late.txt")
                        fixture.left.resolve("late.txt").writeText("outside change")
                        fixture.refresh(lateFile)
                        added = true
                    }
                }
            }

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, callbacks
            )

            assertTrue(added)
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals("recheck_left", result.failure?.stage)
            assertEquals(SyncSide.LEFT, result.failure?.side)
            assertNull(result.failure?.sourceSide)
            assertNull(result.failure?.targetSide)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun nestedReservedMarkerKeepsRecoveryStatusAndPathDiagnostic() {
        val fixture = roots()
        try {
            fixture.left.resolve("nested/deeper").mkdirs()
            fixture.left.resolve("nested/deeper/.materialfiles-sync-stale.stage").writeText("partial")

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals("nested/deeper/.materialfiles-sync-stale.stage", result.failure?.relativePath)
            assertEquals("recovery_required", result.failure?.reason)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun socketTimeoutIsDiagnosedWhileExplicitCancellationStaysPaused() {
        val fixture = roots()
        try {
            val timedOut = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null,
                Callbacks().apply { onCheckCancelledAction = { throw SocketTimeoutException("secret detail") } }
            )
            assertEquals(SyncStatus.ERROR, timedOut.status)
            assertEquals("timeout", timedOut.failure?.reason)
            assertEquals("validation", timedOut.failure?.stage)
            assertFalse(timedOut.failure.toString().contains("secret detail"))

            val cancelled = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null,
                Callbacks().apply { onCheckCancelledAction = { throw CancellationException() } }
            )
            assertEquals(SyncStatus.PAUSED, cancelled.status)
            assertEquals("cancelled", cancelled.detail)
            assertNull(cancelled.failure)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun davSubdirectoryOfSavedRootIsAcceptedAndVaultAncestorsAreRejected() {
        val fixture = roots()
        try {
            File(fixture.left, "vault/d").mkdirs()
            val remoteRoot = fixture.path("/left/vault/d")
            SyncRunner.validateRoots(fixture.rightPath, remoteRoot)

            File(fixture.left, "vault/vault.cryptomator").writeText("marker")
            assertThrowsIOException { SyncRunner.validateRoots(fixture.rightPath, remoteRoot) }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cancelledTransferKeepsOldDestinationAndLeavesRecoveryMarker() {
        val fixture = roots()
        try {
            fixture.left.resolve("large.bin").writeBytes(ByteArray(256 * 1024) { 1 })
            fixture.right.resolve("large.bin").writeText("previous destination")
            val callbacks = Callbacks().apply {
                onProgressAction = { status, _, _, bytes, _ ->
                    if (status == SyncStatus.SYNCING && bytes > 0) throw CancellationException()
                }
            }

            val interrupted = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, callbacks
            )

            assertEquals(SyncStatus.PAUSED, interrupted.status)
            assertEquals("cancelled", interrupted.detail)
            assertEquals("previous destination", fixture.right.resolve("large.bin").readText())
            assertTrue(fixture.right.listFiles()!!.any { it.name.startsWith(".materialfiles-sync-") })
            val recovery = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )
            assertEquals(SyncStatus.PAUSED, recovery.status)
            assertEquals("recovery_required", recovery.detail)
            assertEquals("previous destination", fixture.right.resolve("large.bin").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun checkpointedPartialRunCanResumeWithoutRepeatingCompletedWork() {
        val fixture = roots()
        try {
            fixture.left.resolve("a.txt").writeText("a")
            fixture.left.resolve("b.txt").writeText("b")
            val callbacks = Callbacks().apply {
                onCheckpointAction = { if (checkpoints.size == 1) cancel = true }
            }

            val partial = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, callbacks
            )
            assertEquals(SyncStatus.PAUSED, partial.status)
            assertEquals(setOf("a.txt"), partial.baseline.keys)
            assertEquals("a", fixture.right.resolve("a.txt").readText())
            assertFalse(fixture.right.resolve("b.txt").exists())

            val resumed = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                partial.baseline, null, Callbacks()
            )
            assertEquals(SyncStatus.COMPLETE, resumed.status)
            assertEquals("a", fixture.right.resolve("a.txt").readText())
            assertEquals("b", fixture.right.resolve("b.txt").readText())
            assertEquals(setOf("a.txt", "b.txt"), resumed.baseline.keys)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun warmDigestCacheStillRevalidatesCopySourceBeforeApplying() {
        val fixture = roots()
        try {
            val source = fixture.left.resolve("source.txt")
            source.writeText("first")
            assertTrue(source.setLastModified(1_700_000_000_000L))
            val cacheCallbacks = Callbacks()
            SyncScanner.scan(fixture.leftPath, cacheCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            SyncScanner.scan(fixture.rightPath, cacheCallbacks, SyncSide.RIGHT,
                SyncDigestCache(fixture.rightPath, null))

            var changedAfterPlanning = false
            val callbacks = Callbacks().apply {
                onProgressAction = { status, completed, _, _, _ ->
                    if (!changedAfterPlanning && status == SyncStatus.SYNCING && completed == 0) {
                        source.writeText("later")
                        assertTrue(source.setLastModified(1_700_000_000_000L))
                        fixture.refresh(fixture.leftPath.resolve("source.txt"))
                        changedAfterPlanning = true
                    }
                }
            }
            fixture.requests.clear()

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks, cacheCallbacks.cacheStates.toMap())

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertTrue(changedAfterPlanning)
            assertFalse(fixture.right.resolve("source.txt").exists())
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/source.txt" })
            assertTrue(callbacks.cacheStates.getValue(SyncSide.LEFT).files.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun unchangedWarmCacheRunSkipsReadsInBothInitialAndFinalScans() {
        val fixture = roots()
        try {
            fixture.left.resolve("same.txt").writeText("same")
            fixture.right.resolve("same.txt").writeText("same")
            assertTrue(fixture.left.resolve("same.txt").setLastModified(1_700_000_000_000L))
            assertTrue(fixture.right.resolve("same.txt").setLastModified(1_700_000_000_000L))
            val warmed = Callbacks()
            val baseline = SyncScanner.scan(fixture.leftPath, warmed, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            SyncScanner.scan(fixture.rightPath, warmed, SyncSide.RIGHT,
                SyncDigestCache(fixture.rightPath, null))
            fixture.requests.clear()

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                baseline, null, Callbacks(), warmed.cacheStates.toMap())

            assertEquals(SyncStatus.COMPLETE, result.status)
            assertTrue(result.plan.operations.isEmpty())
            assertEquals(0, fixture.requests.count { it.method == "GET" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun warmDigestCacheStillRevalidatesDeletionTargetBeforeRemovingIt() {
        val fixture = roots()
        try {
            fixture.left.resolve("keep.txt").writeText("keep")
            fixture.right.resolve("keep.txt").writeText("keep")
            val tracked = fixture.right.resolve("tracked.txt")
            tracked.writeText("first")
            assertTrue(tracked.setLastModified(1_700_000_000_000L))
            val baseline = mapOf("keep.txt" to entry("keep"), "tracked.txt" to entry("first"))
            val warmed = Callbacks()
            SyncScanner.scan(fixture.leftPath, warmed, SyncSide.LEFT, SyncDigestCache(fixture.leftPath, null))
            SyncScanner.scan(fixture.rightPath, warmed, SyncSide.RIGHT, SyncDigestCache(fixture.rightPath, null))
            fixture.requests.clear()

            var changedAfterPlanning = false
            val callbacks = Callbacks().apply {
                onProgressAction = { status, completed, _, _, _ ->
                    if (!changedAfterPlanning && status == SyncStatus.SYNCING && completed == 0) {
                        tracked.writeText("later")
                        assertTrue(tracked.setLastModified(1_700_000_000_000L))
                        fixture.refresh(fixture.rightPath.resolve("tracked.txt"))
                        changedAfterPlanning = true
                    }
                }
            }
            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                baseline, null, callbacks, warmed.cacheStates.toMap())

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertTrue(changedAfterPlanning)
            assertEquals("later", tracked.readText())
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/right/tracked.txt" })
            assertTrue(callbacks.cacheStates.getValue(SyncSide.RIGHT).files.keys.none { it == "tracked.txt" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun warmCacheCopySourceIsHashedAgainDuringFinalRecheck() {
        val fixture = roots()
        try {
            val source = fixture.left.resolve("source.txt")
            source.writeText("first")
            assertTrue(source.setLastModified(1_700_000_000_000L))
            val warmed = Callbacks()
            SyncScanner.scan(fixture.leftPath, warmed, SyncSide.LEFT, SyncDigestCache(fixture.leftPath, null))
            SyncScanner.scan(fixture.rightPath, warmed, SyncSide.RIGHT, SyncDigestCache(fixture.rightPath, null))

            val finalLeftRecheck = AtomicBoolean()
            val finalLeftGets = AtomicInteger()
            fixture.onRequest = { request ->
                if (finalLeftRecheck.get() && request.method == "GET" && request.path == "/left/source.txt") {
                    finalLeftGets.incrementAndGet()
                }
            }
            var changed = false
            val callbacks = Callbacks().apply {
                onLogAction = { event, _, details, _ ->
                    val json = runCatching { JSONObject(details) }.getOrNull()
                    if (event == "PHASE" && json != null && json.optString("stage") == "recheck_left" &&
                        json.optString("state") == "started") {
                        source.writeText("later")
                        assertTrue(source.setLastModified(1_700_000_000_000L))
                        fixture.refresh(fixture.leftPath.resolve("source.txt"))
                        changed = true
                        finalLeftRecheck.set(true)
                    }
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks, warmed.cacheStates.toMap())

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertTrue(changed)
            assertEquals(1, finalLeftGets.get())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun warmCacheCopyTargetIsHashedAgainDuringFinalRecheck() {
        val fixture = roots()
        try {
            fixture.left.resolve("replace.txt").writeText("fresh")
            val target = fixture.right.resolve("replace.txt")
            target.writeText("older")
            assertTrue(target.setLastModified(1_700_000_000_000L))
            val baseline = mapOf("replace.txt" to entry("older"))
            val warmed = Callbacks()
            SyncScanner.scan(fixture.leftPath, warmed, SyncSide.LEFT, SyncDigestCache(fixture.leftPath, null))
            SyncScanner.scan(fixture.rightPath, warmed, SyncSide.RIGHT, SyncDigestCache(fixture.rightPath, null))

            val finalRightRecheck = AtomicBoolean()
            val finalRightGets = AtomicInteger()
            fixture.onRequest = { request ->
                if (finalRightRecheck.get() && request.method == "GET" && request.path == "/right/replace.txt") {
                    finalRightGets.incrementAndGet()
                }
            }
            var changed = false
            val callbacks = Callbacks().apply {
                onLogAction = { event, _, details, _ ->
                    val json = runCatching { JSONObject(details) }.getOrNull()
                    if (event == "PHASE" && json != null && json.optString("stage") == "recheck_right" &&
                        json.optString("state") == "started") {
                        target.writeText("other")
                        assertTrue(target.setLastModified(1_700_000_000_000L))
                        fixture.refresh(fixture.rightPath.resolve("replace.txt"))
                        changed = true
                        finalRightRecheck.set(true)
                    }
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                baseline, null, callbacks, warmed.cacheStates.toMap())

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertTrue(changed)
            assertEquals(1, finalRightGets.get())
            assertEquals(entry("other"), callbacks.cacheStates.getValue(SyncSide.RIGHT).files
                .getValue("replace.txt").let { SyncEntry(false, it.size, it.digest) })
        } finally {
            fixture.close()
        }
    }

    private fun roots(): SyncDavTestServer = SyncDavTestServer()

    private fun entry(contents: String): SyncEntry {
        val bytes = contents.toByteArray(Charsets.UTF_8)
        return SyncEntry(
            directory = false,
            size = bytes.size.toLong(),
            digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
        )
    }

    private fun assertThrowsIOException(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected IOException")
        } catch (_: IOException) {
            // Expected.
        }
    }

    private open class Callbacks : SyncCallbacks {
        val checkpoints = mutableListOf<Map<String, SyncEntry>>()
        val cacheStates = mutableMapOf<SyncSide, SyncDigestCacheState>()
        var cancel = false
        var onProgressAction: ((SyncStatus, Int, Int, Long, Long) -> Unit)? = null
        var onCheckpointAction: ((Map<String, SyncEntry>) -> Unit)? = null
        var onCheckCancelledAction: (() -> Unit)? = null
        var onLogAction: ((String, String, String, Boolean) -> Unit)? = null

        override fun checkCancelled() {
            onCheckCancelledAction?.invoke()
            if (cancel) throw CancellationException()
        }

        override fun onProgress(
            status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long
        ) {
            onProgressAction?.invoke(status, completed, total, bytes, totalBytes)
        }

        override fun onOperation(operation: SyncOperation) = Unit

        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
            cacheStates[side] = state
        }

        override fun onLog(event: String, relativePath: String, details: String, flush: Boolean) {
            onLogAction?.invoke(event, relativePath, details, flush)
        }

        override fun onCheckpoint(baseline: Map<String, SyncEntry>) {
            checkpoints += baseline
            onCheckpointAction?.invoke(baseline)
        }
    }
}
