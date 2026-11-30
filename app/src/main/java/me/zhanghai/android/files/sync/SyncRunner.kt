/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.DirectoryStream
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.delete
import me.zhanghai.android.files.provider.common.moveTo
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.document.DocumentPath
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.provider.sftp.isSftpPath
import me.zhanghai.android.files.provider.webdav.WebDavDirectorySnapshot
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.provider.webdav.client.DavUploadReceipt
import me.zhanghai.android.files.provider.webdav.strongEntityTag
import me.zhanghai.android.files.provider.webdav.isWebDavPath
import me.zhanghai.android.files.storage.isNextcloudPath
import me.zhanghai.android.files.util.toHexString

/** Indicates reserved sync staging data needs manual recovery before another run. */
class SyncRecoveryException(cause: Throwable? = null) : IOException("Sync recovery required", cause)

internal enum class SyncEntryChange(val reason: String) {
    APPEARED("entry_appeared"),
    DISAPPEARED("entry_disappeared"),
    TYPE("entry_type_changed"),
    SIZE("entry_size_changed"),
    CONTENT("entry_content_changed")
}

internal class StaleSyncPlanException(
    val side: SyncSide? = null,
    val change: SyncEntryChange? = null
) : IOException("Sync plan changed")
internal class SyncCallbackFailure(cause: Exception) : IOException("Sync callback failed", cause)

private class GuardedSyncCallbacks(
    private val delegate: SyncCallbacks,
    private val scanProgressObserver: (SyncScanProgress) -> Unit
) : SyncCallbacks {
    override val loggingEnabled: Boolean get() = delegate.loggingEnabled

    override fun checkCancelled() = delegate.checkCancelled()

    override fun onProgress(
        status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long
    ) = invoke { delegate.onProgress(status, completed, total, bytes, totalBytes) }

    override fun onScanProgress(progress: SyncScanProgress) = invoke {
        scanProgressObserver(progress)
        delegate.onScanProgress(progress)
    }

    override fun onRecoveryJournal(journal: SyncRecoveryJournal) = invoke {
        delegate.onRecoveryJournal(journal)
    }

    override fun onRecoveryFinished(id: String) = invoke { delegate.onRecoveryFinished(id) }

    override fun onOperation(operation: SyncOperation) = invoke { delegate.onOperation(operation) }

    override fun onOperation(operation: SyncOperation, elapsedMillis: Long) =
        invoke { delegate.onOperation(operation, elapsedMillis) }

    override fun onLog(event: String, relativePath: String, details: String, flush: Boolean) {
        if (!loggingEnabled) return
        // Diagnostic persistence is optional and must never change sync behavior.
        runCatching { delegate.onLog(event, relativePath, details, flush) }
    }

    override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
        // Digest persistence is optional and must never change sync behavior.
        runCatching { delegate.onScanCache(side, state) }
    }

    override fun onCheckpoint(baseline: Map<String, SyncEntry>) =
        invoke { delegate.onCheckpoint(baseline) }

    private inline fun invoke(block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SyncCallbackFailure(e)
        }
    }
}

/** Executes reviewed plans with no-follow revalidation and sibling staging/backup files. */
object SyncRunner {
    fun validateRoots(left: Path, right: Path) {
        val validatedLeft = SyncScanner.validateRoot(left)
        val validatedRight = SyncScanner.validateRoot(right)
        if (overlap(validatedLeft, validatedRight)) throw IOException("Sync roots overlap")
    }

    internal fun rootsOverlap(left: Path, right: Path): Boolean = overlap(left, right)

    internal fun copyForRecovery(
        sourceRoot: Path,
        sourceRelativePath: String,
        targetRoot: Path,
        targetRelativePath: String,
        expectedSource: SyncEntry,
        expectedTarget: SyncEntry?,
        side: SyncSide,
        callbacks: SyncCallbacks,
        sourceSide: SyncSide = side
    ) {
        val source = SyncScanner.pathFor(sourceRoot, sourceRelativePath)
        val target = SyncScanner.pathFor(targetRoot, targetRelativePath)
        validateStableRoot(sourceRoot)
        validateStableRoot(targetRoot)
        revalidate(sourceRoot, source, expectedSource, callbacks, sourceSide)
        revalidate(targetRoot, target, expectedTarget, callbacks, side)
        copyWithBackup(
            sourceRoot, source, targetRoot, target, expectedSource, expectedTarget,
            callbacks, expectedSource.size, 0, 0, { it }, side, sourceSide,
            targetRelativePath, sourceRelativePath, allowServerHash = false
        )
    }

    /** Move a verified same-provider version without replacing an existing path. */
    internal fun moveForRecovery(
        sourceRoot: Path,
        sourceRelativePath: String,
        targetRoot: Path,
        targetRelativePath: String,
        expected: SyncEntry,
        callbacks: SyncCallbacks
    ) {
        validateStableRoot(sourceRoot)
        validateStableRoot(targetRoot)
        val source = SyncScanner.pathFor(sourceRoot, sourceRelativePath)
        val target = SyncScanner.pathFor(targetRoot, targetRelativePath)
        revalidate(sourceRoot, source, expected, callbacks)
        revalidate(targetRoot, target, null, callbacks)
        SyncScanner.validateAncestors(targetRoot, target.parent ?: throw StaleSyncPlanException(), true)
        moveNoReplace(source, target)
        verifyEntry(target, expected, callbacks)
    }

    /**
     * Delete only the private UUID capture produced by recovery's durable move-and-verify protocol.
     * Never pass the original stage or backup path here: its name may be replaced after comparison.
     */
    internal fun deleteForRecovery(
        root: Path,
        relativePath: String,
        expected: SyncEntry,
        callbacks: SyncCallbacks
    ) {
        validateStableRoot(root)
        if (!RECOVERY_CAPTURE_NAME.matches(relativePath.substringAfterLast('/'))) {
            throw SyncRecoveryException(IOException("Recovery deletion requires a private capture path"))
        }
        val path = SyncScanner.pathFor(root, relativePath)
        revalidate(root, path, expected, callbacks)
        if (expected.directory && !isDirectoryEmpty(path)) throw SyncRecoveryException()
        SyncScanner.validateAncestors(root, path.parent ?: throw StaleSyncPlanException(), true)
        path.delete()
        if (readEntryIfMissing(path, callbacks) != null) throw SyncRecoveryException()
    }

