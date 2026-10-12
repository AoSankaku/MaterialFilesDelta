package me.zhanghai.android.files.sync

import java.io.IOException

enum class SyncRecoveryKind { COPY, DELETE }

/** Phase is diagnostic only; recovery always verifies the files that currently exist. */
enum class SyncRecoveryPhase {
    PREPARED,
    STAGING,
    STAGED,
    CAPTURING_TARGET,
    BACKUP_CAPTURED,
    PUBLISHING,
    PUBLISHED,
    CLEANING_BACKUP,
    ROLLING_BACK
}

data class SyncRecoveryJournal(
    val id: String,
    val kind: SyncRecoveryKind,
    val side: SyncSide,
    val relativePath: String,
    val sourceSide: SyncSide? = null,
    val sourceRelativePath: String? = null,
    val sourceRootUri: String,
    val targetRootUri: String,
    val stageRelativePath: String? = null,
    val backupRelativePath: String? = null,
    val expectedSource: SyncEntry? = null,
    val expectedTarget: SyncEntry? = null,
    val expectedSourceSha256: String? = null,
    val expectedTargetSha256: String? = null,
    /** Reserved artifact being atomically moved aside before verified cleanup. */
    val cleanupRelativePath: String? = null,
    /** Private reserved path receiving [cleanupRelativePath] during verified cleanup. */
    val cleanupCaptureRelativePath: String? = null,
    val cleanupExpectedEntry: SyncEntry? = null,
    val cleanupExpectedSha256: String? = null,
    /** A present normal target that must remain unchanged while the artifact is removed. */
    val cleanupKeeperSide: SyncSide? = null,
    val cleanupKeeperRelativePath: String? = null,
    val cleanupKeeperEntry: SyncEntry? = null,
    val cleanupKeeperSha256: String? = null,
    /** For deletion cleanup, the mapped normal target must stay absent; source fields prove why. */
    val cleanupRequiresMissingTarget: Boolean = false,
    val phase: SyncRecoveryPhase = SyncRecoveryPhase.PREPARED
)

data class SyncRecoveryItem(
    val id: String,
    val side: SyncSide,
    val parentRelativePath: String,
    val targetRelativePath: String?,
    val stageRelativePath: String?,
    val backupRelativePath: String?,
    val journal: SyncRecoveryJournal?,
    val candidateTargetPaths: List<String>
)

enum class SyncRecoveryRole { SOURCE, TARGET, STAGE, BACKUP, CLEANUP_SOURCE, CLEANUP_CAPTURE }

typealias SyncRecoveryVersionRole = SyncRecoveryRole
enum class SyncRecoveryVersionState { PRESENT, MISSING, UNREADABLE }

data class SyncRecoveryVersion(
    val role: SyncRecoveryRole,
    val side: SyncSide,
    val relativePath: String,
    val entry: SyncEntry? = null,
    val sha256: String? = null,
    val state: SyncRecoveryVersionState = if (entry == null) SyncRecoveryVersionState.MISSING
        else SyncRecoveryVersionState.PRESENT,
    val error: String? = null
)

enum class SyncRecoveryAction { RESTORE_STAGE, RESTORE_BACKUP, RESTORE_CLEANUP_CAPTURE, CONTINUE, CLEANUP }

data class SyncRecoveryComparison(
    val item: SyncRecoveryItem,
    val targetRelativePath: String?,
    val versions: List<SyncRecoveryVersion>,
    val fingerprint: String,
    val availableActions: Set<SyncRecoveryAction>,
    val removedArtifactRoles: Map<SyncRecoveryAction, Set<SyncRecoveryRole>> = emptyMap()
)

enum class SyncRecoveryStage { WAITING, DISCOVERING, COMPARING }

/** Progress through metadata discovery or the explicit, content-hashing comparison step. */
data class SyncRecoveryProgress(
    val stage: SyncRecoveryStage,
    val side: SyncSide? = null,
    val relativePath: String? = null,
    val discoveredEntries: Long = 0,
    val checkedBytes: Long = 0,
    val totalBytes: Long? = null
)

/** Keeps the exact side and directory visible when discovery could not finish. */
class SyncRecoveryReadException(
    val side: SyncSide,
    val relativePath: String,
    cause: Throwable
) : IOException("Could not read sync recovery directory on $side: $relativePath", cause)
