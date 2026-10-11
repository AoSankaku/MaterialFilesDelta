package me.zhanghai.android.files.sync

enum class SyncMode { ONE_WAY, TWO_WAY }
enum class SyncSide { LEFT, RIGHT }
enum class SyncOperationKind { COPY, CREATE_DIRECTORY, DELETE }
enum class SyncStatus { IDLE, SCANNING, SYNCING, COMPLETE, PAUSED, CONFLICT, DELETION_REVIEW, ERROR }

/** Equality deliberately uses content hashes instead of provider clocks. */
data class SyncEntry(val directory: Boolean, val size: Long = 0, val digest: String = "")

data class SyncOperation(
    val kind: SyncOperationKind,
    val side: SyncSide,
    val relativePath: String,
    val sourceSide: SyncSide? = null,
    val expectedSource: SyncEntry? = null,
    val expectedTarget: SyncEntry? = null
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
    val blockMobileTwoWayOverride: Boolean? = null
) {
    fun isBackgroundEnabled(global: Boolean): Boolean = backgroundEnabledOverride ?: global

    fun isMobileTwoWayBlocked(global: Boolean): Boolean = blockMobileTwoWayOverride ?: global
}

data class SyncSettings(
    val backgroundEnabled: Boolean = false,
    val blockMobileTwoWay: Boolean = true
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
    val conflicts: List<String> = emptyList()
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
    /** Called after each completed operation, so interrupted runs retain their history. */
    fun onCheckpoint(baseline: Map<String, SyncEntry>)
}

data class SyncRunResult(
    val status: SyncStatus,
    val baseline: Map<String, SyncEntry>,
    val plan: SyncPlan,
    val detail: String = "",
    val failure: SyncFailureDiagnostic? = null
)
