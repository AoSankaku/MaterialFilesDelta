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
        execSQL("CREATE TABLE IF NOT EXISTS logs (id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT NOT NULL, time INTEGER NOT NULL, event TEXT NOT NULL, path TEXT NOT NULL)")
        execSQL("CREATE TABLE IF NOT EXISTS options (name TEXT PRIMARY KEY, value INTEGER NOT NULL)")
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
            database.delete("logs", "task_id=?", arrayOf(id))
            database.delete("tasks", "id=?", arrayOf(id))
            database.setTransactionSuccessful()
        } finally {
            database.endTransaction()
        }
    }

    @Synchronized fun appendLog(id: String, event: String, path: String = "") {
        database.insertOrThrow("logs", null, ContentValues().apply {
            put("task_id", id)
            put("time", System.currentTimeMillis())
            put("event", event)
            put("path", path)
        })
        // Bound both disk use and UI reads, independently for each task.
        database.execSQL("DELETE FROM logs WHERE task_id=? AND id NOT IN (SELECT id FROM logs WHERE task_id=? ORDER BY id DESC LIMIT 500)", arrayOf(id, id))
    }

    @Synchronized fun logs(id: String): List<SyncLog> = database.rawQuery(
        "SELECT time,event,path FROM logs WHERE task_id=? ORDER BY id DESC LIMIT 500", arrayOf(id)
    ).use {
        buildList { while (it.moveToNext()) add(SyncLog(it.getLong(0), it.getString(1), it.getString(2))) }
    }

    @Synchronized fun clearLogs(id: String) {
        database.delete("logs", "task_id=?", arrayOf(id))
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
        const val OPTION_BACKGROUND = "background"
        const val OPTION_BLOCK_MOBILE_TWO_WAY = "block_mobile_two_way"
        const val OPTION_BANDWIDTH_LIMIT_MBPS = "bandwidth_limit_mbps"
        const val DEFAULT_BANDWIDTH_LIMIT_MBPS = 80
        const val MIN_BANDWIDTH_LIMIT_MBPS = 0
        const val MAX_BANDWIDTH_LIMIT_MBPS = 10_000
    }
}
