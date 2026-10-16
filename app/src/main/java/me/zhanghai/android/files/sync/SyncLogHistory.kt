/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

/** Severity is kept independent of presentation so every log surface uses the same meaning. */
enum class SyncLogSeverity { INFO, SUCCESS, WARNING, ERROR }

data class SyncLogRun(
    val key: String,
    val runId: String?,
    val entries: List<SyncLog>,
    val terminal: SyncLog? = entries.lastOrNull { it.event in TERMINAL_EVENTS }
) {
    private companion object {
        val TERMINAL_EVENTS = setOf(
            "COMPLETE", "PAUSED", "CONFLICT", "DELETION_REVIEW", "RECOVERY_REQUIRED",
            "MOBILE_DATA_BLOCKED", "ERROR", "INTERRUPTED"
        )
    }
}

internal object SyncLogHistory {
    private data class GroupBuilder(
        val runId: String?,
        val firstPosition: Int,
        val newestFirstEntries: MutableList<SyncLog> = mutableListOf()
    )

    fun group(logs: List<SyncLog>): List<SyncLogRun> {
        if (logs.isEmpty()) return emptyList()

        // Repository logs arrive newest insertion first. Keep first-seen positions for group order,
        // then reverse each group independently to restore insertion order without trusting clocks.
        val namedRuns = linkedMapOf<String, GroupBuilder>()
        val groups = mutableListOf<GroupBuilder>()
        var legacy: GroupBuilder? = null

        fun flushLegacy() {
            legacy?.let(groups::add)
            legacy = null
        }

        logs.forEachIndexed { position, log ->
            val runId = runId(log)
            if (runId != null) {
                flushLegacy()
                val builder = namedRuns.getOrPut(runId) {
                    GroupBuilder(runId = runId, firstPosition = position).also(groups::add)
                }
                builder.newestFirstEntries += log
            } else {
                val builder = legacy ?: GroupBuilder(null, position).also { legacy = it }
                builder.newestFirstEntries += log
                if (log.event == "STARTED" || log.event == "RUN_STARTED") {
                    // Walking backwards, a start marker is the oldest edge of this legacy block.
                    flushLegacy()
                }
            }
        }
        flushLegacy()

        val keyCounts = mutableMapOf<String, Int>()
        return groups.sortedBy { it.firstPosition }.map { builder ->
            val entries = builder.newestFirstEntries.asReversed().toList()
            val baseKey = builder.runId?.let { "run:$it" } ?: entries.firstOrNull()?.let {
                "legacy:${it.timeMillis}:${it.event}:${it.relativePath}"
            } ?: "legacy:empty"
            val duplicateIndex = keyCounts.getOrDefault(baseKey, 0)
            keyCounts[baseKey] = duplicateIndex + 1
            val key = if (duplicateIndex == 0) baseKey else "$baseKey#$duplicateIndex"
            SyncLogRun(key, builder.runId, entries)
        }
    }

    fun severity(log: SyncLog): SyncLogSeverity {
        val reason = SyncLogData.parse(log.details)?.optString("reason").orEmpty()
        return when (log.event) {
            "FAILURE", "ERROR" -> SyncLogSeverity.ERROR
            "COMPLETE" -> SyncLogSeverity.SUCCESS
            "CONFLICT", "DELETION_REVIEW", "RECOVERY_REQUIRED", "MOBILE_DATA_BLOCKED" ->
                SyncLogSeverity.WARNING
            "PAUSED", "INTERRUPTED" -> when (reason) {
                "user_pause", "notification_pause", "scheduled_cancelled", "service_stopped",
                "task_disabled", "task_deleted", "cancelled" -> SyncLogSeverity.INFO
                "io_error", "callback_error", "error" -> SyncLogSeverity.ERROR
                else -> SyncLogSeverity.WARNING
            }
            else -> SyncLogSeverity.INFO
        }
    }

    private fun runId(log: SyncLog): String? =
        (SyncLogData.parse(log.details)?.opt("run") as? String)?.takeIf(String::isNotBlank)
}
