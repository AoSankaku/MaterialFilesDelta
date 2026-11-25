/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CryptomatorSessionNotificationTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun unlockedNotificationOffersALockActionWithoutVaultPathsInItsContent() {
        checkNotification(
            expectedTitle = "Encrypted folder unlocked",
            expectedText = "Vault contents are available. Tap Lock vaults when finished.",
            lockPending = false
        )
    }

    @Test @Config(qualifiers = "ja")
    fun japaneseNotificationOffersALockActionAndShowsWhenLockWaitsForAnOperation() {
        checkNotification(
            expectedTitle = "暗号化フォルダーのロック解除中",
            expectedText = "ファイル操作の完了後に保管庫をロックします。",
            lockPending = true
        )
    }

    @Test fun lockedPlaceholderHasNoLockActionAndRemainingSessionsAreCounted() {
        val locked = CryptomatorSessionNotification.create(context, lockPending = false, unlockedCount = 0)
        val active = CryptomatorSessionNotification.create(context, lockPending = false, unlockedCount = 2)
        assertEquals("Encrypted folders locked", locked.extras.getString(Notification.EXTRA_TITLE))
        assertTrue(locked.actions.isNullOrEmpty())
        assertEquals("2 encrypted folders unlocked", active.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(1, active.actions.size)
    }

    private fun checkNotification(expectedTitle: String, expectedText: String, lockPending: Boolean) {
        val notification = CryptomatorSessionNotification.create(context, lockPending)

        assertEquals(expectedTitle, notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(expectedText, notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, notification.visibility)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
        assertEquals(1, notification.actions.size)
        val action = notification.actions.single()
        assertEquals(context.getString(R.string.cryptomator_lock), action.title.toString())
        assertTrue(action.actionIntent.isImmutable)
        assertTrue(action.actionIntent.isBroadcast)
        val actionIntent = shadowOf(action.actionIntent).savedIntent
        assertEquals(CryptomatorLockReceiver.ACTION_LOCK, actionIntent.action)
        assertEquals(CryptomatorLockReceiver::class.java.name, actionIntent.component?.className)

        val contentIntent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(Intent.ACTION_MAIN, contentIntent.action)
        assertTrue(contentIntent.hasCategory(Intent.CATEGORY_LAUNCHER))
        assertEquals(FileListActivity::class.java.name, contentIntent.component?.className)
        assertTrue(contentIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(contentIntent.flags and Intent.FLAG_ACTIVITY_REORDER_TO_FRONT != 0)
        assertTrue(contentIntent.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertTrue(contentIntent.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP == 0)
    }
}
