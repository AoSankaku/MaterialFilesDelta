/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import me.zhanghai.android.files.R
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SyncNotificationsTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager get() = context.getSystemService(NotificationManager::class.java)
    private val task = SyncTask("task", "Photos", "file:///left", "file:///right", SyncMode.TWO_WAY)

    @Before fun setUp() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        SyncNotifications.createChannels(context)
        manager.cancelAll()
    }

    @Test fun scanningIsOngoingIndeterminateAndImmediatelyVisibleForForegroundSync() {
        val notification = SyncNotifications.progress(context, SyncRecord(task, status = SyncStatus.SCANNING))
        assertEquals("Photos", notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(context.getString(R.string.sync_notification_scanning),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE,
            ReflectionHelpers.getField<Int>(notification, "mFgsDeferBehavior"))
        assertEquals(SyncNotifications.PROGRESS_CHANNEL, notification.channelId)
        assertEquals(Notification.VISIBILITY_PRIVATE, notification.visibility)
        assertEquals(SyncActivity::class.java.name, shadowOf(notification.contentIntent).savedIntent.component?.className)
    }

    @Test fun copyingShowsCompletedOperationsAndUpdatesTheSameNotification() {
        SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SCANNING))
        SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SYNCING, completed = 3, total = 7))
        val notification = manager.activeNotifications.single().notification
        assertEquals(context.getString(R.string.sync_notification_copying_progress, 3, 7),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(3, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(7, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test fun terminalStatusesRemoveProgressWithoutResurrectingIt() {
        for (status in SyncStatus.entries.filter { it != SyncStatus.SCANNING && it != SyncStatus.SYNCING }) {
            SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SCANNING))
            assertEquals(1, manager.activeNotifications.size)
            SyncNotifications.backgroundProgress(context, SyncRecord(task, status = status))
            assertTrue("Progress remains for $status", manager.activeNotifications.isEmpty())
        }
    }

    @Test fun finishingOneTaskPreservesOtherTaskProgressAndDeletionWarnings() {
        val other = task.copy(id = "other", name = "Documents")
        SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SCANNING))
        SyncNotifications.backgroundProgress(context, SyncRecord(other, status = SyncStatus.SYNCING))
        SyncNotifications.attention(context, SyncRecord(task, status = SyncStatus.DELETION_REVIEW))
        SyncNotifications.clearProgress(context, task.id)
        assertEquals(setOf("sync-progress:other", "sync:task"), manager.activeNotifications.map { it.tag }.toSet())
    }

    @Test fun deniedPermissionDoesNotPostProgress() {
        shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SCANNING))
        assertTrue(manager.activeNotifications.isEmpty())
    }
}
