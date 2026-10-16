/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.security.MessageDigest
import java8.nio.file.spi.FileSystemProvider
import java.io.IOException
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import me.zhanghai.android.files.util.WakeWifiLock

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class SyncManagerNotificationControlsTest {
    private lateinit var application: Application
    private lateinit var databaseFile: File
    private lateinit var root: File
    private lateinit var task: SyncTask
    @Volatile private var lastRecoveryService: SyncForegroundService? = null

    @Before fun setUp() {
        application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        TestFileSystemProvider.install()
        installDavFileSystemProvider()
        databaseFile = File(application.noBackupFilesDir, "folder-sync.db")
        resetSyncManager(reopenRepository = true)
        RecoveryStore(application).clearFailure()
        StartupRecovery.initializeGate(application)
        SyncManager.initialize()
        application.getSystemService(NotificationManager::class.java).cancelAll()
        SyncScheduler.reschedule(application, false)

        root = File(application.cacheDir, "sync-notification-${UUID.randomUUID()}").apply { mkdirs() }
        val left = File(root, "left").apply { mkdirs() }
        val right = File(root, "right").apply { mkdirs() }
        task = SyncTask("notification-controls", "Notification controls", left.toURI().toString(),
            right.toURI().toString(), SyncMode.ONE_WAY)
        repository().insert(SyncRecord(task, status = SyncStatus.SCANNING))
        SyncManager.refresh()
    }

    @After fun tearDown() {
        SyncManager.cancelManual()
        assertTrue("Sync run did not retire before its test database was closed", awaitNoActiveRuns())
        SyncScheduler.reschedule(application, false)
        resetSyncManager(reopenRepository = false)
        root.deleteRecursively()
        RecoveryStore(application).clearFailure()
        StartupRecovery.initializeGate(application)
    }

    @Test fun unresolvedJournalSurvivesStartupAndBlocksSyncAndTaskRemoval() {
        SyncDavTestServer().use { dav ->
            val remoteTask = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), logEnabled = false)
            updateRecord(record().copy(task = remoteTask, status = SyncStatus.SYNCING))
            val token = UUID.randomUUID().toString()
            repository().saveRecoveryJournal(task.id, SyncRecoveryJournal(token, SyncRecoveryKind.COPY,
                SyncSide.RIGHT, "file.txt", SyncSide.LEFT, "file.txt", remoteTask.leftUri,
                remoteTask.rightUri, ".materialfiles-sync-$token.stage", ".materialfiles-sync-$token.backup",
                recoveryEntry("NEW"), recoveryEntry("OLD"), phase = SyncRecoveryPhase.STAGING))
            managerField("initialized").setBoolean(SyncManager, false)

            SyncManager.initialize()

            assertEquals(SyncStatus.PAUSED, record().status)
            assertEquals("recovery_required", record().detail)
            assertFalse(SyncManager.runManual(task.id, null) {})
            try {
                SyncManager.deleteTask(task.id)
                throw AssertionError("Task removal must preserve unresolved provenance")
            } catch (_: IllegalStateException) {
            }
            assertTrue(repository().hasRecoveryJournals(task.id))
            assertEquals(remoteTask, record().task)
        }
    }

    @Test fun legacyRecoveryCleanupKeepsOriginalAndInvalidatesApprovalsWithoutResettingBaseline() {
        SyncDavTestServer().use { dav ->
            dav.left.resolve("file.txt").writeText("NEW")
            dav.right.resolve("file.txt").writeText("OLD")
            val token = UUID.randomUUID().toString()
            val stage = dav.right.resolve(".materialfiles-sync-$token.stage").apply { writeText("PART") }
            val backup = dav.right.resolve(".materialfiles-sync-$token.backup").apply { writeText("OLD") }
            val baseline = mapOf("file.txt" to recoveryEntry("OLD"))
            repository().checkpoint(task.id, emptyMap(), baseline)
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString()), status = SyncStatus.PAUSED,
                detail = "recovery_required", pendingPlanFingerprint = "obsolete",
                pendingDeletes = listOf("RIGHT: old"), conflicts = listOf("file.txt")))

            runBlocking {
                val item = runRecoveryBlocking { SyncManager.getRecoveryItems(task.id) }.single()
                assertNull(item.journal)
                assertNull(item.targetRelativePath)
                val comparison = runRecoveryBlocking { SyncManager.compareRecovery(task.id, item, "file.txt") }
                runRecoveryBlocking { SyncManager.applyRecovery(task.id, comparison, SyncRecoveryAction.CLEANUP) }
            }

            assertEquals("OLD", dav.right.resolve("file.txt").readText())
            assertEquals("NEW", dav.left.resolve("file.txt").readText())
            assertFalse(stage.exists())
            assertFalse(backup.exists())
            assertEquals(baseline, repository().get(task.id)!!.baseline)
            assertEquals(SyncStatus.PAUSED, record().status)
            assertEquals("recovery_resolved", record().detail)
            assertNull(record().pendingPlanFingerprint)
            assertTrue(record().pendingDeletes.isEmpty())
            assertTrue(record().conflicts.isEmpty())
        }
    }

    @Test fun legacyContinueVerifiesContentAndAvoidsRepeatingAnUnsupportedUploadHashProof() {
        SyncDavTestServer(emitEntityTags = true, computeUploadSha256 = true,
            nextcloudLayout = true).use { dav ->
            dav.left.resolve("file.txt").writeText("NEW")
            dav.right.resolve("file.txt").writeText("OLD")
            val token = UUID.randomUUID().toString()
            dav.right.resolve(".materialfiles-sync-$token.stage").writeText("NEW")
            dav.right.resolve(".materialfiles-sync-$token.backup").writeText("OLD")
            dav.transformPutHeaders = { _, headers -> headers.toMutableMap().apply {
                if (containsKey("X-Hash-SHA256")) put("X-Hash-SHA256", listOf("0".repeat(64)))
            } }
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString()), status = SyncStatus.PAUSED,
                detail = "recovery_required"))

            runBlocking {
                val item = runRecoveryBlocking { SyncManager.getRecoveryItems(task.id) }.single()
                assertTrue(runRecoveryBlocking { SyncManager.compareRecovery(task.id, item) }
                    .availableActions.isEmpty())
                val comparison = runRecoveryBlocking { SyncManager.compareRecovery(task.id, item, "file.txt") }
                assertTrue(SyncRecoveryAction.CONTINUE in comparison.availableActions)
                val finalInventoryWasProtected = AtomicBoolean(false)
                runRecoveryBlocking {
                    SyncManager.applyRecovery(task.id, comparison, SyncRecoveryAction.CONTINUE,
                        onItems = {
                            val service = lastRecoveryService
                            val lock = service?.javaClass?.getDeclaredField("wakeWifiLock")
                                ?.apply { isAccessible = true }?.get(service) as? WakeWifiLock
                            val requests = service?.javaClass?.getDeclaredField("requests")
                                ?.apply { isAccessible = true }?.get(service) as? SyncForegroundRequests
                            val reserved = synchronized(managerField("lock").get(SyncManager)) {
                                task.id in (managerField("recoveryTasks").get(SyncManager) as Set<*>)
                            }
                            finalInventoryWasProtected.set(lock?.isAcquired == true &&
                                requests?.size == 1 && reserved)
                        })
                }
                assertTrue("The recovery lease must cover final inventory and task-state saving",
                    finalInventoryWasProtected.get())
                assertTrue(runRecoveryBlocking { SyncManager.getRecoveryItems(task.id) }.isEmpty())
            }

            assertEquals("NEW", dav.right.resolve("file.txt").readText())
            assertTrue(dav.right.listFiles()!!.none { it.name.startsWith(".materialfiles-sync-") })
            assertTrue(dav.requests.filter { it.method == "PUT" }.all { it.requestedHash == null })
            assertFalse(repository().hasRecoveryJournals(task.id))
            assertEquals("recovery_resolved", record().detail)
        }
    }

    @Test fun queuedRecoveryReservesTaskBeforeItReachesTheSerialExecutor() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString()), status = SyncStatus.PAUSED,
                detail = "recovery_required"))
            val gate = blockSyncExecutor()
            val caller = Executors.newSingleThreadExecutor()
            try {
                val pending = caller.submit<List<SyncRecoveryItem>> {
                    runBlocking { SyncManager.getRecoveryItems(task.id) }
                }
                val reservations = managerField("recoveryTasks").get(SyncManager) as Set<*>
                val managerLock = managerField("lock").get(SyncManager)
                fun reserved() = synchronized(managerLock) { task.id in reservations }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!reserved() && System.nanoTime() < deadline) Thread.sleep(10)
                assertTrue(reserved())
                assertFalse(SyncManager.runManual(task.id, null) {})
                try {
                    SyncManager.deleteTask(task.id)
                    throw AssertionError("Queued recovery must protect task metadata")
                } catch (_: IllegalStateException) {
                }
                val intent = awaitStartedRecoveryIntent()
                val controller = org.robolectric.Robolectric.buildService(SyncForegroundService::class.java).create()
                try {
                    controller.get().onStartCommand(intent, 0, 1)
                    gate.release.countDown()
                    assertTrue(pending.get(10, TimeUnit.SECONDS).isEmpty())
                    assertFalse(reserved())
                    shadowOf(Looper.getMainLooper()).idle()
                } finally {
                    controller.destroy()
                }
            } finally {
                gate.release.countDown()
                caller.shutdownNow()
            }
        }
    }

    @Test fun normalSyncPersistsJournalBeforePutAndRetiresItOnlyAfterCheckpoint() {
        SyncDavTestServer().use { dav ->
            dav.left.resolve("file.txt").writeText("NEW")
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), logEnabled = false),
                status = SyncStatus.IDLE, detail = ""))
            val journalObserved = AtomicBoolean(false)
            dav.onRequest = { request ->
                if (request.method == "PUT") journalObserved.set(repository().hasRecoveryJournals(task.id))
            }
            assertTrue(SyncManager.runManual(task.id, null) {})
            awaitRunFuture(runFuture(task.id))

            assertTrue(journalObserved.get())
            assertEquals(SyncStatus.COMPLETE, record().status)
            assertEquals(recoveryEntry("NEW"), repository().get(task.id)!!.baseline["file.txt"])
            assertFalse(repository().hasRecoveryJournals(task.id))
        }
    }

    @Test fun cancelledQueuedReadCannotReleaseTheNextRecoveryReservation() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString()), status = SyncStatus.PAUSED,
                detail = "recovery_required"))
            val executorGate = blockSyncExecutor()
            val requestGate = RequestGate()
            val firstRequest = AtomicBoolean(true)
            dav.onRequest = {
                if (firstRequest.compareAndSet(true, false)) requestGate.blockOnce()
            }
            fun reserved() = synchronized(managerField("lock").get(SyncManager)) {
                task.id in (managerField("recoveryTasks").get(SyncManager) as Set<*>)
            }
            try {
                runBlocking {
                    val first = launch(Dispatchers.Default) { SyncManager.getRecoveryItems(task.id) }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!reserved() && System.nanoTime() < deadline) delay(10)
                    assertTrue(reserved())
                    val firstIntent = awaitStartedRecoveryIntent()
                    first.cancelAndJoin()
                    assertFalse("Cancelled queued read should release its own reservation", reserved())

                    val second = async(Dispatchers.Default) { SyncManager.getRecoveryItems(task.id) }
                    val secondDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!reserved() && System.nanoTime() < secondDeadline) delay(10)
                    assertTrue(reserved())
                    val secondIntent = awaitStartedRecoveryIntent()
                    val controller = org.robolectric.Robolectric.buildService(SyncForegroundService::class.java).create()
                    controller.get().onStartCommand(firstIntent, 0, 1)
                    controller.get().onStartCommand(secondIntent, 0, 2)
                    executorGate.release.countDown()
                    try {
                        assertTrue(requestGate.started.await(5, TimeUnit.SECONDS))
                        assertTrue("Retired first read must leave the second read reserved", reserved())
                        assertFalse(SyncManager.runManual(task.id, null) {})
                        requestGate.release.countDown()
                        assertTrue(second.await().isEmpty())
                        assertFalse(reserved())
                        shadowOf(Looper.getMainLooper()).idle()
                    } finally {
                        controller.destroy()
                    }
                }
            } finally {
                executorGate.release.countDown()
                requestGate.release.countDown()
            }
        }
    }

    @Test fun recoveryInventoryReadRequestsForegroundService() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString()), status = SyncStatus.PAUSED,
                detail = "recovery_required"))
            val serviceShadow = shadowOf(application)
            while (serviceShadow.nextStartedService != null) Unit
            val result = CompletableFuture<List<SyncRecoveryItem>>()
            Thread {
                try {
                    result.complete(runBlocking { SyncManager.getRecoveryItems(task.id) })
                } catch (throwable: Throwable) {
                    result.completeExceptionally(throwable)
                }
            }.apply { isDaemon = true; start() }

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            var startIntent = serviceShadow.nextStartedService
            while (startIntent == null && System.nanoTime() < deadline) {
                Thread.sleep(5)
                startIntent = serviceShadow.nextStartedService
            }
            assertNotNull("Recovery inspection must request the foreground service", startIntent)
            assertEquals(SyncForegroundService.ACTION_RECOVERY, startIntent?.action)
            assertTrue(startIntent?.extras?.keySet() == setOf(SyncForegroundService.EXTRA_RECOVERY_TOKEN))
            assertTrue("Recovery must not begin network I/O before service acceptance", dav.requests.isEmpty())

            val controller = org.robolectric.Robolectric.buildService(SyncForegroundService::class.java).create()
            try {
                val service = controller.get()
                val lockField = service.javaClass.getDeclaredField("wakeWifiLock").apply { isAccessible = true }
                assertTrue("The foreground service must acquire its Wi-Fi lock before accepting recovery",
                    (lockField.get(service) as WakeWifiLock).isAcquired)
                assertNotNull(shadowOf(service).lastForegroundNotification)
                assertTrue("Creating the service alone must not start recovery I/O", dav.requests.isEmpty())

                service.onStartCommand(startIntent, 0, 1)
                val notification = shadowOf(service).lastForegroundNotification
                assertEquals(application.getString(R.string.sync_notification_recovering),
                    notification?.extras?.getCharSequence(android.app.Notification.EXTRA_TEXT))
                assertTrue(notification?.actions.orEmpty().isEmpty())
                assertTrue(result.get(10, TimeUnit.SECONDS).isEmpty())
                assertTrue("The accepted recovery request should inspect both DAV roots", dav.requests.isNotEmpty())
                shadowOf(Looper.getMainLooper()).idle()
            } finally {
                controller.destroy()
            }
        }
    }

    @Test fun retiringRecoveryTicketImmediatelyRestoresRemainingManualNotification() {
        val controller = org.robolectric.Robolectric.buildService(SyncForegroundService::class.java).create()
        try {
            val service = controller.get()
            shadowOf(Looper.getMainLooper()).idle()
            val requests = service.javaClass.getDeclaredField("requests")
                .apply { isAccessible = true }.get(service) as SyncForegroundRequests
            val manualTicket = requests.add(task.id)
            val recoveryTicket = requests.addRecovery("opaque-test-token", task.id)
            service.javaClass.getDeclaredMethod("showRecoveryForeground", String::class.java)
                .apply { isAccessible = true }.invoke(service, task.id)
            assertEquals(application.getString(R.string.sync_notification_recovering),
                shadowOf(service).lastForegroundNotification?.extras
                    ?.getCharSequence(android.app.Notification.EXTRA_TEXT))

            service.javaClass.getDeclaredMethod("finishRequest", Long::class.javaPrimitiveType,
                Int::class.javaObjectType).apply { isAccessible = true }
                .invoke(service, recoveryTicket, null)

            assertEquals("A remaining manual ticket must regain its foreground notification at once",
                application.getString(R.string.sync_notification_scanning),
                shadowOf(service).lastForegroundNotification?.extras
                    ?.getCharSequence(android.app.Notification.EXTRA_TEXT))
            assertEquals(setOf(task.id), requests.taskIds())
            assertTrue(requests.remove(manualTicket))
        } finally {
            controller.destroy()
        }
    }

    @Test fun waitingRecoveryDoesNotRestartWhileStoppedAndLoadsOnceWhenStartedAgain() {
        val serviceShadow = shadowOf(application)
        while (serviceShadow.nextStartedService != null) Unit
        val ownerResult = CompletableFuture<List<SyncRecoveryItem>>()
        Thread {
            try {
                ownerResult.complete(runBlocking { SyncManager.getRecoveryItems(task.id) })
            } catch (throwable: Throwable) {
                ownerResult.completeExceptionally(throwable)
            }
        }.apply { isDaemon = true; start() }
        val ownerIntent = awaitStartedRecoveryIntent()
        val ownerToken = requireNotNull(ownerIntent.getStringExtra(SyncForegroundService.EXTRA_RECOVERY_TOKEN))
        val controller = org.robolectric.Robolectric.buildActivity(
            SyncRecoveryActivity::class.java,
            SyncRecoveryActivity.createIntent(application, task.id)
        ).setup().visible()
        var retryToken: String? = null
        try {
            val activity = controller.get()
            awaitCondition {
                activity.findViewById<android.widget.TextView>(R.id.statusText)?.text ==
                    application.getString(R.string.sync_recovery_waiting)
            }

            controller.pause().stop()
            assertTrue(SyncManager.failRecoveryRequest(ownerToken, IOException("release test owner")))
            try {
                ownerResult.get(5, TimeUnit.SECONDS)
                throw AssertionError("The test owner should have been failed before service acceptance")
            } catch (_: ExecutionException) {
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertNull("A stopped recovery screen must not start another foreground request",
                serviceShadow.nextStartedService)

            controller.start().resume().visible()
            val retryIntent = awaitStartedRecoveryIntent()
            retryToken = requireNotNull(retryIntent.getStringExtra(SyncForegroundService.EXTRA_RECOVERY_TOKEN))
            assertEquals(SyncForegroundService.ACTION_RECOVERY, retryIntent.action)
            assertNotEquals(ownerToken, retryToken)
            assertNull("Waiting collectors should trigger only one foreground reload",
                serviceShadow.nextStartedService)
        } finally {
            retryToken?.let { SyncManager.failRecoveryRequest(it, IOException("release retry")) }
            if (!ownerResult.isDone) SyncManager.failRecoveryRequest(ownerToken, IOException("release owner"))
            controller.pause().stop().destroy()
        }
    }

    @Test fun cancellingStartedReadInterruptsItsWorkerAndKeepsRecoveryRequired() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString()), status = SyncStatus.PAUSED,
                detail = "recovery_required"))
            val callbackStarted = CountDownLatch(1)
            val callbackRelease = CountDownLatch(1)
            var controller: org.robolectric.android.controller.ServiceController<SyncForegroundService>? = null
            try {
                runBlocking {
                    val read = launch(Dispatchers.Default) {
                        SyncManager.getRecoveryItems(task.id, onItems = {
                            callbackStarted.countDown()
                            callbackRelease.await(5, TimeUnit.SECONDS)
                        })
                    }
                    val intent = awaitStartedRecoveryIntent()
                    controller = org.robolectric.Robolectric.buildService(SyncForegroundService::class.java).create()
                    controller!!.get().onStartCommand(intent, 0, 1)
                    assertTrue(callbackStarted.await(5, TimeUnit.SECONDS))
                    read.cancelAndJoin()
                    assertTrue("Cancelled read worker must release its reservation", awaitNoActiveRuns())
                    assertEquals("recovery_required", record().detail)
                }
                assertTrue(dav.requests.isEmpty())
            } finally {
                callbackRelease.countDown()
                shadowOf(Looper.getMainLooper()).idle()
                controller?.destroy()
            }
        }
    }

    private fun recoveryEntry(text: String) = SyncEntry(false, text.toByteArray().size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) })

    private fun awaitStartedRecoveryIntent(): android.content.Intent {
        val shadow = shadowOf(application)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var intent = shadow.nextStartedService
        while (intent == null && System.nanoTime() < deadline) {
            Thread.sleep(5)
            intent = shadow.nextStartedService
        }
        return intent ?: throw AssertionError("Recovery did not request its foreground service")
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        assertTrue("Expected recovery UI state was not reached", condition())
    }

    private fun <T> runRecoveryBlocking(block: suspend () -> T): T {
        val result = CompletableFuture<T>()
        Thread {
            try {
                result.complete(runBlocking { block() })
            } catch (throwable: Throwable) {
                result.completeExceptionally(throwable)
            }
        }.apply { isDaemon = true; start() }
        var controller: org.robolectric.android.controller.ServiceController<SyncForegroundService>? = null
        var startId = 0
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        try {
            while (!result.isDone && System.nanoTime() < deadline) {
                val intent = shadowOf(application).nextStartedService
                if (intent != null) {
                    if (controller == null) {
                        controller = org.robolectric.Robolectric.buildService(SyncForegroundService::class.java).create()
                        lastRecoveryService = controller!!.get()
                    }
                    controller!!.get().onStartCommand(intent, 0, ++startId)
                } else {
                    Thread.sleep(5)
                }
            }
            if (!result.isDone) throw AssertionError("Recovery foreground request did not finish")
            shadowOf(Looper.getMainLooper()).idle()
            return try {
                result.get(1, TimeUnit.SECONDS)
            } catch (exception: ExecutionException) {
                throw exception.cause ?: exception
            }
        } finally {
            shadowOf(Looper.getMainLooper()).idle()
            controller?.destroy()
            lastRecoveryService = null
        }
    }

    @Test fun pauseRejectsStaleClicksAndResumeWaitsForRunRetirement() {
        SyncDavTestServer().use { dav ->
            val remoteTask = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString())
            updateRecord(record().copy(task = remoteTask, estimatedRemainingMillis = 120_000))
            val fakeRun = newRun(task.id)
            activeRuns()[task.id] = fakeRun

            assertFalse(SyncManager.pauseFromNotification("missing"))
            assertTrue(SyncManager.pauseFromNotification(task.id))
            assertFalse(SyncManager.pauseFromNotification(task.id))
            assertEquals(SyncStatus.PAUSED, record().status)
            assertEquals("pausing", record().detail)
            assertNull(record().estimatedRemainingMillis)

            updateRecord(record().copy(detail = "interrupted"))
            val finished = CountDownLatch(1)
            assertFalse(SyncManager.resumeFromNotification(task.id) { finished.countDown() })
            assertEquals(SyncStatus.PAUSED, record().status)

            activeRuns().remove(task.id)
            val executorGate = blockSyncExecutor()
            val future = try {
                assertTrue(SyncManager.resumeFromNotification(task.id) { finished.countDown() })
                runFuture(task.id).also { executorGate.release.countDown() }
            } finally {
                executorGate.release.countDown()
            }
            awaitRunFuture(future)
            assertTrue("Resumed sync did not finish", awaitMainCallback(finished))
            assertEquals(SyncStatus.COMPLETE, record().status)
            assertFalse(SyncManager.resumeFromNotification(task.id) {})
            assertEquals(SyncStatus.COMPLETE, record().status)
        }
    }

    @Test fun resumeRejectsDisabledAndProtectedOrNonPausedStatuses() {
        for (status in listOf(SyncStatus.SCANNING, SyncStatus.SYNCING, SyncStatus.COMPLETE,
                SyncStatus.ERROR, SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW)) {
            updateRecord(record().copy(status = status, detail = ""))
            assertFalse("Resume accepted $status", SyncManager.resumeFromNotification(task.id) {})
            assertEquals(status, record().status)
        }
        for (detail in listOf("recovery_required", "plan_changed", "callback_failed")) {
            updateRecord(record().copy(status = SyncStatus.PAUSED, detail = detail))
            assertFalse("Resume accepted $detail", SyncManager.resumeFromNotification(task.id) {})
            assertEquals(detail, record().detail)
        }
        updateRecord(record().copy(status = SyncStatus.PAUSED, detail = "interrupted",
            task = task.copy(enabled = false)))
        assertFalse(SyncManager.resumeFromNotification(task.id) {})
        assertEquals(SyncStatus.PAUSED, record().status)
    }

    @Test fun taskToggleReconcilesSharedScheduleAndCancelsOnlyItsScheduledRun() {
        val firstTask = task.copy(enabled = true, backgroundEnabledOverride = true)
        updateRecord(record().copy(task = firstTask, status = SyncStatus.IDLE))
        val secondRoot = File(root, "second").apply { mkdirs() }
        val secondLeft = File(secondRoot, "left").apply { mkdirs() }
        val secondRight = File(secondRoot, "right").apply { mkdirs() }
        val secondTask = SyncTask(
            "notification-controls-second", "Second task", secondLeft.toURI().toString(),
            secondRight.toURI().toString(), SyncMode.ONE_WAY, backgroundEnabledOverride = true
        )
        repository().insert(SyncRecord(secondTask, status = SyncStatus.IDLE))
        SyncManager.refresh()

        assertTrue(SyncManager.reschedule(application))
        assertEquals(1, scheduledJobCount())
        assertEquals(setOf(firstTask.id, secondTask.id), dueTaskIds().toSet())

        val scheduledRun = newRun(firstTask.id, manual = false)
        activeRuns()[firstTask.id] = scheduledRun
        updateRecord(record().copy(status = SyncStatus.SCANNING, estimatedRemainingMillis = 120_000))
        SyncManager.setTaskEnabled(firstTask.id, false)
        assertTrue(isCancelled(scheduledRun))
        assertNull(record().estimatedRemainingMillis)
        activeRuns().remove(firstTask.id)
        assertEquals(1, scheduledJobCount())
        assertEquals(listOf(secondTask.id), dueTaskIds())

        SyncManager.setTaskEnabled(secondTask.id, false)
        assertEquals(0, scheduledJobCount())
        assertTrue(dueTaskIds().isEmpty())

        SyncManager.setTaskEnabled(firstTask.id, true)
        assertEquals(1, scheduledJobCount())
        assertEquals(listOf(firstTask.id), dueTaskIds())
    }

    @Test fun disablingAnInactiveTaskPreservesItsLastSyncResult() {
        for ((status, detail) in listOf(SyncStatus.COMPLETE to "",
                SyncStatus.ERROR to "io_error", SyncStatus.PAUSED to "user_pause")) {
            val before = record().copy(task = task.copy(enabled = true), status = status,
                detail = detail, completed = 4, total = 5, bytes = 120,
                totalBytes = 150, lastRunMillis = 1_792_118_400_000L)
            updateRecord(before)
            SyncManager.setTaskEnabled(task.id, false)
            assertEquals("Turning scheduling off must preserve $status",
                before.copy(task = before.task.copy(enabled = false)), record())
            val reopened = SyncRepository(application)
            try { assertEquals(record(), reopened.get(task.id)) } finally { reopened.close() }
            assertTrue(SyncManager.runScheduled {}.isEmpty())
            SyncManager.setTaskEnabled(task.id, true)
            assertEquals(if (status == SyncStatus.PAUSED) SyncStatus.IDLE else status, record().status)
        }
    }

    @Test fun rememberedChoicesSurviveInterruptedApprovalReopenAndUnrelatedChanges() {
        SyncDavTestServer().use { dav ->
            task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), mode = SyncMode.TWO_WAY,
                blockMobileTwoWayOverride = false)
            updateRecord(record().copy(task = task))
            val left = mapOf("song.mp3" to recoveryEntry("left"), "other.txt" to recoveryEntry("old"))
            val right = left + ("song.mp3" to recoveryEntry("rght"))
            val original = publishChoiceComparison(left, right)
            approveRememberedChoices(original, mapOf("song.mp3" to SyncSide.LEFT))

            // The actual roots are empty: execution consumes the exact approval, detects a changed
            // plan, and stops without writes. Draft choices must survive that failed attempt.
            val finished = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, record().pendingPlanFingerprint) { finished.countDown() })
            assertTrue(awaitMainCallback(finished))
            assertTrue(awaitNoActiveRuns())
            assertEquals(SyncStatus.PAUSED, record().status)
            assertNull(record().pendingResolution)
            val fresh = publishChoiceComparison(left + ("other.txt" to recoveryEntry("new")),
                right + ("other.txt" to recoveryEntry("new")))
            assertNotEquals(original.originalPlanFingerprint, fresh.originalPlanFingerprint)

            val reopened = SyncRepository(application)
            try {
                reopened.update(reopened.get(task.id)!!)
            } finally {
                val databaseField = SyncRepository::class.java.getDeclaredField("database")
                    .apply { isAccessible = true }
                (databaseField.get(reopened) as SQLiteDatabase).close()
            }
            SyncManager.refresh()
            assertEquals(mapOf("song.mp3" to SyncSide.LEFT), restoredChoiceSelection())
            assertNull("Restoring a draft must not grant execution approval", record().pendingResolution)
            assertTrue(activeRuns().isEmpty())

            val complete = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, null) { complete.countDown() })
            assertTrue(awaitMainCallback(complete))
            assertTrue(awaitNoActiveRuns())
            assertEquals(SyncStatus.COMPLETE, record().status)
            publishChoiceComparison(left, right)
            assertTrue("Completion must retire old choices", restoredChoiceSelection().isEmpty())
        }
    }

    @Test fun rememberedFolderChoiceRejectsChangedContentChildrenHistoryAndIdentity() {
        task = task.copy(mode = SyncMode.TWO_WAY)
        updateRecord(record().copy(task = task))
        val left = mapOf("album" to SyncEntry(true), "album/song.mp3" to recoveryEntry("left"))
        val right = mapOf("album" to recoveryEntry("rght"))
        val changedCases = listOf(
            Triple(left + ("album/song.mp3" to recoveryEntry("edit")), right, emptyMap()),
            Triple(left, right + ("album" to recoveryEntry("edit")), emptyMap()),
            Triple(left + ("album/new.mp3" to recoveryEntry("new")), right, emptyMap()),
            Triple(left - "album/song.mp3", right, emptyMap()),
            Triple(left, right, mapOf("album" to SyncEntry.UNKNOWN_HISTORY))
        )
        for ((changedLeft, changedRight, changedHistory) in changedCases) {
            val original = publishChoiceComparison(left, right)
            approveRememberedChoices(original, mapOf("album" to SyncSide.LEFT))
            publishChoiceComparison(changedLeft, changedRight, changedHistory)
            assertTrue("Changed reviewed subtrees must require a new choice", restoredChoiceSelection().isEmpty())
        }
        val original = publishChoiceComparison(left, right)
        approveRememberedChoices(original, mapOf("album" to SyncSide.LEFT))
        publishChoiceComparison(left, right, identitySuffix = "-different-root")
        assertTrue("Root identity must bind the choice", restoredChoiceSelection().isEmpty())
    }

    @Test fun rememberedChoicesDoNotApplyToNewParentConflictsOrMirrorApprovals() {
        task = task.copy(mode = SyncMode.TWO_WAY)
        updateRecord(record().copy(task = task))
        val left = mapOf("album" to SyncEntry(true), "album/song.mp3" to recoveryEntry("left"))
        val right = mapOf("album" to SyncEntry(true), "album/song.mp3" to recoveryEntry("rght"))
        val original = publishChoiceComparison(left, right)
        approveRememberedChoices(original, mapOf("album/song.mp3" to SyncSide.LEFT))
        publishChoiceComparison(left, mapOf("album" to recoveryEntry("file")))
        assertTrue(restoredChoiceSelection().isEmpty())

        val mirrorComparison = publishChoiceComparison(left, right)
        val mirror = SyncResolution(mirrorComparison.originalPlanFingerprint, mirrorSide = SyncSide.LEFT)
        val preview = SyncManager.prepareResolution(task.id, mirror)!!
        assertTrue(SyncManager.approveResolution(task.id, mirror, preview.fingerprint))
        publishChoiceComparison(left, right)
        assertTrue("Mirror approvals must never become remembered per-file choices",
            restoredChoiceSelection().isEmpty())
    }

    private fun publishChoiceComparison(left: Map<String, SyncEntry>, right: Map<String, SyncEntry>,
        baseline: Map<String, SyncEntry> = emptyMap(), identitySuffix: String = ""): SyncComparison {
        val identity = "${task.leftUri}\u0000${task.rightUri}$identitySuffix"
        val plan = SyncPlanner.plan(task.mode, left, right, baseline, identity)
        val comparison = SyncComparison(left, right, baseline, plan.fingerprint, identity, plan.conflicts)
        repository().saveComparison(task.id, comparison)
        updateRecord(repository().get(task.id)!!.copy(status = SyncStatus.CONFLICT, detail = "conflict",
            pendingResolution = null, pendingPlanFingerprint = plan.fingerprint, conflicts = plan.conflicts))
        return comparison
    }

    private fun approveRememberedChoices(comparison: SyncComparison, choices: Map<String, SyncSide>) {
        val resolution = SyncResolution(comparison.originalPlanFingerprint, choices)
        val preview = SyncManager.prepareResolution(task.id, resolution)!!
        assertTrue(SyncManager.approveResolution(task.id, resolution, preview.fingerprint))
    }

    private fun restoredChoiceSelection(): Map<String, SyncSide> {
        val viewModel = SyncConflictViewModel()
        viewModel.load(task.id)
        awaitCondition { !viewModel.loading && viewModel.presentation != null }
        assertFalse(viewModel.failed)
        return viewModel.selection!!.choices.toMap()
    }

    @Test fun filenameCollisionReasonSurvivesManagerExecutionAndPersistence() {
        SyncDavTestServer().use { local ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { remote ->
                val decomposed = "ほ\u3099くら.mp3"
                val composed = java.text.Normalizer.normalize(decomposed, java.text.Normalizer.Form.NFC)
                local.left.resolve(decomposed).writeText("version one")
                local.left.resolve(composed).writeText("version two")
                val remoteTask = task.copy(leftUri = local.leftPath.toUri().toString(),
                    rightUri = remote.rightPath.toUri().toString(), mode = SyncMode.TWO_WAY,
                    blockMobileTwoWayOverride = false)
                updateRecord(record().copy(task = remoteTask, status = SyncStatus.IDLE))
                val finished = CountDownLatch(1)

                assertTrue(SyncManager.runManual(task.id, null) { finished.countDown() })
                assertTrue("The failing run must finish", awaitMainCallback(finished))
                assertTrue(awaitNoActiveRuns())
                assertEquals(SyncStatus.ERROR, record().status)
                assertEquals("ambiguous_unicode_name", record().detail)
                assertEquals("ambiguous_unicode_name", repository().get(task.id)!!.detail)
                assertEquals(setOf(decomposed, composed), local.left.listFiles()!!.map { it.name }.toSet())
                assertFalse(remote.requests.any { it.method in setOf("PUT", "DELETE", "MOVE", "MKCOL") })
            }
        }
    }

    @Test fun taskIntervalChangePreservesActiveScheduledRunAndRelatedState() {
        val now = System.currentTimeMillis()
        val baseline = mapOf("tracked.txt" to recoveryEntry("tracked baseline"))
        val initial = record().copy(
            task = task.copy(intervalMinutes = 15, backgroundEnabledOverride = true),
            status = SyncStatus.SYNCING,
            completed = 3,
            total = 8,
            bytes = 300,
            totalBytes = 800,
            lastRunMillis = now - 45 * 60_000L,
            pendingDeletes = listOf("deleted.txt"),
            pendingPlanFingerprint = "interval-approval",
            initialized = true,
            conflicts = listOf("conflict.txt"),
            pendingResolution = SyncResolution(
                "interval-comparison", choices = mapOf("conflict.txt" to SyncSide.LEFT)
            ),
            estimatedRemainingMillis = 120_000
        )
        updateRecord(initial)
        repository().checkpoint(task.id, emptyMap(), baseline)

        val secondTask = task.copy(
            id = "${task.id}-other",
            name = "Other scheduled task",
            leftUri = File(root, "other-left").toURI().toString(),
            rightUri = File(root, "other-right").toURI().toString(),
            intervalMinutes = 15,
            backgroundEnabledOverride = true
        )
        repository().insert(SyncRecord(secondTask, status = SyncStatus.IDLE))
        SyncManager.refresh()
        assertTrue(SyncManager.reschedule(application))
        val before = repository().get(task.id)!!
        val otherBefore = repository().get(secondTask.id)!!
        val scheduledRun = newRun(task.id, manual = false)
        activeRuns()[task.id] = scheduledRun
        try {
            assertEquals(listOf(secondTask.id), dueTaskIds())
            val scheduledJobsBefore = scheduledJobCount()

            assertTrue(setTaskIntervalMinutesReflectively(task.id, 60))

            assertEquals(before.copy(task = before.task.copy(intervalMinutes = 60)),
                repository().get(task.id))
            assertEquals(otherBefore, repository().get(secondTask.id))
            assertTrue("Changing an interval must not replace the scheduled Run",
                activeRuns()[task.id] === scheduledRun)
            assertFalse("Changing an interval must not cancel the scheduled Run", isCancelled(scheduledRun))
            assertEquals(scheduledJobsBefore, scheduledJobCount())
            assertEquals(listOf(secondTask.id), dueTaskIds())

            val futureDueRecord = repository().get(task.id)!!.copy(status = SyncStatus.COMPLETE)
            val fifteenMinuteRecord = futureDueRecord.copy(
                task = futureDueRecord.task.copy(intervalMinutes = 15)
            )
            assertTrue(SyncSchedulePolicy.dueTasks(listOf(fifteenMinuteRecord), now,
                backgroundEnabled = false).any { it.task.id == task.id })
            assertFalse(SyncSchedulePolicy.dueTasks(listOf(futureDueRecord), now,
                backgroundEnabled = false).any { it.task.id == task.id })
        } finally {
            activeRuns().remove(task.id)
        }
    }

    @Test fun taskIntervalChangePersistsAcrossRepositoryReopenAndChangesDueTime() {
        val now = System.currentTimeMillis()
        updateRecord(record().copy(
            task = task.copy(intervalMinutes = 15, backgroundEnabledOverride = true),
            status = SyncStatus.COMPLETE,
            lastRunMillis = now - 45 * 60_000L
        ))

        assertTrue(setTaskIntervalMinutesReflectively(task.id, 60))

        val reopened = SyncRepository(application)
        try {
            val persisted = reopened.get(task.id)!!
            assertEquals(60, persisted.task.intervalMinutes)
            assertTrue(SyncSchedulePolicy.dueTasks(listOf(persisted), now,
                backgroundEnabled = false).none { it.task.id == task.id })
            val oldInterval = persisted.copy(task = persisted.task.copy(intervalMinutes = 15))
            assertTrue(SyncSchedulePolicy.dueTasks(listOf(oldInterval), now,
                backgroundEnabled = false).any { it.task.id == task.id })
        } finally {
            val databaseField = SyncRepository::class.java.getDeclaredField("database")
                .apply { isAccessible = true }
            (databaseField.get(reopened) as SQLiteDatabase).close()
        }
    }

    @Test fun taskIntervalRejectsOutOfRangeValuesAndReturnsFalseForMissingTask() {
        val before = repository().get(task.id)!!
        val invalidFailures = listOf(-1, 1, 14).map { interval ->
            runCatching { setTaskIntervalMinutesReflectively(task.id, interval) }.exceptionOrNull()
        }

        assertTrue("Non-zero intervals below 15 minutes must be rejected: $invalidFailures",
            invalidFailures.all { it is IllegalArgumentException })
        assertEquals(before, repository().get(task.id))
        assertFalse(setTaskIntervalMinutesReflectively("missing-sync-task", 60))
        assertEquals(before, repository().get(task.id))
        assertTrue(setTaskIntervalMinutesReflectively(task.id, 15))
        assertEquals(15, repository().get(task.id)!!.task.intervalMinutes)
        assertTrue(setTaskIntervalMinutesReflectively(task.id, 1440))
        assertEquals(1440, repository().get(task.id)!!.task.intervalMinutes)
    }

    @Test fun manualOnlyIntervalPersistsAndStillAllowsManualSync() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), backgroundEnabledOverride = true),
                status = SyncStatus.IDLE))
            assertTrue(SyncManager.reschedule(application))
            assertEquals(1, scheduledJobCount())
            assertTrue(SyncManager.setTaskIntervalMinutes(task.id, 0))
            assertEquals(0, scheduledJobCount())
            assertTrue(dueTaskIds().isEmpty())
            assertTrue(SyncManager.runScheduled {}.isEmpty())
            // Also reject a scheduler decision captured before the interval changed to None.
            val enqueue = SyncManager::class.java.declaredMethods.single { it.name == "enqueue" }
                .apply { isAccessible = true }
            val onFinished: () -> Unit = {}
            assertFalse(enqueue.invoke(SyncManager, task.id, false, null, onFinished, false) as Boolean)
            val reopened = SyncRepository(application)
            try {
                assertEquals(0, reopened.get(task.id)!!.task.intervalMinutes)
            } finally {
                val field = SyncRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
                (field.get(reopened) as SQLiteDatabase).close()
            }
            val done = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, null) { done.countDown() })
            assertTrue(awaitMainCallback(done))
            assertTrue(awaitNoActiveRuns())
            assertEquals(SyncStatus.COMPLETE, record().status)
            assertEquals(0, record().task.intervalMinutes)
            assertEquals(0, scheduledJobCount())
            assertTrue(SyncManager.setTaskIntervalMinutes(task.id, 30))
            assertEquals(1, scheduledJobCount())
        }
    }

    @Test fun extendedIntervalsPersistWithoutReplacingProgressOrOtherTaskState() {
        val initial = record().copy(status = SyncStatus.SCANNING, completed = 3, total = 8,
            bytes = 120, totalBytes = 200, lastRunMillis = 12345,
            pendingPlanFingerprint = "unchanged-approval")
        updateRecord(initial)
        for (minutes in listOf(4320, 1441, 10080, Int.MAX_VALUE, 0, 15)) {
            assertTrue(SyncManager.setTaskIntervalMinutes(task.id, minutes))
            assertEquals(initial.copy(task = initial.task.copy(intervalMinutes = minutes)), record())
            val reopened = SyncRepository(application)
            try {
                assertEquals(minutes, reopened.get(task.id)!!.task.intervalMinutes)
            } finally {
                val field = SyncRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
                (field.get(reopened) as SQLiteDatabase).close()
            }
        }
    }

    @Test fun scheduleAnchorSettingsPreserveAcceptedRunsAndLiveState() {
        val now = System.currentTimeMillis()
        val initial = record().copy(task = task.copy(backgroundEnabledOverride = true),
            status = SyncStatus.SCANNING, completed = 3, total = 8,
            lastRunMillis = now, pendingPlanFingerprint = "keep-this-approval")
        updateRecord(initial)
        val accepted = newRun(task.id, manual = false)
        activeRuns()[task.id] = accepted
        try {
            assertTrue(SyncManager.setScheduleAnchorMillis(now + 86_400_000))
            assertEquals(initial, record())
            assertEquals(now + 86_400_000, SyncManager.settings.value.scheduleAnchorMillis)
            assertTrue(SyncManager.setTaskScheduleAnchor(task.id, true, now + 172_800_000))
            assertEquals(initial.copy(task = initial.task.copy(scheduleAnchorOverride = true,
                scheduleAnchorMillis = now + 172_800_000)), record())
            assertSame(accepted, activeRuns()[task.id])
            assertFalse(isCancelled(accepted))
            assertTrue(SyncManager.setTaskScheduleAnchor(task.id, true, null))
            assertTrue(record().task.scheduleAnchorOverride)
            assertNull(record().task.scheduleAnchorMillis)
            assertTrue(SyncManager.setTaskScheduleAnchor(task.id, false, null))
            assertEquals(initial, record())
            val reopened = SyncRepository(application)
            try {
                assertEquals(now + 86_400_000, reopened.scheduleAnchorMillis)
                assertEquals(initial, reopened.get(task.id))
            } finally { reopened.close() }
            assertTrue(SyncManager.setScheduleAnchorMillis(null))
            assertNull(SyncManager.settings.value.scheduleAnchorMillis)
        } finally { activeRuns().remove(task.id) }
    }

    @Test fun scheduleAnchorRollsBackWhenTheSchedulerRejectsIt() {
        updateRecord(record().copy(task = task.copy(backgroundEnabledOverride = true),
            status = SyncStatus.COMPLETE))
        assertTrue(SyncManager.reschedule(application))
        val scheduler = application.getSystemService(JobScheduler::class.java)
        val jobId = scheduler.allPendingJobs.single { it.service.className == SyncJobService::class.java.name }.id
        scheduler.cancel(jobId)
        shadowOf(scheduler).failOnJob(jobId)
        val before = record()
        val anchor = System.currentTimeMillis() + 86_400_000
        assertFalse(SyncManager.setTaskScheduleAnchor(task.id, true, anchor))
        assertEquals(before, record())
        assertFalse(SyncManager.setScheduleAnchorMillis(anchor))
        assertNull(SyncManager.settings.value.scheduleAnchorMillis)
        assertNull(repository().scheduleAnchorMillis)
        assertFalse(SyncManager.setTaskScheduleAnchor("missing", true, anchor))
        assertTrue(runCatching { SyncManager.setScheduleAnchorMillis(-1L) }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { SyncManager.setTaskScheduleAnchor(task.id, true, Long.MAX_VALUE) }
            .exceptionOrNull() is IllegalArgumentException)
        assertEquals(before, record())
    }

    @Test fun scheduleAnchorFutureRejectsStaleScheduledEnqueueButAllowsManualSync() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), backgroundEnabledOverride = true),
                status = SyncStatus.IDLE))
            val future = System.currentTimeMillis() + 86_400_000
            assertTrue(SyncManager.setScheduleAnchorMillis(future))
            assertTrue(SyncManager.runScheduled {}.isEmpty())
            val enqueue = SyncManager::class.java.declaredMethods.single { it.name == "enqueue" }
                .apply { isAccessible = true }
            val onFinished: () -> Unit = {}
            assertFalse(enqueue.invoke(SyncManager, task.id, false, null, onFinished, false) as Boolean)
            assertEquals(0L, record().lastRunMillis)
            val done = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, null) { done.countDown() })
            assertTrue(awaitMainCallback(done))
            assertTrue(awaitNoActiveRuns())
            assertEquals(SyncStatus.COMPLETE, record().status)
            assertEquals(future, SyncManager.settings.value.scheduleAnchorMillis)
            assertTrue(SyncManager.runScheduled {}.isEmpty())
        }
    }

    @Test fun manualOnlyIntervalLetsTheCurrentScheduledSyncFinishThenRemovesTheJob() {
        SyncDavTestServer().use { dav ->
            updateRecord(record().copy(task = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), backgroundEnabledOverride = true),
                status = SyncStatus.IDLE))
            assertTrue(SyncManager.reschedule(application))
            val gate = RequestGate()
            dav.onRequest = { gate.blockOnce() }
            val done = CountDownLatch(1)
            assertEquals(listOf(task.id), SyncManager.runScheduled { done.countDown() })
            try {
                assertTrue(gate.started.await(5, TimeUnit.SECONDS))
                val current = activeRuns().getValue(task.id)
                assertTrue(SyncManager.setTaskIntervalMinutes(task.id, 0))
                assertFalse(isCancelled(current))
                assertTrue(activeRuns()[task.id] === current)
                assertEquals("Keep the platform job alive while it owns this run", 1, scheduledJobCount())
            } finally {
                gate.release.countDown()
            }
            assertTrue(awaitMainCallback(done))
            assertTrue(awaitNoActiveRuns())
            assertEquals(SyncStatus.COMPLETE, record().status)
            assertEquals(0, record().task.intervalMinutes)
            assertEquals(0, scheduledJobCount())
        }
    }

    @Test fun manualOnlyIntervalIsRestoredIfRestartingTheSchedulerFails() {
        updateRecord(record().copy(task = task.copy(backgroundEnabledOverride = true),
            status = SyncStatus.COMPLETE))
        assertTrue(SyncManager.reschedule(application))
        val scheduler = application.getSystemService(JobScheduler::class.java)
        val jobId = scheduler.allPendingJobs.single { it.service.className == SyncJobService::class.java.name }.id
        assertTrue(SyncManager.setTaskIntervalMinutes(task.id, 0))
        val before = repository().get(task.id)!!
        shadowOf(scheduler).failOnJob(jobId)

        assertFalse(SyncManager.setTaskIntervalMinutes(task.id, 30))
        assertEquals(before, repository().get(task.id))
        assertEquals(0, scheduledJobCount())
    }

    @Test fun disablingAndReenablingPreservesAttentionAndRecoveryState() {
        val pendingDeletes = listOf("deleted.txt")
        val pendingPlanFingerprint = "approved-plan"
        val conflicts = listOf("conflict.txt")
        val protectedRecords = listOf(
            record().copy(status = SyncStatus.CONFLICT, detail = "conflict",
                pendingDeletes = pendingDeletes, pendingPlanFingerprint = pendingPlanFingerprint,
                conflicts = conflicts),
            record().copy(status = SyncStatus.DELETION_REVIEW, detail = "deletion_review",
                pendingDeletes = pendingDeletes, pendingPlanFingerprint = pendingPlanFingerprint,
                conflicts = conflicts),
            record().copy(status = SyncStatus.PAUSED, detail = "recovery_required",
                pendingDeletes = pendingDeletes, pendingPlanFingerprint = pendingPlanFingerprint,
                conflicts = conflicts),
            record().copy(status = SyncStatus.PAUSED, detail = "plan_changed",
                pendingDeletes = pendingDeletes, pendingPlanFingerprint = pendingPlanFingerprint,
                conflicts = conflicts)
        )

        for (protectedRecord in protectedRecords) {
            val initial = protectedRecord.copy(task = task.copy(
                enabled = true, backgroundEnabledOverride = true
            ))
            updateRecord(initial)

            SyncManager.setTaskEnabled(task.id, false)
            assertPreservedProtectedState(initial, enabled = false)

            SyncManager.setTaskEnabled(task.id, true)
            assertPreservedProtectedState(initial, enabled = true)
        }
    }

    @Test fun bandwidthLimitCachesReadsAndTracksPersistedChangesOnRefresh() {
        SyncManager.setBandwidthLimitMbps(37)
        assertEquals(37, SyncManager.bandwidthLimitMbps)
        assertEquals(37, repository().bandwidthLimitMbps)

        repository().bandwidthLimitMbps = 91
        assertEquals("Getter should use the cached value until settings refresh", 37,
            SyncManager.bandwidthLimitMbps)

        SyncManager.refresh()
        assertEquals(91, SyncManager.bandwidthLimitMbps)
    }

    @Test fun comparisonCacheClearsOnlyForAnIdleExistingTask() {
        updateRecord(record().copy(status = SyncStatus.IDLE))
        val state = SyncDigestCacheState("file:///left", mapOf("photo.jpg" to
            SyncCachedDigest(1, "2026-10-11T00:00:00Z", null, "a".repeat(64))))
        repository().saveDigestCache(task.id, SyncSide.LEFT, null, state)
        val baseline = mapOf("kept.txt" to SyncEntry(false, 1, "baseline"))
        repository().checkpoint(task.id, emptyMap(), baseline)

        assertTrue(SyncManager.clearComparisonCache(task.id))
        assertTrue(repository().loadDigestCaches(task.id).isEmpty())
        assertEquals(baseline, repository().get(task.id)!!.baseline)

        repository().saveDigestCache(task.id, SyncSide.LEFT, null, state)
        activeRuns()[task.id] = newRun(task.id)
        try {
            assertFalse(SyncManager.clearComparisonCache(task.id))
            assertEquals(state, repository().loadDigestCaches(task.id).getValue(SyncSide.LEFT))
        } finally {
            activeRuns().remove(task.id)
        }
    }

    @Test fun conflictResolutionPreviewRejectsStaleApprovalAndConsumesTheExactApprovalOnce() {
        SyncDavTestServer().use { dav ->
            dav.left.resolve("shared.txt").writeText("left")
            dav.right.resolve("shared.txt").writeText("right")
            val remoteTask = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), mode = SyncMode.TWO_WAY,
                blockMobileTwoWayOverride = false)
            val captured = SyncRunner.run(dav.leftPath, dav.rightPath, SyncMode.TWO_WAY,
                emptyMap(), null, NoOpSyncCallbacks())
            val comparison = captured.comparison!!
            updateRecord(record().copy(task = remoteTask, status = SyncStatus.CONFLICT,
                conflicts = comparison.conflicts))
            repository().saveComparison(task.id, comparison)
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("shared.txt" to SyncSide.LEFT))

            val preview = SyncManager.prepareResolution(task.id, resolution)!!
            assertFalse(SyncManager.approveResolution(task.id, resolution, "wrong-plan"))
            repository().saveComparison(task.id, comparison.copy(originalPlanFingerprint = "refreshed"))
            assertNull(SyncManager.prepareResolution(task.id, resolution))
            assertFalse(SyncManager.approveResolution(task.id, resolution, preview.fingerprint))
            repository().saveComparison(task.id, comparison)

            val freshPreview = SyncManager.prepareResolution(task.id, resolution)!!
            assertTrue(SyncManager.approveResolution(task.id, resolution, freshPreview.fingerprint))
            assertEquals(resolution, repository().get(task.id)!!.pendingResolution)
            val finished = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, freshPreview.fingerprint) { finished.countDown() })
            awaitRunFuture(runFuture(task.id))

            assertTrue(awaitMainCallback(finished))
            assertEquals(SyncStatus.COMPLETE, record().status)
            assertEquals("left", dav.right.resolve("shared.txt").readText())
            assertNull(repository().get(task.id)!!.pendingResolution)
            assertNull(SyncManager.comparison(task.id))
            assertFalse(SyncManager.approveResolution(task.id, resolution, freshPreview.fingerprint))
        }
    }

    @Test fun approvedResolutionKeepsStrongTagCacheForUnrelatedFiles() {
        SyncDavTestServer(emitEntityTags = true, nextcloudLayout = true).use { dav ->
            dav.left.resolve("shared.mp3").writeText("left")
            dav.right.resolve("shared.mp3").writeText("rght")
            val unchanged = ByteArray(128 * 1024) { (it % 251).toByte() }
            dav.left.resolve("unchanged.mp3").writeBytes(unchanged)
            dav.right.resolve("unchanged.mp3").writeBytes(unchanged)
            val remoteTask = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), mode = SyncMode.TWO_WAY,
                blockMobileTwoWayOverride = false)
            updateRecord(record().copy(task = remoteTask, status = SyncStatus.IDLE))
            val scanned = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, null) { scanned.countDown() })
            assertTrue(awaitMainCallback(scanned))
            assertEquals(SyncStatus.CONFLICT, record().status)
            val comparison = SyncManager.comparison(task.id)!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("shared.mp3" to SyncSide.LEFT))
            val preview = SyncManager.prepareResolution(task.id, resolution)!!
            assertTrue(SyncManager.approveResolution(task.id, resolution, preview.fingerprint))

            dav.requests.clear()
            val applied = CountDownLatch(1)
            assertTrue(SyncManager.runManual(task.id, preview.fingerprint) { applied.countDown() })
            assertTrue(awaitMainCallback(applied))

            assertEquals(SyncStatus.COMPLETE, record().status)
            assertEquals("left", dav.right.resolve("shared.mp3").readText())
            assertFalse("Unchanged strong-ETag files were downloaded again",
                dav.requests.any { it.method == "GET" && it.path.endsWith("/unchanged.mp3") })
            assertTrue(dav.requests.any { it.method == "GET" && it.path.endsWith("/left/shared.mp3") })
            assertTrue(dav.requests.any { it.method == "GET" && it.path.endsWith("/right/shared.mp3") })
        }
    }

    @Test fun acceptedManualRunClearsItsOldWarningBeforeTheWorkerStarts() {
        SyncDavTestServer().use { dav ->
            val remoteTask = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString())
            val notifications = application.getSystemService(NotificationManager::class.java)
            val other = SyncRecord(task.copy(id = "other"), status = SyncStatus.CONFLICT)
            for (status in listOf(SyncStatus.CONFLICT, SyncStatus.DELETION_REVIEW, SyncStatus.ERROR)) {
                notifications.cancelAll()
                val record = record().copy(task = remoteTask, status = status,
                    pendingPlanFingerprint = "reviewed-plan")
                updateRecord(record)
                SyncNotifications.attention(application, record)
                SyncNotifications.attention(application, other)
                assertEquals(2, notifications.activeNotifications.size)
                val gate = blockSyncExecutor()
                var future: Future<*>? = null
                try {
                    assertTrue(SyncManager.runManual(task.id, "reviewed-plan") {})
                    future = runFuture(task.id)
                    assertEquals(SyncStatus.SCANNING, record().status)
                    assertEquals("Old $status warning remains after restart", listOf("sync:other"),
                        notifications.activeNotifications.map { it.tag })
                } finally {
                    gate.release.countDown()
                    future?.let(::awaitRunFuture)
                }
            }
        }
    }

    @Test fun rejectedManualRunKeepsItsReviewWarning() {
        val notifications = application.getSystemService(NotificationManager::class.java)
        val review = record().copy(status = SyncStatus.DELETION_REVIEW,
            pendingPlanFingerprint = "current-plan", pendingDeletes = listOf("RIGHT: old.txt"))
        updateRecord(review)
        SyncNotifications.attention(application, review)

        assertFalse(SyncManager.runManual(task.id, null) {})
        assertFalse(SyncManager.runManual(task.id, "stale-plan") {})
        assertEquals(review, record())
        assertEquals(listOf("sync:${task.id}"), notifications.activeNotifications.map { it.tag })
    }

    @Test fun manualRunConflictPersistsComparisonAndPublishesItsReviewFingerprint() {
        SyncDavTestServer().use { dav ->
            File(dav.left, "shared.txt").writeText("left version")
            File(dav.right, "shared.txt").writeText("right version")
            val remoteTask = task.copy(leftUri = dav.leftPath.toUri().toString(),
                rightUri = dav.rightPath.toUri().toString(), mode = SyncMode.TWO_WAY,
                blockMobileTwoWayOverride = false)
            val baseline = mapOf("shared.txt" to SyncEntry(false, 3, "baseline"))
            repository().checkpoint(task.id, emptyMap(), baseline)
            updateRecord(record().copy(task = remoteTask, status = SyncStatus.IDLE))

            val executorGate = blockSyncExecutor()
            val finished = CountDownLatch(1)
            try {
                assertTrue(SyncManager.runManual(task.id, null) { finished.countDown() })
                val future = runFuture(task.id)
                executorGate.release.countDown()
                awaitRunFuture(future)
            } finally {
                executorGate.release.countDown()
            }

            assertTrue("Conflict completion callback was not delivered", awaitMainCallback(finished))
            val actual = record()
            val comparison = SyncManager.comparison(task.id)!!
            assertEquals(SyncStatus.CONFLICT, actual.status)
            assertEquals(comparison.originalPlanFingerprint, actual.pendingPlanFingerprint)
            assertEquals(comparison.conflicts, actual.conflicts)
            assertEquals(setOf("shared.txt"), comparison.conflictRoots.toSet())
        }
    }

    @Test fun cancelledRunPublishesResumeOnlyAfterActualFinallyAndOldCompletionKeepsSameIdResume() {
        SyncDavTestServer().use { dav ->
            val remoteTask = task.copy(id = "notification-controls-dav",
                leftUri = dav.leftPath.toUri().toString(), rightUri = dav.rightPath.toUri().toString())
            repository().insert(SyncRecord(remoteTask))
            SyncManager.refresh()

            val firstGate = RequestGate()
            val currentGate = AtomicReference(firstGate)
            dav.onRequest = { request ->
                if (request.method == "PROPFIND" && request.path.trimEnd('/') == "/left") {
                    currentGate.get()?.blockOnce()
                }
            }
            val requests = SyncForegroundRequests()
            val oldTicket = requests.add(remoteTask.id)
            val oldCallbackDelivered = CountDownLatch(1)
            val secondGate = RequestGate()
            val executorGate = blockSyncExecutor()
            try {
                assertTrue(SyncManager.runManual(remoteTask.id, null) {
                    requests.remove(oldTicket)
                    oldCallbackDelivered.countDown()
                })
                val firstRunFuture = runFuture(remoteTask.id)
                executorGate.release.countDown()
                assertTrue("Sync did not reach the blocked DAV request", firstGate.started.await(5, TimeUnit.SECONDS))
                val firstRunId = JSONObject(SyncManager.logs(remoteTask.id)
                    .first { it.event == "STARTED" }.details).getString("run")
                SyncManager.clearLogs(remoteTask.id)
                assertTrue(SyncManager.pauseFromNotification(remoteTask.id))
                assertNoResumeNotification(remoteTask.id)

                firstGate.release.countDown()
                awaitRunFuture(firstRunFuture)
                assertTrue("Paused notification was not published after retirement",
                    awaitResumeNotification(remoteTask.id))
                val retiredLogs = SyncManager.logs(remoteTask.id)
                assertTrue(retiredLogs.any { log -> log.event == "INTERRUPTED" &&
                    JSONObject(log.details).optString("run") == firstRunId })
                assertFalse(retiredLogs.any { log -> log.event == "STARTED" &&
                    JSONObject(log.details).optString("run") == firstRunId })
                assertFalse(activeRuns().containsKey(remoteTask.id))

                currentGate.set(secondGate)
                val newTicket = requests.add(remoteTask.id)
                val newCallbackDelivered = CountDownLatch(1)
                assertTrue(SyncManager.resumeFromNotification(remoteTask.id) {
                    requests.remove(newTicket)
                    newCallbackDelivered.countDown()
                })
                val resumedRunFuture = runFuture(remoteTask.id)
                assertFalse(SyncManager.resumeFromNotification(remoteTask.id) {})
                assertTrue("Resumed sync did not reach the second blocked DAV request",
                    secondGate.started.await(5, TimeUnit.SECONDS))

                // The old callback was posted by execute.finally before the second serial run began.
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(oldCallbackDelivered.await(0, TimeUnit.MILLISECONDS))
                assertEquals(1, requests.size)
                assertEquals(setOf(remoteTask.id), requests.taskIds())

                secondGate.release.countDown()
                awaitRunFuture(resumedRunFuture)
                assertTrue("Resumed sync callback was not delivered", awaitCallback(newCallbackDelivered))
                assertTrue(requests.isEmpty)
            } finally {
                executorGate.release.countDown()
                firstGate.release.countDown()
                secondGate.release.countDown()
                SyncManager.cancelManual()
            }
        }
    }

    private fun assertNoResumeNotification(id: String) {
        val notification = application.getSystemService(NotificationManager::class.java).activeNotifications
            .firstOrNull { it.tag == "sync:$id" }?.notification
        assertFalse(notification?.actions.orEmpty().any {
            it.title == application.getString(R.string.sync_resume)
        })
    }

    private fun awaitResumeNotification(id: String): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val notification = application.getSystemService(NotificationManager::class.java).activeNotifications
                .firstOrNull { it.tag == "sync:$id" }?.notification
            if (notification?.actions.orEmpty().any {
                    it.title == application.getString(R.string.sync_resume)
                }) return true
            Thread.sleep(10)
        }
        return false
    }

    private fun awaitCallback(latch: CountDownLatch): Boolean = awaitMainCallback(latch)

    private fun awaitNoActiveRuns(): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        fun busy() = synchronized(managerField("lock").get(SyncManager)) {
            activeRuns().isNotEmpty() ||
                (managerField("recoveryTasks").get(SyncManager) as Set<*>).isNotEmpty()
        }
        while (busy() && System.nanoTime() < deadline) Thread.sleep(10)
        return !busy()
    }

    private fun awaitRunFuture(future: Future<*>) {
        try {
            future.get(10, TimeUnit.SECONDS)
        } catch (exception: ExecutionException) {
            throw AssertionError("Sync run failed outside its normal error handling", exception.cause)
        }
    }

    private fun awaitMainCallback(latch: CountDownLatch): Boolean {
        val mainLooper = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (latch.count > 0 && System.nanoTime() < deadline) {
            mainLooper.idle()
            if (latch.count > 0) Thread.sleep(10)
        }
        mainLooper.idle()
        return latch.await(0, TimeUnit.MILLISECONDS)
    }

    private fun record(): SyncRecord = SyncManager.records.value.single { it.task.id == task.id }

    private fun updateRecord(record: SyncRecord) {
        repository().update(record)
        SyncManager.refresh()
    }

    private fun repository(): SyncRepository {
        val lazy = managerField("repository\$delegate").get(SyncManager) as Lazy<*>
        return lazy.value as SyncRepository
    }

    private fun activeRuns(): MutableMap<String, Any> =
        managerField("runs").get(SyncManager) as MutableMap<String, Any>

    private fun runFuture(id: String): Future<*> {
        val run = activeRuns()[id] ?: error("No active run for $id")
        val futureField = run.javaClass.getDeclaredField("future").apply { isAccessible = true }
        return futureField.get(run) as Future<*>
    }

    private fun blockSyncExecutor(): ExecutorGate {
        val executor = managerField("executor").get(SyncManager) as ExecutorService
        val gate = ExecutorGate()
        executor.submit {
            gate.started.countDown()
            check(gate.release.await(10, TimeUnit.SECONDS)) { "Sync executor gate timed out" }
        }
        check(gate.started.await(5, TimeUnit.SECONDS)) { "Sync executor did not reach its test gate" }
        return gate
    }

    private fun installDavFileSystemProvider() {
        if (FileSystemProvider.installedProviders().none { it.scheme.equals("dav", ignoreCase = true) }) {
            FileSystemProvider.installProvider(WebDavFileSystemProvider)
        }
    }

    private fun newRun(id: String, manual: Boolean = true): Any {
        val runClass = Class.forName("me.zhanghai.android.files.sync.SyncManager\$Run")
        val constructor = runClass.getDeclaredConstructor(String::class.java, Boolean::class.javaPrimitiveType!!)
            .apply { isAccessible = true }
        return constructor.newInstance(id, manual)
    }

    private fun setTaskIntervalMinutesReflectively(id: String, minutes: Int): Boolean {
        val method = SyncManager::class.java.getDeclaredMethod(
            "setTaskIntervalMinutes", String::class.java, Int::class.javaPrimitiveType!!
        ).apply { isAccessible = true }
        return try {
            method.invoke(SyncManager, id, minutes) as Boolean
        } catch (exception: InvocationTargetException) {
            throw exception.targetException
        }
    }

    private fun isCancelled(run: Any): Boolean =
        (run.javaClass.getDeclaredField("cancelled").apply { isAccessible = true }
            .get(run) as AtomicBoolean).get()

    private fun scheduledJobCount(): Int = application.getSystemService(JobScheduler::class.java)
        .allPendingJobs.count { it.service?.className == SyncJobService::class.java.name }

    private fun dueTaskIds(): List<String> = SyncSchedulePolicy.dueTasks(
        SyncManager.records.value, System.currentTimeMillis(), backgroundEnabled = false
    ).map { it.task.id }

    private fun assertPreservedProtectedState(initial: SyncRecord, enabled: Boolean) {
        val actual = record()
        assertEquals(enabled, actual.task.enabled)
        assertEquals(initial.status, actual.status)
        assertEquals(initial.detail, actual.detail)
        assertEquals(initial.pendingDeletes, actual.pendingDeletes)
        assertEquals(initial.pendingPlanFingerprint, actual.pendingPlanFingerprint)
        assertEquals(initial.conflicts, actual.conflicts)
    }

    private fun resetSyncManager(reopenRepository: Boolean) {
        val manager = SyncManager
        val repositoryLazy = managerField("repository\$delegate").get(manager) as Lazy<*>
        val repository = if (repositoryLazy.isInitialized()) repositoryLazy.value as SyncRepository else null
        val databaseField = SyncRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
        repository?.let { (databaseField.get(it) as SQLiteDatabase).close() }
        activeRuns().clear()
        (managerField("recoveryTasks").get(manager) as MutableSet<*>).clear()
        (managerField("recoveryTaskOwners").get(manager) as MutableMap<*, *>).clear()
        (managerField("recoveryRequests").get(manager) as MutableMap<*, *>).clear()
        @Suppress("UNCHECKED_CAST")
        (managerField("mutableRecords").get(manager) as MutableStateFlow<List<SyncRecord>>).value = emptyList()
        managerField("initialized").setBoolean(manager, false)
        if (databaseFile.exists() && !databaseFile.delete()) {
            error("Could not clear sync test database")
        }
        if (reopenRepository && repository != null) {
            val replacement = SyncRepository(application)
            databaseField.set(repository, databaseField.get(replacement))
        }
    }

    private fun managerField(name: String) = SyncManager.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private class RequestGate {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        private val claimed = java.util.concurrent.atomic.AtomicBoolean()

        fun blockOnce() {
            if (!claimed.compareAndSet(false, true)) return
            started.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "DAV request gate timed out" }
        }
    }

    private class ExecutorGate {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
    }

    private class NoOpSyncCallbacks : SyncCallbacks {
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
