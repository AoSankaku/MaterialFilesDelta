package me.zhanghai.android.files.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Device-local history is deliberately excluded from Android backup/restore. */
internal class SyncRepository(context: Context) {
    private val database = SQLiteDatabase.openOrCreateDatabase(
        File(context.noBackupFilesDir, "folder-sync.db"), null
    ).apply {
        execSQL("CREATE TABLE IF NOT EXISTS tasks (id TEXT PRIMARY KEY, config TEXT NOT NULL, state TEXT NOT NULL)")
        execSQL("CREATE TABLE IF NOT EXISTS baseline (task_id TEXT NOT NULL, path TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(task_id,path))")
        execSQL("CREATE TABLE IF NOT EXISTS comparisons (task_id TEXT PRIMARY KEY, fingerprint TEXT NOT NULL, identity TEXT NOT NULL)")
        execSQL("CREATE TABLE IF NOT EXISTS comparison_entries (task_id TEXT NOT NULL, snapshot TEXT NOT NULL, path TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(task_id,snapshot,path))")
        execSQL("CREATE TABLE IF NOT EXISTS comparison_conflicts (task_id TEXT NOT NULL, path TEXT NOT NULL, PRIMARY KEY(task_id,path))")
        execSQL("CREATE TABLE IF NOT EXISTS options (name TEXT PRIMARY KEY, value INTEGER NOT NULL)")
        // Recovery state is mandatory: never disable it when optional logs or digest caches fail.
        execSQL("CREATE TABLE IF NOT EXISTS recovery_journal (task_id TEXT NOT NULL, id TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(task_id,id))")
    }

    private var logsAvailable = true
    private var digestCacheAvailable = true

    init {
        try {
            database.execSQL("CREATE TABLE IF NOT EXISTS logs (id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT NOT NULL, time INTEGER NOT NULL, event TEXT NOT NULL, path TEXT NOT NULL, details TEXT NOT NULL DEFAULT '')")
            migrateLogDetails()
            database.execSQL("CREATE INDEX IF NOT EXISTS logs_task_id_id ON logs(task_id,id)")
            database.execSQL("CREATE INDEX IF NOT EXISTS logs_time ON logs(time)")
            pruneLogs()
        } catch (_: SQLiteException) {
            // Optional history must not prevent task configuration or checkpoints from opening.
            logsAvailable = false
        }
    }

    init {
        try {
            database.execSQL("CREATE TABLE IF NOT EXISTS digest_cache_roots (task_id TEXT NOT NULL, side TEXT NOT NULL, root TEXT NOT NULL, PRIMARY KEY(task_id,side))")
            database.execSQL("CREATE TABLE IF NOT EXISTS digest_cache (task_id TEXT NOT NULL, side TEXT NOT NULL, path TEXT NOT NULL, size INTEGER NOT NULL, modified TEXT NOT NULL, file_key TEXT, digest TEXT NOT NULL, etag TEXT, PRIMARY KEY(task_id,side,path))")
            migrateDigestCacheEntityTag()
        } catch (_: SQLiteException) {
            // The comparison cache is optional and must not prevent synchronization history from opening.
            digestCacheAvailable = false
        }
    }

