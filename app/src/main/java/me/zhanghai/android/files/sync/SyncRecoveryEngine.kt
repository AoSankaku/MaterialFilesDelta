package me.zhanghai.android.files.sync

import java.io.IOException
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java8.nio.file.DirectoryStream
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.webdav.WebDavDirectorySnapshot
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.provider.webdav.strongEntityTag
import me.zhanghai.android.files.storage.isNextcloudPath

/**
 * Discovers and resolves interrupted sync transactions. Every comparison is a fresh, uncached
 * read; journal phases are included for display/fingerprinting but never establish file identity.
 */
internal object SyncRecoveryEngine {
    private data class Roots(val left: Path, val right: Path) {
        fun get(side: SyncSide): Path = if (side == SyncSide.LEFT) left else right
        fun other(side: SyncSide): SyncSide = if (side == SyncSide.LEFT) SyncSide.RIGHT else SyncSide.LEFT
    }

    private data class Child(val path: Path, val attributes: BasicFileAttributes)
    private data class DirectoryListing(
        val attributes: BasicFileAttributes,
        val children: Map<String, Child>
    )
    private data class RootInventory(
        val attributes: MutableMap<String, BasicFileAttributes>,
        val children: MutableMap<String, Set<String>>
    )
    private data class ArtifactGroup(
        val token: String?,
        val side: SyncSide,
        val parent: String,
        var stage: String? = null,
        var backup: String? = null,
        var unknown: String? = null
    )
    private data class TreeResult(
        val entry: SyncEntry,
        val sha256: String
    )

    fun discover(
        task: SyncTask,
        journals: List<SyncRecoveryJournal>,
        baseline: Map<String, SyncEntry> = emptyMap(),
        callbacks: SyncCallbacks = RecoveryCallbacks,
        onItems: (List<SyncRecoveryItem>) -> Unit = {},
        onProgress: (SyncRecoveryProgress) -> Unit = {}
    ): List<SyncRecoveryItem> = SyncRecoveryReadRetry.run(callbacks) {
        discoverOnce(task, journals, baseline, callbacks, onItems, onProgress)
    }

