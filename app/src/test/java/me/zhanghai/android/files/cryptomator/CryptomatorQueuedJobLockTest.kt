package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.Handler
import android.os.Looper
import java.net.URI
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.filejob.FileJobProgress
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.util.WakeWifiLock
import java.util.concurrent.ExecutorService
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultSession
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorQueuedJobLockTest {
    private lateinit var owner: CryptomatorSessions
    private var previousOwner: CryptomatorSessions? = null
    private var jobId: Int? = null
    private var service: FileJobService? = null

    @Before fun setUp() {
        TestFileSystemProvider.install()
        previousOwner = ReflectionHelpers.getStaticField(CryptomatorSessions::class.java, "instance")
        owner = CryptomatorSessions(Handler(Looper.getMainLooper())) { 0L }
        ReflectionHelpers.setStaticField(CryptomatorSessions::class.java, "instance", owner)
    }

    @After fun tearDown() {
        jobId?.let { FileJobService.cancelJob(it) }
        service?.onDestroy()
        owner.lockAll()
        shadowOf(Looper.getMainLooper()).idle()
        ReflectionHelpers.setStaticField(CryptomatorSessions::class.java, "instance", previousOwner)
    }

    @Test fun queuedMoveHoldsVaultUntilCancellation() {
        val entry = createVault()
        enqueueMove(false)
        shadowOf(Looper.getMainLooper()).idle()
        jobId = FileJobProgress.liveData.value!!.single().id
        owner.lockAll()
        assertTrue(owner.isLockPending)
        verifyNoInteractions(entry.session, entry.store)
        FileJobService.cancelJob(jobId!!)
        assertEquals(0, owner.unlockedSessionCount)
        verify(entry.session).close()
        assertFalse(owner.isLockPending)
    }

    @Test fun rejectedServiceStartReleasesVaultProtection() {
        val entry = createVault()
        assertThrows(IllegalStateException::class.java) { enqueueMove(true) }
        owner.lockAll()
        assertEquals(0, owner.unlockedSessionCount)
        verify(entry.session).close()
    }

    @Test fun failedWakeLockDoesNotSubmitWorkerOrLeakVaultProtection() {
        val entry = createVault()
        val service = Robolectric.buildService(FileJobService::class.java).get()
        this.service = service
        val wakeLock = mock(WakeWifiLock::class.java)
        doThrow(IllegalStateException("Wake lock rejected")).`when`(wakeLock).isAcquired = true
        val executor = mock(ExecutorService::class.java)
        ReflectionHelpers.setField(service, "wakeWifiLock", wakeLock)
        ReflectionHelpers.setField(service, "executorService", executor)
        ReflectionHelpers.setStaticField(FileJobService::class.java, "instance", service)
        assertThrows(IllegalStateException::class.java) { enqueueMove(false) }
        verify(executor, never()).execute(any())
        owner.lockAll()
        assertEquals(0, owner.unlockedSessionCount)
        verify(entry.session).close()
    }

    private fun createVault(): CryptomatorSessions.Entry = owner.create(
        Paths.get(URI.create("file:///tmp/queued-vault")), mock(VaultSession::class.java),
        mock(LocalStore::class.java), 300, null
    )!!

    private fun enqueueMove(reject: Boolean) {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startService(service: Intent): ComponentName? {
                if (reject) throw IllegalStateException("Service start rejected")
                return service.component
            }
        }
        FileJobService.move(listOf(Paths.get(URI.create("file:///tmp/source"))),
            Paths.get(URI.create("file:///tmp/target")), context)
    }
}
