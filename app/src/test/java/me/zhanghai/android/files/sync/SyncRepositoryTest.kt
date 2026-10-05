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
        repository.insert(SyncRecord(task))
        val baseline = mapOf("a" to SyncEntry(false, 3, "abc"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        repository.update(repository.list().single().copy(task = task.copy(logEnabled = false, enabled = false)))
        assertEquals(baseline, repository.get(task.id)!!.baseline)
        assertFalse(repository.get(task.id)!!.task.logEnabled)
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