    private fun discoverOnce(
        task: SyncTask,
        journals: List<SyncRecoveryJournal>,
        baseline: Map<String, SyncEntry>,
        callbacks: SyncCallbacks,
        onItems: (List<SyncRecoveryItem>) -> Unit,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): List<SyncRecoveryItem> {
        callbacks.checkCancelled()
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.WAITING))
        val rawRoots = rawRoots(task)
        val normalizedJournals = journals.map { normalizeJournalPaths(it, rawRoots) }
        normalizedJournals.forEach { validateJournalTaskBinding(it, rawRoots) }
        if (SyncRunner.rootsOverlap(rawRoots.left, rawRoots.right)) throw IOException("Sync roots overlap")

        val inventories = mapOf(
            SyncSide.LEFT to RootInventory(LinkedHashMap(), linkedMapOf("" to emptySet())),
            SyncSide.RIGHT to RootInventory(LinkedHashMap(), linkedMapOf("" to emptySet()))
        )
        val artifacts = LinkedHashMap<String, ArtifactGroup>()

        fun publishItems(): List<SyncRecoveryItem> {
            val remainingArtifacts = artifacts.values.toMutableList()
            val result = LinkedHashMap<String, SyncRecoveryItem>()

            for (journal in normalizedJournals) {
                callbacks.checkCancelled()
                val parent = parentPath(journal.relativePath)
                val recordedArtifactPaths = listOfNotNull(
                    journal.stageRelativePath,
                    journal.backupRelativePath,
                    journal.cleanupRelativePath,
                    journal.cleanupCaptureRelativePath
                ).toSet()
                val matching = remainingArtifacts.firstOrNull {
                    val stageCompatible = journal.stageRelativePath == null || it.stage == null ||
                        it.stage == journal.stageRelativePath
                    val backupCompatible = journal.backupRelativePath == null || it.backup == null ||
                        it.backup == journal.backupRelativePath
                    val sameRecordedArtifact = (journal.stageRelativePath != null &&
                        it.stage == journal.stageRelativePath) || (journal.backupRelativePath != null &&
                        it.backup == journal.backupRelativePath)
                    it.side == journal.side && it.parent == parent && stageCompatible && backupCompatible &&
                        (sameRecordedArtifact || it.token == journal.id && it.stage == null && it.backup == null)
                }
                // A cleanup capture has its own UUID. Claim every exact path recorded by this journal,
                // rather than leaving the capture as a second, unmapped legacy recovery row.
                remainingArtifacts.removeAll { artifact ->
                    artifact.side == journal.side && artifact.parent == parent &&
                        (artifact.stage in recordedArtifactPaths || artifact.backup in recordedArtifactPaths ||
                            artifact.unknown in recordedArtifactPaths) || artifact == matching
                }
                result[journal.id] = SyncRecoveryItem(
                    id = journal.id,
                    side = journal.side,
                    parentRelativePath = parent,
                    targetRelativePath = journal.relativePath,
                    stageRelativePath = journal.stageRelativePath ?: matching?.stage,
                    backupRelativePath = journal.backupRelativePath ?: matching?.backup,
                    journal = journal,
                    candidateTargetPaths = candidates(parent, inventories, baseline)
                )
            }

            for (artifact in remainingArtifacts) {
                callbacks.checkCancelled()
                val path = artifact.unknown
                val id = artifact.token?.let { "legacy:${artifact.side}:${artifact.parent}:$it" }
                    ?: "legacy-unknown:${artifact.side}:${path.orEmpty()}"
                result[id] = SyncRecoveryItem(
                    id = id,
                    side = artifact.side,
                    parentRelativePath = artifact.parent,
                    targetRelativePath = null,
                    stageRelativePath = artifact.stage ?: path,
                    backupRelativePath = artifact.backup,
                    journal = null,
                    candidateTargetPaths = candidates(artifact.parent, inventories, baseline)
                )
            }
            val snapshot = result.values.sortedWith(
                compareBy<SyncRecoveryItem>({ it.side.name }, { it.parentRelativePath }, { it.id })
            )
            onItems(snapshot)
            return snapshot
        }

        // Durable rows can be rendered before any provider-backed root validation or listing.
        publishItems()
        val validatedRoots = mutableMapOf<SyncSide, Path>()
        var firstFailure: Exception? = null
        for (side in listOf(SyncSide.LEFT, SyncSide.RIGHT)) {
            // Continue metadata-only inspection on the other side after one provider fails. A
            // partial snapshot remains visible, but the recorded failure still prevents success.
            try {
                val root = discoveryRoot(side, rawRoots.get(side), callbacks, onProgress)
                validatedRoots[side] = root
                walkMetadata(root, side, inventories.getValue(side), callbacks,
                    onProgress = { relativePath, visited ->
                        onProgress(SyncRecoveryProgress(SyncRecoveryStage.DISCOVERING, side, relativePath,
                            discoveredEntries = visited))
                    },
                    onDirectory = { relativePath, listing ->
                        for (artifact in discoverArtifactsInDirectory(side, relativePath, listing)) {
                            val key = artifactKey(artifact)
                            artifacts[key] = artifacts[key]?.let { mergeArtifacts(it, artifact) } ?: artifact
                        }
                        if (normalizedJournals.any { parentPath(it.relativePath) == relativePath } ||
                            artifacts.values.any { it.parent == relativePath }
                        ) publishItems()
                    })
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: InterruptedIOException) {
                throw exception
            } catch (exception: Exception) {
                if (firstFailure == null) firstFailure = exception
            }
        }
        firstFailure?.let { throw it }
        val roots = Roots(validatedRoots.getValue(SyncSide.LEFT), validatedRoots.getValue(SyncSide.RIGHT))
        if (SyncRunner.rootsOverlap(roots.left, roots.right)) throw IOException("Sync roots overlap")
        normalizedJournals.forEach { validateJournalBinding(it, roots) }
        return publishItems()
    }

    /** Rebuild one row from the current journal and just its artifact parent directories. */
    internal fun refreshItem(
        task: SyncTask,
        item: SyncRecoveryItem,
        journals: List<SyncRecoveryJournal>,
        baseline: Map<String, SyncEntry>,
        callbacks: SyncCallbacks = RecoveryCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit = {},
        targetRelativePath: String? = null
    ): SyncRecoveryItem = SyncRecoveryReadRetry.run(callbacks) {
        refreshItemOnce(task, item, journals, baseline, callbacks, onProgress, targetRelativePath)
    }

    private fun refreshItemOnce(
        task: SyncTask,
        item: SyncRecoveryItem,
        journals: List<SyncRecoveryJournal>,
        baseline: Map<String, SyncEntry>,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit,
        targetRelativePath: String?
    ): SyncRecoveryItem {
        callbacks.checkCancelled()
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.WAITING, item.side, item.parentRelativePath))
        val mapped = item.journal != null || targetRelativePath != null
        val roots = if (mapped) roots(task, callbacks, onProgress) else
            rootsForReadOnlyArtifact(task, item.side, callbacks, onProgress)
        val normalizedItem = normalizeItemPaths(item, roots)
        val normalizedJournals = journals.map { normalizeJournalPaths(it, roots) }
        val inventories = mapOf(
            SyncSide.LEFT to RootInventory(LinkedHashMap(), linkedMapOf("" to emptySet())),
            SyncSide.RIGHT to RootInventory(LinkedHashMap(), linkedMapOf("" to emptySet()))
        )
        // Candidate discovery reads only the two selected parent directories. A missing sibling
        // directory is valid; other I/O failures are kept visible with their side and path.
        for (side in if (mapped) listOf(SyncSide.LEFT, SyncSide.RIGHT) else listOf(normalizedItem.side)) {
            val parentForSide = if (side == normalizedItem.side) normalizedItem.parentRelativePath
                else item.parentRelativePath
            readParentInventory(roots.get(side), side, parentForSide, inventories.getValue(side),
                callbacks, onProgress, allowMissing = true)
            if (parentForSide != normalizedItem.parentRelativePath) {
                inventories.getValue(side).children[normalizedItem.parentRelativePath] =
                    inventories.getValue(side).children[parentForSide].orEmpty()
            }
        }
        val current = if (normalizedItem.journal != null) {
            val journal = normalizedJournals.singleOrNull { it.id == normalizedItem.id }
                ?: throw IOException("Recovery journal is no longer available")
            if (journal != normalizedItem.journal) throw IOException("Recovery journal changed")
            validateJournalBinding(journal, roots)
            val artifacts = discoverArtifactsInInventory(journal.side, normalizedItem.parentRelativePath,
                inventories.getValue(journal.side))
            val matching = matchingJournalArtifact(journal, artifacts)
            journalItem(journal, matching, inventories, baseline)
        } else {
            if (normalizedJournals.any { it.id == normalizedItem.id }) {
                throw IOException("Recovery item is not a legacy artifact")
            }
            val artifacts = discoverArtifactsInInventory(normalizedItem.side, normalizedItem.parentRelativePath,
                inventories.getValue(item.side))
            val matching = artifacts.singleOrNull { artifactId(it) == normalizedItem.id }
                ?: throw IOException("Recovery artifact is no longer available")
            legacyItem(matching, inventories, baseline)
        }
        if (normalizedItem.id != current.id || normalizedItem.side != current.side ||
            normalizedItem.parentRelativePath != current.parentRelativePath ||
            normalizedItem.targetRelativePath != current.targetRelativePath ||
            normalizedItem.journal != current.journal ||
            (normalizedItem.stageRelativePath != null && normalizedItem.stageRelativePath != current.stageRelativePath) ||
            (normalizedItem.backupRelativePath != null && normalizedItem.backupRelativePath != current.backupRelativePath)
        ) throw IOException("Recovery item changed")
        return current
    }

    fun compare(
        task: SyncTask,
        item: SyncRecoveryItem,
        targetRelativePath: String? = null
    ): SyncRecoveryComparison = compare(task, item, targetRelativePath, RecoveryCallbacks)

    internal fun compare(
        task: SyncTask,
        item: SyncRecoveryItem,
        targetRelativePath: String?,
        callbacks: SyncCallbacks
    ): SyncRecoveryComparison = compare(task, item, targetRelativePath, callbacks) { }

    internal fun compare(
        task: SyncTask,
        item: SyncRecoveryItem,
        targetRelativePath: String?,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): SyncRecoveryComparison = SyncRecoveryReadRetry.run(callbacks) {
        compareOnce(task, item, targetRelativePath, callbacks, onProgress)
    }

    private fun compareOnce(
        task: SyncTask,
        item: SyncRecoveryItem,
        targetRelativePath: String?,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): SyncRecoveryComparison {
        callbacks.checkCancelled()
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.WAITING, item.side, item.parentRelativePath))
        val mapped = item.journal != null || targetRelativePath != null
        val roots = if (!mapped) {
            rootsForReadOnlyArtifact(task, item.side, callbacks, onProgress)
        } else {
            roots(task, callbacks, onProgress)
        }
        val logicalTarget = resolveTarget(item, targetRelativePath, roots.get(item.side))
        val normalizedItem = normalizeItemPaths(item, roots)
        val target = logicalTarget?.let { normalizePathForRoot(roots.get(item.side), it) }
        val comparisonTarget = if (normalizedItem.journal == null) logicalTarget else target
        normalizedItem.journal?.let { validateJournalBinding(it, roots) }
        val sourceSide = normalizedItem.journal?.sourceSide ?: roots.other(normalizedItem.side)
        val sourceRelativePath = normalizedItem.journal?.sourceRelativePath ?: logicalTarget?.let {
            normalizePathForRoot(roots.get(sourceSide), it)
        }
        val versions = mutableListOf<SyncRecoveryVersion>()
        val readCache = mutableMapOf<Pair<SyncSide, String>, SyncRecoveryVersion>()

        fun add(role: SyncRecoveryRole, side: SyncSide, relative: String?) {
            if (relative == null) return
            val key = side to relative
            var checkedBytes = 0L
            var checkedPath: String? = null
            val version = readCache.getOrPut(key) {
                onProgress(SyncRecoveryProgress(SyncRecoveryStage.COMPARING, side, relative))
                readVersion(roots.get(side), side, relative, role, callbacks) { currentPath, bytes, totalBytes ->
                    if (checkedPath != currentPath) {
                        checkedPath = currentPath
                        checkedBytes = 0
                    }
                    checkedBytes += bytes
                    onProgress(SyncRecoveryProgress(SyncRecoveryStage.COMPARING, side, currentPath,
                        checkedBytes = checkedBytes, totalBytes = totalBytes))
                }
            }
            versions += version.copy(role = role)
        }

        if (target != null && sourceRelativePath != null) {
            add(SyncRecoveryRole.SOURCE, sourceSide, sourceRelativePath)
        }
        if (target != null) add(SyncRecoveryRole.TARGET, normalizedItem.side, target)
        add(SyncRecoveryRole.STAGE, normalizedItem.side, normalizedItem.stageRelativePath)
        add(SyncRecoveryRole.BACKUP, normalizedItem.side, normalizedItem.backupRelativePath)
        val cleanupSourcePath = normalizedItem.journal?.cleanupRelativePath
        if (cleanupSourcePath != null && cleanupSourcePath !in listOf(
                normalizedItem.journal.stageRelativePath, normalizedItem.journal.backupRelativePath
            )
        ) add(SyncRecoveryRole.CLEANUP_SOURCE, normalizedItem.side, cleanupSourcePath)
        add(SyncRecoveryRole.CLEANUP_CAPTURE, normalizedItem.side, normalizedItem.journal?.cleanupCaptureRelativePath)

        val fingerprint = comparisonFingerprint(task, roots, normalizedItem, comparisonTarget, versions)
        val available = availableActions(roots, normalizedItem, target, versions)
        val removed = available.associateWith { action -> removedRoles(action, normalizedItem, versions) }
        return SyncRecoveryComparison(normalizedItem, comparisonTarget, versions, fingerprint, available, removed)
    }

    fun apply(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        action: SyncRecoveryAction,
        callbacks: SyncCallbacks
    ) {
        callbacks.checkCancelled()
        val pinned = compare(task, comparison.item, comparison.targetRelativePath, callbacks)
        pinned.versions.firstOrNull { it.state == SyncRecoveryVersionState.UNREADABLE }?.let { unreadable ->
            throw SyncRecoveryReadException(unreadable.side, unreadable.relativePath,
                IOException(unreadable.error ?: "Could not read recovery version"))
        }
        if (pinned.fingerprint != comparison.fingerprint || action !in pinned.availableActions ||
            action !in comparison.availableActions
        ) throw SyncRecoveryException(IOException("Recovery comparison changed; review it again"))

        val durable = adoptLegacyMapping(task, pinned, action, callbacks)

        when (action) {
            SyncRecoveryAction.RESTORE_STAGE -> restore(task, durable, SyncRecoveryRole.STAGE, callbacks)
            SyncRecoveryAction.RESTORE_BACKUP -> restore(task, durable, SyncRecoveryRole.BACKUP, callbacks)
            SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE ->
                restore(task, durable, SyncRecoveryRole.CLEANUP_CAPTURE, callbacks)
            SyncRecoveryAction.CONTINUE -> continueOperation(task, durable, callbacks)
            SyncRecoveryAction.CLEANUP -> cleanup(task, durable, callbacks)
        }
    }

    /** Save a user-selected legacy mapping before its first filesystem mutation. */
    private fun adoptLegacyMapping(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        action: SyncRecoveryAction,
        callbacks: SyncCallbacks
    ): SyncRecoveryComparison {
        val item = comparison.item
        if (item.journal != null) return comparison
        val roots = roots(task)
        val targetPath = comparison.targetRelativePath?.let {
            normalizePathForRoot(roots.get(item.side), it)
        } ?: throw SyncRecoveryException()
        val stage = comparison.versionOrNull(SyncRecoveryRole.STAGE)
        val backup = comparison.versionOrNull(SyncRecoveryRole.BACKUP)
        val target = comparison.versionOrNull(SyncRecoveryRole.TARGET)
        val source = comparison.versionOrNull(SyncRecoveryRole.SOURCE)
        val selected = when (action) {
            SyncRecoveryAction.RESTORE_STAGE, SyncRecoveryAction.CONTINUE -> stage
            SyncRecoveryAction.RESTORE_BACKUP -> backup
            SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE ->
                comparison.versionOrNull(SyncRecoveryRole.CLEANUP_CAPTURE)
            SyncRecoveryAction.CLEANUP -> target
        }
        val sourceForJournal = if (action == SyncRecoveryAction.CONTINUE) source else selected
        val journalSource = when (action) {
            SyncRecoveryAction.CONTINUE -> if (stage == null) target ?: source else source
            SyncRecoveryAction.CLEANUP -> target
            else -> selected
        }
        val journalTarget = if (action == SyncRecoveryAction.CONTINUE) backup ?: target else target
        val sourceSide = sourceForJournal?.side ?: item.side
        val sourceRelative = sourceForJournal?.relativePath ?: targetPath
        val journal = SyncRecoveryJournal(
            id = UUID.randomUUID().toString(),
            kind = SyncRecoveryKind.COPY,
            side = item.side,
            relativePath = targetPath,
            sourceSide = sourceSide,
            sourceRelativePath = sourceRelative,
            sourceRootUri = roots.get(sourceSide).toUri().toString(),
            targetRootUri = roots.get(item.side).toUri().toString(),
            stageRelativePath = item.stageRelativePath,
            backupRelativePath = item.backupRelativePath,
            expectedSource = journalSource?.entry,
            expectedTarget = journalTarget?.entry,
            expectedSourceSha256 = journalSource?.sha256,
            expectedTargetSha256 = journalTarget?.sha256,
            phase = SyncRecoveryPhase.PREPARED
        )
        callbacks.onRecoveryJournal(journal)
        return comparison.copy(item = item.copy(journal = journal))
    }

    private fun restore(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        selectedRole: SyncRecoveryRole,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        val item = comparison.item
        val targetRelative = comparison.targetRelativePath ?: throw SyncRecoveryException()
        val selected = comparison.version(selectedRole)
        if (selected.state != SyncRecoveryVersionState.PRESENT || selected.entry == null || selected.sha256 == null) {
            throw SyncRecoveryException()
        }
        val target = comparison.version(SyncRecoveryRole.TARGET)
        if (target.state == SyncRecoveryVersionState.UNREADABLE ||
            (target.entry?.directory == true && !isEmptyDirectory(roots.get(item.side), target.relativePath))
        ) throw SyncRecoveryException()
        verifyPinnedVersion(roots, selected, callbacks)

        if (!selected.entry.directory) {
            val sourceRoot = roots.get(selected.side)
            SyncRunner.copyForRecovery(
                sourceRoot, selected.relativePath, roots.get(item.side), targetRelative,
                selected.entry, target.entry, item.side, callbacks, sourceSide = selected.side
            )
            verifyTargetMatches(roots, item.side, targetRelative, selected, callbacks)
        } else {
            if (target.state != SyncRecoveryVersionState.MISSING) {
                throw SyncRecoveryException(IOException("Directory recovery requires a missing target"))
            }
            val actionJournal = beginDirectoryRestoreJournal(
                item, roots, targetRelative, selected, target, callbacks
            )
            fun phase(value: SyncRecoveryPhase) {
                callbacks.onRecoveryJournal(actionJournal.copy(phase = value))
            }
            phase(SyncRecoveryPhase.PUBLISHING)
            SyncRunner.moveForRecovery(
                roots.get(selected.side), selected.relativePath, roots.get(item.side), targetRelative,
                selected.entry, callbacks
            )
            verifyTargetMatches(roots, item.side, targetRelative, selected, callbacks)
            phase(SyncRecoveryPhase.PUBLISHED)
            val published = selected.copy(role = SyncRecoveryRole.TARGET, side = item.side,
                relativePath = targetRelative)
            if (selectedRole == SyncRecoveryRole.CLEANUP_CAPTURE) {
                val refreshed = compare(task, item, targetRelative, callbacks)
                val cleared = clearConsumedCleanupCapture(task, refreshed, published, callbacks)
                cleanupArtifacts(task, cleared, callbacks, targetMustMatch = published,
                    artifactPins = comparison.versions)
                return
            }
            cleanupArtifacts(task, comparison, callbacks, consumed = setOf(selectedRole),
                targetMustMatch = published, artifactPins = comparison.versions)
            return
        }
        val published = selected.copy(role = SyncRecoveryRole.TARGET, side = item.side,
            relativePath = targetRelative)
        if (selectedRole == SyncRecoveryRole.CLEANUP_CAPTURE) {
            val approvedCapture = comparison.version(SyncRecoveryRole.CLEANUP_CAPTURE)
            val refreshed = compare(task, item, targetRelative, callbacks)
            val currentCapture = refreshed.version(SyncRecoveryRole.CLEANUP_CAPTURE)
            if (!sameVersion(approvedCapture, currentCapture)) {
                throw SyncRecoveryException(IOException("Selected cleanup capture changed during restore"))
            }
            val cleanedCapture = cleanupPinnedArtifact(task, refreshed, approvedCapture, targetMustMatch = published,
                requiresMissingTarget = false, callbacks = callbacks)
            cleanupArtifacts(task, cleanedCapture, callbacks, targetMustMatch = published,
                artifactPins = comparison.versions)
            return
        }
        cleanupArtifacts(task, comparison, callbacks, targetMustMatch = published,
            artifactPins = comparison.versions)
    }

    private fun continueOperation(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ) {
        val item = comparison.item
        val journal = item.journal ?: throw SyncRecoveryException()
        if (journal.cleanupRelativePath != null) {
            continuePendingCleanup(task, comparison, callbacks)
            return
        }
        when (journal.kind) {
            SyncRecoveryKind.COPY -> continueCopy(task, comparison, callbacks)
            SyncRecoveryKind.DELETE -> continueDelete(task, comparison, callbacks)
        }
    }

    private fun continueCopy(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        val item = comparison.item
        val journal = item.journal ?: throw SyncRecoveryException()
        val targetPath = comparison.targetRelativePath ?: throw SyncRecoveryException()
        val sourceExpected = journal.expectedSource ?: throw SyncRecoveryException()
        val target = comparison.version(SyncRecoveryRole.TARGET)
        val source = comparison.version(SyncRecoveryRole.SOURCE)
        if (!matchesExpected(source, sourceExpected, journal.expectedSourceSha256)) {
            throw SyncRecoveryException(IOException("The source no longer matches the journal"))
        }
        if (matchesExpected(target, sourceExpected, journal.expectedSourceSha256)) {
            cleanupArtifacts(task, comparison, callbacks, targetMustMatch = target,
                artifactPins = comparison.versions)
            return
        }

        val stage = comparison.version(SyncRecoveryRole.STAGE)
        if (!matchesExpected(stage, sourceExpected, journal.expectedSourceSha256)) {
            throw SyncRecoveryException(IOException("The source or staged copy no longer matches the journal"))
        }
        if (!matchesExpectedNullable(target, journal.expectedTarget, journal.expectedTargetSha256)) {
            throw SyncRecoveryException()
        }
        callbacks.onRecoveryJournal(journal.copy(phase = SyncRecoveryPhase.PUBLISHING))
        if (stage.entry?.directory == true) {
            if (target.state != SyncRecoveryVersionState.MISSING) throw SyncRecoveryException()
            SyncRunner.moveForRecovery(
                roots.get(stage.side), stage.relativePath, roots.get(item.side), targetPath,
                stage.entry, callbacks
            )
        } else {
            SyncRunner.copyForRecovery(
                roots.get(stage.side), stage.relativePath, roots.get(item.side), targetPath,
                stage.entry ?: throw SyncRecoveryException(), target.entry, item.side, callbacks,
                sourceSide = stage.side
            )
        }
        verifyTargetMatches(roots, item.side, targetPath, stage, callbacks)
        val published = stage.copy(role = SyncRecoveryRole.TARGET, side = item.side,
            relativePath = targetPath)
        cleanupArtifacts(task, comparison, callbacks,
            consumed = if (stage.entry?.directory == true) setOf(SyncRecoveryRole.STAGE) else emptySet(),
            targetMustMatch = published, artifactPins = comparison.versions)
    }

    private fun continueDelete(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        val item = comparison.item
        var journal = item.journal ?: throw SyncRecoveryException()
        val target = comparison.version(SyncRecoveryRole.TARGET)
        val backup = comparison.version(SyncRecoveryRole.BACKUP)
        val source = comparison.versionOrNull(SyncRecoveryRole.SOURCE)
        val expectedSource = journal.expectedSource
        val expectedSourceSha256 = journal.expectedSourceSha256
        val sourceProven = when {
            expectedSource != null -> source?.let {
                matchesExpected(it, expectedSource, expectedSourceSha256)
            } == true
            else -> source?.state == SyncRecoveryVersionState.MISSING
        }
        if (!sourceProven) throw SyncRecoveryException(IOException("The delete source changed"))
        val expectedTarget = journal.expectedTarget ?: throw SyncRecoveryException()
        val targetPath = comparison.targetRelativePath ?: throw SyncRecoveryException()
        var backupPath = journal.backupRelativePath ?: item.backupRelativePath
        if (target.state == SyncRecoveryVersionState.PRESENT) {
            if (!matchesExpected(target, expectedTarget, journal.expectedTargetSha256) ||
                backup.state != SyncRecoveryVersionState.MISSING
            ) {
                throw SyncRecoveryException()
            }
            if (expectedTarget.directory && !isEmptyDirectory(roots.get(item.side), target.relativePath)) {
                throw SyncRecoveryException(IOException("Cannot continue deletion of a non-empty directory"))
            }
            val capturedBackupPath = backupPath ?: throw SyncRecoveryException()
            backupPath = capturedBackupPath
            callbacks.onRecoveryJournal(journal.copy(backupRelativePath = capturedBackupPath,
                phase = SyncRecoveryPhase.CAPTURING_TARGET))
            SyncRunner.moveForRecovery(
                roots.get(item.side), targetPath, roots.get(item.side), capturedBackupPath, expectedTarget, callbacks
            )
        } else if (target.state != SyncRecoveryVersionState.MISSING) {
            throw SyncRecoveryException()
        }

        val capturedBackupPath = backupPath ?: throw SyncRecoveryException()
        backupPath = capturedBackupPath
        journal = journal.copy(backupRelativePath = capturedBackupPath)
        val currentBackup = readVersion(roots.get(item.side), item.side, capturedBackupPath, SyncRecoveryRole.BACKUP, callbacks)
        if (currentBackup.state == SyncRecoveryVersionState.MISSING && target.state == SyncRecoveryVersionState.MISSING) {
            val finalTarget = readVersion(roots.get(item.side), item.side, targetPath,
                SyncRecoveryRole.TARGET, callbacks)
            val finalSource = journal.sourceRelativePath?.let {
                readVersion(roots.get(journal.sourceSide ?: roots.other(item.side)),
                    journal.sourceSide ?: roots.other(item.side), it, SyncRecoveryRole.SOURCE, callbacks)
            }
            if (finalTarget.state != SyncRecoveryVersionState.MISSING ||
                (expectedSource != null &&
                    (finalSource == null || !matchesExpected(finalSource, expectedSource,
                        expectedSourceSha256))) ||
                (expectedSource == null && finalSource?.state != SyncRecoveryVersionState.MISSING)
            ) throw SyncRecoveryException()
            val completed = compare(task, item.copy(journal = journal), targetPath, callbacks)
            cleanupArtifacts(task, completed, callbacks, targetMustMatch = null,
                requiresMissingTarget = true, artifactPins = comparison.versions)
            return
        }
        if (!matchesExpected(currentBackup, expectedTarget, journal.expectedTargetSha256) ||
            (expectedTarget.directory && !isEmptyDirectory(roots.get(item.side), capturedBackupPath))
        ) throw SyncRecoveryException()
        val sourceAfterCapture = journal.sourceRelativePath?.let {
            readVersion(roots.get(journal.sourceSide ?: roots.other(item.side)),
                journal.sourceSide ?: roots.other(item.side), it, SyncRecoveryRole.SOURCE, callbacks)
        }
        if (expectedSource != null &&
            (sourceAfterCapture == null || !matchesExpected(sourceAfterCapture, expectedSource,
                expectedSourceSha256))
        ) throw SyncRecoveryException()
        if (expectedSource == null && sourceAfterCapture?.state != SyncRecoveryVersionState.MISSING) {
            throw SyncRecoveryException()
        }
        journal = journal.copy(phase = SyncRecoveryPhase.BACKUP_CAPTURED)
        callbacks.onRecoveryJournal(journal)
        val afterCapture = compare(task, item.copy(journal = journal), targetPath, callbacks)
        val capturedVersion = afterCapture.version(SyncRecoveryRole.BACKUP)
        if (!matchesExpected(capturedVersion, expectedTarget, journal.expectedTargetSha256)) {
            throw SyncRecoveryException(IOException("Delete backup changed before cleanup"))
        }
        val afterCleanup = cleanupPinnedArtifact(task, afterCapture, capturedVersion, targetMustMatch = null,
            requiresMissingTarget = true, callbacks = callbacks)
        cleanupArtifacts(task, afterCleanup, callbacks, targetMustMatch = null,
            requiresMissingTarget = true, artifactPins = comparison.versions)
    }

    private fun cleanup(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        val item = comparison.item
        val target = comparison.versionOrNull(SyncRecoveryRole.TARGET)
        if (target?.state == SyncRecoveryVersionState.PRESENT) {
            var current = comparison
            val journal = item.journal ?: throw SyncRecoveryException()
            if (journal.cleanupRelativePath != null) {
                val oldPath = journal.cleanupRelativePath
                val oldRole = cleanupPathRole(journal, oldPath)
                val capture = current.version(SyncRecoveryRole.CLEANUP_CAPTURE)
                if (capture.state == SyncRecoveryVersionState.PRESENT) {
                    // CLEANUP is a deliberate user choice based on the fresh comparison. Remove
                    // the captured bytes first under a new durable capture intent; then the
                    // ordinary stage/backup names remain available for their own reviewed cleanup.
                    current = cleanupPinnedArtifact(task, current, capture, target,
                        requiresMissingTarget = false, callbacks = callbacks)
                } else {
                    val old = current.version(oldRole)
                    if (old.state == SyncRecoveryVersionState.PRESENT) {
                        current = cleanupPinnedArtifact(task, current, old, target,
                            requiresMissingTarget = false, callbacks = callbacks)
                    } else {
                        current = clearPendingCleanupFields(task, current, callbacks)
                    }
                }
            }
            val freshTarget = current.version(SyncRecoveryRole.TARGET)
            if (!sameVersion(target, freshTarget)) throw SyncRecoveryException()
            cleanupArtifacts(task, current, callbacks, targetMustMatch = target,
                artifactPins = comparison.versions)
        } else {
            val journal = item.journal
            if (journal?.cleanupRelativePath != null && journal.cleanupRequiresMissingTarget) {
                val sourceMatches = deleteSourceMatches(journal, comparison.versions)
                if (target?.state != SyncRecoveryVersionState.MISSING || !sourceMatches) {
                    throw SyncRecoveryException(IOException("Delete source or target changed during cleanup"))
                }
                var current = comparison
                val capture = current.versionOrNull(SyncRecoveryRole.CLEANUP_CAPTURE)
                if (capture?.state == SyncRecoveryVersionState.PRESENT) {
                    current = cleanupPinnedArtifact(task, current, capture, targetMustMatch = null,
                        requiresMissingTarget = true, callbacks = callbacks)
                } else {
                    val oldPath = journal.cleanupRelativePath
                    val old = current.versionOrNull(cleanupPathRole(journal, oldPath))
                    if (old?.state == SyncRecoveryVersionState.PRESENT) {
                        current = cleanupPinnedArtifact(task, current, old, targetMustMatch = null,
                            requiresMissingTarget = true, callbacks = callbacks)
                    } else {
                        current = clearPendingCleanupFields(task, current, callbacks)
                    }
                }
                cleanupArtifacts(task, current, callbacks, targetMustMatch = null,
                    requiresMissingTarget = true, artifactPins = comparison.versions)
                return
            }
            val hasArtifacts = listOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP).any {
                comparison.versionOrNull(it)?.state == SyncRecoveryVersionState.PRESENT
            }
            if (hasArtifacts) throw SyncRecoveryException()
            val targetPath = comparison.targetRelativePath
            if (targetPath != null && readVersion(roots.get(item.side), item.side, targetPath,
                    SyncRecoveryRole.TARGET, callbacks).state != SyncRecoveryVersionState.MISSING
            ) throw SyncRecoveryException(IOException("Recovery target changed"))
            for (role in listOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP)) {
                val artifact = comparison.versionOrNull(role) ?: continue
                if (readVersion(roots.get(artifact.side), artifact.side, artifact.relativePath, role,
                        callbacks).state != SyncRecoveryVersionState.MISSING
                ) throw SyncRecoveryException(IOException("Recovery artifact changed"))
            }
            if (journal?.kind == SyncRecoveryKind.COPY) {
                val expected = journal.expectedSource ?: throw SyncRecoveryException()
                val sourceSide = journal.sourceSide ?: roots.other(journal.side)
                val sourcePath = journal.sourceRelativePath ?: journal.relativePath
                val source = readVersion(roots.get(sourceSide), sourceSide, sourcePath,
                    SyncRecoveryRole.SOURCE, callbacks)
                if (!matchesExpected(source, expected, journal.expectedSourceSha256)) {
                    throw SyncRecoveryException(IOException("Copy source changed before cleanup"))
                }
            }
            item.journal?.let { callbacks.onRecoveryFinished(it.id) }
        }
    }

    private fun clearPendingCleanupFields(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ): SyncRecoveryComparison {
        val journal = comparison.item.journal ?: throw SyncRecoveryException()
        val capturePath = journal.cleanupCaptureRelativePath ?: throw SyncRecoveryException()
        if (readVersion(roots(task).get(journal.side), journal.side, capturePath,
                SyncRecoveryRole.CLEANUP_CAPTURE, callbacks).state != SyncRecoveryVersionState.MISSING
        ) throw SyncRecoveryException()
        val cleared = journal.withoutCleanupIntent()
        callbacks.onRecoveryJournal(cleared)
        return compare(task, comparison.item.copy(journal = cleared), comparison.targetRelativePath, callbacks)
    }

    private fun clearConsumedCleanupCapture(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        targetMustMatch: SyncRecoveryVersion,
        callbacks: SyncCallbacks
    ): SyncRecoveryComparison {
        val journal = comparison.item.journal ?: throw SyncRecoveryException()
        val capturePath = journal.cleanupCaptureRelativePath ?: throw SyncRecoveryException()
        val roots = roots(task)
        val capture = readVersion(roots.get(journal.side), journal.side, capturePath,
            SyncRecoveryRole.CLEANUP_CAPTURE, callbacks)
        if (capture.state != SyncRecoveryVersionState.MISSING) throw SyncRecoveryException()
        verifyPinnedVersion(roots, targetMustMatch, callbacks)
        val cleared = journal.withoutCleanupIntent()
        callbacks.onRecoveryJournal(cleared)
        return compare(task, comparison.item.copy(journal = cleared), comparison.targetRelativePath, callbacks)
    }

    private fun cleanupArtifacts(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks,
        consumed: Set<SyncRecoveryRole> = emptySet(),
        targetMustMatch: SyncRecoveryVersion?,
        requiresMissingTarget: Boolean = false,
        artifactPins: List<SyncRecoveryVersion> = comparison.versions
    ) {
        val roots = roots(task)
        var currentComparison = comparison
        comparison.item.journal ?: throw SyncRecoveryException()
        val target = targetMustMatch ?: currentComparison.versionOrNull(SyncRecoveryRole.TARGET)
        for (role in listOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP)) {
            val current = currentComparison.versionOrNull(role) ?: continue
            if (role in consumed) {
                val consumedPath = readVersion(roots.get(current.side), current.side, current.relativePath,
                    role, callbacks)
                if (consumedPath.state != SyncRecoveryVersionState.MISSING) {
                    throw SyncRecoveryException(IOException("Consumed recovery artifact reappeared"))
                }
                continue
            }
            val pinned = artifactPins.firstOrNull {
                it.role == role && it.relativePath == current.relativePath && it.side == current.side
            } ?: throw SyncRecoveryException(IOException("Recovery artifact was not part of the reviewed comparison"))
            if (current.state == SyncRecoveryVersionState.MISSING) continue
            if (current.state != SyncRecoveryVersionState.PRESENT || pinned.state != SyncRecoveryVersionState.PRESENT ||
                pinned.entry == null || !sameVersion(pinned, current)
            ) {
                throw SyncRecoveryException()
            }
            verifyPinnedVersion(roots, pinned, callbacks)
            currentComparison = cleanupPinnedArtifact(task, currentComparison, pinned,
                targetMustMatch = target, requiresMissingTarget = requiresMissingTarget,
                callbacks = callbacks)
        }
        val finalJournal = currentComparison.item.journal ?: throw SyncRecoveryException()
        if (finalJournal.cleanupRelativePath != null) throw SyncRecoveryException()
        if (requiresMissingTarget) {
            verifyDeleteCleanupProof(task, finalJournal, callbacks)
        } else if (target != null && target.state == SyncRecoveryVersionState.PRESENT) {
            verifyPinnedVersion(roots, target, callbacks)
        }
        for (role in listOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP)) {
            val pinned = currentComparison.versionOrNull(role) ?: continue
            val current = readVersion(roots.get(pinned.side), pinned.side, pinned.relativePath, role, callbacks)
            if (current.state != SyncRecoveryVersionState.MISSING) {
                throw SyncRecoveryException(IOException("Recovery artifact remains after cleanup"))
            }
        }
        val capturePath = finalJournal.cleanupCaptureRelativePath
        if (capturePath != null && readVersion(roots.get(finalJournal.side), finalJournal.side, capturePath,
                SyncRecoveryRole.CLEANUP_CAPTURE, callbacks).state != SyncRecoveryVersionState.MISSING
        ) throw SyncRecoveryException(IOException("Recovery cleanup capture remains"))
        for (pinned in artifactPins.filter {
            it.state == SyncRecoveryVersionState.PRESENT &&
                it.role in setOf(SyncRecoveryRole.CLEANUP_SOURCE, SyncRecoveryRole.CLEANUP_CAPTURE)
        }) {
            val current = readVersion(roots.get(pinned.side), pinned.side, pinned.relativePath,
                pinned.role, callbacks)
            if (current.state != SyncRecoveryVersionState.MISSING) {
                throw SyncRecoveryException(IOException("Reviewed recovery artifact remains after cleanup"))
            }
        }
        callbacks.onRecoveryFinished(finalJournal.id)
    }

    private fun cleanupPinnedArtifact(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        pinned: SyncRecoveryVersion,
        targetMustMatch: SyncRecoveryVersion?,
        requiresMissingTarget: Boolean,
        callbacks: SyncCallbacks
    ): SyncRecoveryComparison {
        val roots = roots(task)
        val item = comparison.item
        val journal = item.journal ?: throw SyncRecoveryException()
        val previousCleanupPath = journal.cleanupRelativePath
        val previousPathIsTracked = previousCleanupPath == null || previousCleanupPath in
            listOf(journal.stageRelativePath, journal.backupRelativePath) || previousCleanupPath == pinned.relativePath
        val previousExternalSource = if (previousCleanupPath != null && !previousPathIsTracked) {
            comparison.versionOrNull(SyncRecoveryRole.CLEANUP_SOURCE)
        } else null
        val canRebaseCleanupPath = previousPathIsTracked ||
            previousExternalSource?.state == SyncRecoveryVersionState.MISSING
        if (pinned.side != item.side || pinned.entry == null || pinned.sha256 == null ||
            (pinned.relativePath !in listOf(journal.stageRelativePath, journal.backupRelativePath,
                journal.cleanupRelativePath, journal.cleanupCaptureRelativePath)) ||
            !canRebaseCleanupPath || previousExternalSource?.state == SyncRecoveryVersionState.PRESENT
        ) throw SyncRecoveryException()
        if (!canRemoveArtifact(roots, pinned)) {
            throw SyncRecoveryException(IOException("Cannot recursively remove a recovery directory"))
        }
        verifyPinnedVersion(roots, pinned, callbacks)

        val keeper = if (requiresMissingTarget) null else targetMustMatch
            ?: comparison.versionOrNull(SyncRecoveryRole.TARGET)
            ?: throw SyncRecoveryException()
        if (!requiresMissingTarget && keeper?.state != SyncRecoveryVersionState.PRESENT) {
            throw SyncRecoveryException()
        }
        val capturePath = newCleanupCapturePath(pinned.relativePath)
        val existingCapture = readVersion(roots.get(item.side), item.side, capturePath,
            SyncRecoveryRole.CLEANUP_CAPTURE, callbacks)
        if (existingCapture.state != SyncRecoveryVersionState.MISSING) {
            throw SyncRecoveryException()
        }
        val cleanupJournal = journal.copy(
            cleanupRelativePath = pinned.relativePath,
            cleanupCaptureRelativePath = capturePath,
            cleanupExpectedEntry = pinned.entry,
            cleanupExpectedSha256 = pinned.sha256,
            cleanupKeeperSide = keeper?.side,
            cleanupKeeperRelativePath = keeper?.relativePath,
            cleanupKeeperEntry = keeper?.entry,
            cleanupKeeperSha256 = keeper?.sha256,
            cleanupRequiresMissingTarget = requiresMissingTarget,
            phase = SyncRecoveryPhase.CLEANING_BACKUP
        )
        // The destination, artifact identity and keeper proof are durable before MOVE can happen.
        callbacks.onRecoveryJournal(cleanupJournal)
        val withIntent = compare(task, item.copy(journal = cleanupJournal), comparison.targetRelativePath, callbacks)
        return finishPendingCleanup(task, withIntent, callbacks)
    }

    private fun continuePendingCleanup(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ) {
        val originalJournal = comparison.item.journal ?: throw SyncRecoveryException()
        val requiresMissingTarget = originalJournal.cleanupRequiresMissingTarget
        val finished = finishPendingCleanup(task, comparison, callbacks)
        val journal = finished.item.journal ?: throw SyncRecoveryException()
        if (requiresMissingTarget) {
            cleanupArtifacts(task, finished, callbacks, targetMustMatch = null,
                requiresMissingTarget = true, artifactPins = comparison.versions)
        } else {
            val target = finished.version(SyncRecoveryRole.TARGET)
            val keeperEntry = originalJournal.cleanupKeeperEntry ?: throw SyncRecoveryException()
            val keeperSha = originalJournal.cleanupKeeperSha256 ?: throw SyncRecoveryException()
            if (!matchesExpected(target, keeperEntry, keeperSha)) {
                throw SyncRecoveryException(IOException("The published recovery target changed"))
            }
            cleanupArtifacts(task, finished, callbacks, targetMustMatch = target,
                artifactPins = comparison.versions)
        }
    }

    private fun finishPendingCleanup(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        callbacks: SyncCallbacks
    ): SyncRecoveryComparison {
        val roots = roots(task)
        var item = comparison.item
        var journal = item.journal ?: throw SyncRecoveryException()
        val oldPath = journal.cleanupRelativePath ?: throw SyncRecoveryException()
        val capturePath = journal.cleanupCaptureRelativePath ?: throw SyncRecoveryException()
        val expected = journal.cleanupExpectedEntry ?: throw SyncRecoveryException()
        val expectedSha256 = journal.cleanupExpectedSha256 ?: throw SyncRecoveryException()
        val oldRole = cleanupPathRole(journal, oldPath)
        var current = compare(task, item, comparison.targetRelativePath, callbacks)
        var oldArtifact = current.version(oldRole)
        var captured = current.version(SyncRecoveryRole.CLEANUP_CAPTURE)
        verifyCleanupProof(task, current, journal, callbacks)

        when {
            oldArtifact.state == SyncRecoveryVersionState.PRESENT &&
                captured.state == SyncRecoveryVersionState.MISSING -> {
                if (!matchesExpected(oldArtifact, expected, expectedSha256) || !canRemoveArtifact(roots, oldArtifact)) {
                    throw SyncRecoveryException(IOException("Recovery artifact changed before capture"))
                }
                // Recheck both the keeper and the old path after the durable intent callback. It may
                // take time to persist, and the artifact might have been replaced meanwhile.
                verifyCleanupProof(task, current, journal, callbacks)
                oldArtifact = readVersion(roots.get(item.side), item.side, oldPath, oldRole, callbacks)
                if (!matchesExpected(oldArtifact, expected, expectedSha256) || !canRemoveArtifact(roots, oldArtifact)) {
                    throw SyncRecoveryException(IOException("Recovery artifact changed before capture"))
                }
                SyncRunner.moveForRecovery(roots.get(item.side), oldPath, roots.get(item.side), capturePath,
                    expected, callbacks)
                current = compare(task, item, comparison.targetRelativePath, callbacks)
                oldArtifact = current.version(oldRole)
                captured = current.version(SyncRecoveryRole.CLEANUP_CAPTURE)
                if (oldArtifact.state != SyncRecoveryVersionState.MISSING ||
                    !matchesExpected(captured, expected, expectedSha256)
                ) {
                    rollbackMismatchedCapture(task, current, captured, oldRole, callbacks)
                    throw SyncRecoveryException(IOException("Captured recovery bytes changed"))
                }
                journal = journal.copy(phase = SyncRecoveryPhase.BACKUP_CAPTURED)
                item = item.copy(journal = journal)
                callbacks.onRecoveryJournal(journal)
                current = compare(task, item, comparison.targetRelativePath, callbacks)
                oldArtifact = current.version(oldRole)
                captured = current.version(SyncRecoveryRole.CLEANUP_CAPTURE)
            }
            oldArtifact.state == SyncRecoveryVersionState.MISSING &&
                captured.state in setOf(SyncRecoveryVersionState.PRESENT, SyncRecoveryVersionState.MISSING) -> Unit
            else -> throw SyncRecoveryException(IOException("Both the recovery artifact and its capture exist"))
        }

        verifyCleanupProof(task, current, journal, callbacks)
        oldArtifact = current.version(oldRole)
        captured = current.version(SyncRecoveryRole.CLEANUP_CAPTURE)
        if (oldArtifact.state != SyncRecoveryVersionState.MISSING) {
            throw SyncRecoveryException(IOException("Recovery artifact was replaced during cleanup"))
        }
        if (captured.state == SyncRecoveryVersionState.PRESENT) {
            if (!matchesExpected(captured, expected, expectedSha256) || !canRemoveArtifact(roots, captured)) {
                rollbackMismatchedCapture(task, current, captured, oldRole, callbacks)
                throw SyncRecoveryException(IOException("Captured recovery bytes changed before deletion"))
            }
            // Check the private capture again after all journal callbacks, immediately before delete.
            verifyCleanupProof(task, current, journal, callbacks)
            val latestCapture = readVersion(roots.get(item.side), item.side, capturePath,
                SyncRecoveryRole.CLEANUP_CAPTURE, callbacks)
            if (!matchesExpected(latestCapture, expected, expectedSha256) || !canRemoveArtifact(roots, latestCapture)) {
                rollbackMismatchedCapture(task, current, latestCapture, oldRole, callbacks)
                throw SyncRecoveryException(IOException("Captured recovery bytes changed before deletion"))
            }
            SyncRunner.deleteForRecovery(roots.get(item.side), capturePath, expected, callbacks)
        }

        current = compare(task, item, comparison.targetRelativePath, callbacks)
        oldArtifact = current.version(oldRole)
        captured = current.version(SyncRecoveryRole.CLEANUP_CAPTURE)
        verifyCleanupProof(task, current, journal, callbacks)
        if (oldArtifact.state != SyncRecoveryVersionState.MISSING ||
            captured.state != SyncRecoveryVersionState.MISSING
        ) throw SyncRecoveryException(IOException("Recovery cleanup did not remove the verified capture"))

        journal = journal.copy(
            cleanupRelativePath = null,
            cleanupCaptureRelativePath = null,
            cleanupExpectedEntry = null,
            cleanupExpectedSha256 = null,
            cleanupKeeperSide = null,
            cleanupKeeperRelativePath = null,
            cleanupKeeperEntry = null,
            cleanupKeeperSha256 = null,
            cleanupRequiresMissingTarget = false,
            phase = SyncRecoveryPhase.CLEANING_BACKUP
        )
        callbacks.onRecoveryJournal(journal)
        return compare(task, item.copy(journal = journal), comparison.targetRelativePath, callbacks)
    }

    private fun rollbackMismatchedCapture(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        captured: SyncRecoveryVersion,
        oldRole: SyncRecoveryRole,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        val item = comparison.item
        val journal = item.journal ?: throw SyncRecoveryException()
        if (captured.state != SyncRecoveryVersionState.PRESENT || captured.entry == null) return
        val oldPath = journal.cleanupRelativePath ?: return
        val capturePath = journal.cleanupCaptureRelativePath ?: return
        val old = readVersion(roots.get(item.side), item.side, oldPath, oldRole, callbacks)
        if (old.state != SyncRecoveryVersionState.MISSING) return
        try {
            SyncRunner.moveForRecovery(roots.get(item.side), capturePath, roots.get(item.side), oldPath,
                captured.entry, callbacks)
            val restored = readVersion(roots.get(item.side), item.side, oldPath, oldRole, callbacks)
            if (!sameVersion(captured, restored)) return
            callbacks.onRecoveryJournal(journal.copy(
                cleanupRelativePath = null,
                cleanupCaptureRelativePath = null,
                cleanupExpectedEntry = null,
                cleanupExpectedSha256 = null,
                cleanupKeeperSide = null,
                cleanupKeeperRelativePath = null,
                cleanupKeeperEntry = null,
                cleanupKeeperSha256 = null,
                cleanupRequiresMissingTarget = false,
                phase = SyncRecoveryPhase.ROLLING_BACK
            ))
        } catch (_: Exception) {
            // Keep the journal and private capture if the original name cannot be restored safely.
        }
    }

    private fun verifyCleanupProof(
        task: SyncTask,
        comparison: SyncRecoveryComparison,
        journal: SyncRecoveryJournal,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        if (journal.cleanupRequiresMissingTarget) {
            verifyDeleteCleanupProof(task, journal, callbacks)
        } else {
            val side = journal.cleanupKeeperSide ?: throw SyncRecoveryException()
            val path = journal.cleanupKeeperRelativePath ?: throw SyncRecoveryException()
            val expected = journal.cleanupKeeperEntry ?: throw SyncRecoveryException()
            val expectedSha = journal.cleanupKeeperSha256 ?: throw SyncRecoveryException()
            if (side != journal.side || path != journal.relativePath) throw SyncRecoveryException()
            val keeper = readVersion(roots.get(side), side, path, SyncRecoveryRole.TARGET, callbacks)
            if (!matchesExpected(keeper, expected, expectedSha)) {
                throw SyncRecoveryException(IOException("Recovery keeper changed during cleanup"))
            }
        }
    }

    private fun verifyDeleteCleanupProof(
        task: SyncTask,
        journal: SyncRecoveryJournal,
        callbacks: SyncCallbacks
    ) {
        val roots = roots(task)
        if (journal.kind != SyncRecoveryKind.DELETE) throw SyncRecoveryException()
        val target = readVersion(roots.get(journal.side), journal.side, journal.relativePath,
            SyncRecoveryRole.TARGET, callbacks)
        if (target.state != SyncRecoveryVersionState.MISSING) {
            throw SyncRecoveryException(IOException("Delete target reappeared during recovery cleanup"))
        }
        val sourceSide = journal.sourceSide ?: roots.other(journal.side)
        val sourcePath = journal.sourceRelativePath ?: journal.relativePath
        val source = readVersion(roots.get(sourceSide), sourceSide, sourcePath,
            SyncRecoveryRole.SOURCE, callbacks)
        val sourceProven = if (journal.expectedSource != null) {
            matchesExpected(source, journal.expectedSource, journal.expectedSourceSha256)
        } else source.state == SyncRecoveryVersionState.MISSING
        if (!sourceProven) throw SyncRecoveryException(IOException("Delete source changed during cleanup"))
    }

    private fun newCleanupCapturePath(artifactPath: String): String {
        val parent = parentPath(artifactPath)
        val name = "$RESERVED_PREFIX${UUID.randomUUID()}.backup"
        return if (parent.isEmpty()) name else "$parent/$name"
    }

    private fun beginDirectoryRestoreJournal(
        item: SyncRecoveryItem,
        roots: Roots,
        targetPath: String,
        selected: SyncRecoveryVersion,
        target: SyncRecoveryVersion,
        callbacks: SyncCallbacks
    ): SyncRecoveryJournal {
        val journal = item.journal?.let { existing -> existing.copy(
            id = existing.id,
            kind = SyncRecoveryKind.COPY,
            side = item.side,
            relativePath = targetPath,
            sourceSide = selected.side,
            sourceRelativePath = selected.relativePath,
            sourceRootUri = roots.get(selected.side).toUri().toString(),
            targetRootUri = roots.get(item.side).toUri().toString(),
            stageRelativePath = item.stageRelativePath,
            backupRelativePath = item.backupRelativePath,
            expectedSource = selected.entry,
            expectedTarget = target.entry,
            expectedSourceSha256 = selected.sha256,
            expectedTargetSha256 = target.sha256,
            phase = SyncRecoveryPhase.PREPARED
        ) } ?: SyncRecoveryJournal(
            id = UUID.randomUUID().toString(),
            kind = SyncRecoveryKind.COPY,
            side = item.side,
            relativePath = targetPath,
            sourceSide = selected.side,
            sourceRelativePath = selected.relativePath,
            sourceRootUri = roots.get(selected.side).toUri().toString(),
            targetRootUri = roots.get(item.side).toUri().toString(),
            stageRelativePath = item.stageRelativePath,
            expectedSource = selected.entry,
            expectedTarget = target.entry,
            expectedSourceSha256 = selected.sha256,
            expectedTargetSha256 = target.sha256,
            phase = SyncRecoveryPhase.PREPARED
        )
        callbacks.onRecoveryJournal(journal)
        return journal
    }

    private fun verifyTargetMatches(
        roots: Roots,
        side: SyncSide,
        path: String,
        selected: SyncRecoveryVersion,
        callbacks: SyncCallbacks
    ) {
        val actual = readVersion(roots.get(side), side, path, SyncRecoveryRole.TARGET, callbacks)
        if (actual.state != SyncRecoveryVersionState.PRESENT || actual.entry != selected.entry ||
            actual.sha256 != selected.sha256
        ) throw SyncRecoveryException(IOException("Published recovery copy did not verify"))
    }

    private fun verifyPinnedVersion(roots: Roots, pinned: SyncRecoveryVersion, callbacks: SyncCallbacks) {
        val actual = readVersion(roots.get(pinned.side), pinned.side, pinned.relativePath, pinned.role, callbacks)
        if (!sameVersion(actual, pinned)) throw SyncRecoveryException(IOException("A recovery version changed"))
    }

    private fun availableActions(
        roots: Roots,
        item: SyncRecoveryItem,
        targetPath: String?,
        versions: List<SyncRecoveryVersion>
    ): Set<SyncRecoveryAction> {
        if (item.id.startsWith("legacy-unknown:")) return emptySet()
        if (versions.any { it.state == SyncRecoveryVersionState.UNREADABLE }) return emptySet()
        val journal = item.journal
        if (journal?.cleanupRelativePath != null) {
            val pendingActions = linkedSetOf<SyncRecoveryAction>()
            if (canContinuePendingCleanup(roots, item, versions)) pendingActions += SyncRecoveryAction.CONTINUE
            val target = versions.firstOrNull { it.role == SyncRecoveryRole.TARGET }
            val capture = versions.firstOrNull { it.role == SyncRecoveryRole.CLEANUP_CAPTURE }
            val artifacts = versions.filter {
                it.role in setOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP,
                    SyncRecoveryRole.CLEANUP_SOURCE, SyncRecoveryRole.CLEANUP_CAPTURE)
            }
            val targetSafe = target?.state == SyncRecoveryVersionState.MISSING ||
                (target?.state == SyncRecoveryVersionState.PRESENT && target.entry != null &&
                    (!target.entry.directory || isEmptyDirectory(roots.get(target.side), target.relativePath)))
            val cleanupPath = journal.cleanupRelativePath
            val cleanupRole = cleanupPathRole(journal, cleanupPath)
            val cleanupSource = versions.firstOrNull {
                it.role == cleanupRole && it.relativePath == cleanupPath
            }
            val sourceCanBeRebased = cleanupRole != SyncRecoveryRole.CLEANUP_SOURCE ||
                cleanupSource?.state != SyncRecoveryVersionState.PRESENT
            val artifactsSafe = artifacts.filter { it.state == SyncRecoveryVersionState.PRESENT }
                .all { canRemoveArtifact(roots, it) }
            val deleteProof = !journal.cleanupRequiresMissingTarget ||
                (target?.state == SyncRecoveryVersionState.MISSING && deleteSourceMatches(journal, versions))
            if (targetSafe && sourceCanBeRebased && artifactsSafe && deleteProof) {
                pendingActions += SyncRecoveryAction.CLEANUP
            }
            if (targetPath != null && capture?.state == SyncRecoveryVersionState.PRESENT && targetSafe &&
                capture.entry != null && capture.sha256 != null && sourceCanBeRebased && deleteProof &&
                (capture.entry.directory.not() || target?.state == SyncRecoveryVersionState.MISSING)
            ) pendingActions += SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE
            return pendingActions
        }
        val target = versions.firstOrNull { it.role == SyncRecoveryRole.TARGET }
        val artifacts = versions.filter { it.role == SyncRecoveryRole.STAGE || it.role == SyncRecoveryRole.BACKUP }
        val allArtifactsSafe = artifacts.filter { it.state == SyncRecoveryVersionState.PRESENT }
            .all { canRemoveArtifact(roots, it) }
        val targetSafe = target?.state == SyncRecoveryVersionState.MISSING ||
            (target?.state == SyncRecoveryVersionState.PRESENT && target.entry != null &&
                (!target.entry.directory || isEmptyDirectory(roots.get(target.side), target.relativePath)))
        val actions = linkedSetOf<SyncRecoveryAction>()
        if (targetPath != null) {
            val stage = versions.firstOrNull { it.role == SyncRecoveryRole.STAGE }
            val backup = versions.firstOrNull { it.role == SyncRecoveryRole.BACKUP }
            if (stage?.state == SyncRecoveryVersionState.PRESENT && targetSafe &&
                restoreArtifactsSafe(roots, artifacts, SyncRecoveryRole.STAGE, stage, target)
            ) {
                actions += SyncRecoveryAction.RESTORE_STAGE
            }
            if (backup?.state == SyncRecoveryVersionState.PRESENT && targetSafe &&
                restoreArtifactsSafe(roots, artifacts, SyncRecoveryRole.BACKUP, backup, target)
            ) {
                actions += SyncRecoveryAction.RESTORE_BACKUP
            }
            if (canContinue(roots, item, versions)) actions += SyncRecoveryAction.CONTINUE
        }
        val noArtifacts = artifacts.none { it.state == SyncRecoveryVersionState.PRESENT }
        val completedDeleteWithoutArtifacts = target?.state == SyncRecoveryVersionState.MISSING && noArtifacts &&
            journal?.kind == SyncRecoveryKind.DELETE && deleteSourceMatches(journal, versions)
        val preparedCopyWithoutArtifacts = target?.state == SyncRecoveryVersionState.MISSING && noArtifacts &&
            journal?.kind == SyncRecoveryKind.COPY && journal.expectedSource != null &&
            journal.expectedSourceSha256 != null && versions.firstOrNull {
                it.role == SyncRecoveryRole.SOURCE
            }?.let { matchesExpected(it, journal.expectedSource, journal.expectedSourceSha256) } == true
        val preservedTargetWithoutArtifacts = target?.state == SyncRecoveryVersionState.PRESENT && noArtifacts &&
            target.entry != null && target.sha256 != null
        val cleanupHasArtifacts = artifacts.any { it.state == SyncRecoveryVersionState.PRESENT }
        if (allArtifactsSafe && (completedDeleteWithoutArtifacts || preparedCopyWithoutArtifacts ||
                preservedTargetWithoutArtifacts ||
                target?.state == SyncRecoveryVersionState.PRESENT && cleanupHasArtifacts)
        ) actions += SyncRecoveryAction.CLEANUP
        return actions
    }

    private fun canContinuePendingCleanup(
        roots: Roots,
        item: SyncRecoveryItem,
        versions: List<SyncRecoveryVersion>
    ): Boolean {
        val journal = item.journal ?: return false
        val oldPath = journal.cleanupRelativePath ?: return false
        val capturePath = journal.cleanupCaptureRelativePath ?: return false
        val expected = journal.cleanupExpectedEntry ?: return false
        val expectedSha = journal.cleanupExpectedSha256 ?: return false
        val oldRole = cleanupPathRole(journal, oldPath)
        val old = versions.firstOrNull { it.role == oldRole && it.relativePath == oldPath } ?: return false
        val captured = versions.firstOrNull {
            it.role == SyncRecoveryRole.CLEANUP_CAPTURE && it.relativePath == capturePath
        } ?: return false
        if (old.state == SyncRecoveryVersionState.UNREADABLE ||
            captured.state == SyncRecoveryVersionState.UNREADABLE
        ) return false
        val artifactProof = when {
            old.state == SyncRecoveryVersionState.PRESENT && captured.state == SyncRecoveryVersionState.MISSING ->
                matchesExpected(old, expected, expectedSha) && canRemoveArtifact(roots, old)
            old.state == SyncRecoveryVersionState.MISSING && captured.state == SyncRecoveryVersionState.PRESENT ->
                matchesExpected(captured, expected, expectedSha) && canRemoveArtifact(roots, captured)
            old.state == SyncRecoveryVersionState.MISSING && captured.state == SyncRecoveryVersionState.MISSING -> true
            else -> false
        }
        if (!artifactProof) return false
        return if (journal.cleanupRequiresMissingTarget) {
            journal.kind == SyncRecoveryKind.DELETE &&
                versions.firstOrNull { it.role == SyncRecoveryRole.TARGET }?.state == SyncRecoveryVersionState.MISSING &&
                deleteSourceMatches(journal, versions)
        } else {
            val target = versions.firstOrNull { it.role == SyncRecoveryRole.TARGET } ?: return false
            val keeperEntry = journal.cleanupKeeperEntry ?: return false
            val keeperSha = journal.cleanupKeeperSha256 ?: return false
            journal.cleanupKeeperSide == journal.side &&
                journal.cleanupKeeperRelativePath == journal.relativePath &&
                matchesExpected(target, keeperEntry, keeperSha)
        }
    }

    private fun cleanupPathRole(journal: SyncRecoveryJournal, path: String): SyncRecoveryRole = when (path) {
        journal.stageRelativePath -> SyncRecoveryRole.STAGE
        journal.backupRelativePath -> SyncRecoveryRole.BACKUP
        else -> SyncRecoveryRole.CLEANUP_SOURCE
    }

    private fun deleteSourceMatches(
        journal: SyncRecoveryJournal,
        versions: List<SyncRecoveryVersion>
    ): Boolean {
        val source = versions.firstOrNull { it.role == SyncRecoveryRole.SOURCE } ?: return false
        return if (journal.expectedSource != null) {
            matchesExpected(source, journal.expectedSource, journal.expectedSourceSha256)
        } else source.state == SyncRecoveryVersionState.MISSING
    }

    private fun restoreArtifactsSafe(
        roots: Roots,
        artifacts: List<SyncRecoveryVersion>,
        selectedRole: SyncRecoveryRole,
        selected: SyncRecoveryVersion,
        target: SyncRecoveryVersion?
    ): Boolean {
        if (selected.entry?.directory == true && target?.state != SyncRecoveryVersionState.MISSING) return false
        return artifacts.filter { it.state == SyncRecoveryVersionState.PRESENT && it.role != selectedRole }
            .all { canRemoveArtifact(roots, it) } &&
            (selected.entry?.directory != true || target?.state == SyncRecoveryVersionState.MISSING)
    }

    private fun canContinue(
        roots: Roots,
        item: SyncRecoveryItem,
        versions: List<SyncRecoveryVersion>
    ): Boolean {
        val journal = item.journal
        val target = versions.firstOrNull { it.role == SyncRecoveryRole.TARGET } ?: return false
        val source = versions.firstOrNull { it.role == SyncRecoveryRole.SOURCE }
        val stage = versions.firstOrNull { it.role == SyncRecoveryRole.STAGE }
        val backup = versions.firstOrNull { it.role == SyncRecoveryRole.BACKUP }
        if (journal == null) {
            val sourceAvailable = source?.state == SyncRecoveryVersionState.PRESENT && source.sha256 != null
            val stagedCopyAvailable = stage?.state == SyncRecoveryVersionState.PRESENT &&
                sourceAvailable && source?.sha256 == stage.sha256 &&
                (target.state == SyncRecoveryVersionState.MISSING || target.state == SyncRecoveryVersionState.PRESENT)
            val publishedTargetAvailable = stage?.state != SyncRecoveryVersionState.PRESENT &&
                target.state == SyncRecoveryVersionState.PRESENT && sourceAvailable &&
                source?.sha256 == target.sha256
            val artifactsSafe = listOfNotNull(stage, backup).filter {
                it.state == SyncRecoveryVersionState.PRESENT
            }.all { canRemoveArtifact(roots, it) }
            return (stagedCopyAvailable || publishedTargetAvailable) && artifactsSafe
        }
        if (journal.kind == SyncRecoveryKind.COPY) {
            val expected = journal.expectedSource ?: return false
            val sourceReady = matchesExpected(source ?: return false, expected, journal.expectedSourceSha256)
            if (!sourceReady) return false
            val targetAlreadyPublished = matchesExpected(target, expected, journal.expectedSourceSha256)
            if (targetAlreadyPublished) {
                return listOfNotNull(stage, backup).filter { it.state == SyncRecoveryVersionState.PRESENT }
                    .all { canRemoveArtifact(roots, it) }
            }
            val stageVersion = stage ?: return false
            val stageReady = matchesExpected(stageVersion, expected, journal.expectedSourceSha256)
            val targetBeforePublish = matchesExpectedNullable(target, journal.expectedTarget, journal.expectedTargetSha256)
            val artifactsSafe = listOfNotNull(stage, backup).filter {
                it.state == SyncRecoveryVersionState.PRESENT &&
                    !(stageVersion.entry?.directory == true && it.role == SyncRecoveryRole.STAGE &&
                        target.state == SyncRecoveryVersionState.MISSING)
            }.all { canRemoveArtifact(roots, it) }
            return stageReady && targetBeforePublish && artifactsSafe
        }
        val expected = journal.expectedTarget ?: return false
        val sourceProof = when {
            journal.expectedSource != null -> source?.let {
                matchesExpected(it, journal.expectedSource, journal.expectedSourceSha256)
            } == true
            else -> source?.state == SyncRecoveryVersionState.MISSING
        }
        if (!sourceProof) return false
        val backupCaptured = backup?.let { matchesExpected(it, expected, journal.expectedTargetSha256) } == true
        val originalUnchanged = target.state == SyncRecoveryVersionState.PRESENT &&
            matchesExpected(target, expected, journal.expectedTargetSha256) &&
            (!expected.directory || canRemoveArtifact(roots, target))
        val deletionCompleted = target.state == SyncRecoveryVersionState.MISSING &&
            (backupCaptured || backup?.state == SyncRecoveryVersionState.MISSING)
        return (backupCaptured && target.state == SyncRecoveryVersionState.MISSING || originalUnchanged || deletionCompleted) &&
            (backup?.state != SyncRecoveryVersionState.PRESENT || canRemoveArtifact(roots, backup))
    }

    private fun canRemoveArtifact(roots: Roots, version: SyncRecoveryVersion): Boolean {
        if (version.state != SyncRecoveryVersionState.PRESENT || version.entry == null) return false
        return !version.entry.directory || isEmptyDirectory(roots.get(version.side), version.relativePath)
    }

    private fun matchesExpected(
        version: SyncRecoveryVersion,
        expected: SyncEntry,
        expectedSha256: String? = null
    ): Boolean = version.state == SyncRecoveryVersionState.PRESENT && version.entry == expected &&
        (!expected.directory || version.sha256 != null) &&
        (expectedSha256 == null || version.sha256 == expectedSha256)

    private fun matchesExpectedNullable(
        version: SyncRecoveryVersion,
        expected: SyncEntry?,
        expectedSha256: String? = null
    ): Boolean = if (expected == null) version.state == SyncRecoveryVersionState.MISSING
        else matchesExpected(version, expected, expectedSha256)

    private fun removedRoles(
        action: SyncRecoveryAction,
        item: SyncRecoveryItem,
        versions: List<SyncRecoveryVersion>
    ): Set<SyncRecoveryRole> = when (action) {
        SyncRecoveryAction.RESTORE_STAGE, SyncRecoveryAction.RESTORE_BACKUP,
        SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE,
        SyncRecoveryAction.CONTINUE, SyncRecoveryAction.CLEANUP ->
            versions.filter {
                it.role in setOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP,
                    SyncRecoveryRole.CLEANUP_SOURCE, SyncRecoveryRole.CLEANUP_CAPTURE) &&
                    it.state == SyncRecoveryVersionState.PRESENT
            }.mapTo(linkedSetOf()) { it.role }
    }

    private fun resolveTarget(item: SyncRecoveryItem, requested: String?, targetRoot: Path): String? {
        val normalizeUnicodeNames = isNextcloudPath(targetRoot)
        fun equivalent(first: String, second: String): Boolean =
            first == second || normalizeUnicodeNames &&
                SyncPathNames.normalizeRelativePath(first) == SyncPathNames.normalizeRelativePath(second)
        val fixed = item.journal?.relativePath ?: item.targetRelativePath
        if (requested == null) {
            fixed?.let(::rejectTargetPath)
            return fixed
        }
        val resolved = if ('/' in requested) {
            SyncPlanner.validateRelativePath(requested)
            requested
        } else {
            SyncPlanner.validateRelativePath(requested)
            if (item.parentRelativePath.isEmpty()) requested else "${item.parentRelativePath}/$requested"
        }
        SyncPlanner.validateRelativePath(resolved)
        rejectTargetPath(resolved)
        val parent = parentPath(resolved)
        if (!equivalent(parent, item.parentRelativePath) || fileName(resolved).startsWith(RESERVED_PREFIX)) {
            throw IOException("Recovery target must be a normal filename in the artifact's directory")
        }
        if (fixed != null && !equivalent(fixed, resolved)) throw IOException("Journal target cannot be remapped")
        val candidateMatches = resolved in item.candidateTargetPaths || normalizeUnicodeNames &&
            item.candidateTargetPaths.any { equivalent(it, resolved) }
        if (item.journal == null && !candidateMatches && requested.contains('/')) {
            throw IOException("Recovery target is outside the candidate directory")
        }
        return resolved
    }

    private fun readVersion(
        root: Path,
        side: SyncSide,
        relativePath: String,
        role: SyncRecoveryRole,
        callbacks: SyncCallbacks,
        onBytes: (relativePath: String, bytes: Long, totalBytes: Long?) -> Unit = { _, _, _ -> }
    ): SyncRecoveryVersion {
        return try {
            SyncPlanner.validateRelativePath(relativePath)
            rejectReservedPath(relativePath)
            val path = SyncScanner.pathFor(root, relativePath)
            SyncScanner.validateAncestors(root, path, includeLeaf = true)
            val result = hashPath(root, path, callbacks, relativePath, onBytes)
            SyncRecoveryVersion(role, side, relativePath, result.entry, result.sha256,
                SyncRecoveryVersionState.PRESENT)
        } catch (_: NoSuchFileException) {
            val parent = SyncScanner.pathFor(root, relativePath).parent ?: root
            try {
                SyncScanner.validateAncestors(root, parent, includeLeaf = true)
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: InterruptedIOException) {
                throw exception
            } catch (exception: Exception) {
                return unreadableVersion(role, side, relativePath, exception)
            }
            SyncRecoveryVersion(role, side, relativePath, state = SyncRecoveryVersionState.MISSING)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: Exception) {
            unreadableVersion(role, side, relativePath, exception)
        }
    }

    private fun unreadableVersion(
        role: SyncRecoveryRole,
        side: SyncSide,
        relativePath: String,
        exception: Exception
    ): SyncRecoveryVersion {
        if (SyncRecoveryReadRetry.isTransientNetworkReadFailure(exception)) {
            throw SyncRecoveryReadException(side, relativePath, exception)
        }
        return SyncRecoveryVersion(role, side, relativePath,
            state = SyncRecoveryVersionState.UNREADABLE,
            error = exception.message?.take(MAX_ERROR_CHARS) ?: exception.javaClass.simpleName)
    }

    private fun hashPath(
        root: Path,
        path: Path,
        callbacks: SyncCallbacks,
        rootRelativePath: String,
        onBytes: (relativePath: String, bytes: Long, totalBytes: Long?) -> Unit = { _, _, _ -> }
    ): TreeResult {
        val attributes = freshAttributes(path)
        SyncScanner.requireSafeAttributes(path, attributes)
        if (!attributes.isDirectory) {
            onBytes(rootRelativePath, 0, attributes.size())
            val entry = SyncEntry(false, attributes.size(), SyncScanner.hashFile(path, attributes, callbacks) { bytes ->
                onBytes(rootRelativePath, bytes, attributes.size())
            })
            SyncScanner.validateAncestors(root, path, includeLeaf = true)
            val after = freshAttributes(path)
            SyncScanner.requireSafeAttributes(path, after)
            if (!sameAttributes(attributes, after)) throw IOException("Recovery file changed during comparison")
            return TreeResult(entry, entry.digest)
        }
        if (CryptomatorVault.isVaultRoot(path)) throw IOException("Unsupported sync recovery path")
        val entries = LinkedHashMap<String, SyncEntry>()
        var visited = 0
        fun walk(directory: Path, relative: String, depth: Int, expected: BasicFileAttributes?) {
            callbacks.checkCancelled()
            if (depth > MAX_DEPTH) throw IOException("Recovery tree is too deep")
            SyncScanner.validateAncestors(root, directory, includeLeaf = true)
            val before = readDirectory(directory, callbacks)
            if (expected != null && !sameAttributes(expected, before.attributes)) {
                throw IOException("Recovery directory changed during comparison")
            }
            SyncScanner.requireSafeAttributes(directory, before.attributes)
            if (!before.attributes.isDirectory) throw IOException("Recovery path is not a directory")
            if (relative.isNotEmpty()) entries[relative] = SyncEntry(true)
            for ((name, child) in before.children.toSortedMap()) {
                callbacks.checkCancelled()
                if (name == VAULT_MARKER || name == MASTER_KEY_MARKER) {
                    throw IOException("Unsupported sync recovery path")
                }
                val childRelative = if (relative.isEmpty()) name else "$relative/$name"
                SyncPlanner.validateRelativePath(childRelative)
                visited++
                if (visited > MAX_ENTRIES) throw IOException("Recovery tree is too large")
                SyncScanner.requireSafeAttributes(child.path, child.attributes)
                if (child.attributes.isDirectory) {
                    if (CryptomatorVault.isVaultRoot(child.path)) throw IOException("Unsupported sync recovery path")
                    walk(child.path, childRelative, depth + 1, child.attributes)
                } else {
                    if (child.attributes.size() < 0) throw IOException("Invalid recovery file size")
                    val displayPath = if (rootRelativePath.isEmpty()) childRelative
                        else "$rootRelativePath/$childRelative"
                    onBytes(displayPath, 0, child.attributes.size())
                    val digest = SyncScanner.hashFile(child.path, child.attributes, callbacks) { bytes ->
                        onBytes(displayPath, bytes, child.attributes.size())
                    }
                    entries[childRelative] = SyncEntry(false, child.attributes.size(), digest)
                }
            }
            val after = readDirectory(directory, callbacks)
            if (!sameListing(before, after)) throw IOException("Recovery directory changed during comparison")
            SyncScanner.validateAncestors(root, directory, includeLeaf = true)
        }
        walk(path, "", 0, attributes)
        val afterRoot = freshAttributes(path)
        if (!sameAttributes(attributes, afterRoot)) throw IOException("Recovery directory changed during comparison")
        SyncScanner.validateAncestors(root, path, includeLeaf = true)
        return TreeResult(SyncEntry(true), treeFingerprint(entries))
    }

    private fun walkMetadata(
        root: Path,
        side: SyncSide,
        inventory: RootInventory,
        callbacks: SyncCallbacks,
        onProgress: (relativePath: String, visited: Long) -> Unit,
        onDirectory: (relativePath: String, listing: DirectoryListing) -> Unit
    ) {
        val validated = root
        var visited = 0L
        fun walk(directory: Path, relative: String, depth: Int, expected: BasicFileAttributes?) {
            try {
                callbacks.checkCancelled()
                onProgress(relative, visited)
                if (depth > MAX_DEPTH) throw IOException("Sync recovery tree is too deep")
                SyncScanner.validateAncestors(validated, directory, includeLeaf = true)
                val before = readDirectory(directory, callbacks)
                if (expected != null && !sameAttributes(expected, before.attributes)) {
                    throw IOException("Sync recovery tree changed during discovery")
                }
                SyncScanner.requireSafeAttributes(directory, before.attributes)
                if (!before.attributes.isDirectory || CryptomatorVault.isVaultRoot(directory)) {
                    throw IOException("Unsupported sync recovery path")
                }
                inventory.children[relative] = before.children.keys
                for ((name, child) in before.children.toSortedMap()) {
                    callbacks.checkCancelled()
                    if (name == VAULT_MARKER || name == MASTER_KEY_MARKER) {
                        throw IOException("Unsupported sync recovery path")
                    }
                    val childRelative = if (relative.isEmpty()) name else "$relative/$name"
                    SyncPlanner.validateRelativePath(childRelative)
                    SyncScanner.requireSafeAttributes(child.path, child.attributes)
                    inventory.attributes[childRelative] = child.attributes
                    visited++
                    if (visited > MAX_ENTRIES) throw IOException("Sync recovery tree is too large")
                    if (child.attributes.size() < 0) throw IOException("Invalid sync recovery file size")
                }
                // Publish reserved names from this listing before requesting any child directories.
                onDirectory(relative, before)
                onProgress(relative, visited)
                for ((name, child) in before.children.toSortedMap()) {
                    callbacks.checkCancelled()
                    if (child.attributes.isDirectory) {
                        val childRelative = if (relative.isEmpty()) name else "$relative/$name"
                        walk(child.path, childRelative, depth + 1, child.attributes)
                    }
                }
                // Discovery only exposes candidate rows; it grants no mutation permission. A
                // second Depth:1 PROPFIND for every directory nearly doubles remote latency, so
                // mutations instead re-read and hash the selected paths in compare/apply.
                SyncScanner.validateAncestors(validated, directory, includeLeaf = true)
                callbacks.checkCancelled()
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: InterruptedIOException) {
                throw exception
            } catch (exception: SyncRecoveryReadException) {
                throw exception
            } catch (exception: Exception) {
                throw SyncRecoveryReadException(side, relative, exception)
            }
        }
        walk(validated, "", 0, null)
    }

    private fun readDirectory(directory: Path, callbacks: SyncCallbacks): DirectoryListing {
        if (directory is WebDavPath) {
            val snapshot = WebDavDirectorySnapshot.read(directory)
            val children = LinkedHashMap<String, Child>()
            for ((name, member) in snapshot.members) {
                callbacks.checkCancelled()
                if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\\' in name ||
                    name.any(Char::isISOControl)
                ) throw IOException("Invalid WebDAV recovery member")
                SyncPlanner.validateRelativePath(name)
                children[name] = Child(member.path, member.attributes)
            }
            return DirectoryListing(snapshot.attributes, children)
        }
        val attributes = freshAttributes(directory)
        SyncScanner.requireSafeAttributes(directory, attributes)
        if (!attributes.isDirectory) throw IOException("Recovery path is not a directory")
        val children = LinkedHashMap<String, Child>()
        val stream: DirectoryStream<Path> = directory.newDirectoryStream()
        try {
            for (path in stream) {
                callbacks.checkCancelled()
                val name = SyncScanner.nameOf(path)
                if (children.containsKey(name)) throw IOException("Ambiguous sync recovery filename")
                val childAttributes = freshAttributes(path)
                children[name] = Child(path, childAttributes)
            }
        } finally {
            stream.close()
        }
        return DirectoryListing(attributes, children)
    }

    private fun freshAttributes(path: Path): BasicFileAttributes = when (path) {
        is WebDavPath -> try {
            WebDavDirectorySnapshot.readFreshFileAttributes(path)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (fileFailure: Exception) {
            try {
                WebDavDirectorySnapshot.read(path).attributes
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: InterruptedIOException) {
                throw exception
            } catch (_: Exception) {
                throw fileFailure
            }
        }
        else -> Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }

    private fun sameListing(first: DirectoryListing, second: DirectoryListing): Boolean =
        sameAttributes(first.attributes, second.attributes) &&
            first.children.keys == second.children.keys && first.children.all { (name, child) ->
                second.children[name]?.let { sameAttributes(child.attributes, it.attributes) } == true
            }

    private fun sameAttributes(first: BasicFileAttributes, second: BasicFileAttributes): Boolean =
        first.isDirectory == second.isDirectory && first.isRegularFile == second.isRegularFile &&
            first.isSymbolicLink == second.isSymbolicLink && first.isOther == second.isOther &&
            first.size() == second.size() && first.lastModifiedTime() == second.lastModifiedTime() &&
            (first.fileKey() == null || second.fileKey() == null || first.fileKey() == second.fileKey()) &&
            first.strongEntityTag == second.strongEntityTag

    private fun discoverArtifactsInDirectory(
        side: SyncSide,
        parent: String,
        listing: DirectoryListing
    ): List<ArtifactGroup> = artifactGroups(side, parent, listing.children.keys)

    private fun discoverArtifactsInInventory(
        side: SyncSide,
        parent: String,
        inventory: RootInventory
    ): List<ArtifactGroup> = artifactGroups(side, parent,
        inventory.children[parent].orEmpty())

    private fun artifactGroups(side: SyncSide, parent: String, names: Collection<String>): List<ArtifactGroup> {
        val groups = LinkedHashMap<String, ArtifactGroup>()
        for (name in names.sorted()) {
            if (!name.startsWith(RESERVED_PREFIX)) continue
            val path = if (parent.isEmpty()) name else "$parent/$name"
            val match = ARTIFACT_NAME.matchEntire(name)
            val token = match?.groupValues?.get(1)?.takeIf(::isUuid)
            val key = if (token != null) "$side\u0000$parent\u0000$token" else "$side\u0000$path"
            val group = groups.getOrPut(key) { ArtifactGroup(token, side, parent) }
            when {
                match?.groupValues?.get(2) == "stage" && group.stage == null -> group.stage = path
                match?.groupValues?.get(2) == "backup" && group.backup == null -> group.backup = path
                else -> group.unknown = path
            }
        }
        return groups.values.toList()
    }

    private fun artifactKey(artifact: ArtifactGroup): String = artifact.token?.let {
        "${artifact.side}\u0000${artifact.parent}\u0000$it"
    } ?: "${artifact.side}\u0000${artifact.unknown.orEmpty()}"

    private fun mergeArtifacts(first: ArtifactGroup, next: ArtifactGroup): ArtifactGroup = first.copy(
        stage = first.stage ?: next.stage,
        backup = first.backup ?: next.backup,
        unknown = first.unknown ?: next.unknown
    )

    private fun artifactId(artifact: ArtifactGroup): String = artifact.token?.let {
        "legacy:${artifact.side}:${artifact.parent}:$it"
    } ?: "legacy-unknown:${artifact.side}:${artifact.unknown.orEmpty()}"

    private fun matchingJournalArtifact(
        journal: SyncRecoveryJournal,
        artifacts: List<ArtifactGroup>
    ): ArtifactGroup? = artifacts.firstOrNull {
        val stageCompatible = journal.stageRelativePath == null || it.stage == null ||
            it.stage == journal.stageRelativePath
        val backupCompatible = journal.backupRelativePath == null || it.backup == null ||
            it.backup == journal.backupRelativePath
        val sameRecordedArtifact = (journal.stageRelativePath != null &&
            it.stage == journal.stageRelativePath) || (journal.backupRelativePath != null &&
            it.backup == journal.backupRelativePath)
        it.side == journal.side && it.parent == parentPath(journal.relativePath) &&
            stageCompatible && backupCompatible &&
            (sameRecordedArtifact || it.token == journal.id && it.stage == null && it.backup == null)
    }

    private fun journalItem(
        journal: SyncRecoveryJournal,
        matching: ArtifactGroup?,
        inventories: Map<SyncSide, RootInventory>,
        baseline: Map<String, SyncEntry>
    ) = SyncRecoveryItem(
        id = journal.id,
        side = journal.side,
        parentRelativePath = parentPath(journal.relativePath),
        targetRelativePath = journal.relativePath,
        stageRelativePath = journal.stageRelativePath ?: matching?.stage,
        backupRelativePath = journal.backupRelativePath ?: matching?.backup,
        journal = journal,
        candidateTargetPaths = candidates(parentPath(journal.relativePath), inventories, baseline)
    )

    private fun legacyItem(
        artifact: ArtifactGroup,
        inventories: Map<SyncSide, RootInventory>,
        baseline: Map<String, SyncEntry>
    ): SyncRecoveryItem = SyncRecoveryItem(
        id = artifactId(artifact),
        side = artifact.side,
        parentRelativePath = artifact.parent,
        targetRelativePath = null,
        stageRelativePath = artifact.stage ?: artifact.unknown,
        backupRelativePath = artifact.backup,
        journal = null,
        candidateTargetPaths = candidates(artifact.parent, inventories, baseline)
    )

    private fun readParentInventory(
        root: Path,
        side: SyncSide,
        relativePath: String,
        inventory: RootInventory,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit,
        allowMissing: Boolean
    ) {
        callbacks.checkCancelled()
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.DISCOVERING, side, relativePath))
        try {
            val directory = if (relativePath.isEmpty()) root else SyncScanner.pathFor(root, relativePath)
            SyncScanner.validateAncestors(root, directory, includeLeaf = true)
            val listing = readDirectory(directory, callbacks)
            SyncScanner.requireSafeAttributes(directory, listing.attributes)
            if (!listing.attributes.isDirectory || CryptomatorVault.isVaultRoot(directory)) {
                throw IOException("Recovery candidate parent is not a supported directory")
            }
            inventory.children[relativePath] = listing.children.keys
            for ((name, child) in listing.children) {
                val childPath = if (relativePath.isEmpty()) name else "$relativePath/$name"
                SyncPlanner.validateRelativePath(childPath)
                SyncScanner.requireSafeAttributes(child.path, child.attributes)
                inventory.attributes[childPath] = child.attributes
            }
            callbacks.checkCancelled()
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: NoSuchFileException) {
            if (!allowMissing) throw SyncRecoveryReadException(side, relativePath, exception)
        } catch (exception: SyncRecoveryReadException) {
            throw exception
        } catch (exception: Exception) {
            throw SyncRecoveryReadException(side, relativePath, exception)
        }
    }

    private fun candidates(
        parent: String,
        inventories: Map<SyncSide, RootInventory>,
        baseline: Map<String, SyncEntry>
    ): List<String> {
        val names = linkedSetOf<String>()
        for (side in listOf(SyncSide.LEFT, SyncSide.RIGHT)) {
            inventories.getValue(side).children[parent].orEmpty()
                .filterTo(names) { !it.startsWith(RESERVED_PREFIX) }
        }
        baseline.keys.asSequence().filter { parentPath(it) == parent && !fileName(it).startsWith(RESERVED_PREFIX) }
            .mapTo(names, ::fileName)
        return names.map { if (parent.isEmpty()) it else "$parent/$it" }.sorted()
    }

    private fun readVersion(
        roots: Roots,
        side: SyncSide,
        relativePath: String,
        role: SyncRecoveryRole,
        callbacks: SyncCallbacks
    ): SyncRecoveryVersion = readVersion(roots.get(side), side, relativePath, role, callbacks)

    private fun rawRoots(task: SyncTask): Roots = Roots(
        Paths.get(URI(task.leftUri)).toAbsolutePath().normalize(),
        Paths.get(URI(task.rightUri)).toAbsolutePath().normalize()
    )

    private fun roots(task: SyncTask): Roots {
        val raw = rawRoots(task)
        val left = SyncScanner.validateRoot(raw.left)
        val right = SyncScanner.validateRoot(raw.right)
        if (SyncRunner.rootsOverlap(left, right)) throw IOException("Sync roots overlap")
        return Roots(left, right)
    }

    private fun roots(
        task: SyncTask,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): Roots = discoveryRoots(task, callbacks, onProgress)

    private fun rootsForReadOnlyArtifact(
        task: SyncTask,
        side: SyncSide,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): Roots {
        val raw = rawRoots(task)
        val validated = discoveryRoot(side, raw.get(side), callbacks, onProgress)
        return if (side == SyncSide.LEFT) Roots(validated, raw.right) else Roots(raw.left, validated)
    }

    private fun discoveryRoots(
        task: SyncTask,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): Roots {
        val raw = rawRoots(task)
        val left = discoveryRoot(SyncSide.LEFT, raw.left, callbacks, onProgress)
        val right = discoveryRoot(SyncSide.RIGHT, raw.right, callbacks, onProgress)
        if (SyncRunner.rootsOverlap(left, right)) throw IOException("Sync roots overlap")
        return Roots(left, right)
    }

    private fun discoveryRoot(
        side: SyncSide,
        path: Path,
        callbacks: SyncCallbacks,
        onProgress: (SyncRecoveryProgress) -> Unit
    ): Path {
        callbacks.checkCancelled()
        onProgress(SyncRecoveryProgress(SyncRecoveryStage.WAITING, side, ""))
        return try {
            SyncScanner.validateRoot(path)
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: InterruptedIOException) {
            throw exception
        } catch (exception: Exception) {
            throw SyncRecoveryReadException(side, "", exception)
        }
    }

    private fun validateJournalTaskBinding(journal: SyncRecoveryJournal, roots: Roots) {
        validateJournalBinding(journal, roots)
    }

    /**
     * Old journals stored the user's spelling while Nextcloud may expose the same path in NFC.
     * Normalize only the path fields belonging to a recognized Nextcloud root before matching
     * artifacts or validating the journal. Root URIs and all content proofs remain unchanged.
     */
    private fun normalizeJournalPaths(journal: SyncRecoveryJournal, roots: Roots): SyncRecoveryJournal {
        val sourceSide = journal.sourceSide ?: when (journal.sourceRootUri) {
            roots.left.toUri().toString() -> SyncSide.LEFT
            roots.right.toUri().toString() -> SyncSide.RIGHT
            else -> null
        }
        return journal.copy(
            relativePath = normalizePathForRoot(roots.get(journal.side), journal.relativePath),
            sourceRelativePath = journal.sourceRelativePath?.let { path ->
                sourceSide?.let { normalizePathForRoot(roots.get(it), path) } ?: path
            },
            stageRelativePath = journal.stageRelativePath?.let {
                normalizePathForRoot(roots.get(journal.side), it)
            },
            backupRelativePath = journal.backupRelativePath?.let {
                normalizePathForRoot(roots.get(journal.side), it)
            },
            cleanupRelativePath = journal.cleanupRelativePath?.let {
                normalizePathForRoot(roots.get(journal.side), it)
            },
            cleanupCaptureRelativePath = journal.cleanupCaptureRelativePath?.let {
                normalizePathForRoot(roots.get(journal.side), it)
            },
            cleanupKeeperRelativePath = journal.cleanupKeeperRelativePath?.let { path ->
                val side = journal.cleanupKeeperSide
                if (side == null) path else normalizePathForRoot(roots.get(side), path)
            }
        )
    }

    private fun normalizeItemPaths(item: SyncRecoveryItem, roots: Roots): SyncRecoveryItem {
        val journal = item.journal?.let { normalizeJournalPaths(it, roots) }
        val parent = normalizePathForRoot(roots.get(item.side), item.parentRelativePath)
        val target = item.targetRelativePath?.let { normalizePathForRoot(roots.get(item.side), it) }
        val stage = item.stageRelativePath?.let { normalizePathForRoot(roots.get(item.side), it) }
        val backup = item.backupRelativePath?.let { normalizePathForRoot(roots.get(item.side), it) }
        val candidates = item.candidateTargetPaths.map {
            normalizePathForRoot(roots.get(item.side), it)
        }
        val id = if (journal != null) item.id else when {
            item.id.startsWith("legacy:${item.side}:") ->
                "legacy:${item.side}:$parent:${item.id.substringAfterLast(':')}"
            item.id.startsWith("legacy-unknown:${item.side}:") ->
                "legacy-unknown:${item.side}:${stage.orEmpty()}"
            else -> item.id
        }
        return item.copy(
            id = id,
            parentRelativePath = parent,
            targetRelativePath = target,
            stageRelativePath = stage,
            backupRelativePath = backup,
            journal = journal,
            candidateTargetPaths = candidates
        )
    }

    private fun normalizePathForRoot(root: Path, relativePath: String): String = when {
        relativePath.isEmpty() || !isNextcloudPath(root) -> relativePath
        else -> SyncPathNames.normalizeRelativePath(relativePath)
    }

    private fun validateJournalBinding(journal: SyncRecoveryJournal, roots: Roots) {
        SyncPlanner.validateRelativePath(journal.relativePath)
        rejectTargetPath(journal.relativePath)
        if (fileName(journal.relativePath).startsWith(RESERVED_PREFIX)) {
            throw IOException("Journal target cannot be a recovery artifact")
        }
        val targetRoot = roots.get(journal.side)
        if (journal.targetRootUri != targetRoot.toUri().toString()) {
            throw IOException("Recovery journal belongs to a different target root")
        }
        val sourceSide = journal.sourceSide
        if (sourceSide != null && journal.sourceRootUri != roots.get(sourceSide).toUri().toString()) {
            throw IOException("Recovery journal belongs to a different source root")
        }
        if (sourceSide == null && journal.sourceRootUri !in listOf(roots.left.toUri().toString(), roots.right.toUri().toString())) {
            throw IOException("Recovery journal belongs to a different source root")
        }
        journal.sourceRelativePath?.let(SyncPlanner::validateRelativePath)
        for (artifact in listOfNotNull(journal.stageRelativePath, journal.backupRelativePath)) {
            SyncPlanner.validateRelativePath(artifact)
            rejectReservedPath(artifact)
            if (parentPath(artifact) != parentPath(journal.relativePath) ||
                ARTIFACT_NAME.matchEntire(fileName(artifact)) == null
            ) throw IOException("Invalid recovery journal artifact path")
        }
        journal.sourceRelativePath?.let(::rejectReservedPath)
        journal.expectedSourceSha256?.let(::validateSha256)
        journal.expectedTargetSha256?.let(::validateSha256)
        journal.cleanupRelativePath?.let { validateCleanupArtifactPath(it, journal) }
        journal.cleanupCaptureRelativePath?.let { validateCleanupArtifactPath(it, journal) }
        journal.cleanupExpectedSha256?.let(::validateSha256)
        journal.cleanupKeeperSha256?.let(::validateSha256)
        val hasCleanupIntent = journal.cleanupRelativePath != null
        val hasCleanupFields = journal.cleanupCaptureRelativePath != null || journal.cleanupExpectedEntry != null ||
            journal.cleanupExpectedSha256 != null || journal.cleanupKeeperSide != null ||
            journal.cleanupKeeperRelativePath != null || journal.cleanupKeeperEntry != null ||
            journal.cleanupKeeperSha256 != null || journal.cleanupRequiresMissingTarget
        if (hasCleanupIntent) {
            if (journal.cleanupCaptureRelativePath == null || journal.cleanupExpectedEntry == null ||
                journal.cleanupExpectedSha256 == null || journal.cleanupRelativePath == journal.cleanupCaptureRelativePath
            ) throw IOException("Incomplete recovery cleanup journal")
            if (journal.cleanupRequiresMissingTarget) {
                if (journal.kind != SyncRecoveryKind.DELETE || journal.cleanupKeeperSide != null ||
                    journal.cleanupKeeperRelativePath != null || journal.cleanupKeeperEntry != null ||
                    journal.cleanupKeeperSha256 != null
                ) throw IOException("Invalid delete cleanup proof")
            } else if (journal.cleanupKeeperSide != journal.side ||
                journal.cleanupKeeperRelativePath != journal.relativePath ||
                journal.cleanupKeeperEntry == null || journal.cleanupKeeperSha256 == null
            ) throw IOException("Incomplete recovery keeper proof")
        } else if (hasCleanupFields) {
            throw IOException("Recovery cleanup proof has no source artifact")
        }
    }

    private fun validateCleanupArtifactPath(path: String, journal: SyncRecoveryJournal) {
        SyncPlanner.validateRelativePath(path)
        rejectReservedPath(path)
        if (parentPath(path) != parentPath(journal.relativePath) ||
            ARTIFACT_NAME.matchEntire(fileName(path)) == null
        ) throw IOException("Invalid recovery cleanup artifact path")
    }

    private fun comparisonFingerprint(
        task: SyncTask,
        roots: Roots,
        item: SyncRecoveryItem,
        target: String?,
        versions: List<SyncRecoveryVersion>
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun add(value: String?) {
            val bytes = (value ?: "<null>").toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        add(task.id); add(roots.left.toUri().toString()); add(roots.right.toUri().toString())
        add(item.id); add(item.side.name); add(item.parentRelativePath); add(target)
        add(item.stageRelativePath); add(item.backupRelativePath)
        item.journal?.let { journal ->
            add(journal.id); add(journal.kind.name); add(journal.side.name); add(journal.relativePath)
            add(journal.sourceSide?.name); add(journal.sourceRelativePath)
            add(journal.sourceRootUri); add(journal.targetRootUri)
            add(journal.stageRelativePath); add(journal.backupRelativePath); add(journal.phase.name)
            add(journal.expectedSource?.let(::entryText)); add(journal.expectedTarget?.let(::entryText))
            add(journal.expectedSourceSha256); add(journal.expectedTargetSha256)
            add(journal.cleanupRelativePath); add(journal.cleanupCaptureRelativePath)
            add(journal.cleanupExpectedEntry?.let(::entryText)); add(journal.cleanupExpectedSha256)
            add(journal.cleanupKeeperSide?.name); add(journal.cleanupKeeperRelativePath)
            add(journal.cleanupKeeperEntry?.let(::entryText)); add(journal.cleanupKeeperSha256)
            add(journal.cleanupRequiresMissingTarget.toString())
        }
        for (version in versions.sortedWith(compareBy({ it.role.name }, { it.side.name }, { it.relativePath }))) {
            add(version.role.name); add(version.side.name); add(version.relativePath); add(version.state.name)
            add(version.entry?.let(::entryText)); add(version.sha256); add(version.error)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun treeFingerprint(entries: Map<String, SyncEntry>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        fun addString(value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
            digest.update(bytes)
        }
        for ((path, entry) in entries.toSortedMap()) {
            addString(path); addString(if (entry.directory) "directory" else "file")
            digest.update(ByteBuffer.allocate(8).putLong(entry.size).array())
            addString(entry.digest)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun entryText(entry: SyncEntry): String =
        "${if (entry.directory) 'd' else 'f'}:${entry.size}:${entry.digest}"

    internal fun emptyDirectorySha256(): String = treeFingerprint(emptyMap())

    internal fun snapshotSubtreeSha256(rootPath: String, snapshot: Map<String, SyncEntry>): String? {
        if (snapshot[rootPath]?.directory != true) return null
        val entries = snapshot.asSequence()
            .filter { (path, _) -> path != rootPath && SyncPlanner.isDescendant(path, rootPath) }
            .associate { (path, entry) -> path.removePrefix("$rootPath/") to entry }
        return treeFingerprint(entries)
    }

    private fun sameVersion(first: SyncRecoveryVersion, second: SyncRecoveryVersion): Boolean =
        first.state == second.state && first.entry == second.entry && first.sha256 == second.sha256

    private fun isEmptyDirectory(root: Path, relativePath: String): Boolean = try {
        val directory = SyncScanner.pathFor(root, relativePath)
        SyncScanner.validateAncestors(root, directory, includeLeaf = true)
        if (directory is WebDavPath) {
            WebDavDirectorySnapshot.read(directory).members.isEmpty()
        } else {
            val stream = directory.newDirectoryStream()
            try { !stream.iterator().hasNext() } finally { stream.close() }
        }
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: InterruptedIOException) {
        throw exception
    } catch (_: Exception) {
        false
    }

    private fun rejectReservedPath(relativePath: String) {
        if (relativePath.split('/').any { it == VAULT_MARKER || it == MASTER_KEY_MARKER }) {
            throw IOException("Unsupported sync recovery path")
        }
    }

    private fun rejectTargetPath(relativePath: String) {
        rejectReservedPath(relativePath)
        if (relativePath.split('/').any { it.startsWith(RESERVED_PREFIX) }) {
            throw IOException("Recovery target cannot be a reserved artifact path")
        }
    }

    private fun validateSha256(value: String) {
        if (!SHA256.matches(value)) throw IOException("Invalid recovery journal digest")
    }

    private fun parentPath(path: String): String = path.substringBeforeLast('/', "")
    private fun fileName(path: String): String = path.substringAfterLast('/')
    private fun isUuid(value: String): Boolean = try { UUID.fromString(value).toString() == value.lowercase() } catch (_: Exception) { false }

    private val SyncRecoveryComparison.versionsByRole: Map<SyncRecoveryRole, SyncRecoveryVersion>
        get() = versions.associateBy { it.role }

    private fun SyncRecoveryComparison.version(role: SyncRecoveryRole): SyncRecoveryVersion =
        versionsByRole[role] ?: throw SyncRecoveryException()

    private fun SyncRecoveryComparison.versionOrNull(role: SyncRecoveryRole): SyncRecoveryVersion? =
        versionsByRole[role]

    private fun SyncRecoveryJournal.withoutCleanupIntent(): SyncRecoveryJournal = copy(
        cleanupRelativePath = null,
        cleanupCaptureRelativePath = null,
        cleanupExpectedEntry = null,
        cleanupExpectedSha256 = null,
        cleanupKeeperSide = null,
        cleanupKeeperRelativePath = null,
        cleanupKeeperEntry = null,
        cleanupKeeperSha256 = null,
        cleanupRequiresMissingTarget = false
    )

    private object RecoveryCallbacks : SyncCallbacks {
        override val loggingEnabled: Boolean get() = false
        override fun checkCancelled() {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("Recovery cancelled")
        }
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }

    private const val RESERVED_PREFIX = ".materialfiles-sync-"
    private const val VAULT_MARKER = "vault.cryptomator"
    private const val MASTER_KEY_MARKER = "masterkey.cryptomator"
    private const val MAX_DEPTH = 128
    private const val MAX_ENTRIES = 100_000
    private const val MAX_ERROR_CHARS = 160
    private val ARTIFACT_NAME = Regex("^\\.materialfiles-sync-([A-Za-z0-9-]+)\\.(stage|backup)$")
    private val SHA256 = Regex("^[0-9a-fA-F]{64}$")
}
