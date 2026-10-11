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
}
