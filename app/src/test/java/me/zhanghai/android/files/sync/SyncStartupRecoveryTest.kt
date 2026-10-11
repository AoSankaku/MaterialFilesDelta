package me.zhanghai.android.files.sync

import android.app.Application
import android.app.NotificationManager
import android.app.job.JobParameters
import android.content.Intent
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.app.StartupRecovery
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.spy
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class SyncStartupRecoveryTest {
    private lateinit var application: Application
    private lateinit var databaseFile: File

    @Before
    fun setUp() {
        application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        databaseFile = File(application.noBackupFilesDir, "folder-sync.db")
        resetSyncManager()
        clearSyncNotificationChannels()
        RecoveryStore(application).clearFailure()
        StartupRecovery.initializeGate(application)
    }

    @After
    fun tearDown() {
        resetSyncManager()
        clearSyncNotificationChannels()
        RecoveryStore(application).clearFailure()
        StartupRecovery.initializeGate(application)
    }

    @Test
    fun scheduledJobDoesNotStartBeforeSyncInitialization() {
        assertFalse(SyncManager.isInitialized)

        assertFalse(SyncJobService().onStartJob(mock(JobParameters::class.java)))
    }

    @Test
    fun recoveryGatePreventsScheduledJobEvenAfterSyncInitialization() {
        SyncManager.initialize()
        assertTrue(SyncManager.isInitialized)
        StartupRecovery.recordRequiredFailure(
            application, "test", IllegalStateException("private failure details")
        )

        assertFalse(SyncJobService().onStartJob(mock(JobParameters::class.java)))
    }

    @Test
    fun foregroundServiceDoesNotStartBeforeSyncInitialization() {
        val controller = Robolectric.buildService(SyncForegroundService::class.java).create()
        try {
            val service = controller.get()
            service.onStartCommand(Intent().putExtra(SyncForegroundService.EXTRA_ID, "missing"), 0, 1)

            assertNull(shadowOf(service).lastForegroundNotification)
            assertTrue(shadowOf(service).isStoppedBySelf)
            assertFalse(hasSyncNotificationChannels())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun notificationControlsAreIgnoredBeforeInitializationAndDuringRecovery() {
        val receiver = SyncNotificationReceiver()
        receiver.onReceive(application, Intent(SyncNotificationReceiver.ACTION_PAUSE)
            .putExtra(SyncNotificationReceiver.EXTRA_ID, "task"))
        receiver.onReceive(application, Intent("unknown")
            .putExtra(SyncNotificationReceiver.EXTRA_ID, "task"))
        receiver.onReceive(application, Intent(SyncNotificationReceiver.ACTION_PAUSE))
        assertFalse(SyncManager.isInitialized)
        assertFalse(databaseFile.exists())
        assertFalse(SyncManager.resumeFromNotification("task") {})
        assertFalse(databaseFile.exists())

        SyncManager.initialize()
        StartupRecovery.recordRequiredFailure(application, "test", IllegalStateException("recovery"))
        receiver.onReceive(application, Intent(SyncNotificationReceiver.ACTION_PAUSE)
            .putExtra(SyncNotificationReceiver.EXTRA_ID, "task"))
        assertFalse(SyncManager.resumeFromNotification("task") {})
        assertFalse(databaseFile.exists())
    }

    @Test
    fun recoveryGatePreventsForegroundServiceStartupAfterSyncInitialization() {
        SyncManager.initialize()
        StartupRecovery.recordRequiredFailure(
            application, "test", IllegalStateException("private failure details")
        )

        val controller = Robolectric.buildService(SyncForegroundService::class.java).create()
        try {
            assertNull(shadowOf(controller.get()).lastForegroundNotification)
            assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun failedInitializationDoesNotMarkManagerInitialized() {
        val failingApplication = spy(application)
        doThrow(IllegalStateException("notification service unavailable"))
            .`when`(failingApplication).getSystemService(NotificationManager::class.java)
        setAppProviderApplication(failingApplication)

        try {
            SyncManager.initialize()
            fail("Notification channel creation should fail during initialization")
        } catch (_: IllegalStateException) {
            // Optional initialization reports this failure to the startup initializer.
        } finally {
            setAppProviderApplication(application)
        }

        assertFalse(SyncManager.isInitialized)
        assertFalse(SyncJobService().onStartJob(mock(JobParameters::class.java)))
    }

    @Test
    fun noConfigurationInitializationSucceedsWithoutOpeningDatabase() {
        assertFalse(databaseFile.exists())

        SyncManager.initialize()

        assertTrue(SyncManager.isInitialized)
        assertFalse(databaseFile.exists())
    }

    private fun hasSyncNotificationChannels(): Boolean {
        val manager = application.getSystemService(NotificationManager::class.java)
        return manager.getNotificationChannel(SyncNotifications.PROGRESS_CHANNEL) != null ||
            manager.getNotificationChannel(SyncNotifications.ATTENTION_CHANNEL) != null
    }

    private fun clearSyncNotificationChannels() {
        val manager = application.getSystemService(NotificationManager::class.java)
        manager.deleteNotificationChannel(SyncNotifications.PROGRESS_CHANNEL)
        manager.deleteNotificationChannel(SyncNotifications.ATTENTION_CHANNEL)
    }

    private fun resetSyncManager() {
        val manager = SyncManager
        manager.javaClass.getDeclaredField("initialized").apply { isAccessible = true }
            .setBoolean(manager, false)
        databaseFile.delete()
    }

    private fun setAppProviderApplication(value: Application) {
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, value)
    }
}
