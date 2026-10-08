/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.text.format.Formatter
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

    @Test fun copyingOneLargeFileUpdatesByteProgressBeforeTheOperationCompletes() {
        val totalBytes = 1024L * 1024 * 1024
        for (percent in listOf(25, 50, 75, 100)) {
            val bytes = totalBytes * percent / 100
            SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SYNCING,
                completed = 0, total = 1, bytes = bytes, totalBytes = totalBytes))
            val notification = manager.activeNotifications.single().notification
            val text = context.getString(R.string.sync_notification_transferring_progress, percent,
                Formatter.formatFileSize(context, bytes), Formatter.formatFileSize(context, totalBytes))
            assertEquals(text, notification.extras.getCharSequence(Notification.EXTRA_TEXT))
            assertEquals("$text\n${context.getString(R.string.sync_notification_copying_progress, 0, 1)}",
                notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            assertEquals(percent * 10, notification.extras.getInt(Notification.EXTRA_PROGRESS))
            assertEquals(1000, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        }
    }

    @Test fun byteProgressHandlesTotalsBeyondTheNotificationIntegerRange() {
        val totalBytes = Long.MAX_VALUE
        val notification = SyncNotifications.progress(context, SyncRecord(task, status = SyncStatus.SYNCING,
            completed = 0, total = 1, bytes = totalBytes / 2, totalBytes = totalBytes))
        assertEquals(500, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(1000, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
    }

    @Test fun roundingDoesNotShowOneHundredPercentBeforeAllBytesAreTransferred() {
        val totalBytes = Long.MAX_VALUE
        val bytes = totalBytes - 1
        val notification = SyncNotifications.progress(context, SyncRecord(task, status = SyncStatus.SYNCING,
            completed = 0, total = 1, bytes = bytes, totalBytes = totalBytes))
        assertEquals(context.getString(R.string.sync_notification_transferring_progress, 99,
            Formatter.formatFileSize(context, bytes), Formatter.formatFileSize(context, totalBytes)),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(999, notification.extras.getInt(Notification.EXTRA_PROGRESS))
    }

    @Test @Config(qualifiers = "ja") fun transferProgressUsesJapaneseNotificationText() {
        val bytes = 512L * 1024 * 1024
        val totalBytes = bytes * 2
        val notification = SyncNotifications.progress(context, SyncRecord(task, status = SyncStatus.SYNCING,
            completed = 0, total = 1, bytes = bytes, totalBytes = totalBytes))
        assertEquals("転送中… 50%・${Formatter.formatFileSize(context, bytes)} / ${Formatter.formatFileSize(context, totalBytes)}",
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
    }

    @Test fun scanningShowsCheckedBytesWithoutClaimingAKnownTotal() {
        val bytes = 512L * 1024 * 1024
        val notification = SyncNotifications.progress(context, SyncRecord(task, status = SyncStatus.SCANNING,
            bytes = bytes))
        assertEquals(context.getString(R.string.sync_notification_scanning_bytes,
            Formatter.formatFileSize(context, bytes)),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test fun syncingWithNoKnownTotalsRemainsIndeterminate() {
        val notification = SyncNotifications.progress(context, SyncRecord(task, status = SyncStatus.SYNCING))
        assertEquals(context.getString(R.string.sync_notification_copying),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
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
