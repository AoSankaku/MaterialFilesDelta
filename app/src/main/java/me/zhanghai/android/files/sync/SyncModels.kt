package me.zhanghai.android.files.sync

enum class SyncMode { ONE_WAY, TWO_WAY }
enum class SyncSide { LEFT, RIGHT }
enum class SyncOperationKind { COPY, CREATE_DIRECTORY, DELETE }
enum class SyncStatus { IDLE, SCANNING, SYNCING, COMPLETE, PAUSED, CONFLICT, DELETION_REVIEW, ERROR }
enum class SyncScanStage { DISCOVERING, CHECKING }

data class SyncScanProgress(
    val stage: SyncScanStage,
    val side: SyncSide? = null,
    val completedEntries: Int = 0,
    val totalEntries: Int? = null,
    val checkedBytes: Long = 0,
    val totalBytes: Long? = null,
    val finalCheck: Boolean = false,
    val finished: Boolean = false
)

/** Equality deliberately uses content hashes instead of provider clocks. */
data class SyncEntry(
    val directory: Boolean,
    val size: Long = 0,
    val digest: String = "",
    val historyUncertain: Boolean = false
) {
    val isUnknownHistory: Boolean get() = historyUncertain || digest == UNKNOWN_HISTORY_DIGEST

    companion object {
        const val UNKNOWN_HISTORY_DIGEST = "materialfiles:unknown-history:v1"
        val UNKNOWN_HISTORY = SyncEntry(
            directory = true,
            size = 0,
            digest = UNKNOWN_HISTORY_DIGEST,
            historyUncertain = true
        )
    }
}

data class SyncOperation(
    val kind: SyncOperationKind,
    val side: SyncSide,
    val relativePath: String,
    val sourceSide: SyncSide? = null,
    val expectedSource: SyncEntry? = null,
    val expectedTarget: SyncEntry? = null,
    /** A source path whose captured subtree must remain unchanged while replacing a target type. */
    val replacementSourcePath: String? = null,
    /** Resolution deletes run before any creation/copy so directory replacements can be prepared. */
    val resolutionPreparation: Boolean = false
)

data class SyncPlan(
    val operations: List<SyncOperation>,
    val conflicts: List<String>,
    val requiresDeletionApproval: Boolean,
    val fingerprint: String
)

data class SyncTask(
    val id: String,
    val name: String,
    val leftUri: String,
    val rightUri: String,
    val mode: SyncMode,
    val enabled: Boolean = true,
    val intervalMinutes: Int = 15,
    val logEnabled: Boolean = true,
    val backgroundEnabledOverride: Boolean? = null,
    val blockMobileTwoWayOverride: Boolean? = null,
    val scheduleAnchorOverride: Boolean = false,
    val scheduleAnchorMillis: Long? = null
) {
    fun isBackgroundEnabled(global: Boolean): Boolean = backgroundEnabledOverride ?: global

    fun scheduleAnchor(global: Long?): Long? =
        if (scheduleAnchorOverride) scheduleAnchorMillis else global

    /** Zero is the persisted manual-only interval; it never enables a scheduled start. */
    fun isSchedulingEnabled(global: Boolean): Boolean =
        enabled && intervalMinutes > 0 && isBackgroundEnabled(global)

    fun isMobileTwoWayBlocked(global: Boolean): Boolean = blockMobileTwoWayOverride ?: global
}

/** Snapshots captured when a run paused on conflicts. Maps contain sync-relative paths. */
data class SyncComparison(
    val left: Map<String, SyncEntry>,
    val right: Map<String, SyncEntry>,
    val baseline: Map<String, SyncEntry>,
    val originalPlanFingerprint: String,
    /** Canonical root URIs, separated by NUL, as used for plan fingerprints. */
    val identity: String,
    val conflicts: List<String>
) {
    val conflictRoots: List<String> by lazy(LazyThreadSafetyMode.PUBLICATION) {
        SyncPlanner.conflictRoots(conflicts)
    }
}

/** A one-run choice for every conflict root, or one mirror direction for all roots. */
data class SyncResolution(
    val comparisonFingerprint: String,
    val choices: Map<String, SyncSide> = emptyMap(),
    val mirrorSide: SyncSide? = null
)

/** A reusable per-conflict draft bound to the exact subtree state it was chosen for. */
data class SyncRememberedChoice(
    val side: SyncSide,
    val scopeFingerprint: String
)

data class SyncSettings(
    val backgroundEnabled: Boolean = false,
    val blockMobileTwoWay: Boolean = true,
    val scheduleAnchorMillis: Long? = null
)

data class SyncRecord(
    val task: SyncTask,
    val status: SyncStatus = SyncStatus.IDLE,
    val completed: Int = 0,
    val total: Int = 0,
    val bytes: Long = 0,
    val totalBytes: Long = 0,
    val lastRunMillis: Long = 0,
    val detail: String = "",
    val pendingDeletes: List<String> = emptyList(),
    val pendingPlanFingerprint: String? = null,
    val baseline: Map<String, SyncEntry> = emptyMap(),
    val initialized: Boolean = false,
    val conflicts: List<String> = emptyList(),
    val pendingResolution: SyncResolution? = null,
    val scanProgress: SyncScanProgress? = null,
    /** Estimate for the current scan/transfer phase, sampled from a monotonic clock. */
    val estimatedRemainingMillis: Long? = null,
    /** Per-root choices shown as drafts only when their captured conflict scopes still match. */
    val rememberedChoices: Map<String, SyncRememberedChoice> = emptyMap()
)

data class SyncLog(
    val timeMillis: Long,
    val event: String,
    val relativePath: String,
    val details: String = ""
)

interface SyncCallbacks {
    fun checkCancelled()
    fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long)
    fun onOperation(operation: SyncOperation)
    fun onOperation(operation: SyncOperation, elapsedMillis: Long) = onOperation(operation)
    val loggingEnabled: Boolean get() = true
    fun onLog(event: String, relativePath: String = "", details: String = "", flush: Boolean = false) = Unit
    /** Called after a complete scan or cache invalidation; persistence is optional. */
    fun onScanCache(side: SyncSide, state: SyncDigestCacheState) = Unit
    /** Structured scan progress includes both roots and counts cached files as checked work. */
    fun onScanProgress(progress: SyncScanProgress) = Unit
    /** Persist before a recovery-sensitive copy, move, or delete is attempted. */
    fun onRecoveryJournal(journal: SyncRecoveryJournal) = Unit
    /** Called only after verification proves the transaction has no unresolved artifacts. */
    fun onRecoveryFinished(id: String) = Unit
    /** Called after each completed operation, so interrupted runs retain their history. */
    fun onCheckpoint(baseline: Map<String, SyncEntry>)
}

data class SyncRunResult(
    val status: SyncStatus,
    val baseline: Map<String, SyncEntry>,
    val plan: SyncPlan,
    val detail: String = "",
    val failure: SyncFailureDiagnostic? = null,
    val comparison: SyncComparison? = null
)