    fun run(
        left: Path,
        right: Path,
        mode: SyncMode,
        baseline: Map<String, SyncEntry>,
        approvedFingerprint: String?,
        callbacks: SyncCallbacks,
        digestCaches: Map<SyncSide, SyncDigestCacheState>? = null,
        resolution: SyncResolution? = null,
        previewOnly: Boolean = false
    ): SyncRunResult {
        var workingBaseline = baseline.toSortedMap()
        var plan = EMPTY_PLAN
        var stage = "validation"
        var side: SyncSide? = SyncSide.LEFT
        var relativePath = ""
        var failureSourceSide: SyncSide? = null
        var failureTargetSide: SyncSide? = null
        var digestCacheBySide: Map<SyncSide, SyncDigestCache>? = null
        var pathNames: SyncPathNames? = null
        try {
            val safeCallbacks = GuardedSyncCallbacks(callbacks) { progress ->
                val stageName = when (progress.stage) {
                    SyncScanStage.DISCOVERING -> "discovering"
                    SyncScanStage.CHECKING -> "checking"
                }
                stage = if (progress.finalCheck) "recheck_${progress.side?.name?.lowercase(Locale.ROOT) ?: stageName}"
                    else "scan_${progress.side?.name?.lowercase(Locale.ROOT) ?: stageName}"
                side = progress.side
                relativePath = ""
            }
            safeCallbacks.checkCancelled()

            fun publishInvalidatedCaches(operations: List<SyncOperation>) {
                val caches = digestCacheBySide ?: return
                val changedSides = mutableSetOf<SyncSide>()
                for (operation in operations) {
                    val targetPath = pathNames?.physicalRelativePath(operation.side, operation.relativePath)
                        ?: operation.relativePath
                    if (caches.getValue(operation.side).invalidate(
                            targetPath,
                            includeDescendants = operation.kind == SyncOperationKind.DELETE &&
                                operation.expectedTarget?.directory == true
                        )) {
                        changedSides += operation.side
                    }
                    if (operation.kind == SyncOperationKind.COPY) {
                        operation.sourceSide?.let { sourceSide ->
                            val sourcePath = pathNames?.physicalRelativePath(sourceSide, operation.relativePath)
                                ?: operation.relativePath
                            if (caches.getValue(sourceSide).invalidate(sourcePath,
                                    includeDescendants = false)) {
                                changedSides += sourceSide
                            }
                        }
                    }
                }
                changedSides.forEach { changedSide ->
                    safeCallbacks.onScanCache(changedSide, caches.getValue(changedSide).snapshot())
                }
            }

            fun phase(name: String, phaseSide: SyncSide? = null, state: String = "started") {
                if (safeCallbacks.loggingEnabled) safeCallbacks.onLog("PHASE", details = SyncLogData.encode(
                    "stage" to name, "side" to phaseSide?.name, "state" to state
                ), flush = true)
            }

            fun scanBoth(
                leftScanRoot: Path,
                rightScanRoot: Path,
                finalCheck: Boolean
            ): Pair<Map<String, SyncEntry>, Map<String, SyncEntry>> {
                val progress = SyncScanProgressReporter(safeCallbacks, finalCheck)

                stage = if (finalCheck) "recheck_left" else "scan_left"
                side = SyncSide.LEFT
                phase(stage, side)
                val leftInventory = SyncScanner.inventory(leftScanRoot, safeCallbacks, SyncSide.LEFT, progress)

                stage = if (finalCheck) "recheck_right" else "scan_right"
                side = SyncSide.RIGHT
                phase(stage, side)
                val rightInventory = SyncScanner.inventory(rightScanRoot, safeCallbacks, SyncSide.RIGHT, progress)

                progress.setTotals(
                    saturatedEntryTotal(leftInventory.totalEntries, rightInventory.totalEntries),
                    saturatedByteTotal(leftInventory.totalBytes, rightInventory.totalBytes)
                )

                stage = if (finalCheck) "recheck_left" else "scan_left"
                side = SyncSide.LEFT
                val leftCache = digestCacheBySide?.get(SyncSide.LEFT)
                val leftSnapshot = SyncScanner.scanInventory(leftInventory, safeCallbacks, leftCache, progress)
                if (safeCallbacks.loggingEnabled) safeCallbacks.onLog("SNAPSHOT", details = SyncLogData.encode(
                    "stage" to stage, "side" to side?.name, "folders" to leftSnapshot.values.count { it.directory },
                    "files" to leftSnapshot.values.count { !it.directory }, "bytes" to snapshotBytes(leftSnapshot)
                ), flush = true)

                stage = if (finalCheck) "recheck_right" else "scan_right"
                side = SyncSide.RIGHT
                val rightCache = digestCacheBySide?.get(SyncSide.RIGHT)
                val rightSnapshot = SyncScanner.scanInventory(rightInventory, safeCallbacks, rightCache, progress)
                if (safeCallbacks.loggingEnabled) safeCallbacks.onLog("SNAPSHOT", details = SyncLogData.encode(
                    "stage" to stage, "side" to side?.name, "folders" to rightSnapshot.values.count { it.directory },
                    "files" to rightSnapshot.values.count { !it.directory }, "bytes" to snapshotBytes(rightSnapshot)
                ), flush = true)
                progress.finish(SyncSide.RIGHT)
                return leftSnapshot to rightSnapshot
            }

            phase(stage, side)
            val leftRoot = SyncScanner.validateRoot(left)
            side = SyncSide.RIGHT
            val rightRoot = SyncScanner.validateRoot(right)
            if (overlap(leftRoot, rightRoot)) throw IOException("Sync roots overlap")
            side = null
            val runPathNames = SyncPathNames.forRoots(leftRoot, rightRoot)
            pathNames = runPathNames
            runPathNames.validateBaseline(baseline)
            side = null
            phase("validation", state = "complete")

            // Reviewed roots always need fresh hashes. Elsewhere, a strong entity tag can
            // prove that cached content is unchanged; clocks alone cannot do this during review.
            // The policy also applies to newly remembered entries and the final scan.
            digestCacheBySide = digestCaches?.takeIf { resolution?.mirrorSide == null }?.let { initialStates ->
                resolution?.choices?.keys?.forEach(SyncPlanner::validateRelativePath)
                SyncSide.entries.associateWith { cacheSide ->
                    val root = if (cacheSide == SyncSide.LEFT) leftRoot else rightRoot
                    val excludedPaths = resolution?.choices?.keys.orEmpty().map {
                        runPathNames.physicalRelativePath(cacheSide, it)
                    }.toSet()
                    SyncDigestCache(root, initialStates[cacheSide],
                        requireStrongEntityTag = resolution != null, excludedPaths = excludedPaths)
                }
            }

            val (rawLeftSnapshot, rawRightSnapshot) = scanBoth(leftRoot, rightRoot, finalCheck = false)
            val alignedSnapshots = runPathNames.align(rawLeftSnapshot, rawRightSnapshot, baseline)
            val leftSnapshot = alignedSnapshots.left
            val rightSnapshot = alignedSnapshots.right
            val effectiveBaseline = alignedSnapshots.baseline
            workingBaseline = effectiveBaseline.toSortedMap()

            safeCallbacks.checkCancelled()
            stage = "planning"
            side = null
            phase(stage)
            val identity = "${leftRoot.toUri()}\u0000${rightRoot.toUri()}"
            val normalPlan = SyncPlanner.plan(mode, leftSnapshot, rightSnapshot, effectiveBaseline, identity)
            if (resolution != null && resolution.comparisonFingerprint != normalPlan.fingerprint) {
                val comparison = normalPlan.conflicts.takeIf { it.isNotEmpty() }?.let {
                    SyncComparison(leftSnapshot.toMap(), rightSnapshot.toMap(), effectiveBaseline.toMap(),
                        normalPlan.fingerprint, identity, it.toList())
                }
                return if (comparison != null) {
                    SyncRunResult(SyncStatus.CONFLICT, workingBaseline, normalPlan, "resolution_stale",
                        comparison = comparison)
                } else {
                    SyncRunResult(SyncStatus.PAUSED, workingBaseline, normalPlan, "plan_changed")
                }
            }
            plan = if (resolution == null) normalPlan else SyncPlanner.resolve(
                mode, leftSnapshot, rightSnapshot, effectiveBaseline, resolution, identity
            )
            if (previewOnly) {
                val comparison = plan.conflicts.takeIf { it.isNotEmpty() }?.let {
                    SyncComparison(leftSnapshot.toMap(), rightSnapshot.toMap(), effectiveBaseline.toMap(),
                        plan.fingerprint, identity, it.toList())
                }
                return SyncRunResult(SyncStatus.COMPLETE, workingBaseline, plan, "preview",
                    comparison = comparison)
            }
            if (safeCallbacks.loggingEnabled) safeCallbacks.onLog("PLAN", details = SyncLogData.encode(
                "copy" to plan.operations.count { it.kind == SyncOperationKind.COPY },
                "directories" to plan.operations.count { it.kind == SyncOperationKind.CREATE_DIRECTORY },
                "delete" to plan.operations.count { it.kind == SyncOperationKind.DELETE },
                "conflicts" to plan.conflicts.size
            ), flush = true)
            if (plan.conflicts.isNotEmpty()) {
                val comparison = SyncComparison(leftSnapshot.toMap(), rightSnapshot.toMap(), effectiveBaseline.toMap(),
                    plan.fingerprint, identity, plan.conflicts.toList())
                return SyncRunResult(SyncStatus.CONFLICT, workingBaseline, plan, "conflict",
                    comparison = comparison)
            }
            if (resolution != null && approvedFingerprint != plan.fingerprint) {
                return if (approvedFingerprint == null && plan.requiresDeletionApproval) {
                    SyncRunResult(SyncStatus.DELETION_REVIEW, workingBaseline, plan, "deletion_review")
                } else {
                    SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan,
                        if (approvedFingerprint == null) "resolution_approval_required" else "plan_changed")
                }
            }
            if (approvedFingerprint != null && approvedFingerprint != plan.fingerprint) {
                return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan, "plan_changed")
            }
            if (plan.requiresDeletionApproval && approvedFingerprint != plan.fingerprint) {
                return SyncRunResult(
                    SyncStatus.DELETION_REVIEW, workingBaseline, plan, "deletion_review"
                )
            }