    @Synchronized fun list(): List<SyncRecord> = database.rawQuery(
        "SELECT config,state FROM tasks ORDER BY rowid", null
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(decodeRecord(cursor.getString(0), cursor.getString(1)))
        }
    }

    @Synchronized fun get(id: String): SyncRecord? {
        val record = database.rawQuery("SELECT config,state FROM tasks WHERE id=?", arrayOf(id)).use {
            if (it.moveToFirst()) decodeRecord(it.getString(0), it.getString(1)) else null
        } ?: return null
        val baseline = database.rawQuery("SELECT path,data FROM baseline WHERE task_id=?", arrayOf(id)).use {
            buildMap {
                while (it.moveToNext()) put(it.getString(0), decodeEntry(JSONObject(it.getString(1))))
            }
        }
        return record.copy(baseline = baseline)
    }

    /** Loads the last paused comparison on demand; snapshots are stored outside task progress state. */
    @Synchronized fun comparison(id: String): SyncComparison? {
        val metadata = database.rawQuery(
            "SELECT fingerprint,identity FROM comparisons WHERE task_id=?", arrayOf(id)
        ).use { if (it.moveToFirst()) it.getString(0) to it.getString(1) else null } ?: return null
        val snapshots = mutableMapOf(
            "LEFT" to mutableMapOf<String, SyncEntry>(),
            "RIGHT" to mutableMapOf<String, SyncEntry>(),
            "BASELINE" to mutableMapOf<String, SyncEntry>()
        )
        database.rawQuery(
            "SELECT snapshot,path,data FROM comparison_entries WHERE task_id=?", arrayOf(id)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                snapshots[cursor.getString(0)]?.put(cursor.getString(1), decodeEntry(JSONObject(cursor.getString(2))))
            }
        }
        val conflicts = database.rawQuery(
            "SELECT path FROM comparison_conflicts WHERE task_id=? ORDER BY path", arrayOf(id)
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        val comparison = SyncComparison(
            snapshots.getValue("LEFT").toMap(), snapshots.getValue("RIGHT").toMap(),
            snapshots.getValue("BASELINE").toMap(), metadata.first, metadata.second, conflicts
        )
        SyncPlanner.validateSnapshot(comparison.left)
        SyncPlanner.validateSnapshot(comparison.right)
        SyncPlanner.validateSnapshot(comparison.baseline, allowHistoryUncertain = true)
        return comparison
    }

    @Synchronized fun saveComparison(id: String, comparison: SyncComparison) {
        SyncPlanner.validateSnapshot(comparison.left)
        SyncPlanner.validateSnapshot(comparison.right)
        SyncPlanner.validateSnapshot(comparison.baseline, allowHistoryUncertain = true)
        database.beginTransaction()
        try {
            val exists = database.rawQuery("SELECT 1 FROM tasks WHERE id=?", arrayOf(id)).use { it.moveToFirst() }
            if (!exists) return
            database.delete("comparison_entries", "task_id=?", arrayOf(id))
            database.delete("comparison_conflicts", "task_id=?", arrayOf(id))
            database.insertWithOnConflict("comparisons", null, ContentValues().apply {
                put("task_id", id)
                put("fingerprint", comparison.originalPlanFingerprint)
                put("identity", comparison.identity)
            }, SQLiteDatabase.CONFLICT_REPLACE)
            for ((snapshot, entries) in listOf(
                "LEFT" to comparison.left, "RIGHT" to comparison.right, "BASELINE" to comparison.baseline
            )) {
                for ((path, entry) in entries) {
                    database.insertOrThrow("comparison_entries", null, ContentValues().apply {
                        put("task_id", id)
                        put("snapshot", snapshot)
                        put("path", path)
                        put("data", encodeEntry(entry).toString())
                    })
                }
            }
            for (path in comparison.conflicts.distinct()) {
                database.insertOrThrow("comparison_conflicts", null, ContentValues().apply {
                    put("task_id", id)
                    put("path", path)
                })
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun clearComparison(id: String) {
        database.beginTransaction()
        try {
            database.delete("comparison_entries", "task_id=?", arrayOf(id))
            database.delete("comparison_conflicts", "task_id=?", arrayOf(id))
            database.delete("comparisons", "task_id=?", arrayOf(id))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun insert(record: SyncRecord) {
        database.insertOrThrow("tasks", null, ContentValues().apply {
            put("id", record.task.id)
            put("config", encodeTask(record.task).toString())
            put("state", encodeState(record).toString())
        })
    }

    @Synchronized fun update(record: SyncRecord) {
        database.update("tasks", ContentValues().apply {
            put("config", encodeTask(record.task).toString())
            put("state", encodeState(record).toString())
        }, "id=?", arrayOf(record.task.id))
    }

    @Synchronized fun checkpoint(id: String, before: Map<String, SyncEntry>, after: Map<String, SyncEntry>) {
        SyncPlanner.validateSnapshot(after, allowHistoryUncertain = true)
        database.beginTransaction()
        try {
            for (path in before.keys - after.keys) {
                database.delete("baseline", "task_id=? AND path=?", arrayOf(id, path))
            }
            for ((path, entry) in after) {
                if (before[path] == entry) continue
                val inserted = database.insertWithOnConflict("baseline", null, ContentValues().apply {
                    put("task_id", id)
                    put("path", path)
                    put("data", encodeEntry(entry).toString())
                }, SQLiteDatabase.CONFLICT_REPLACE)
                if (inserted == -1L) throw SQLiteException("Cannot save synchronization history")
            }
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun loadDigestCaches(
        taskId: String,
        shouldAbort: () -> Boolean = { false }
    ): Map<SyncSide, SyncDigestCacheState> {
        if (!digestCacheAvailable) return emptyMap()
        return try {
            val roots = mutableMapOf<SyncSide, String>()
            database.rawQuery(
                "SELECT side,root FROM digest_cache_roots WHERE task_id=?", arrayOf(taskId)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val side = runCatching { SyncSide.valueOf(cursor.getString(0)) }.getOrNull() ?: continue
                    roots[side] = cursor.getString(1)
                }
            }
            val files = mutableMapOf<SyncSide, MutableMap<String, SyncCachedDigest>>()
            var rowsVisited = 0
            database.rawQuery(
                "SELECT side,path,size,modified,file_key,digest,etag FROM digest_cache WHERE task_id=?",
                arrayOf(taskId)
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    if ((rowsVisited++ and CACHE_SAVE_CANCELLATION_INTERVAL_MASK) == 0 && shouldAbort()) {
                        throw DigestCacheLoadAborted()
                    }
                    val side = runCatching { SyncSide.valueOf(cursor.getString(0)) }.getOrNull() ?: continue
                    if (side !in roots) continue
                    val path = cursor.getString(1) ?: continue
                    if (!isValidCachePath(path)) continue
                    val modified = cursor.getString(3) ?: continue
                    val digestValue = cursor.getString(5) ?: continue
                    val digest = SyncCachedDigest(
                        cursor.getLong(2), modified,
                        if (cursor.isNull(4)) null else cursor.getString(4), digestValue,
                        if (cursor.isNull(6)) null else cursor.getString(6)
                    )
                    if (!digest.isValid()) continue
                    files.getOrPut(side) { mutableMapOf() }[path] = digest
                }
            }
            roots.mapValues { (side, root) ->
                SyncDigestCacheState(root, files[side].orEmpty().toMap())
            }
        } catch (_: DigestCacheLoadAborted) {
            emptyMap()
        } catch (_: Exception) {
            digestCacheAvailable = false
            emptyMap()
        }
    }

    /** Applies a digest snapshot diff. Cache failures are intentionally independent of task data. */
    @Synchronized fun saveDigestCache(
        taskId: String,
        side: SyncSide,
        before: SyncDigestCacheState?,
        after: SyncDigestCacheState,
        shouldAbort: () -> Boolean = { false }
    ): Boolean {
        if (!digestCacheAvailable) return false
        if (before != null && before.rootUri == after.rootUri && before.files == after.files) return true
        return try {
            var saved = false
            database.beginTransaction()
            try {
                if (shouldAbort()) throw DigestCacheSaveAborted()
                val taskExists = database.rawQuery(
                    "SELECT 1 FROM tasks WHERE id=?", arrayOf(taskId)
                ).use { it.moveToFirst() }
                if (!taskExists) return false

                val storedRoot = database.rawQuery(
                    "SELECT root FROM digest_cache_roots WHERE task_id=? AND side=?",
                    arrayOf(taskId, side.name)
                ).use { if (it.moveToFirst()) it.getString(0) else null }
                val canApplyDiff = storedRoot == after.rootUri && before?.rootUri == after.rootUri
                val previousFiles = if (canApplyDiff) before?.files.orEmpty() else emptyMap()
                if (!canApplyDiff) {
                    database.delete("digest_cache", "task_id=? AND side=?", arrayOf(taskId, side.name))
                    val insertedRoot = database.insertWithOnConflict("digest_cache_roots", null, ContentValues().apply {
                        put("task_id", taskId)
                        put("side", side.name)
                        put("root", after.rootUri)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    if (insertedRoot == -1L) throw SQLiteException("Cannot save synchronization cache root")
                }

                var rowsVisited = 0
                for (path in previousFiles.keys) {
                    if (path in after.files) continue
                    if ((rowsVisited++ and CACHE_SAVE_CANCELLATION_INTERVAL_MASK) == 0 && shouldAbort()) {
                        throw DigestCacheSaveAborted()
                    }
                    database.delete("digest_cache", "task_id=? AND side=? AND path=?",
                        arrayOf(taskId, side.name, path))
                }
                for ((path, digest) in after.files) {
                    if (previousFiles[path] == digest) continue
                    if ((rowsVisited++ and CACHE_SAVE_CANCELLATION_INTERVAL_MASK) == 0 && shouldAbort()) {
                        throw DigestCacheSaveAborted()
                    }
                    val inserted = database.insertWithOnConflict("digest_cache", null, ContentValues().apply {
                        put("task_id", taskId)
                        put("side", side.name)
                        put("path", path)
                        put("size", digest.size)
                        put("modified", digest.modifiedTime)
                        put("file_key", digest.fileKey)
                        put("digest", digest.digest)
                        put("etag", digest.strongEntityTag)
                    }, SQLiteDatabase.CONFLICT_REPLACE)
                    if (inserted == -1L) throw SQLiteException("Cannot save synchronization digest cache")
                }
                if (shouldAbort()) throw DigestCacheSaveAborted()
                database.setTransactionSuccessful()
                saved = true
            } catch (_: DigestCacheSaveAborted) {
                // Roll back optional cache updates promptly when a run is stopped.
            } finally {
                database.endTransaction()
            }
            saved
        } catch (_: SQLiteException) {
            digestCacheAvailable = false
            false
        }
    }

    @Synchronized fun clearDigestCache(taskId: String): Boolean {
        if (!digestCacheAvailable) return false
        return try {
            database.beginTransaction()
            try {
                database.delete("digest_cache", "task_id=?", arrayOf(taskId))
                database.delete("digest_cache_roots", "task_id=?", arrayOf(taskId))
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
            true
        } catch (_: SQLiteException) {
            digestCacheAvailable = false
            false
        }
    }

    @Synchronized fun remove(id: String) {
        check(!hasRecoveryJournals(id)) { "Cannot remove a task with unresolved recovery journals" }
        if (digestCacheAvailable) {
            try {
                database.delete("digest_cache", "task_id=?", arrayOf(id))
                database.delete("digest_cache_roots", "task_id=?", arrayOf(id))
            } catch (_: SQLiteException) {
                digestCacheAvailable = false
            }
        }
        database.beginTransaction()
        try {
            database.delete("baseline", "task_id=?", arrayOf(id))
            database.delete("comparison_entries", "task_id=?", arrayOf(id))
            database.delete("comparison_conflicts", "task_id=?", arrayOf(id))
            database.delete("comparisons", "task_id=?", arrayOf(id))
            if (logsAvailable) {
                try {
                    database.delete("logs", "task_id=?", arrayOf(id))
                } catch (_: SQLiteException) {
                    logsAvailable = false
                }
            }
            database.delete("tasks", "id=?", arrayOf(id))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun getRecoveryJournals(taskId: String): List<SyncRecoveryJournal> =
        database.rawQuery(
            "SELECT data FROM recovery_journal WHERE task_id=? ORDER BY id", arrayOf(taskId)
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(decodeRecoveryJournal(JSONObject(cursor.getString(0))))
                }
            }
        }

    @Synchronized fun hasRecoveryJournals(taskId: String): Boolean =
        database.rawQuery(
            "SELECT 1 FROM recovery_journal WHERE task_id=? LIMIT 1", arrayOf(taskId)
        ).use { it.moveToFirst() }

    /** Mandatory synchronous persistence used before any recovery-sensitive filesystem change. */
    @Synchronized fun saveRecoveryJournal(taskId: String, journal: SyncRecoveryJournal) {
        require(taskId.isNotBlank() && journal.id.isNotBlank())
        validateRecoveryJournal(journal)
        database.beginTransaction()
        try {
            val inserted = database.insertWithOnConflict(
                "recovery_journal", null, ContentValues().apply {
                    put("task_id", taskId)
                    put("id", journal.id)
                    put("data", encodeRecoveryJournal(journal).toString())
                }, SQLiteDatabase.CONFLICT_REPLACE
            )
            if (inserted == -1L) throw SQLiteException("Cannot save synchronization recovery journal")
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun removeRecoveryJournal(taskId: String, id: String) {
        database.beginTransaction()
        try {
            database.delete("recovery_journal", "task_id=? AND id=?", arrayOf(taskId, id))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun appendLog(id: String, event: String, path: String = "", details: String = "") =
        appendLogs(id, listOf(SyncLog(System.currentTimeMillis(), event, path, details)))

    @Synchronized fun appendLogs(id: String, logs: List<SyncLog>) {
        if (logs.isEmpty() || !logsAvailable) return
        try {
            database.beginTransaction()
            try {
                for (log in logs) {
                    database.insertOrThrow("logs", null, ContentValues().apply {
                        put("task_id", id)
                        put("time", log.timeMillis)
                        put("event", SyncLogData.truncateUtf8(log.event, MAX_LOG_EVENT_BYTES))
                        put("path", SyncLogData.truncateUtf8(log.relativePath, MAX_LOG_PATH_BYTES))
                        put("details", SyncLogData.boundedJson(log.details, MAX_LOG_DETAILS_BYTES))
                    })
                }
                pruneLogs(id)
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        } catch (_: SQLiteException) {
            logsAvailable = false
        }
    }

    @Synchronized fun logs(id: String): List<SyncLog> {
        if (!logsAvailable) return emptyList()
        return try {
            database.rawQuery(
                "SELECT time,event,path,details FROM logs WHERE task_id=? ORDER BY id DESC LIMIT $MAX_LOGS_PER_TASK", arrayOf(id)
            ).use {
                buildList {
                    while (it.moveToNext()) add(SyncLog(it.getLong(0), it.getString(1), it.getString(2), it.getString(3)))
                }
            }
        } catch (_: SQLiteException) {
            logsAvailable = false
            emptyList()
        }
    }

    @Synchronized fun clearLogs(id: String) {
        if (!logsAvailable) return
        try {
            database.delete("logs", "task_id=?", arrayOf(id))
        } catch (_: SQLiteException) {
            logsAvailable = false
        }
    }

    @Synchronized fun close() = database.close()

    var backgroundEnabled: Boolean
        @Synchronized get() = getOption(OPTION_BACKGROUND, 0) != 0
        @Synchronized set(value) = setOption(OPTION_BACKGROUND, if (value) 1 else 0)

    var blockMobileTwoWay: Boolean
        @Synchronized get() = getOption(OPTION_BLOCK_MOBILE_TWO_WAY, 1) != 0
        @Synchronized set(value) = setOption(OPTION_BLOCK_MOBILE_TWO_WAY, if (value) 1 else 0)

    var scheduleAnchorMillis: Long?
        @Synchronized get() = database.rawQuery(
            "SELECT value FROM options WHERE name=?", arrayOf(OPTION_SCHEDULE_ANCHOR)
        ).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0).takeIf {
                SyncSchedulePolicy.isValidAnchor(it)
            } else null
        }
        @Synchronized set(value) {
            require(SyncSchedulePolicy.isValidAnchor(value))
            if (value == null) {
                database.delete("options", "name=?", arrayOf(OPTION_SCHEDULE_ANCHOR))
            } else {
                setLongOption(OPTION_SCHEDULE_ANCHOR, value)
            }
        }

    var bandwidthLimitMbps: Int
        @Synchronized get() = getOption(OPTION_BANDWIDTH_LIMIT_MBPS, DEFAULT_BANDWIDTH_LIMIT_MBPS)
            .coerceIn(MIN_BANDWIDTH_LIMIT_MBPS, MAX_BANDWIDTH_LIMIT_MBPS)
        @Synchronized set(value) {
            require(value in MIN_BANDWIDTH_LIMIT_MBPS..MAX_BANDWIDTH_LIMIT_MBPS)
            setOption(OPTION_BANDWIDTH_LIMIT_MBPS, value)
        }

    private fun getOption(name: String, defaultValue: Int): Int =
        database.rawQuery("SELECT value FROM options WHERE name=?", arrayOf(name)).use {
            if (it.moveToFirst()) it.getInt(0) else defaultValue
        }

    private fun setOption(name: String, value: Int) {
        val inserted = database.insertWithOnConflict("options", null, ContentValues().apply {
            put("name", name)
            put("value", value)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        if (inserted == -1L) throw SQLiteException("Cannot save synchronization settings")
    }

    private fun setLongOption(name: String, value: Long) {
        val inserted = database.insertWithOnConflict("options", null, ContentValues().apply {
            put("name", name)
            put("value", value)
        }, SQLiteDatabase.CONFLICT_REPLACE)
        if (inserted == -1L) throw SQLiteException("Cannot save synchronization settings")
    }

    fun recoverInterrupted() {
        for (record in list()) {
            if (record.status == SyncStatus.SCANNING || record.status == SyncStatus.SYNCING) {
                update(record.copy(status = SyncStatus.PAUSED, detail = "interrupted", estimatedRemainingMillis = null))
                if (record.task.logEnabled) appendLog(record.task.id, "INTERRUPTED")
            }
        }
    }

    private fun migrateLogDetails() {
        val hasDetails = database.rawQuery("PRAGMA table_info(logs)", null).use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            var found = false
            while (cursor.moveToNext()) if (cursor.getString(nameColumn) == "details") found = true
            found
        }
        if (!hasDetails) database.execSQL("ALTER TABLE logs ADD COLUMN details TEXT NOT NULL DEFAULT ''")
    }

    private fun migrateDigestCacheEntityTag() {
        val hasEntityTag = database.rawQuery("PRAGMA table_info(digest_cache)", null).use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            var found = false
            while (cursor.moveToNext()) if (cursor.getString(nameColumn) == "etag") found = true
            found
        }
        if (!hasEntityTag) database.execSQL("ALTER TABLE digest_cache ADD COLUMN etag TEXT")
    }

    private fun pruneLogs(taskId: String? = null) {
        val cutoff = System.currentTimeMillis() - MAX_LOG_AGE_MILLIS
        database.delete("logs", "time<?", arrayOf(cutoff.toString()))
        if (taskId != null) {
            database.execSQL(
                "DELETE FROM logs WHERE task_id=? AND id NOT IN (SELECT id FROM logs WHERE task_id=? ORDER BY id DESC LIMIT $MAX_LOGS_PER_TASK)",
                arrayOf(taskId, taskId)
            )
        } else {
            val taskIds = database.rawQuery("SELECT DISTINCT task_id FROM logs", null).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
            }
            for (id in taskIds) pruneTaskLogs(id)
        }
        database.execSQL("DELETE FROM logs WHERE id NOT IN (SELECT id FROM logs ORDER BY id DESC LIMIT $MAX_LOGS_TOTAL)")
    }

    private fun pruneTaskLogs(taskId: String) {
        database.execSQL(
            "DELETE FROM logs WHERE task_id=? AND id NOT IN (SELECT id FROM logs WHERE task_id=? ORDER BY id DESC LIMIT $MAX_LOGS_PER_TASK)",
            arrayOf(taskId, taskId)
        )
    }

    private fun isValidCachePath(path: String): Boolean = try {
        SyncPlanner.validateRelativePath(path)
        true
    } catch (_: Exception) {
        false
    }

    private fun encodeTask(task: SyncTask) = JSONObject().apply {
        require(SyncSchedulePolicy.isValidAnchor(task.scheduleAnchorMillis))
        require(task.scheduleAnchorOverride || task.scheduleAnchorMillis == null)
        put("id", task.id); put("name", task.name)
        put("left", task.leftUri); put("right", task.rightUri)
        put("mode", task.mode.name); put("enabled", task.enabled)
        put("interval", task.intervalMinutes); put("logs", task.logEnabled)
        task.backgroundEnabledOverride?.let { put("backgroundEnabledOverride", it) }
        task.blockMobileTwoWayOverride?.let { put("blockMobileTwoWayOverride", it) }
        if (task.scheduleAnchorOverride) {
            put("scheduleAnchorOverride", true)
            put("scheduleAnchorMillis", task.scheduleAnchorMillis ?: JSONObject.NULL)
        }
    }

    private fun encodeState(record: SyncRecord) = JSONObject().apply {
        put("status", record.status.name); put("completed", record.completed); put("total", record.total)
        put("bytes", record.bytes); put("totalBytes", record.totalBytes); put("lastRun", record.lastRunMillis)
        put("detail", record.detail); put("deletes", JSONArray(record.pendingDeletes))
        put("fingerprint", record.pendingPlanFingerprint); put("initialized", record.initialized)
        put("conflicts", JSONArray(record.conflicts))
        if (record.rememberedChoices.isNotEmpty()) put("rememberedChoices", JSONObject().apply {
            for ((path, choice) in record.rememberedChoices.toSortedMap()) put(path, JSONObject().apply {
                put("side", choice.side.name)
                put("scopeFingerprint", choice.scopeFingerprint)
            })
        })
        record.estimatedRemainingMillis?.let { put("estimatedRemainingMillis", it) }
        record.pendingResolution?.let { put("pendingResolution", encodeResolution(it)) }
        record.scanProgress?.let { progress ->
            put("scanProgress", JSONObject().apply {
                put("stage", progress.stage.name)
                put("side", progress.side?.name)
                put("completedEntries", progress.completedEntries)
                put("totalEntries", progress.totalEntries)
                put("checkedBytes", progress.checkedBytes)
                put("totalBytes", progress.totalBytes)
                put("finalCheck", progress.finalCheck)
                put("finished", progress.finished)
            })
        }
    }

    private fun decodeRecord(config: String, state: String): SyncRecord {
        val task = JSONObject(config).let {
            val requestedAnchorOverride = it.optBoolean("scheduleAnchorOverride", false)
            val anchorFieldPresent = it.has("scheduleAnchorMillis")
            val anchorIsExplicitNull = anchorFieldPresent && it.isNull("scheduleAnchorMillis")
            val requestedAnchorMillis = if (!anchorFieldPresent || anchorIsExplicitNull) null else
                runCatching { it.getLong("scheduleAnchorMillis") }.getOrNull()
            val hasValidAnchor = (!anchorFieldPresent || anchorIsExplicitNull) ||
                requestedAnchorMillis != null && SyncSchedulePolicy.isValidAnchor(requestedAnchorMillis)
            SyncTask(it.getString("id"), it.getString("name"), it.getString("left"), it.getString("right"),
                SyncMode.valueOf(it.getString("mode")), it.getBoolean("enabled"), it.getInt("interval"), it.getBoolean("logs"),
                it.optNullableBoolean("backgroundEnabledOverride"), it.optNullableBoolean("blockMobileTwoWayOverride"),
                scheduleAnchorOverride = requestedAnchorOverride && hasValidAnchor,
                scheduleAnchorMillis = requestedAnchorMillis.takeIf { hasValidAnchor && requestedAnchorOverride })
        }
        return JSONObject(state).let {
            val deletes = it.getJSONArray("deletes")
            val conflicts = it.optJSONArray("conflicts") ?: JSONArray()
            SyncRecord(task, SyncStatus.valueOf(it.getString("status")), it.getInt("completed"), it.getInt("total"),
                it.getLong("bytes"), it.getLong("totalBytes"), it.getLong("lastRun"), it.getString("detail"),
                List(deletes.length()) { index -> deletes.getString(index) },
                if (it.isNull("fingerprint")) null else it.getString("fingerprint"), initialized = it.optBoolean("initialized"),
                conflicts = List(conflicts.length()) { index -> conflicts.getString(index) },
                pendingResolution = it.optJSONObject("pendingResolution")?.let { value ->
                    runCatching { decodeResolution(value) }.getOrNull()
                },
                scanProgress = it.optJSONObject("scanProgress")?.let { value ->
                    runCatching { decodeScanProgress(value) }.getOrNull()
                },
                estimatedRemainingMillis = if (it.isNull("estimatedRemainingMillis")) null else
                    runCatching { it.getLong("estimatedRemainingMillis").takeIf { value -> value >= 0 } }.getOrNull(),
                rememberedChoices = decodeRememberedChoices(it.optJSONObject("rememberedChoices")))
        }
    }

    private fun decodeRememberedChoices(json: JSONObject?): Map<String, SyncRememberedChoice> {
        if (json == null) return emptyMap()
        return buildMap {
            val keys = json.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                if (runCatching { SyncPlanner.validateRelativePath(path) }.isFailure) continue
                val choice = json.optJSONObject(path) ?: continue
                val side = runCatching { SyncSide.valueOf(choice.getString("side")) }.getOrNull() ?: continue
                val fingerprint = choice.optString("scopeFingerprint")
                    .takeIf(REMEMBERED_CHOICE_FINGERPRINT_PATTERN::matches) ?: continue
                put(path, SyncRememberedChoice(side, fingerprint))
            }
        }
    }

    private fun decodeScanProgress(json: JSONObject): SyncScanProgress {
        val progress = SyncScanProgress(
            SyncScanStage.valueOf(json.getString("stage")),
            json.optString("side").takeIf { it.isNotEmpty() && it != "null" }?.let(SyncSide::valueOf),
            json.getInt("completedEntries"),
            if (json.isNull("totalEntries")) null else json.getInt("totalEntries"),
            json.getLong("checkedBytes"),
            if (json.isNull("totalBytes")) null else json.getLong("totalBytes"),
            json.optBoolean("finalCheck"), json.optBoolean("finished")
        )
        require(progress.completedEntries >= 0 && progress.checkedBytes >= 0)
        progress.totalEntries?.let { require(it >= progress.completedEntries) }
        progress.totalBytes?.let { require(it >= progress.checkedBytes) }
        require(!progress.finished || (progress.stage == SyncScanStage.CHECKING &&
            progress.totalEntries == progress.completedEntries && progress.totalBytes == progress.checkedBytes))
        return progress
    }

    private fun encodeResolution(resolution: SyncResolution) = JSONObject().apply {
        put("comparisonFingerprint", resolution.comparisonFingerprint)
        put("mirrorSide", resolution.mirrorSide?.name)
        put("choices", JSONObject().apply {
            for ((path, side) in resolution.choices.toSortedMap()) put(path, side.name)
        })
    }

    private fun decodeResolution(json: JSONObject) = SyncResolution(
        json.getString("comparisonFingerprint"),
        json.optJSONObject("choices")?.let { choices ->
            buildMap {
                val keys = choices.keys()
                while (keys.hasNext()) {
                    val path = keys.next()
                    put(path, SyncSide.valueOf(choices.getString(path)))
                }
            }
        }.orEmpty(),
        json.optString("mirrorSide").takeIf(String::isNotEmpty)?.let(SyncSide::valueOf)
    )

    private fun encodeEntry(entry: SyncEntry) = JSONObject().apply {
        val value = if (entry.isUnknownHistory) SyncEntry.UNKNOWN_HISTORY else entry
        put("directory", value.directory); put("size", value.size); put("digest", value.digest)
        if (value.historyUncertain) put("historyUncertain", true)
    }

    private fun encodeRecoveryJournal(journal: SyncRecoveryJournal) = JSONObject().apply {
        put("id", journal.id)
        put("kind", journal.kind.name)
        put("side", journal.side.name)
        put("relativePath", journal.relativePath)
        put("sourceSide", journal.sourceSide?.name)
        put("sourceRelativePath", journal.sourceRelativePath)
        put("sourceRootUri", journal.sourceRootUri)
        put("targetRootUri", journal.targetRootUri)
        put("stageRelativePath", journal.stageRelativePath)
        put("backupRelativePath", journal.backupRelativePath)
        put("expectedSource", journal.expectedSource?.let(::encodeEntry) ?: JSONObject.NULL)
        put("expectedTarget", journal.expectedTarget?.let(::encodeEntry) ?: JSONObject.NULL)
        put("expectedSourceSha256", journal.expectedSourceSha256)
        put("expectedTargetSha256", journal.expectedTargetSha256)
        put("cleanupRelativePath", journal.cleanupRelativePath)
        put("cleanupCaptureRelativePath", journal.cleanupCaptureRelativePath)
        put("cleanupExpectedEntry", journal.cleanupExpectedEntry?.let(::encodeEntry) ?: JSONObject.NULL)
        put("cleanupExpectedSha256", journal.cleanupExpectedSha256)
        put("cleanupKeeperSide", journal.cleanupKeeperSide?.name)
        put("cleanupKeeperRelativePath", journal.cleanupKeeperRelativePath)
        put("cleanupKeeperEntry", journal.cleanupKeeperEntry?.let(::encodeEntry) ?: JSONObject.NULL)
        put("cleanupKeeperSha256", journal.cleanupKeeperSha256)
        put("cleanupRequiresMissingTarget", journal.cleanupRequiresMissingTarget)
        put("phase", journal.phase.name)
    }

    private fun decodeRecoveryJournal(json: JSONObject): SyncRecoveryJournal = SyncRecoveryJournal(
        id = json.getString("id"),
        kind = SyncRecoveryKind.valueOf(json.getString("kind")),
        side = SyncSide.valueOf(json.getString("side")),
        relativePath = json.getString("relativePath"),
        sourceSide = json.optString("sourceSide").takeIf { it.isNotEmpty() && it != "null" }
            ?.let(SyncSide::valueOf),
        sourceRelativePath = json.optString("sourceRelativePath").takeIf { it.isNotEmpty() && it != "null" },
        sourceRootUri = json.getString("sourceRootUri"),
        targetRootUri = json.getString("targetRootUri"),
        stageRelativePath = json.optString("stageRelativePath").takeIf { it.isNotEmpty() && it != "null" },
        backupRelativePath = json.optString("backupRelativePath").takeIf { it.isNotEmpty() && it != "null" },
        expectedSource = json.optJSONObject("expectedSource")?.let(::decodeEntry),
        expectedTarget = json.optJSONObject("expectedTarget")?.let(::decodeEntry),
        expectedSourceSha256 = json.optString("expectedSourceSha256")
            .takeIf { it.isNotEmpty() && it != "null" },
        expectedTargetSha256 = json.optString("expectedTargetSha256")
            .takeIf { it.isNotEmpty() && it != "null" },
        cleanupRelativePath = json.optString("cleanupRelativePath")
            .takeIf { it.isNotEmpty() && it != "null" },
        cleanupCaptureRelativePath = json.optString("cleanupCaptureRelativePath")
            .takeIf { it.isNotEmpty() && it != "null" },
        cleanupExpectedEntry = json.optJSONObject("cleanupExpectedEntry")?.let(::decodeEntry),
        cleanupExpectedSha256 = json.optString("cleanupExpectedSha256")
            .takeIf { it.isNotEmpty() && it != "null" },
        cleanupKeeperSide = json.optString("cleanupKeeperSide")
            .takeIf { it.isNotEmpty() && it != "null" }?.let(SyncSide::valueOf),
        cleanupKeeperRelativePath = json.optString("cleanupKeeperRelativePath")
            .takeIf { it.isNotEmpty() && it != "null" },
        cleanupKeeperEntry = json.optJSONObject("cleanupKeeperEntry")?.let(::decodeEntry),
        cleanupKeeperSha256 = json.optString("cleanupKeeperSha256")
            .takeIf { it.isNotEmpty() && it != "null" },
        cleanupRequiresMissingTarget = json.optBoolean("cleanupRequiresMissingTarget", false),
        phase = SyncRecoveryPhase.valueOf(json.getString("phase"))
    ).also { journal ->
        validateRecoveryJournal(journal)
        require(journal.id.isNotBlank() && journal.sourceRootUri.isNotBlank() && journal.targetRootUri.isNotBlank())
        SyncPlanner.validateRelativePath(journal.relativePath)
        journal.sourceRelativePath?.let(SyncPlanner::validateRelativePath)
        journal.stageRelativePath?.let(SyncPlanner::validateRelativePath)
        journal.backupRelativePath?.let(SyncPlanner::validateRelativePath)
        journal.cleanupRelativePath?.let(SyncPlanner::validateRelativePath)
        journal.cleanupCaptureRelativePath?.let(SyncPlanner::validateRelativePath)
        journal.cleanupKeeperRelativePath?.let(SyncPlanner::validateRelativePath)
    }

    private fun decodeEntry(json: JSONObject): SyncEntry {
        val directory = json.getBoolean("directory")
        val size = json.getLong("size")
        val digest = json.getString("digest")
        val historyUncertain = json.optBoolean("historyUncertain", false) ||
            digest == SyncEntry.UNKNOWN_HISTORY_DIGEST
        if (historyUncertain) {
            require(directory && size == 0L && digest == SyncEntry.UNKNOWN_HISTORY_DIGEST) {
                "Invalid unknown-history marker"
            }
            return SyncEntry.UNKNOWN_HISTORY
        }
        return SyncEntry(directory, size, digest)
    }

    private fun validateRecoveryJournal(journal: SyncRecoveryJournal) {
        require(listOf(
            journal.expectedSource, journal.expectedTarget, journal.cleanupExpectedEntry,
            journal.cleanupKeeperEntry
        ).none { it?.isUnknownHistory == true }) {
            "Unknown history cannot be used as a recovery proof"
        }
    }

    private fun JSONObject.optNullableBoolean(name: String): Boolean? =
        if (!has(name) || isNull(name)) null else getBoolean(name)

    private companion object {
        const val MAX_LOGS_PER_TASK = 500
        const val MAX_LOGS_TOTAL = 2000
        const val MAX_LOG_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000
        const val MAX_LOG_EVENT_BYTES = 64
        const val MAX_LOG_PATH_BYTES = 1024
        const val MAX_LOG_DETAILS_BYTES = 1536
        val REMEMBERED_CHOICE_FINGERPRINT_PATTERN = Regex("[0-9a-f]{64}")
        const val CACHE_SAVE_CANCELLATION_INTERVAL_MASK = 0x7F
        const val OPTION_BACKGROUND = "background"
        const val OPTION_BLOCK_MOBILE_TWO_WAY = "block_mobile_two_way"
        const val OPTION_BANDWIDTH_LIMIT_MBPS = "bandwidth_limit_mbps"
        const val DEFAULT_BANDWIDTH_LIMIT_MBPS = 80
        const val MIN_BANDWIDTH_LIMIT_MBPS = 0
        const val MAX_BANDWIDTH_LIMIT_MBPS = 10_000
        private const val OPTION_SCHEDULE_ANCHOR = "schedule_anchor_millis"
    }

    private class DigestCacheSaveAborted : RuntimeException()
    private class DigestCacheLoadAborted : RuntimeException()
}
