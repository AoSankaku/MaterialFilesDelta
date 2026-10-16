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
import org.json.JSONArray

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

    @Test fun scheduleAnchorGlobalOptionUses64BitsAndCanBeCleared() {
        assertNull(repository.scheduleAnchorMillis)
        val anchor = 1_792_118_400_000L
        repository.scheduleAnchorMillis = anchor
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(anchor, repository.scheduleAnchorMillis)
        assertFalse(repository.backgroundEnabled)
        assertTrue(repository.blockMobileTwoWay)
        repository.scheduleAnchorMillis = null
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertNull(repository.scheduleAnchorMillis)
    }

    @Test fun scheduleAnchorTaskOverrideDistinguishesInheritanceRelativeAndDate() {
        val anchor = 1_792_118_400_000L
        val variants = listOf(task,
            task.copy(id = "relative", scheduleAnchorOverride = true),
            task.copy(id = "date", scheduleAnchorOverride = true, scheduleAnchorMillis = anchor))
        variants.forEach { repository.insert(SyncRecord(it, lastRunMillis = 12345)) }
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        variants.forEach {
            assertEquals(it, repository.get(it.id)!!.task)
            assertEquals(12345L, repository.get(it.id)!!.lastRunMillis)
        }
        repository.get("date")!!.let {
            repository.update(it.copy(task = it.task.copy(scheduleAnchorOverride = false,
                scheduleAnchorMillis = null)))
        }
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertFalse(repository.get("date")!!.task.scheduleAnchorOverride)
        assertNull(repository.get("date")!!.task.scheduleAnchorMillis)
    }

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

    @Test fun scanTotalsAndActiveSideSurviveReopenAndInterruptedRecovery() {
        val progress = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 3, 7, 512, 1024, true)
        repository.insert(SyncRecord(task, status = SyncStatus.SCANNING, scanProgress = progress))
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(progress, repository.get(task.id)!!.scanProgress)
        repository.recoverInterrupted()
        assertEquals(SyncStatus.PAUSED, repository.get(task.id)!!.status)
        assertEquals(progress, repository.get(task.id)!!.scanProgress)
    }

    @Test fun discoveringScanDoesNotInventTotalsOnRestore() {
        val progress = SyncScanProgress(SyncScanStage.DISCOVERING, SyncSide.LEFT, 123)
        repository.insert(SyncRecord(task, status = SyncStatus.SCANNING, scanProgress = progress))
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(progress, repository.get(task.id)!!.scanProgress)
        assertNull(repository.get(task.id)!!.scanProgress!!.totalBytes)
        assertNull(repository.get(task.id)!!.scanProgress!!.totalEntries)
    }

    @Test fun finishedScanStateSurvivesReopen() {
        val progress = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 7, 7, 1024, 1024, finished = true)
        repository.insert(SyncRecord(task, status = SyncStatus.SCANNING, scanProgress = progress))
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(progress, repository.get(task.id)!!.scanProgress)
    }

    @Test fun recoveryJournalsSurviveReopenAndBlockTaskDeletionUntilResolved() {
        repository.insert(SyncRecord(task))
        val journal = SyncRecoveryJournal(
            id = "transaction-1",
            kind = SyncRecoveryKind.COPY,
            side = SyncSide.RIGHT,
            relativePath = "photo.jpg",
            sourceSide = SyncSide.LEFT,
            sourceRelativePath = "photo.jpg",
            sourceRootUri = "file:///left",
            targetRootUri = "file:///right",
            stageRelativePath = ".materialfiles-sync-transaction-1.stage",
            backupRelativePath = ".materialfiles-sync-transaction-1.backup",
            expectedSource = SyncEntry(false, 4, "a".repeat(64)),
            expectedTarget = SyncEntry(false, 3, "b".repeat(64)),
            expectedSourceSha256 = "a".repeat(64),
            expectedTargetSha256 = "b".repeat(64),
            cleanupRelativePath = ".materialfiles-sync-transaction-1.stage",
            cleanupCaptureRelativePath = ".materialfiles-sync-transaction-2.backup",
            cleanupExpectedEntry = SyncEntry(false, 4, "a".repeat(64)),
            cleanupExpectedSha256 = "a".repeat(64),
            cleanupKeeperSide = SyncSide.RIGHT,
            cleanupKeeperRelativePath = "photo.jpg",
            cleanupKeeperEntry = SyncEntry(false, 4, "a".repeat(64)),
            cleanupKeeperSha256 = "a".repeat(64),
            cleanupRequiresMissingTarget = false,
            phase = SyncRecoveryPhase.BACKUP_CAPTURED
        )
        repository.saveRecoveryJournal(task.id, journal)
        assertTrue(repository.hasRecoveryJournals(task.id))

        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(listOf(journal), repository.getRecoveryJournals(task.id))
        assertThrows(IllegalStateException::class.java) { repository.remove(task.id) }

        val deleteCleanup = journal.copy(kind = SyncRecoveryKind.DELETE,
            expectedSource = null, expectedSourceSha256 = null,
            cleanupKeeperSide = null, cleanupKeeperRelativePath = null,
            cleanupKeeperEntry = null, cleanupKeeperSha256 = null,
            cleanupRequiresMissingTarget = true)
        repository.saveRecoveryJournal(task.id, deleteCleanup)
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(listOf(deleteCleanup), repository.getRecoveryJournals(task.id))

        repository.removeRecoveryJournal(task.id, journal.id)
        assertFalse(repository.hasRecoveryJournals(task.id))
        repository.remove(task.id)
        assertNull(repository.get(task.id))
    }

    @Test fun remainingTimeSurvivesReopenButIsClearedForAnInterruptedRun() {
        repository.insert(SyncRecord(task, status = SyncStatus.SCANNING, estimatedRemainingMillis = 300_000))
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(300_000L, repository.get(task.id)!!.estimatedRemainingMillis)
        repository.recoverInterrupted()
        assertEquals(SyncStatus.PAUSED, repository.get(task.id)!!.status)
        assertNull(repository.get(task.id)!!.estimatedRemainingMillis)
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

    @Test fun comparisonSnapshotsAndPendingResolutionSurviveReopenAndAreClearedWithTask() {
        repository.insert(SyncRecord(task, status = SyncStatus.CONFLICT, conflicts = listOf("folder", "folder/file.txt")))
        val left = mapOf("folder" to SyncEntry(true), "folder/file.txt" to SyncEntry(false, 1, "left"))
        val right = mapOf("folder" to SyncEntry(true), "folder/file.txt" to SyncEntry(false, 1, "right"))
        val comparison = SyncComparison(left, right, emptyMap(), "comparison-fingerprint", "left-root\u0000right-root",
            listOf("folder", "folder/file.txt"))
        val resolution = SyncResolution(comparison.originalPlanFingerprint, mapOf("folder" to SyncSide.RIGHT))
        repository.saveComparison(task.id, comparison)
        repository.update(repository.get(task.id)!!.copy(
            pendingResolution = resolution, pendingPlanFingerprint = "resolved-plan-fingerprint"))

        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(comparison, repository.comparison(task.id))
        assertEquals(resolution, repository.get(task.id)!!.pendingResolution)
        assertEquals("resolved-plan-fingerprint", repository.get(task.id)!!.pendingPlanFingerprint)

        repository.remove(task.id)
        assertNull(repository.comparison(task.id))
    }

    @Test fun unknownHistoryPersistsAndFlaglessSentinelSurvivesLegacyRewrite() {
        repository.insert(SyncRecord(task))
        val known = SyncEntry(false, 4, "known-digest")
        val uncertain = SyncEntry.UNKNOWN_HISTORY
        val baseline = mapOf("known.txt" to known, "uncertain" to uncertain,
            "uncertain/child.txt" to uncertain)
        repository.checkpoint(task.id, emptyMap(), baseline)
        val comparison = SyncComparison(
            left = mapOf("known.txt" to known),
            right = mapOf("known.txt" to known),
            baseline = baseline,
            originalPlanFingerprint = "unknown-fingerprint",
            identity = "left-root\u0000right-root",
            conflicts = listOf("uncertain")
        )
        repository.saveComparison(task.id, comparison)
        repository.close()

        val databaseFile = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            val baselineData = database.rawQuery(
                "SELECT data FROM baseline WHERE task_id=? AND path=?", arrayOf(task.id, "uncertain")
            ).use { cursor -> assertTrue(cursor.moveToFirst()); JSONObject(cursor.getString(0)) }
            assertTrue(baselineData.getBoolean("historyUncertain"))
            baselineData.remove("historyUncertain")
            database.execSQL("UPDATE baseline SET data=? WHERE task_id=? AND path=?",
                arrayOf(baselineData.toString(), task.id, "uncertain"))

            val comparisonData = database.rawQuery(
                "SELECT data FROM comparison_entries WHERE task_id=? AND snapshot='BASELINE' AND path=?",
                arrayOf(task.id, "uncertain")
            ).use { cursor -> assertTrue(cursor.moveToFirst()); JSONObject(cursor.getString(0)) }
            comparisonData.remove("historyUncertain")
            database.execSQL(
                "UPDATE comparison_entries SET data=? WHERE task_id=? AND snapshot='BASELINE' AND path=?",
                arrayOf(comparisonData.toString(), task.id, "uncertain"))
        }

        repository = SyncRepository(RuntimeEnvironment.getApplication())
        val restored = repository.get(task.id)!!.baseline
        assertFalse(restored.getValue("known.txt").isUnknownHistory)
        assertEquals(uncertain, restored.getValue("uncertain"))
        assertEquals(uncertain, restored.getValue("uncertain/child.txt"))
        assertEquals(baseline, repository.comparison(task.id)!!.baseline)
    }

    @Test fun recoveryJournalRejectsUnknownHistoryAsProofWhenSavingOrLoading() {
        repository.insert(SyncRecord(task))
        val journal = SyncRecoveryJournal(
            id = "history-proof",
            kind = SyncRecoveryKind.COPY,
            side = SyncSide.RIGHT,
            relativePath = "item.txt",
            sourceSide = SyncSide.LEFT,
            sourceRelativePath = "item.txt",
            sourceRootUri = "file:///left",
            targetRootUri = "file:///right",
            expectedSource = SyncEntry(false, 1, "a".repeat(64)),
            expectedSourceSha256 = "a".repeat(64)
        )
        assertThrows(IllegalArgumentException::class.java) {
            repository.saveRecoveryJournal(task.id, journal.copy(expectedSource = SyncEntry.UNKNOWN_HISTORY))
        }
        repository.saveRecoveryJournal(task.id, journal)
        repository.close()

        val databaseFile = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            val data = database.rawQuery(
                "SELECT data FROM recovery_journal WHERE task_id=? AND id=?", arrayOf(task.id, journal.id)
            ).use { cursor -> assertTrue(cursor.moveToFirst()); JSONObject(cursor.getString(0)) }
            data.put("expectedSource", JSONObject()
                .put("directory", true)
                .put("size", 0)
                .put("digest", SyncEntry.UNKNOWN_HISTORY_DIGEST))
            database.execSQL("UPDATE recovery_journal SET data=? WHERE task_id=? AND id=?",
                arrayOf(data.toString(), task.id, journal.id))
        }

        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertThrows(IllegalArgumentException::class.java) { repository.getRecoveryJournals(task.id) }
    }

    @Test fun legacyTaskStateWithoutPendingResolutionStillLoads() {
        repository.insert(SyncRecord(task, status = SyncStatus.CONFLICT, conflicts = listOf("both.txt")))
        repository.close()
        val databaseFile = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            database.execSQL("UPDATE tasks SET state=? WHERE id=?", arrayOf(
                JSONObject().apply {
                    put("status", SyncStatus.CONFLICT.name); put("completed", 0); put("total", 0)
                    put("bytes", 0); put("totalBytes", 0); put("lastRun", 0); put("detail", "")
                    put("deletes", JSONArray()); put("fingerprint", JSONObject.NULL); put("initialized", false)
                    put("conflicts", JSONArray(listOf("both.txt")))
                }.toString(), task.id
            ))
        }

        repository = SyncRepository(RuntimeEnvironment.getApplication())
        val restored = repository.get(task.id)!!
        assertNull(restored.pendingResolution)
        assertTrue(restored.rememberedChoices.isEmpty())
        assertEquals(listOf("both.txt"), restored.conflicts)
    }

    @Test fun malformedRememberedChoicesDoNotLoseTheTaskOrGrantApproval() {
        repository.insert(SyncRecord(task, status = SyncStatus.CONFLICT, conflicts = listOf("both.txt")))
        repository.close()
        val databaseFile = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE).use { database ->
            val state = database.rawQuery("SELECT state FROM tasks WHERE id=?", arrayOf(task.id)).use {
                assertTrue(it.moveToFirst())
                JSONObject(it.getString(0))
            }
            state.put("rememberedChoices", JSONObject().apply {
                put("both.txt", JSONObject().put("side", "LEFT").put("scopeFingerprint", "a".repeat(64)))
                put("invalid-side", JSONObject().put("side", "OTHER").put("scopeFingerprint", "b".repeat(64)))
                put("invalid-digest", JSONObject().put("side", "RIGHT").put("scopeFingerprint", "bad"))
                put("../escape", JSONObject().put("side", "LEFT").put("scopeFingerprint", "c".repeat(64)))
                put("invalid-value", "bad")
            })
            database.execSQL("UPDATE tasks SET state=? WHERE id=?", arrayOf(state.toString(), task.id))
        }
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        val restored = repository.get(task.id)!!
        assertEquals(SyncStatus.CONFLICT, restored.status)
        assertEquals(listOf("both.txt"), restored.conflicts)
        assertEquals(mapOf("both.txt" to SyncRememberedChoice(SyncSide.LEFT, "a".repeat(64))),
            restored.rememberedChoices)
        assertNull(restored.pendingResolution)
        assertNull(restored.pendingPlanFingerprint)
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

    @Test fun digestCachePersistsByTaskAndSideAndAppliesRootAndEntryChanges() {
        val otherTask = task.copy(id = "other-cache-task")
        repository.insert(SyncRecord(task))
        repository.insert(SyncRecord(otherTask))
        val baseline = mapOf("kept.txt" to SyncEntry(false, 4, "baseline-digest"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        repository.backgroundEnabled = true
        fun digest(value: Char) = SyncCachedDigest(1, "2026-10-11T00:00:00Z", null,
            value.toString().repeat(64))
        val original = SyncDigestCacheState("file:///left", mapOf(
            "kept.txt" to digest('a'), "removed.txt" to digest('b')))
        val right = SyncDigestCacheState("file:///right", mapOf("right.txt" to digest('c')))

        assertTrue(repository.saveDigestCache(task.id, SyncSide.LEFT, null, original))
        assertTrue(repository.saveDigestCache(task.id, SyncSide.RIGHT, null, right))
        assertTrue(repository.saveDigestCache(otherTask.id, SyncSide.LEFT, null,
            SyncDigestCacheState("file:///left", mapOf("other.txt" to digest('d')))))
        assertEquals(mapOf(SyncSide.LEFT to original, SyncSide.RIGHT to right),
            repository.loadDigestCaches(task.id))

        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        val loaded = repository.loadDigestCaches(task.id)
        assertEquals(original, loaded[SyncSide.LEFT])
        assertEquals(right, loaded[SyncSide.RIGHT])
        assertEquals("other.txt", repository.loadDigestCaches(otherTask.id)
            .getValue(SyncSide.LEFT).files.keys.single())

        val updated = SyncDigestCacheState("file:///left", mapOf(
            "kept.txt" to digest('a'), "added.txt" to digest('e')))
        assertTrue(repository.saveDigestCache(task.id, SyncSide.LEFT, loaded[SyncSide.LEFT], updated))
        assertEquals(updated, repository.loadDigestCaches(task.id).getValue(SyncSide.LEFT))

        val newRoot = SyncDigestCacheState("file:///new-left", mapOf("new.txt" to digest('f')))
        assertTrue(repository.saveDigestCache(task.id, SyncSide.LEFT, updated, newRoot))
        assertEquals(newRoot, repository.loadDigestCaches(task.id).getValue(SyncSide.LEFT))
        assertEquals(right, repository.loadDigestCaches(task.id).getValue(SyncSide.RIGHT))

        assertTrue(repository.clearDigestCache(task.id))
        assertTrue(repository.loadDigestCaches(task.id).isEmpty())
        assertEquals(baseline, repository.get(task.id)!!.baseline)
        assertTrue(repository.backgroundEnabled)

        assertTrue(repository.saveDigestCache(task.id, SyncSide.LEFT, null, original))
        repository.remove(task.id)
        assertTrue(repository.loadDigestCaches(task.id).isEmpty())
        assertEquals("other.txt", repository.loadDigestCaches(otherTask.id)
            .getValue(SyncSide.LEFT).files.keys.single())
    }

    @Test fun digestCacheEntityTagColumnMigratesWithoutLosingExistingData() {
        repository.insert(SyncRecord(task))
        val baseline = mapOf("kept.txt" to SyncEntry(false, 4, "baseline-digest"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        repository.backgroundEnabled = true
        repository.appendLog(task.id, "BEFORE_MIGRATION")
        val original = SyncDigestCacheState("file:///left", mapOf(
            "cached.txt" to SyncCachedDigest(
                4, "2026-10-11T00:00:00Z", "file-key", "a".repeat(64)
            )
        ))
        assertTrue(repository.saveDigestCache(task.id, SyncSide.LEFT, null, original))
        repository.close()

        val databaseFile = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        val legacyDatabase = SQLiteDatabase.openDatabase(
            databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE
        )
        try {
            legacyDatabase.execSQL("ALTER TABLE digest_cache RENAME TO digest_cache_with_etag")
            legacyDatabase.execSQL("CREATE TABLE digest_cache (task_id TEXT NOT NULL, side TEXT NOT NULL, path TEXT NOT NULL, size INTEGER NOT NULL, modified TEXT NOT NULL, file_key TEXT, digest TEXT NOT NULL, PRIMARY KEY(task_id,side,path))")
            legacyDatabase.execSQL("INSERT INTO digest_cache SELECT task_id,side,path,size,modified,file_key,digest FROM digest_cache_with_etag")
            legacyDatabase.execSQL("DROP TABLE digest_cache_with_etag")
        } finally {
            legacyDatabase.close()
        }

        repository = SyncRepository(RuntimeEnvironment.getApplication())

        assertEquals(original, repository.loadDigestCaches(task.id).getValue(SyncSide.LEFT))
        assertEquals(baseline, repository.get(task.id)!!.baseline)
        assertTrue(repository.backgroundEnabled)
        assertEquals("BEFORE_MIGRATION", repository.logs(task.id).single().event)
    }

    @Test fun abortedDigestCacheSaveRollsBackWithoutChangingTaskHistory() {
        repository.insert(SyncRecord(task))
        val baseline = mapOf("kept.txt" to SyncEntry(false, 4, "baseline-digest"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        val files = (0..128).associate { index ->
            "file-$index.txt" to SyncCachedDigest(1, "2026-10-11T00:00:00Z", null,
                index.toString(16).padStart(64, '0'))
        }
        var cancellationChecks = 0

        val saved = repository.saveDigestCache(task.id, SyncSide.LEFT, null,
            SyncDigestCacheState("file:///left", files)) {
            ++cancellationChecks == 3
        }

        assertFalse(saved)
        assertEquals(3, cancellationChecks)
        assertTrue(repository.loadDigestCaches(task.id).isEmpty())
        assertEquals(baseline, repository.get(task.id)!!.baseline)
    }

    @Test fun malformedDigestCacheSchemaFallsBackWithoutAffectingTaskHistory() {
        repository.insert(SyncRecord(task))
        val baseline = mapOf("kept.txt" to SyncEntry(false, 4, "baseline-digest"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        repository.close()

        val databaseFile = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        val malformedDatabase = SQLiteDatabase.openDatabase(databaseFile.path, null, SQLiteDatabase.OPEN_READWRITE)
        try {
            malformedDatabase.execSQL("DROP TABLE digest_cache")
            malformedDatabase.execSQL("CREATE TABLE digest_cache (task_id TEXT NOT NULL, side TEXT NOT NULL)")
        } finally {
            malformedDatabase.close()
        }
        repository = SyncRepository(RuntimeEnvironment.getApplication())

        assertTrue(repository.loadDigestCaches(task.id).isEmpty())
        assertFalse(repository.clearDigestCache(task.id))
        assertEquals(baseline, repository.get(task.id)!!.baseline)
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
        assertFalse(decoded.scheduleAnchorOverride)
        assertNull(decoded.scheduleAnchorMillis)
        assertEquals(12345L, decoded.scheduleAnchor(12345L))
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

    @Test fun oldLogSchemaMigratesIdempotentlyAndRetainsTaskOptionsAndBaseline() {
        repository.close()
        val file = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        SQLiteDatabase.deleteDatabase(file)
        val old = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            old.execSQL("CREATE TABLE tasks (id TEXT PRIMARY KEY, config TEXT NOT NULL, state TEXT NOT NULL)")
            old.execSQL("CREATE TABLE baseline (task_id TEXT NOT NULL, path TEXT NOT NULL, data TEXT NOT NULL, PRIMARY KEY(task_id,path))")
            old.execSQL("CREATE TABLE logs (id INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT NOT NULL, time INTEGER NOT NULL, event TEXT NOT NULL, path TEXT NOT NULL)")
            old.execSQL("CREATE TABLE options (name TEXT PRIMARY KEY, value INTEGER NOT NULL)")
            val config = JSONObject().put("id", task.id).put("name", task.name).put("left", task.leftUri)
                .put("right", task.rightUri).put("mode", task.mode.name).put("enabled", true)
                .put("interval", 15).put("logs", true)
            val state = JSONObject().put("status", SyncStatus.IDLE.name).put("completed", 0).put("total", 0)
                .put("bytes", 0).put("totalBytes", 0).put("lastRun", 123L).put("detail", "")
                .put("deletes", JSONArray()).put("fingerprint", JSONObject.NULL).put("initialized", true)
                .put("conflicts", JSONArray())
            old.execSQL("INSERT INTO tasks(id,config,state) VALUES(?,?,?)", arrayOf(task.id, config.toString(), state.toString()))
            old.execSQL("INSERT INTO baseline(task_id,path,data) VALUES(?,?,?)", arrayOf(task.id, "kept.txt",
                JSONObject().put("directory", false).put("size", 4).put("digest", "digest").toString()))
            old.execSQL("INSERT INTO options(name,value) VALUES('background',1)")
            old.execSQL("INSERT INTO logs(task_id,time,event,path) VALUES(?,?,?,?)",
                arrayOf<Any>(task.id, System.currentTimeMillis(), "COPY_RIGHT", "kept.txt"))
        } finally {
            old.close()
        }

        repository = SyncRepository(RuntimeEnvironment.getApplication())
        assertEquals(mapOf("kept.txt" to SyncEntry(false, 4, "digest")), repository.get(task.id)!!.baseline)
        assertTrue(repository.backgroundEnabled)
        assertEquals("COPY_RIGHT", repository.logs(task.id).single().event)
        assertEquals("", repository.logs(task.id).single().details)
        repository.close()
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        val db = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
        try {
            val detailsCount = db.rawQuery("PRAGMA table_info(logs)", null).use { cursor ->
                val column = cursor.getColumnIndexOrThrow("name")
                var count = 0
                while (cursor.moveToNext()) if (cursor.getString(column) == "details") count++
                count
            }
            assertEquals(1, detailsCount)
        } finally {
            db.close()
        }
        assertEquals(123L, repository.get(task.id)!!.lastRunMillis)
        assertEquals(1, repository.logs(task.id).size)
    }

    @Test fun logBatchEnforcesGlobalAgeAndUtf8Bounds() {
        val now = System.currentTimeMillis()
        repeat(4) { taskIndex ->
            repository.appendLogs("batch-$taskIndex", (0 until 500).map { index ->
                SyncLog(now, "E", "$taskIndex-$index")
            })
        }
        val oldDb = SQLiteDatabase.openDatabase(
            File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db").path,
            null, SQLiteDatabase.OPEN_READWRITE
        )
        try {
            oldDb.execSQL("INSERT INTO logs(task_id,time,event,path,details) VALUES(?,?,?,?,?)",
                arrayOf<Any>("expired", now - 31L * 24 * 60 * 60 * 1000, "OLD", "old", ""))
        } finally {
            oldDb.close()
        }
        repository.appendLogs("newest", listOf(SyncLog(now + 1, "E".repeat(100), "😀".repeat(1000),
            SyncLogData.encode("failurePath" to "😀".repeat(1000),
                "exceptionTypes" to listOf("SyncPathFailure", "ForbiddenException"), "httpStatus" to 403))))

        assertTrue(repository.logs("expired").isEmpty())
        assertTrue((0 until 4).sumOf { repository.logs("batch-$it").size } + repository.logs("newest").size <= 2000)
        val newest = repository.logs("newest").single()
        assertTrue(newest.event.toByteArray(Charsets.UTF_8).size <= 64)
        assertTrue(newest.relativePath.toByteArray(Charsets.UTF_8).size <= 1024)
        assertTrue(newest.details.toByteArray(Charsets.UTF_8).size <= 1536)
        val details = JSONObject(newest.details)
        assertEquals(403, details.getInt("httpStatus"))
        assertTrue(details.getJSONArray("exceptionTypes").length() > 0)
    }

    @Test fun unavailableLogSchemaDoesNotBlockTaskAndCheckpointOperations() {
        repository.close()
        val file = File(RuntimeEnvironment.getApplication().noBackupFilesDir, "folder-sync.db")
        SQLiteDatabase.deleteDatabase(file)
        val broken = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            broken.execSQL("CREATE VIEW logs AS SELECT 1 AS id, 'x' AS task_id, 0 AS time, 'E' AS event, '' AS path, '' AS details")
        } finally {
            broken.close()
        }
        repository = SyncRepository(RuntimeEnvironment.getApplication())
        repository.insert(SyncRecord(task))
        val baseline = mapOf("safe.txt" to SyncEntry(false, 1, "digest"))
        repository.checkpoint(task.id, emptyMap(), baseline)
        repository.appendLog(task.id, "STARTED")

        assertEquals(baseline, repository.get(task.id)!!.baseline)
        assertTrue(repository.logs(task.id).isEmpty())
        repository.remove(task.id)
        assertNull(repository.get(task.id))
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
