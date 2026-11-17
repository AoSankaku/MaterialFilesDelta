/* Copyright (c) 2026 Cryptomator vault integration contributors. */

package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import java.net.URI
import java8.nio.file.Path
import me.zhanghai.android.files.R
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultSession
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorSessionServiceTest {
    private lateinit var application: Application
    private lateinit var owner: CryptomatorSessions
    private var previousOwner: CryptomatorSessions? = null
    private var serviceController: ServiceController<CryptomatorSessionService>? = null
    private var clockNow = 0L

    @Before fun setUp() {
        application = RuntimeEnvironment.getApplication()
        previousOwner = ReflectionHelpers.getStaticField(CryptomatorSessions::class.java, "instance")
        owner = createOwner { CryptomatorSessionService.update(application) }
    }

    @After fun tearDown() {
        serviceController?.destroy()
        owner.lockAll()
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setStaticField(CryptomatorSessions::class.java, "instance", previousOwner)
    }

    @Test fun removingTaskLocksUnlockedVaults() {
        val controller = createService()
        val entry = createVault()

        controller.get().onTaskRemoved(null)

        assertEquals(0, owner.unlockedSessionCount)
        verify(entry.store).close()
        verify(entry.session).close()
        assertTrue(activeVaultNotifications().isEmpty())
    }

    @Test fun removingTaskDefersLockAndShowsPendingStateUntilFileOperationFinishes() {
        val controller = createService()
        val operation = owner.beginFileOperation()
        val entry = createVault()

        controller.get().onTaskRemoved(null)

        assertEquals(1, owner.unlockedSessionCount)
        assertTrue(owner.isLockPending)
        val notification = shadowOf(controller.get()).lastForegroundNotification
        assertEquals(application.getString(R.string.cryptomator_sessions_notification_waiting),
            notification?.extras?.getCharSequence(Notification.EXTRA_TEXT).toString())

        operation.close()

        assertEquals(0, owner.unlockedSessionCount)
        assertFalse(owner.isLockPending)
        verify(entry.store).close()
        verify(entry.session).close()
        assertTrue(activeVaultNotifications().isEmpty())
    }

    @Test fun notificationReceiverLocksOnlyForItsExplicitAction() {
        createService()
        val entry = createVault()
        val receiver = CryptomatorLockReceiver()

        receiver.onReceive(application, Intent("unrelated.action"))
        assertEquals(1, owner.unlockedSessionCount)

        receiver.onReceive(application, Intent(CryptomatorLockReceiver.ACTION_LOCK))
        assertEquals(0, owner.unlockedSessionCount)
        verify(entry.session).close()
    }

    @Test fun emptyServiceStartDoesNotRestoreOrRetainAnUnlockedSession() {
        val service = createService().get()

        val result = service.onStartCommand(Intent(), 0, 1)

        assertEquals(android.app.Service.START_NOT_STICKY, result)
        assertEquals(0, owner.unlockedSessionCount)
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertTrue(activeVaultNotifications().isEmpty())
    }

    @Test fun unexpectedServiceDestructionSafelyLocksAStillUnlockedVault() {
        val controller = createService()
        val entry = createVault()

        controller.destroy()
        serviceController = null

        assertEquals(0, owner.unlockedSessionCount)
        verify(entry.session).close()
        assertNull(shadowOf(application).getNextStartedService())
    }

    @Test fun unlockAfterExpectedStopQueuesRestartAndSurvivesOldServiceDestruction() {
        val controller = createService()
        val oldService = controller.get()
        assertEquals(android.app.Service.START_NOT_STICKY,
            oldService.onStartCommand(Intent(), 0, 1))

        val entry = createVault("/unlocked-again")
        val restart = shadowOf(application).getNextStartedService()
        assertEquals(ComponentName(application, CryptomatorSessionService::class.java), restart?.component)
        assertEquals(1, owner.unlockedSessionCount)

        controller.destroy()
        serviceController = null

        assertEquals(1, owner.unlockedSessionCount)
        verify(entry.session, Mockito.never()).close()
    }

    @Test fun serviceDestructionLocksEveryVaultWhenAnotherVaultAlreadyHasAPendingLock() {
        val controller = createService()
        val operation = owner.beginFileOperation()
        val first = createVault("/timeout", timeoutSeconds = 15)
        val second = createVault("/still-active", timeoutSeconds = 300)
        owner.onAppBackgrounded()
        clockNow = 15_000L

        assertTrue(owner.hasUnlockedSessions())
        assertTrue(owner.isLockPending)
        assertEquals(2, owner.unlockedSessionCount)
        controller.destroy()
        serviceController = null

        assertEquals(2, owner.unlockedSessionCount)
        assertTrue(owner.isLockPending)
        operation.close()

        assertEquals(0, owner.unlockedSessionCount)
        assertFalse(owner.isLockPending)
        verify(first.session).close()
        verify(second.session).close()
    }

    @Test fun failedForegroundStartRequestsOneSafeLockWithoutRecursiveRestart() {
        val failingApplication = Mockito.spy(application)
        doThrow(IllegalStateException("service start denied"))
            .`when`(failingApplication).startForegroundService(Mockito.any(Intent::class.java))
        owner = createOwner { CryptomatorSessionService.update(failingApplication) }
        val session = mock(VaultSession::class.java)
        val store = mock(LocalStore::class.java)

        val entry = owner.create(root("/start-failure"), session, store, 300, null)

        assertNull(entry)
        assertEquals(0, owner.unlockedSessionCount)
        verify(failingApplication, times(1)).startForegroundService(Mockito.any(Intent::class.java))
        verify(store).close()
        verify(session).close()
    }

    @Test @Config(sdk = [35])
    fun manifestKeepsTheLockServiceAndReceiverPrivateAndTheServiceOutOfTaskRemoval() {
        val packageManager = application.packageManager
        val service = packageManager.getServiceInfo(
            ComponentName(application, CryptomatorSessionService::class.java), PackageManager.GET_META_DATA
        )
        val receiver = packageManager.getReceiverInfo(
            ComponentName(application, CryptomatorLockReceiver::class.java), PackageManager.GET_META_DATA
        )

        assertFalse(service.exported)
        assertEquals(0, service.flags and ServiceInfo.FLAG_STOP_WITH_TASK)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, service.foregroundServiceType)
        assertFalse(receiver.exported)
    }

    private fun createService(): ServiceController<CryptomatorSessionService> =
        Robolectric.buildService(CryptomatorSessionService::class.java).create().also {
            serviceController = it
        }

    private fun createOwner(stateChanged: () -> Unit): CryptomatorSessions {
        val sessions = CryptomatorSessions(
            Handler(Looper.getMainLooper()), java.util.function.LongSupplier { clockNow },
            Runnable(stateChanged)
        )
        ReflectionHelpers.setStaticField(CryptomatorSessions::class.java, "instance", sessions)
        return sessions
    }

    private fun createVault(
        path: String = "/service-vault", timeoutSeconds: Int = 300
    ): CryptomatorSessions.Entry = owner.create(
        root(path), mock(VaultSession::class.java), mock(LocalStore::class.java), timeoutSeconds, null
    )!!

    private fun root(path: String): Path = mock(Path::class.java).apply {
        Mockito.`when`(toAbsolutePath()).thenReturn(this)
        Mockito.`when`(normalize()).thenReturn(this)
        Mockito.`when`(toUri()).thenReturn(URI.create("file:///storage/emulated/0$path"))
    }

    private fun activeVaultNotifications(): List<Notification> =
        application.getSystemService(NotificationManager::class.java).activeNotifications
            .filter { it.id == me.zhanghai.android.files.app.NotificationIds.CRYPTOMATOR_SESSIONS }
            .map { it.notification }
}
