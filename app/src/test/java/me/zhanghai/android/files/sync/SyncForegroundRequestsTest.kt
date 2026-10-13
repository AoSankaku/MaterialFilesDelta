package me.zhanghai.android.files.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncForegroundRequestsTest {
    @Test fun retiringAnOlderRequestDoesNotRemoveAResumeForTheSameTask() {
        val requests = SyncForegroundRequests()
        val oldRequest = requests.add("task")
        val resumedRequest = requests.add("task")

        assertTrue(requests.remove(oldRequest))
        assertEquals(setOf("task"), requests.taskIds())
        assertFalse(requests.isEmpty)
        assertFalse(requests.remove(oldRequest))
        assertTrue(requests.remove(resumedRequest))
        assertTrue(requests.isEmpty)
    }

    @Test fun recoveryTicketsStaySeparateFromManualRequestsAndExposeOnlyAcceptedTaskIds() {
        val requests = SyncForegroundRequests()
        val manual = requests.add("manual")
        val recoveryA = requests.addRecovery("opaque-a", "recovery-a")
        val recoveryB = requests.addRecovery("opaque-b", "recovery-b")

        assertEquals(setOf("manual"), requests.taskIds())
        assertEquals(setOf("opaque-a", "opaque-b"), requests.recoveryTokens())
        assertEquals(setOf("recovery-a", "recovery-b"), requests.recoveryTaskIds())

        assertTrue(requests.remove(recoveryA))
        assertEquals(setOf("opaque-b"), requests.recoveryTokens())
        assertEquals(setOf("manual"), requests.taskIds())
        assertFalse(requests.remove(recoveryA))
        assertTrue(requests.remove(manual))
        assertEquals(setOf("recovery-b"), requests.recoveryTaskIds())
        assertTrue(requests.remove(recoveryB))
        assertTrue(requests.isEmpty)
    }
}
