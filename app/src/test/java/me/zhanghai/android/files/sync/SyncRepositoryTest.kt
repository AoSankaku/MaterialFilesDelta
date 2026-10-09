package me.zhanghai.android.files.sync

import android.database.sqlite.SQLiteDatabase
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import org.json.JSONObject

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncRepositoryTest {
    private lateinit var repository: SyncRepository
    private val task = SyncTask("task", "Photos", "file:///left", "file:///right", SyncMode.TWO_WAY)

    @Before fun setUp() {
        SQLiteDatabase.deleteDatabase(File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db"))
        repository = SyncRepository(RuntimeEnvironment.getApplication())
    }

    @After fun tearDown() { repository.close() }

    @Test fun backgroundConsentDefaultsOffAndSurvivesReopen() {
        assertFalse(repository.backgroundEnabled)
        repository.backgroundEnabled = true
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertTrue(repository.backgroundEnabled)
    }

    @Test fun globalSyncOptionsUseLegacyDefaultsAndSurviveReopen() {
        assertTrue(repository.blockMobileTwoWay)
        assertEquals(80, repository.bandwidthLimitMbps)

        repository.blockMobileTwoWay = false
        repository.bandwidthLimitMbps = 0
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())

        assertFalse(repository.blockMobileTwoWay)
        assertEquals(0, repository.bandwidthLimitMbps)
    }

    @Test fun bandwidthLimitAcceptsBoundsAndRejectsOutOfRangeValues() {
        repository.bandwidthLimitMbps = 0
        repository.bandwidthLimitMbps = 10_000
        assertEquals(10_000, repository.bandwidthLimitMbps)

        try {
            repository.bandwidthLimitMbps = -1
            fail("Negative bandwidth limit should be rejected")
        } catch (_: IllegalArgumentException) {
        }
        try {
            repository.bandwidthLimitMbps = 10_001
            fail("Bandwidth limit over 10000 Mbps should be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun interruptedRunRetainsCommittedFileHistoryAndProgress() {
        repository.insert(SyncRecord(task, status = SyncStatus.SYNCING, completed = 1, total = 5))
        val entries = mapOf("photo.jpg" to SyncEntry(false, 12, "digest"))
        repository.checkpoint(task.id, emptyMap(), entries)
        repository.recoverInterrupted()
        val recovered = repository.get(task.id)!!
        assertEquals(SyncStatus.PAUSED, recovered.status)
        assertEquals(1, recovered.completed)
        assertEquals(entries, recovered.baseline)
        assertEquals("INTERRUPTED", repository.logs(task.id).single().event)
    }

    @Test fun restartDoesNotApproveDeletionsOrResolveConflicts() {
        repository.insert(SyncRecord(task, status = SyncStatus.DELETION_REVIEW,
            pendingDeletes = listOf("RIGHT: a", "RIGHT: b"), pendingPlanFingerprint = "specific-plan"))
        val conflictTask = task.copy(id = "conflict")
        repository.insert(SyncRecord(conflictTask, status = SyncStatus.CONFLICT, conflicts = listOf("both.txt")))
        repository.recoverInterrupted()
        assertEquals(SyncStatus.DELETION_REVIEW, repository.get(task.id)!!.status)
        assertEquals("specific-plan", repository.get(task.id)!!.pendingPlanFingerprint)
        assertEquals(listOf("RIGHT: a", "RIGHT: b"), repository.get(task.id)!!.pendingDeletes)
        assertEquals(listOf("both.txt"), repository.get(conflictTask.id)!!.conflicts)
    }

    @Test fun checkpointsReplaceOnlyChangedHistoryAndPersistDeletion() {
        repository.insert(SyncRecord(task))
        val before = mapOf("a" to SyncEntry(false, 1, "old"), "b" to SyncEntry(true))
        repository.checkpoint(task.id, emptyMap(), before)
        val after = mapOf("a" to SyncEntry(false, 2, "new"), "c" to SyncEntry(false, 0, "empty"))
        repository.checkpoint(task.id, before, after)
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(after, repository.get(task.id)!!.baseline)
    }

    @Test fun taskConfigurationUpdateDoesNotEraseHistory() {
        val pendingReview = SyncRecord(task, status = SyncStatus.DELETION_REVIEW, completed = 3, total = 7,
            bytes = 10, totalBytes = 20, lastRunMillis = 1234, detail = "pending_approval",
            pendingDeletes = listOf("RIGHT: old.txt"), pendingPlanFingerprint = "plan", initialized = true)
        repository.insert(pendingReview)
        val baseline = mapOf("a" to SyncEntry(false, 3, "abc"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        repository.appendLog(task.id, "STARTED")
        repository.update(repository.list().single().copy(task = task.copy(logEnabled = false, enabled = false,
            backgroundEnabledOverride = true, blockMobileTwoWayOverride = false)))
        val updated = repository.get(task.id)!!
        assertEquals(baseline, updated.baseline)
        assertFalse(updated.task.logEnabled)
        assertFalse(updated.task.enabled)
        assertEquals(SyncStatus.DELETION_REVIEW, updated.status)
        assertEquals(3, updated.completed)
        assertEquals(7, updated.total)
        assertEquals(10, updated.bytes)
        assertEquals(20, updated.totalBytes)
        assertEquals(1234, updated.lastRunMillis)
        assertEquals("pending_approval", updated.detail)
        assertEquals(listOf("RIGHT: old.txt"), updated.pendingDeletes)
        assertEquals("plan", updated.pendingPlanFingerprint)
        assertTrue(updated.initialized)
        assertEquals("STARTED", repository.logs(task.id).single().event)
    }

    @Test fun taskOverridesPersistExplicitValuesAndResetToInheritance() {
        repository.insert(SyncRecord(task.copy(backgroundEnabledOverride = true, blockMobileTwoWayOverride = false)))
        val secondTask = task.copy(id = "second", backgroundEnabledOverride = false, blockMobileTwoWayOverride = true)
        repository.insert(SyncRecord(secondTask))

        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(true, repository.get(task.id)!!.task.backgroundEnabledOverride)
        assertEquals(false, repository.get(task.id)!!.task.blockMobileTwoWayOverride)
        assertEquals(false, repository.get(secondTask.id)!!.task.backgroundEnabledOverride)
        assertEquals(true, repository.get(secondTask.id)!!.task.blockMobileTwoWayOverride)

        repository.get(task.id)!!.let { record ->
            repository.update(record.copy(task = record.task.copy(
                backgroundEnabledOverride = null, blockMobileTwoWayOverride = null)))
        }
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertNull(repository.get(task.id)!!.task.backgroundEnabledOverride)
        assertNull(repository.get(task.id)!!.task.blockMobileTwoWayOverride)
    }

    @Test fun legacyTaskConfigurationWithoutOverrideKeysInheritsGlobalSettings() {
        repository.insert(SyncRecord(task))
        repository.close()
        val database = SQLiteDatabase.openDatabase(
            File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db").path,
            null, SQLiteDatabase.OPEN_READWRITE)
        try {
            val config = database.rawQuery("SELECT config FROM tasks WHERE id=?", arrayOf(task.id)).use {
                assertTrue(it.moveToFirst())
                it.getString(0)
            }
            assertFalse(JSONObject(config).has("backgroundEnabledOverride"))
            assertFalse(JSONObject(config).has("blockMobileTwoWayOverride"))
            val explicitNullOverrides = JSONObject(config)
                .put("backgroundEnabledOverride", JSONObject.NULL)
                .put("blockMobileTwoWayOverride", JSONObject.NULL)
            database.execSQL("UPDATE tasks SET config=? WHERE id=?", arrayOf(explicitNullOverrides.toString(), task.id))
        } finally {
            database.close()
        }
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        val decoded = repository.get(task.id)!!.task
        assertNull(decoded.backgroundEnabledOverride)
        assertNull(decoded.blockMobileTwoWayOverride)
    }

    @Test fun logsAreBoundedPerTaskAndCanBeCleared() {
        repository.insert(SyncRecord(task))
        for (index in 0..510) repository.appendLog(task.id, "COPY_RIGHT", "file$index")
        repository.appendLog("other", "STARTED")
        assertEquals(500, repository.logs(task.id).size)
        assertEquals("file510", repository.logs(task.id).first().relativePath)
        repository.clearLogs(task.id)
        assertTrue(repository.logs(task.id).isEmpty())
        assertEquals(1, repository.logs("other").size)
    }

    @Test fun removingTaskOnlyRemovesItsConfigurationAndHistory() {
        val unrelatedTask = task.copy(id = "other")
        repository.insert(SyncRecord(task))
        repository.insert(SyncRecord(unrelatedTask))
        repository.checkpoint(task.id, emptyMap(), mapOf("a" to SyncEntry(true)))
        repository.appendLog(task.id, "STARTED")
        repository.remove(task.id)
        assertNull(repository.get(task.id))
        assertTrue(repository.logs(task.id).isEmpty())
        assertNotNull(repository.get(unrelatedTask.id))
    }
}
