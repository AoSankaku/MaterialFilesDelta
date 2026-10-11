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
        execSQL("CREATE TABLE IF NOT EXISTS options (name TEXT PRIMARY KEY, value INTEGER NOT NULL)")
    }

    private var logsAvailable = true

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

    @Synchronized fun remove(id: String) {
        database.beginTransaction()
        try {
            database.delete("baseline", "task_id=?", arrayOf(id))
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

    fun recoverInterrupted() {
        for (record in list()) {
            if (record.status == SyncStatus.SCANNING || record.status == SyncStatus.SYNCING) {
                update(record.copy(status = SyncStatus.PAUSED, detail = "interrupted"))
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

    private fun encodeTask(task: SyncTask) = JSONObject().apply {
        put("id", task.id); put("name", task.name)
        put("left", task.leftUri); put("right", task.rightUri)
        put("mode", task.mode.name); put("enabled", task.enabled)
        put("interval", task.intervalMinutes); put("logs", task.logEnabled)
        task.backgroundEnabledOverride?.let { put("backgroundEnabledOverride", it) }
        task.blockMobileTwoWayOverride?.let { put("blockMobileTwoWayOverride", it) }
    }

    private fun encodeState(record: SyncRecord) = JSONObject().apply {
        put("status", record.status.name); put("completed", record.completed); put("total", record.total)
        put("bytes", record.bytes); put("totalBytes", record.totalBytes); put("lastRun", record.lastRunMillis)
        put("detail", record.detail); put("deletes", JSONArray(record.pendingDeletes))
        put("fingerprint", record.pendingPlanFingerprint); put("initialized", record.initialized)
        put("conflicts", JSONArray(record.conflicts))
    }

    private fun decodeRecord(config: String, state: String): SyncRecord {
        val task = JSONObject(config).let {
            SyncTask(it.getString("id"), it.getString("name"), it.getString("left"), it.getString("right"),
                SyncMode.valueOf(it.getString("mode")), it.getBoolean("enabled"), it.getInt("interval"), it.getBoolean("logs"),
                it.optNullableBoolean("backgroundEnabledOverride"), it.optNullableBoolean("blockMobileTwoWayOverride"))
        }
        return JSONObject(state).let {
            val deletes = it.getJSONArray("deletes")
            val conflicts = it.optJSONArray("conflicts") ?: JSONArray()
            SyncRecord(task, SyncStatus.valueOf(it.getString("status")), it.getInt("completed"), it.getInt("total"),
                it.getLong("bytes"), it.getLong("totalBytes"), it.getLong("lastRun"), it.getString("detail"),
                List(deletes.length()) { index -> deletes.getString(index) },
                if (it.isNull("fingerprint")) null else it.getString("fingerprint"), initialized = it.optBoolean("initialized"),
                conflicts = List(conflicts.length()) { index -> conflicts.getString(index) })
        }
    }

    private fun encodeEntry(entry: SyncEntry) = JSONObject().apply {
        put("directory", entry.directory); put("size", entry.size); put("digest", entry.digest)
    }

    private fun decodeEntry(json: JSONObject) = SyncEntry(
        json.getBoolean("directory"), json.getLong("size"), json.getString("digest")
    )

    private fun JSONObject.optNullableBoolean(name: String): Boolean? =
        if (!has(name) || isNull(name)) null else getBoolean(name)

    private companion object {
        const val MAX_LOGS_PER_TASK = 500
        const val MAX_LOGS_TOTAL = 2000
        const val MAX_LOG_AGE_MILLIS = 30L * 24 * 60 * 60 * 1000
        const val MAX_LOG_EVENT_BYTES = 64
        const val MAX_LOG_PATH_BYTES = 1024
        const val MAX_LOG_DETAILS_BYTES = 1536
        const val OPTION_BACKGROUND = "background"
        const val OPTION_BLOCK_MOBILE_TWO_WAY = "block_mobile_two_way"
        const val OPTION_BANDWIDTH_LIMIT_MBPS = "bandwidth_limit_mbps"
        const val DEFAULT_BANDWIDTH_LIMIT_MBPS = 80
        const val MIN_BANDWIDTH_LIMIT_MBPS = 0
        const val MAX_BANDWIDTH_LIMIT_MBPS = 10_000
    }
}