            val totalBytes = plan.operations.asSequence()
                .filter { it.kind == SyncOperationKind.COPY }
                .sumOf { it.expectedSource?.size ?: 0L }
            var copiedBytes = 0L
            safeCallbacks.onProgress(SyncStatus.SYNCING, 0, plan.operations.size, 0, totalBytes)
            stage = "applying"
            side = null
            phase(stage)
            publishInvalidatedCaches(plan.operations)
            val roots = mapOf(SyncSide.LEFT to leftRoot, SyncSide.RIGHT to rightRoot)
            val expectedLeft = leftSnapshot.toMutableMap()
            val expectedRight = rightSnapshot.toMutableMap()

            for ((index, operation) in plan.operations.withIndex()) {
                safeCallbacks.checkCancelled()
                failureSourceSide = operation.sourceSide
                failureTargetSide = operation.side.takeIf { operation.sourceSide != null }
                side = operation.side.takeIf { operation.sourceSide == null }
                relativePath = operation.relativePath
                val targetRoot = roots.getValue(operation.side)
                val sourceRoot = operation.sourceSide?.let(roots::getValue)
                val operationStartedNanos = if (safeCallbacks.loggingEnabled) System.nanoTime() else 0L
                executeOperation(
                    operation, targetRoot, sourceRoot, safeCallbacks, totalBytes,
                    completedOperations = index,
                    totalOperations = plan.operations.size,
                    bytesCopied = { copiedBytes += it; copiedBytes },
                    sourceSnapshot = operation.sourceSide?.let { sourceSide ->
                        if (sourceSide == SyncSide.LEFT) leftSnapshot else rightSnapshot
                    }.orEmpty()
                )
                when (operation.kind) {
                    SyncOperationKind.COPY, SyncOperationKind.CREATE_DIRECTORY -> {
                        operation.expectedSource?.let { entry ->
                            workingBaseline[operation.relativePath] = entry
                            if (!entry.directory) {
                                val prefix = "${operation.relativePath}/"
                                workingBaseline.tailMap(prefix).keys
                                    .takeWhile { it.startsWith(prefix) }.toList()
                                    .forEach(workingBaseline::remove)
                            }
                            snapshotFor(operation.side, expectedLeft, expectedRight)[operation.relativePath] = entry
                        }
                    }
                    SyncOperationKind.DELETE -> {
                        workingBaseline.remove(operation.relativePath)
                        snapshotFor(operation.side, expectedLeft, expectedRight).remove(operation.relativePath)
                    }
                }
                val operationElapsed = if (operationStartedNanos == 0L) 0L
                    else (System.nanoTime() - operationStartedNanos) / 1_000_000
                safeCallbacks.onOperation(operation, operationElapsed)
                safeCallbacks.onCheckpoint(workingBaseline.toMap())
                safeCallbacks.onProgress(
                    SyncStatus.SYNCING, index + 1, plan.operations.size, copiedBytes, totalBytes
                )
            }

