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

    @Test fun approvedResolutionScanExplainsWhyTheCountsRestartInEnglish() {
        checkApprovedResolutionScanExplanation("choices")
    }

    @Test @Config(qualifiers = "ja")
    fun approvedResolutionScanExplainsWhyTheCountsRestartInJapanese() {
        checkApprovedResolutionScanExplanation("選択")
    }

    private fun checkApprovedResolutionScanExplanation(expected: String) {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, detail = "checking_resolution",
            scanProgress = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.LEFT, 1, 24, 10, 240))
        val progress = SyncProgressPresentation.from(context, record)
        assertTrue(progress.text, progress.text.contains(expected, ignoreCase = true))
        val notification = SyncNotifications.progress(context, record)
        assertEquals(progress.text, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
    }

    @Test fun filenameCollisionNotificationExplainsReasonAndRenameRemedyInEnglish() {
        checkFilenameCollisionNotification("Unicode", "_copy")
    }

    @Test @Config(qualifiers = "ja")
    fun filenameCollisionNotificationExplainsReasonAndRenameRemedyInJapanese() {
        checkFilenameCollisionNotification("濁点", "_別版")
    }

    private fun checkFilenameCollisionNotification(reasonWord: String, renameExample: String) {
        SyncNotifications.attention(context, SyncRecord(task, status = SyncStatus.ERROR,
            detail = "ambiguous_unicode_name"))
        val notification = manager.activeNotifications.single().notification
        assertNotEquals(context.getString(R.string.sync_notification_error),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        val expanded = notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString()
        assertTrue(expanded, expanded.contains("Nextcloud") && expanded.contains(reasonWord) &&
            expanded.contains(renameExample))

        SyncNotifications.attention(context, SyncRecord(task, status = SyncStatus.ERROR, detail = "io_error"))
        val ordinary = manager.activeNotifications.single().notification
        assertEquals(context.getString(R.string.sync_notification_error),
            ordinary.extras.getCharSequence(Notification.EXTRA_TEXT))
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

    @Test fun recoveryNotificationOpensRecoveryWithoutManualSyncControls() {
        val notification = SyncNotifications.recoveryProgress(context, task.id)
        val intent = shadowOf(notification.contentIntent).savedIntent

        assertEquals(context.getString(R.string.sync_notification_recovering),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(notification.actions.orEmpty().isEmpty())
        assertEquals(SyncRecoveryActivity::class.java.name, intent.component?.className)
        assertEquals(task.id, intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID))
        assertTrue(intent.flags and android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0)
        assertTrue(intent.flags and android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
    }

    @Test fun runningNotificationsHaveImmutableTaskScopedPauseActions() {
        val firstId = "Aa"
        val secondId = "BB"
        assertEquals(firstId.hashCode(), secondId.hashCode())

        val first = SyncNotifications.progress(context,
            SyncRecord(task.copy(id = firstId), status = SyncStatus.SCANNING)).actions.single()
        val second = SyncNotifications.progress(context,
            SyncRecord(task.copy(id = secondId), status = SyncStatus.SYNCING)).actions.single()
        val firstIntent = shadowOf(first.actionIntent).savedIntent
        val secondIntent = shadowOf(second.actionIntent).savedIntent

        assertEquals(context.getString(R.string.sync_pause), first.title)
        assertTrue(first.actionIntent.isImmutable)
        assertTrue(first.actionIntent.isBroadcast)
        assertEquals(SyncNotificationReceiver::class.java.name, firstIntent.component?.className)
        assertEquals(SyncNotificationReceiver.ACTION_PAUSE, firstIntent.action)
        assertEquals(firstId, firstIntent.getStringExtra(SyncNotificationReceiver.EXTRA_ID))
        assertEquals(firstId, firstIntent.data?.lastPathSegment)
        assertEquals(secondId, secondIntent.getStringExtra(SyncNotificationReceiver.EXTRA_ID))
        assertNotEquals(first.actionIntent, second.actionIntent)
    }

    @Test fun pausedNotificationIsQuietAndHasImmutableForegroundResumeAction() {
        val record = SyncRecord(task, status = SyncStatus.PAUSED, detail = "interrupted")
        SyncNotifications.paused(context, record)

        val notification = manager.activeNotifications.single().notification
        val action = notification.actions.single()
        val intent = shadowOf(action.actionIntent).savedIntent
        assertEquals(SyncNotifications.PROGRESS_CHANNEL, notification.channelId)
        assertEquals(NotificationCompat.CATEGORY_STATUS, notification.category)
        assertEquals(0, notification.flags and Notification.FLAG_ONGOING_EVENT)
        assertTrue(notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertNull(notification.sound)
        assertNull(notification.vibrate)
        assertEquals(0, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(context.getString(R.string.sync_resume), action.title)
        assertTrue(action.actionIntent.isImmutable)
        assertTrue(action.actionIntent.isForegroundService)
        assertEquals(SyncForegroundService::class.java.name, intent.component?.className)
        assertEquals(SyncForegroundService.ACTION_RESUME, intent.action)
        assertEquals(task.id, intent.getStringExtra(SyncForegroundService.EXTRA_ID))
        assertEquals(task.id, intent.data?.lastPathSegment)
    }

    @Test fun ordinaryPauseDoesNotPublishResumeUntilRetirementAllowsIt() {
        val record = SyncRecord(task, status = SyncStatus.PAUSED, detail = "interrupted")

        SyncNotifications.attention(context, record)
        assertTrue(manager.activeNotifications.isEmpty())

        SyncNotifications.attention(context, record, allowResume = true)
        assertEquals(context.getString(R.string.sync_resume),
            manager.activeNotifications.single().notification.actions.single().title)
    }

    @Test fun disabledAndProtectedPausedTasksDoNotGetResumeControls() {
        SyncNotifications.paused(context, SyncRecord(task.copy(enabled = false), status = SyncStatus.PAUSED))
        assertTrue(manager.activeNotifications.isEmpty())

        for (detail in listOf("recovery_required", "plan_changed", "callback_failed")) {
            SyncNotifications.attention(context, SyncRecord(task, status = SyncStatus.PAUSED, detail = detail))
            val warning = manager.activeNotifications.single().notification
            assertEquals(SyncNotifications.ATTENTION_CHANNEL, warning.channelId)
            assertTrue(warning.actions.orEmpty().isEmpty())
        }
        for (status in listOf(SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW)) {
            SyncNotifications.attention(context, SyncRecord(task, status = status))
            assertTrue(manager.activeNotifications.single().notification.actions.orEmpty().isEmpty())
        }
    }

    @Test fun copyingShowsCompletedOperationsAndUpdatesTheSameNotification() {
        SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SCANNING))
        SyncNotifications.backgroundProgress(context, SyncRecord(task, status = SyncStatus.SYNCING, completed = 3, total = 7))
        val notification = manager.activeNotifications.single().notification
        assertEquals(context.getString(R.string.sync_progress_operations_percent, 42, 3, 7),
            notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(428, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(1000, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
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
            assertEquals("$text\n${context.getString(R.string.sync_notification_copying_progress, 0, 1)}\n" +
                "${context.getString(R.string.sync_eta_final_check_follows)}\n" +
                context.getString(R.string.sync_eta_estimating, context.getString(R.string.sync_eta_transfer_phase)),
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

    @Test fun knownScanTotalsShowOverallPercentageAndExpandedCounts() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, scanProgress =
            SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 2, 5, 512, 1024))
        val display = SyncProgressPresentation.from(context, record)
        val notification = SyncNotifications.progress(context, record)
        assertEquals(display.summary, notification.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(display.text, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertEquals(500, notification.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(1000, notification.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
    }

    @Test fun remainingTimeAppearsInTheNotificationHeaderAndExpandedBody() {
        val record = SyncRecord(task, status = SyncStatus.SCANNING, estimatedRemainingMillis = 300_000,
            scanProgress = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, 512, 1024))
        val display = SyncProgressPresentation.from(context, record)
        val notification = SyncNotifications.progress(context, record)
        assertEquals(display.remainingText, notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertEquals(display.text, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("about 5 minutes"))
    }

    @Test fun inventoryDiscoveryAndFinalVerificationHaveDistinctLabels() {
        val discovery = SyncRecord(task, status = SyncStatus.SCANNING, scanProgress =
            SyncScanProgress(SyncScanStage.DISCOVERING, SyncSide.LEFT, 123))
        val notification = SyncNotifications.progress(context, discovery)
        assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertTrue(notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().contains("123"))
        val verification = discovery.copy(scanProgress =
            SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2, 512, 1024, true))
        assertTrue(SyncNotifications.progress(context, verification).extras
            .getCharSequence(Notification.EXTRA_TEXT).toString().startsWith("Final verification"))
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
