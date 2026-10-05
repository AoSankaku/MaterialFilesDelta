/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.os.SystemClock
import android.test.InstrumentationTestCase
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import me.zhanghai.android.files.R
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.NoneAuthentication
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.util.valueCompat

/** Holds the first remote lookup so the notification must precede any scanner progress. */
class SyncNotificationDeviceTest : InstrumentationTestCase() {
    fun testScheduledNotificationDuringRootLookupAndClearedOnFailure() = exercise(manual = false)

    fun testManualNotificationWhileAppIsBackgroundedAndClearedOnPause() = exercise(manual = true)

    private fun exercise(manual: Boolean) {
        val context = instrumentation.targetContext
        val manager = context.getSystemService(NotificationManager::class.java)
        assertTrue("Notification permission must be granted on the disposable emulator",
            SyncManager.notificationsAllowed(context))
        val id = UUID.randomUUID().toString()
        val server = BlockingLookupServer()
        val authority = Authority(Protocol.DAV, "127.0.0.1", server.port, "notification-$id")
        val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
        val storage = WebDavServer(null, "Notification fixture", authority, NoneAuthentication, "")
        val repository = SyncRepository(context)
        val previousBackground = repository.backgroundEnabled
        val finished = CountDownLatch(1)
        var activity: Activity? = null
        var started = false
        try {
            onMain {
                Settings.STORAGES.putValue(Settings.STORAGES.valueCompat + storage)
            }
            // A restored configuration exercises the first lookup without warming provider caches.
            repository.insert(SyncRecord(SyncTask(id, "Background notification fixture",
                fileSystem.getPath("/left").toUri().toString(),
                fileSystem.getPath("/right").toUri().toString(), SyncMode.TWO_WAY)))
            onMain { SyncManager.refresh() }
            if (manual) {
                activity = instrumentation.startActivitySync(
                    Intent(context, SyncActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                onMain { SyncManager.startNow(context, id) }
                started = true
                onMain { activity!!.moveTaskToBack(true) }
            } else {
                assertEquals("Only the test fixture may be scheduled", listOf(id),
                    SyncSchedulePolicy.dueTasks(SyncManager.records.value, System.currentTimeMillis()).map { it.task.id })
                repository.backgroundEnabled = true
                started = SyncManager.runScheduled { finished.countDown() }.contains(id)
                assertTrue(started)
            }
            assertTrue("The sync worker must reach remote root validation; state=${SyncManager.records.value.find { it.task.id == id }?.status}",
                server.entered.await(10, TimeUnit.SECONDS))
            await("An ongoing notification must be visible before the first lookup completes") {
                manager.activeNotifications.any {
                    (if (manual) it.id == SyncNotifications.FOREGROUND_ID else it.tag == "sync-progress:$id") &&
                        it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() == "Background notification fixture"
                }
            }
            val notification = manager.activeNotifications.single {
                if (manual) it.id == SyncNotifications.FOREGROUND_ID else it.tag == "sync-progress:$id"
            }.notification
            assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
            assertEquals(context.getString(R.string.sync_notification_scanning),
                notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
            assertTrue(notification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
            assertEquals(SyncNotifications.PROGRESS_CHANNEL, notification.channelId)
            assertNotNull(notification.contentIntent)
            if (manual) onMain { SyncManager.pause(id) }
            server.release.countDown()
            if (manual) {
                await("Manual pause must finish") {
                    SyncManager.logs(id).any { it.event == "INTERRUPTED" }
                }
                assertEquals(SyncStatus.PAUSED, SyncManager.records.value.single { it.task.id == id }.status)
            } else {
                assertTrue("Scheduled run must finish", finished.await(10, TimeUnit.SECONDS))
                assertEquals(SyncStatus.ERROR, SyncManager.records.value.single { it.task.id == id }.status)
                assertTrue("Connection errors must retain an attention notification",
                    manager.activeNotifications.any { it.tag == "sync:$id" })
            }
            await("Progress notification must disappear when work stops") {
                manager.activeNotifications.none {
                    if (manual) it.id == SyncNotifications.FOREGROUND_ID else it.tag == "sync-progress:$id"
                }
            }
            assertTrue("Validation must not mutate the remote folder", server.requestLine.startsWith("PROPFIND "))
        } finally {
            if (started) onMain { SyncManager.pause(id) }
            server.close()
            if (started && !manual) finished.await(10, TimeUnit.SECONDS)
            onMain {
                SyncManager.deleteTask(id)
                Settings.STORAGES.putValue(Settings.STORAGES.valueCompat.filterNot { it.id == storage.id })
                activity?.finish()
            }
            repository.backgroundEnabled = previousBackground
            repository.close()
            fileSystem.close()
        }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (!condition() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(50)
        assertTrue(message, condition())
    }

    private class BlockingLookupServer : AutoCloseable {
        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        @Volatile var requestLine = ""
            private set
        private val worker = thread(name = "SyncNotificationFixture", isDaemon = true) {
            runCatching {
                socket.accept().use { client ->
                    // Vault probes may ignore this first failure and try another lookup. Refuse
                    // those immediately instead of leaving connections waiting in the backlog.
                    socket.close()
                    client.soTimeout = 10_000
                    val input = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                    requestLine = input.readLine()
                    var length = 0
                    while (true) {
                        val header = input.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", true)) length = header.substringAfter(':').trim().toInt()
                    }
                    repeat(length) { check(input.read() != -1) }
                    entered.countDown()
                    check(release.await(30, TimeUnit.SECONDS))
                    client.getOutputStream().write(
                        "HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                }
            }
        }

        override fun close() {
            release.countDown()
            socket.close()
            worker.join(2_000)
        }
    }
}