            safeCallbacks.checkCancelled()
            failureSourceSide = null
            failureTargetSide = null
            relativePath = ""
            stage = "recheck_left"
            side = SyncSide.LEFT
            val (rawFinalLeft, rawFinalRight) = scanBoth(leftRoot, rightRoot, finalCheck = true)
            val finalLeft = runPathNames.mapSnapshot(rawFinalLeft, SyncSide.LEFT)
            val finalRight = runPathNames.mapSnapshot(rawFinalRight, SyncSide.RIGHT)
            val leftChanged = finalLeft != expectedLeft
            val rightChanged = finalRight != expectedRight
            if (leftChanged || rightChanged) {
                stage = when {
                    leftChanged && !rightChanged -> "recheck_left"
                    rightChanged && !leftChanged -> "recheck_right"
                    else -> "recheck"
                }
                side = when {
                    leftChanged && !rightChanged -> SyncSide.LEFT
                    rightChanged && !leftChanged -> SyncSide.RIGHT
                    else -> null
                }
                val failure = SyncFailureDiagnostic.from(IOException("Sync plan changed"), stage, side, "")
                return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan, "plan_changed", failure)
            }
            val finalBaseline = finalLeft.keys.intersect(finalRight.keys).asSequence()
                .filter { finalLeft[it] == finalRight[it] }
                .associateWith { finalLeft.getValue(it) }
                .toSortedMap()
            safeCallbacks.onCheckpoint(finalBaseline)
            safeCallbacks.onProgress(
                SyncStatus.COMPLETE, plan.operations.size, plan.operations.size, copiedBytes, totalBytes
            )
            return SyncRunResult(SyncStatus.COMPLETE, finalBaseline, plan)
        } catch (_: CancellationException) {
            return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan, "cancelled")
        } catch (exception: SyncCallbackFailure) {
            return SyncRunResult(SyncStatus.ERROR, workingBaseline, plan, "callback_error",
                SyncFailureDiagnostic.from(exception.cause ?: exception, stage, side, relativePath,
                    failureSourceSide, failureTargetSide))
        } catch (exception: SyncRecoveryException) {
            return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan, "recovery_required",
                SyncFailureDiagnostic.from(exception, stage, side, relativePath,
                    failureSourceSide, failureTargetSide))
        } catch (exception: StaleSyncPlanException) {
            return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan, "plan_changed",
                SyncFailureDiagnostic.from(exception, stage, side, relativePath,
                    failureSourceSide, failureTargetSide))
        } catch (exception: SyncPathFailure) {
            val failureSide = exception.side ?: side
            val failurePath = exception.relativePath.ifBlank { relativePath }
            when (val cause = exception.unwrapSyncPathFailure()) {
                is CancellationException -> return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan, "cancelled")
                is SyncRecoveryException -> return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan,
                    "recovery_required", SyncFailureDiagnostic.from(exception, stage, failureSide, failurePath,
                        failureSourceSide, failureTargetSide))
                is StaleSyncPlanException -> return SyncRunResult(SyncStatus.PAUSED, workingBaseline, plan,
                    "plan_changed", SyncFailureDiagnostic.from(exception, stage, failureSide, failurePath,
                        failureSourceSide, failureTargetSide))
                is SyncCallbackFailure -> return SyncRunResult(SyncStatus.ERROR, workingBaseline, plan,
                    "callback_error", SyncFailureDiagnostic.from(cause.cause ?: cause, stage, failureSide, failurePath,
                        failureSourceSide, failureTargetSide))
                else -> {
                    val failure = SyncFailureDiagnostic.from(exception, stage, failureSide, failurePath,
                        failureSourceSide, failureTargetSide)
                    return SyncRunResult(SyncStatus.ERROR, workingBaseline, plan,
                        failure.taskErrorDetail, failure)
                }
            }
        } catch (exception: Exception) {
            val failure = SyncFailureDiagnostic.from(exception, stage, side, relativePath,
                failureSourceSide, failureTargetSide)
            return SyncRunResult(SyncStatus.ERROR, workingBaseline, plan, failure.taskErrorDetail, failure)
        }
    }

    private fun snapshotBytes(entries: Map<String, SyncEntry>): Long = entries.values.asSequence()
        .filterNot { it.directory }
        .fold(0L) { total, entry ->
            if (Long.MAX_VALUE - total < entry.size) Long.MAX_VALUE else total + entry.size
        }

    private fun saturatedEntryTotal(left: Int, right: Int): Int =
        if (Int.MAX_VALUE - left < right) Int.MAX_VALUE else left + right

    private fun saturatedByteTotal(left: Long, right: Long): Long =
        if (Long.MAX_VALUE - left < right) Long.MAX_VALUE else left + right

    private fun snapshotFor(
        side: SyncSide,
        left: MutableMap<String, SyncEntry>,
        right: MutableMap<String, SyncEntry>
    ): MutableMap<String, SyncEntry> = if (side == SyncSide.LEFT) left else right

    private fun executeOperation(
        operation: SyncOperation,
        targetRoot: Path,
        sourceRoot: Path?,
        callbacks: SyncCallbacks,
        totalBytes: Long,
        completedOperations: Int,
        totalOperations: Int,
        bytesCopied: (Long) -> Long,
        sourceSnapshot: Map<String, SyncEntry>
    ) {
        validateStableRoot(targetRoot)
        val target = SyncScanner.pathFor(targetRoot, operation.relativePath)
        val expectedTarget = operation.expectedTarget
        revalidate(targetRoot, target, expectedTarget, callbacks, operation.side)

        when (operation.kind) {
            SyncOperationKind.DELETE -> deleteVerified(
                targetRoot, target, expectedTarget!!,
                sourceRoot ?: throw StaleSyncPlanException(), operation.relativePath, callbacks,
                operation.replacementSourcePath, operation.expectedSource, sourceSnapshot,
                operation.sourceSide, operation.resolutionPreparation,
                operation.side
            )
            SyncOperationKind.CREATE_DIRECTORY -> {
                val source = sourceRoot ?: throw StaleSyncPlanException()
                validateStableRoot(source)
                val sourcePath = SyncScanner.pathFor(source, operation.relativePath)
                revalidate(source, sourcePath, operation.expectedSource, callbacks, operation.sourceSide)
                revalidate(targetRoot, target, null, callbacks, operation.side)
                val parent = target.parent ?: throw StaleSyncPlanException()
                SyncScanner.validateAncestors(targetRoot, parent, includeLeaf = true)
                Files.createDirectory(target)
                FileChangeNotifications.changed(target)
                verifyEntry(target, operation.expectedSource!!, callbacks)
            }
            SyncOperationKind.COPY -> {
                val source = sourceRoot ?: throw StaleSyncPlanException()
                validateStableRoot(source)
                val sourcePath = SyncScanner.pathFor(source, operation.relativePath)
                val expectedSource = operation.expectedSource ?: throw StaleSyncPlanException()
                revalidate(source, sourcePath, expectedSource, callbacks, operation.sourceSide)
                copyWithBackup(
                    source, sourcePath, targetRoot, target, expectedSource, expectedTarget,
                    callbacks, totalBytes, completedOperations, totalOperations, bytesCopied,
                    side = operation.side, sourceSide = operation.sourceSide,
                    relativePath = operation.relativePath
                )
            }
        }
    }

    private fun copyWithBackup(
        sourceRoot: Path,
        source: Path,
        targetRoot: Path,
        target: Path,
        expectedSource: SyncEntry,
        expectedTarget: SyncEntry?,
        callbacks: SyncCallbacks,
        totalBytes: Long,
        completedOperations: Int,
        totalOperations: Int,
        bytesCopied: (Long) -> Long,
        side: SyncSide,
        sourceSide: SyncSide?,
        relativePath: String,
        sourceRelativePath: String = relativePath,
        allowServerHash: Boolean = true
    ) {
        if (expectedSource.directory) throw StaleSyncPlanException()
        val parent = target.parent ?: throw StaleSyncPlanException()
        SyncScanner.validateAncestors(targetRoot, parent, includeLeaf = true)
        val token = UUID.randomUUID().toString()
        val stage = parent.resolve("$RESERVED_PREFIX$token.stage")
        val backup = parent.resolve("$RESERVED_PREFIX$token.backup")
        val journalRelativePath = relativePathOf(targetRoot, target)
        val journalSourceRelativePath = relativePathOf(sourceRoot, source)
        if (readEntryIfMissing(stage, callbacks) != null || readEntryIfMissing(backup, callbacks) != null) {
            throw SyncRecoveryException()
        }

        var journal = SyncRecoveryJournal(
            id = token,
            kind = SyncRecoveryKind.COPY,
            side = side,
            relativePath = journalRelativePath,
            sourceSide = sourceSide,
            sourceRelativePath = journalSourceRelativePath,
            sourceRootUri = sourceRoot.toUri().toString(),
            targetRootUri = targetRoot.toUri().toString(),
            stageRelativePath = relativePathOf(targetRoot, stage),
            backupRelativePath = relativePathOf(targetRoot, backup),
            expectedSource = expectedSource,
            expectedTarget = expectedTarget,
            expectedSourceSha256 = expectedSource.digest,
            expectedTargetSha256 = expectedTarget?.let {
                if (it.directory) SyncRecoveryEngine.emptyDirectorySha256() else it.digest
            },
            phase = SyncRecoveryPhase.PREPARED
        )
        callbacks.onRecoveryJournal(journal)
        fun setPhase(phase: SyncRecoveryPhase) {
            journal = journal.copy(phase = phase)
            callbacks.onRecoveryJournal(journal)
        }

        var stageCreated = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            var fileBytes = 0L
            val requestServerHash = allowServerHash && isNextcloudUploadHashEligible(stage)
            val uploadReceipt = AtomicReference<DavUploadReceipt?>()
            setPhase(SyncRecoveryPhase.STAGING)
            source.newInputStream(LinkOption.NOFOLLOW_LINKS as OpenOption).use { input ->
                val output = if (requestServerHash) {
                    WebDavFileSystemProvider.newOutputStreamWithReceipt(
                        stage as WebDavPath,
                        true,
                        uploadReceipt::set,
                        StandardOpenOption.CREATE_NEW,
                        StandardOpenOption.WRITE
                    )
                } else {
                    Files.newOutputStream(stage, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                }
                output.use { stageOutput ->
                    stageCreated = true
                    while (true) {
                        callbacks.checkCancelled()
                        val count = input.read(buffer)
                        if (count == -1) break
                        stageOutput.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                        fileBytes += count
                        callbacks.onProgress(
                            SyncStatus.SYNCING,
                            completedOperations,
                            totalOperations,
                            bytesCopied(count.toLong()),
                            totalBytes
                        )
                    }
                }
            }
            val copiedDigest = digest.digest().toHexString().lowercase(Locale.ROOT)
            if (fileBytes != expectedSource.size || copiedDigest != expectedSource.digest) {
                throw StaleSyncPlanException()
            }
            val receipt = uploadReceipt.get()
            if (receipt?.sha256 != null && receipt.sha256 != copiedDigest) {
                throw IOException("Server upload checksum does not match the copied content")
            }
            setPhase(SyncRecoveryPhase.STAGED)

            // Reprove every read-only prerequisite after a broken response. The staged upload
            // and all journal transitions and file mutations stay outside this retry boundary.
            SyncRecoveryReadRetry.run(callbacks) {
                callbacks.checkCancelled()
                validateStableRoot(sourceRoot)
                validateStableRoot(targetRoot)
                revalidate(sourceRoot, source, expectedSource, callbacks)
                revalidate(targetRoot, target, expectedTarget, callbacks)
                if (!isStageVerifiedByReceipt(stage, expectedSource, receipt, targetRoot, callbacks)) {
                    verifyEntry(stage, expectedSource, callbacks)
                }
                if (expectedTarget != null) {
                    revalidate(targetRoot, target, expectedTarget, callbacks)
                }
            }

            var backupCreated = false
            if (expectedTarget != null) {
                setPhase(SyncRecoveryPhase.CAPTURING_TARGET)
                moveNoReplace(target, backup)
                backupCreated = true
                try {
                    verifyEntry(backup, expectedTarget, callbacks)
                    setPhase(SyncRecoveryPhase.BACKUP_CAPTURED)
                } catch (exception: Exception) {
                    throw SyncRecoveryException(exception)
                }
            }

            try {
                revalidate(targetRoot, target, null, callbacks)
                setPhase(SyncRecoveryPhase.PUBLISHING)
                moveNoReplace(stage, target)
            } catch (e: Exception) {
                if (backupCreated) restoreBackupIfSafe(
                    targetRoot, target, backup, expectedTarget!!, callbacks, ::setPhase
                )
                throw e
            }

            try {
                verifyEntry(target, expectedSource, callbacks)
                setPhase(SyncRecoveryPhase.PUBLISHED)
            } catch (exception: Exception) {
                throw SyncRecoveryException(exception)
            }

            if (backupCreated) {
                try {
                    verifyEntry(backup, expectedTarget!!, callbacks)
                    setPhase(SyncRecoveryPhase.CLEANING_BACKUP)
                    backup.delete()
                    if (readEntryIfMissing(backup, callbacks) != null) throw SyncRecoveryException()
                } catch (exception: Exception) {
                    throw SyncRecoveryException(exception)
                }
            }
            if (readEntryIfMissing(stage, callbacks) == null &&
                (expectedTarget == null || readEntryIfMissing(backup, callbacks) == null)
            ) callbacks.onRecoveryFinished(journal.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncRecoveryException) {
            throw e
        } catch (e: Exception) {
            // A stage file is intentionally retained after an ambiguous transfer failure. The
            // next scan will pause instead of accidentally syncing that recovery artifact.
            if (stageCreated) throw SyncRecoveryException(e)
            throw e
        }
    }

    private fun isStageVerifiedByReceipt(
        stage: Path,
        expectedSource: SyncEntry,
        receipt: DavUploadReceipt?,
        targetRoot: Path,
        callbacks: SyncCallbacks
    ): Boolean {
        if (receipt?.sha256 == null || receipt.strongEntityTag == null) return false
        val webDavStage = stage as? WebDavPath ?: return false
        SyncScanner.validateAncestors(targetRoot, stage, includeLeaf = false)
        callbacks.checkCancelled()
        val attributes = try {
            WebDavDirectorySnapshot.readFreshFileAttributes(webDavStage)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (_: Exception) {
            return false
        }
        return attributes.isRegularFile && !attributes.isSymbolicLink &&
            attributes.size() == expectedSource.size &&
            attributes.strongEntityTag == receipt.strongEntityTag
    }

    private fun restoreBackupIfSafe(
        root: Path,
        target: Path,
        backup: Path,
        expectedBackup: SyncEntry,
        callbacks: SyncCallbacks,
        setPhase: (SyncRecoveryPhase) -> Unit
    ) {
        try {
            if (readEntryIfMissing(target, callbacks) == null) {
                verifyEntry(backup, expectedBackup, callbacks)
                validateStableRoot(root)
                SyncScanner.validateAncestors(root, target.parent ?: throw StaleSyncPlanException(), true)
                setPhase(SyncRecoveryPhase.ROLLING_BACK)
                moveNoReplace(backup, target)
                verifyEntry(target, expectedBackup, callbacks)
            }
        } catch (_: Exception) {
            // Preserve the backup when a safe rollback cannot be proven.
        }
    }

    private fun deleteVerified(
        root: Path,
        target: Path,
        expected: SyncEntry,
        sourceRoot: Path,
        relativePath: String,
        callbacks: SyncCallbacks,
        replacementSourcePath: String? = null,
        expectedReplacementSource: SyncEntry? = null,
        sourceSnapshot: Map<String, SyncEntry> = emptyMap(),
        sourceSide: SyncSide? = null,
        resolutionPreparation: Boolean = false,
        targetSide: SyncSide
    ) {
        revalidate(root, target, expected, callbacks)
        validateStableRoot(root)
        if (replacementSourcePath == null) {
            if (resolutionPreparation) {
                assertSourceMissingForResolution(sourceRoot, relativePath, sourceSnapshot, callbacks)
            } else {
                assertSourceMissing(sourceRoot, relativePath, callbacks)
            }
        } else {
            val expectedSource = expectedReplacementSource ?: throw StaleSyncPlanException()
            assertReplacementSourceUnchanged(sourceRoot, replacementSourcePath, expectedSource,
                sourceSnapshot, sourceSide, callbacks)
        }
        SyncScanner.validateAncestors(root, target.parent ?: throw StaleSyncPlanException(), true)

        val token = UUID.randomUUID().toString()
        val backup = target.parent!!.resolve("$RESERVED_PREFIX$token.backup")
        val journalRelativePath = relativePathOf(root, target)
        val journalSourceRelativePath = physicalRelativePath(sourceRoot,
            replacementSourcePath ?: relativePath)
        if (readEntryIfMissing(backup, callbacks) != null) throw SyncRecoveryException()
        var journal = SyncRecoveryJournal(
            id = token,
            kind = SyncRecoveryKind.DELETE,
            side = targetSide,
            relativePath = journalRelativePath,
            sourceSide = sourceSide,
            sourceRelativePath = journalSourceRelativePath,
            sourceRootUri = sourceRoot.toUri().toString(),
            targetRootUri = root.toUri().toString(),
            backupRelativePath = relativePathOf(root, backup),
            expectedSource = expectedReplacementSource,
            expectedTarget = expected,
            expectedSourceSha256 = expectedReplacementSource?.let {
                if (!it.directory) it.digest else {
                    val hashPath = replacementSourcePath ?: relativePath
                    val hashSnapshot = if (isNextcloudPath(sourceRoot)) {
                        SyncPathNames.validateCanonicalPaths(sourceSnapshot, "replacement source snapshot")
                        sourceSnapshot.entries.associate { (path, entry) ->
                            physicalRelativePath(sourceRoot, path) to entry
                        }
                    } else sourceSnapshot
                    SyncRecoveryEngine.snapshotSubtreeSha256(
                        physicalRelativePath(sourceRoot, hashPath), hashSnapshot
                    )
                }
            },
            expectedTargetSha256 = if (expected.directory) {
                SyncRecoveryEngine.emptyDirectorySha256()
            } else expected.digest,
            phase = SyncRecoveryPhase.PREPARED
        )
        callbacks.onRecoveryJournal(journal)
        fun setPhase(phase: SyncRecoveryPhase) {
            journal = journal.copy(phase = phase)
            callbacks.onRecoveryJournal(journal)
        }
        var backupCreated = false
        var captured: SyncEntry? = null
        try {
            try {
                setPhase(SyncRecoveryPhase.CAPTURING_TARGET)
                moveNoReplace(target, backup)
            } catch (_: NoSuchFileException) {
                throw StaleSyncPlanException()
            }
            backupCreated = true
            captured = SyncScanner.readEntry(backup, callbacks) ?: throw SyncRecoveryException()
            if (captured != expected) {
                restoreCapturedOrPause(root, target, backup, captured, journal, callbacks, ::setPhase)
                backupCreated = false
                throw StaleSyncPlanException()
            }
            if (expected.directory && !isDirectoryEmpty(backup)) {
                restoreCapturedOrPause(root, target, backup, captured, journal, callbacks, ::setPhase)
                backupCreated = false
                throw StaleSyncPlanException()
            }
            setPhase(SyncRecoveryPhase.BACKUP_CAPTURED)

            // Check the source again after capture to narrow the race with a newly-created file.
            if (replacementSourcePath == null) {
                if (resolutionPreparation) {
                    assertSourceMissingForResolution(sourceRoot, relativePath, sourceSnapshot, callbacks)
                } else {
                    assertSourceMissing(sourceRoot, relativePath, callbacks)
                }
            } else {
                assertReplacementSourceUnchanged(sourceRoot, replacementSourcePath,
                    expectedReplacementSource ?: throw StaleSyncPlanException(), sourceSnapshot,
                    sourceSide, callbacks)
            }
            if (readEntryIfMissing(target, callbacks) != null) {
                // A replacement at the original name belongs to the outside writer. Keep both
                // it and our captured backup for explicit recovery.
                throw SyncRecoveryException()
            }
            verifyEntry(backup, expected, callbacks)
            if (expected.directory && !isDirectoryEmpty(backup)) throw SyncRecoveryException()
            if (readEntryIfMissing(target, callbacks) != null) throw SyncRecoveryException()
            setPhase(SyncRecoveryPhase.CLEANING_BACKUP)
            backup.delete()
            if (readEntryIfMissing(backup, callbacks) != null) throw SyncRecoveryException()
            backupCreated = false
            callbacks.onRecoveryFinished(journal.id)
        } catch (e: CancellationException) {
            if (backupCreated) restoreCapturedOrPause(root, target, backup, captured, journal, callbacks, ::setPhase)
            throw e
        } catch (e: StaleSyncPlanException) {
            if (backupCreated) restoreCapturedOrPause(root, target, backup, captured, journal, callbacks, ::setPhase)
            throw e
        } catch (e: SyncRecoveryException) {
            throw e
        } catch (e: Exception) {
            if (backupCreated) restoreCapturedOrPause(root, target, backup, captured, journal, callbacks, ::setPhase)
            throw e
        }
    }

    private fun assertReplacementSourceUnchanged(
        root: Path,
        relativePath: String,
        expectedRoot: SyncEntry,
        capturedSnapshot: Map<String, SyncEntry>,
        side: SyncSide?,
        callbacks: SyncCallbacks
    ) {
        validateStableRoot(root)
        if (isNextcloudPath(root)) {
            SyncPathNames.validateCanonicalPaths(capturedSnapshot, "captured replacement source snapshot")
        }
        val expectedSubtree = capturedSnapshot.filterKeys {
            it == relativePath || SyncPlanner.isDescendant(it, relativePath)
        }.mapKeys { (path, _) -> physicalRelativePath(root, path) }
        val physicalRootRelativePath = physicalRelativePath(root, relativePath)
        if (expectedSubtree[physicalRootRelativePath] != expectedRoot) throw StaleSyncPlanException()
        val sourcePath = SyncScanner.pathFor(root, relativePath)
        SyncScanner.validateAncestors(root, sourcePath, includeLeaf = true)
        val currentRoot = SyncScanner.readEntry(sourcePath, callbacks) ?: throw StaleSyncPlanException()
        if (currentRoot != expectedRoot) throw StaleSyncPlanException()
        val current = if (expectedRoot.directory) {
            val scanned = SyncScanner.scan(sourcePath, callbacks, side)
            if (isNextcloudPath(root)) {
                SyncPathNames.validateCanonicalPaths(scanned, "replacement source subtree")
            }
            buildMap {
                put(physicalRootRelativePath, currentRoot)
                for ((path, entry) in scanned) {
                    put("$physicalRootRelativePath/$path", entry)
                }
            }
        } else {
            mapOf(physicalRootRelativePath to currentRoot)
        }
        if (current != expectedSubtree) throw StaleSyncPlanException()
    }

    private fun assertSourceMissing(root: Path, relativePath: String, callbacks: SyncCallbacks) {
        validateStableRoot(root)
        val segments = relativePath.split('/')
        for (index in segments.dropLast(1).indices) {
            val current = SyncScanner.pathFor(root, segments.take(index + 1).joinToString("/"))
            val attributes = try {
                readNoFollow(current)
            } catch (_: NoSuchFileException) {
                return
            }
            if (attributes.isSymbolicLink || attributes.isOther) throw IOException("Unsafe sync path")
            if (!attributes.isDirectory) throw StaleSyncPlanException()
        }
        val source = SyncScanner.pathFor(root, relativePath)
        if (readEntryIfMissing(source, callbacks) != null) throw StaleSyncPlanException()
    }

    /** Allows missing descendants beneath a captured file chosen for a file/directory replacement. */
    private fun assertSourceMissingForResolution(
        root: Path,
        relativePath: String,
        capturedSnapshot: Map<String, SyncEntry>,
        callbacks: SyncCallbacks
    ) {
        validateStableRoot(root)
        val segments = relativePath.split('/')
        for (index in segments.dropLast(1).indices) {
            val current = SyncScanner.pathFor(root, segments.take(index + 1).joinToString("/"))
            val attributes = try {
                readNoFollow(current)
            } catch (_: NoSuchFileException) {
                return
            }
            if (attributes.isSymbolicLink || attributes.isOther) throw IOException("Unsafe sync path")
            if (!attributes.isDirectory) {
                val ancestor = segments.take(index + 1).joinToString("/")
                val expected = capturedSnapshot[ancestor]
                if (expected == null || expected.directory ||
                    readEntryIfMissing(current, callbacks) != expected
                ) throw StaleSyncPlanException()
                return
            }
        }
        val source = SyncScanner.pathFor(root, relativePath)
        if (readEntryIfMissing(source, callbacks) != null) throw StaleSyncPlanException()
    }

    private fun isDirectoryEmpty(path: Path): Boolean {
        val stream = path.newDirectoryStream()
        try {
            return !stream.iterator().hasNext()
        } finally {
            stream.close()
        }
    }

    private fun restoreCapturedOrPause(
        root: Path,
        target: Path,
        backup: Path,
        captured: SyncEntry?,
        journal: SyncRecoveryJournal,
        callbacks: SyncCallbacks,
        setPhase: (SyncRecoveryPhase) -> Unit
    ) {
        val entry = captured ?: throw SyncRecoveryException()
        setPhase(SyncRecoveryPhase.ROLLING_BACK)
        if (!restoreCaptured(root, target, backup, entry, callbacks)) throw SyncRecoveryException()
        callbacks.onRecoveryFinished(journal.id)
    }

    private fun restoreCaptured(
        root: Path,
        target: Path,
        backup: Path,
        captured: SyncEntry,
        callbacks: SyncCallbacks
    ): Boolean {
        return try {
            if (readEntryIfMissing(target, callbacks) != null) return false
            if (SyncScanner.readEntry(backup, callbacks) != captured) return false
            if (captured.directory && !isDirectoryEmpty(backup)) return false
            validateStableRoot(root)
            SyncScanner.validateAncestors(root, target.parent ?: return false, includeLeaf = true)
            moveNoReplace(backup, target)
            SyncScanner.readEntry(target, callbacks) == captured && readEntryIfMissing(backup, callbacks) == null
        } catch (_: Exception) {
            false
        }
    }

    private fun revalidate(
        root: Path,
        path: Path,
        expected: SyncEntry?,
        callbacks: SyncCallbacks,
        side: SyncSide? = null
    ) {
        // readEntry performs the no-follow leaf checks. Validate parents separately so a
        // missing leaf is reported as a changed plan rather than an unattributed I/O error.
        SyncScanner.validateAncestors(root, path, includeLeaf = false)
        val current = readEntryIfMissing(path, callbacks)
        if (current != expected) {
            val change = when {
                expected == null -> SyncEntryChange.APPEARED
                current == null -> SyncEntryChange.DISAPPEARED
                current.directory != expected.directory -> SyncEntryChange.TYPE
                current.size != expected.size -> SyncEntryChange.SIZE
                else -> SyncEntryChange.CONTENT
            }
            throw StaleSyncPlanException(side, change)
        }
    }

    private fun verifyEntry(path: Path, expected: SyncEntry, callbacks: SyncCallbacks) {
        val attributes = readNoFollow(path)
        if (attributes.isSymbolicLink || attributes.isOther ||
            (expected.directory && !attributes.isDirectory) ||
            (!expected.directory && !attributes.isRegularFile)
        ) throw StaleSyncPlanException()
        val actual = SyncScanner.readEntry(path, callbacks) ?: throw StaleSyncPlanException()
        if (actual != expected) throw StaleSyncPlanException()
    }

    private fun readEntryIfMissing(path: Path, callbacks: SyncCallbacks): SyncEntry? =
        try {
            SyncScanner.readEntry(path, callbacks)
        } catch (_: NoSuchFileException) {
            null
        }

    private fun validateStableRoot(root: Path) {
        if (SyncScanner.validateRoot(root) != root) throw StaleSyncPlanException()
    }

    private fun readNoFollow(path: Path): BasicFileAttributes =
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)

    private fun moveNoReplace(source: Path, target: Path) {
        val linuxSource = source as? LinuxPath
        val linuxTarget = target as? LinuxPath
        if (linuxSource != null && linuxTarget != null &&
            linuxSource.fileSystem == linuxTarget.fileSystem
        ) {
            try {
                Syscall.renameNoReplace(linuxSource.toByteString(), linuxTarget.toByteString())
                FileChangeNotifications.removed(source)
                FileChangeNotifications.changed(target)
            } catch (e: SyscallException) {
                throw e.toFileSystemException(source.toString(), target.toString())
            }
        } else {
            source.moveTo(target)
        }
    }

    private fun relativePathOf(root: Path, path: Path): String {
        val normalizedRoot = root.normalize()
        val normalizedPath = path.normalize()
        if (normalizedPath == normalizedRoot || !normalizedPath.startsWith(normalizedRoot)) {
            throw IOException("Invalid sync recovery path")
        }
        val relative = normalizedRoot.relativize(normalizedPath)
        return (0 until relative.nameCount).joinToString("/") { index ->
            SyncScanner.nameOf(normalizedRoot.resolve(relative.subpath(0, index + 1)))
        }
    }

    private fun physicalRelativePath(root: Path, relativePath: String): String =
        relativePathOf(root, SyncScanner.pathFor(root, relativePath))

    private fun overlap(left: Path, right: Path): Boolean {
        val leftDocument = left as? DocumentPath
        val rightDocument = right as? DocumentPath
        if (leftDocument != null || rightDocument != null) {
            if (leftDocument != null && rightDocument != null) {
                if (leftDocument.treeUri != rightDocument.treeUri) return true
                val normalizedLeft = left.normalize()
                val normalizedRight = right.normalize()
                return normalizedLeft.startsWith(normalizedRight) ||
                    normalizedRight.startsWith(normalizedLeft)
            }
            val other = if (leftDocument != null) right else left
            // SAF document IDs are opaque; don't guess that a provider path is disjoint from a
            // Linux folder. Clearly remote protocols have independent namespaces.
            return !(other.isSftpPath || other.isWebDavPath)
        }
        if (left.fileSystem == right.fileSystem && (left.startsWith(right) || right.startsWith(left))) {
            return true
        }
        val leftIdentity = uriIdentity(left.toUri()) ?: return false
        val rightIdentity = uriIdentity(right.toUri()) ?: return false
        if (leftIdentity.scheme != rightIdentity.scheme ||
            leftIdentity.authority != rightIdentity.authority ||
            leftIdentity.resource != rightIdentity.resource
        ) return false
        return isPathPrefix(leftIdentity.path, rightIdentity.path) ||
            isPathPrefix(rightIdentity.path, leftIdentity.path)
    }

    private fun uriIdentity(uri: URI): UriIdentity? {
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host?.lowercase()
        val port = when {
            uri.port == defaultPort(scheme) -> -1
            else -> uri.port
        }
        val authority = if (host != null) {
            // Credentials do not partition a remote filesystem namespace. Treat paths reached
            // through different accounts on one endpoint as potentially overlapping.
            "$host${if (port == -1) "" else ":$port"}"
        } else {
            uri.rawAuthority?.lowercase() ?: ""
        }
        return when (scheme) {
            "document" -> {
                // A document URI stores its tree URI in the URI path and the document-relative
                // path in the query. URI.path/query expose decoded values; rawQuery would make
                // escaped filename bytes compare differently from DocumentPath segments.
                UriIdentity(
                    scheme, "", uri.path.orEmpty().removePrefix("/"),
                    uri.query.orEmpty().split('/').filter(String::isNotEmpty)
                )
            }
            "content" -> UriIdentity(
                scheme, authority, uri.path.orEmpty(),
                uri.query.orEmpty().split('/').filter(String::isNotEmpty)
            )
            else -> UriIdentity(
                scheme, authority, "", uri.path.orEmpty().split('/').filter(String::isNotEmpty)
            )
        }
    }

    private fun isPathPrefix(prefix: List<String>, path: List<String>): Boolean =
        prefix.size <= path.size && prefix.indices.all { prefix[it] == path[it] }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "http" -> 80
        "https" -> 443
        "dav" -> 80
        "davs" -> 443
        "ftp" -> 21
        "sftp" -> 22
        else -> -1
    }

    private data class UriIdentity(
        val scheme: String,
        val authority: String,
        val resource: String,
        val path: List<String>
    )

    private val EMPTY_PLAN = SyncPlan(emptyList(), emptyList(), false, "")
    private val RECOVERY_CAPTURE_NAME = Regex(
        "^\\.materialfiles-sync-[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.backup$"
    )
    private const val RESERVED_PREFIX = ".materialfiles-sync-"
    private const val COPY_BUFFER_SIZE = 64 * 1024
}
