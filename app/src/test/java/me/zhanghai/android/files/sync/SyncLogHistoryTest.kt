/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncLogHistoryTest {
    @Test fun runsStaySeparateAndNewestActivityComesFirstDespiteClockChanges() {
        val oldStart = log(500, "STARTED", "old")
        val oldError = log(600, "ERROR", "old")
        val newStart = log(100, "STARTED", "new")
        val newCopy = log(90, "OPERATION", "new", path = "photo.jpg")
        val newEnd = log(80, "COMPLETE", "new")
        val groups = SyncLogHistory.group(listOf(newEnd, newCopy, newStart, oldError, oldStart))

        assertEquals(listOf("new", "old"), groups.map { it.runId })
        assertEquals(listOf(newStart, newCopy, newEnd), groups[0].entries)
        assertEquals(newEnd, groups[0].terminal)
        assertEquals(listOf(oldStart, oldError), groups[1].entries)
    }

    @Test fun interleavedRunEntriesAndOmissionSummariesKeepTheirOwnIdentity() {
        val startA = log(1, "STARTED", "a")
        val startB = log(2, "STARTED", "b")
        val omitted = SyncLog(3, "OPERATIONS_OMITTED", "", SyncLogData.encode("run" to "a", "count" to 25))
        val endB = log(4, "COMPLETE", "b")
        val endA = log(5, "ERROR", "a")
        val groups = SyncLogHistory.group(listOf(endA, endB, omitted, startB, startA))

        assertEquals(listOf("a", "b"), groups.map { it.runId })
        assertEquals(listOf(startA, omitted, endA), groups[0].entries)
        assertEquals(listOf(startB, endB), groups[1].entries)
    }

    @Test fun legacyStartsSplitExecutionsAndStandaloneActionsDoNotJoinNamedRuns() {
        val legacyStart = SyncLog(1, "STARTED", "")
        val legacyEnd = SyncLog(2, "ERROR", "old.txt")
        val otherStart = SyncLog(3, "RUN_STARTED", "")
        val otherEnd = SyncLog(4, "COMPLETE", "")
        val namedStart = log(5, "STARTED", "named")
        val namedEnd = log(6, "COMPLETE", "named")
        val standalone = log(7, "PAUSED", reason = "user_pause")
        val groups = SyncLogHistory.group(listOf(standalone, namedEnd, namedStart, otherEnd, otherStart, legacyEnd, legacyStart))

        assertEquals(4, groups.size)
        assertEquals(listOf(standalone), groups[0].entries)
        assertNull(groups[0].runId)
        assertEquals(listOf(namedStart, namedEnd), groups[1].entries)
        assertEquals(listOf(otherStart, otherEnd), groups[2].entries)
        assertEquals(listOf(legacyStart, legacyEnd), groups[3].entries)
        assertEquals(4, groups.map { it.key }.toSet().size)
    }

    @Test fun partialRetainedHistoryDoesNotInventCompletionOrMergeMalformedMetadata() {
        val failure = log(1, "FAILURE", "partial", path = "problem.txt")
        val phase = log(2, "PHASE", "partial")
        val broken = SyncLog(3, "INTERRUPTED", "", "{not-json")
        val groups = SyncLogHistory.group(listOf(broken, phase, failure))

        assertEquals(2, groups.size)
        assertNull(groups[0].runId)
        assertNull(groups[1].terminal)
        assertEquals(listOf(failure, phase), groups[1].entries)
        assertTrue(SyncLogHistory.group(emptyList()).isEmpty())
    }

    @Test fun duplicateLegacyStartTimestampsStillHaveDistinctSelectionKeys() {
        val start = SyncLog(1, "STARTED", "")
        val groups = SyncLogHistory.group(listOf(SyncLog(1, "ERROR", ""), start,
            SyncLog(1, "COMPLETE", ""), start))

        assertEquals(2, groups.size)
        assertNotEquals(groups[0].key, groups[1].key)
    }

    @Test fun severityDistinguishesFailureAttentionSuccessAndRoutineProgress() {
        for (event in listOf("FAILURE", "ERROR")) {
            assertEquals(event, SyncLogSeverity.ERROR, SyncLogHistory.severity(log(1, event)))
        }
        for (event in listOf("CONFLICT", "DELETION_REVIEW", "RECOVERY_REQUIRED", "MOBILE_DATA_BLOCKED")) {
            assertEquals(event, SyncLogSeverity.WARNING, SyncLogHistory.severity(log(1, event)))
        }
        assertEquals(SyncLogSeverity.SUCCESS, SyncLogHistory.severity(log(1, "COMPLETE")))
        for (event in listOf("STARTED", "PHASE", "PLAN", "SNAPSHOT", "OPERATION", "COPY_LEFT", "OPERATIONS_OMITTED", "UNKNOWN_FUTURE_EVENT")) {
            assertEquals(event, SyncLogSeverity.INFO, SyncLogHistory.severity(log(1, event)))
        }
    }

    @Test fun ordinaryPauseIsInformationalButRecoveryAndUnknownPauseNeedAttention() {
        for (event in listOf("PAUSED", "INTERRUPTED")) {
            for (reason in listOf("user_pause", "notification_pause", "scheduled_cancelled", "service_stopped", "task_disabled", "task_deleted", "cancelled")) {
                assertEquals("$event/$reason", SyncLogSeverity.INFO,
                    SyncLogHistory.severity(log(1, event, reason = reason)))
            }
            for (reason in listOf("recovery_required", "plan_changed", "", "future_reason")) {
                assertEquals("$event/$reason", SyncLogSeverity.WARNING,
                    SyncLogHistory.severity(log(1, event, reason = reason)))
            }
        }
    }

    private fun log(time: Long, event: String, run: String? = null, reason: String = "", path: String = "") =
        SyncLog(time, event, path, SyncLogData.encode("run" to run, "reason" to reason))
}
