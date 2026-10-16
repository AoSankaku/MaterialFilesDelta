/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncCopyVerificationRetryTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun truncatedReadAfterStagingRetriesVerificationWithoutUploadingAgain() {
        SyncDavTestServer().use { dav ->
            val (source, old) = files(dav)
            val callbacks = Callbacks()
            val failures = AtomicInteger()
            dav.truncateGetResponse = { request ->
                callbacks.staged.get() && request.path == "/right/song.mp3" &&
                    failures.getAndIncrement() == 0
            }
            val result = run(dav, callbacks)

            assertEquals("The verified stage should survive a transient read failure: ${result.failure}",
                SyncStatus.COMPLETE, result.status)
            assertEquals(source, dav.left.resolve("song.mp3").readText())
            assertEquals(source, dav.right.resolve("song.mp3").readText())
            assertNotEquals(old, source)
            assertEquals(1, dav.requests.count { it.method == "PUT" })
            assertEquals(2, dav.requests.count { it.method == "MOVE" })
            assertEquals(1, callbacks.completed)
            assertTrue(callbacks.journals.isEmpty())
        }
    }

    @Test fun repeatedTruncationStopsAfterBoundedReadsAndPreservesBothVersions() {
        SyncDavTestServer().use { dav ->
            val (source, old) = files(dav)
            val callbacks = Callbacks()
            val failures = AtomicInteger()
            dav.truncateGetResponse = { request ->
                (callbacks.staged.get() && request.path == "/right/song.mp3").also {
                    if (it) failures.incrementAndGet()
                }
            }
            val result = run(dav, callbacks)

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals(3, failures.get())
            assertTrue(result.failure!!.exceptionTypes.contains("ProtocolException"))
            assertEquals(source, dav.left.resolve("song.mp3").readText())
            assertEquals(old, dav.right.resolve("song.mp3").readText())
            val journal = callbacks.journals.values.single()
            assertEquals(SyncRecoveryPhase.STAGED, journal.phase)
            assertEquals(source, File(dav.right, journal.stageRelativePath!!).readText())
            assertEquals(1, dav.requests.count { it.method == "PUT" })
            assertTrue(dav.requests.none { it.method == "MOVE" || it.method == "DELETE" })
        }
    }

    @Test fun targetChangedAfterTruncationIsPreservedInsteadOfApplyingTheOldPlan() {
        SyncDavTestServer().use { dav ->
            val (source, _) = files(dav)
            val callbacks = Callbacks()
            val injected = AtomicBoolean()
            dav.truncateGetResponse = { request ->
                if (callbacks.staged.get() && request.path == "/right/song.mp3" &&
                    injected.compareAndSet(false, true)) {
                    dav.right.resolve("song.mp3").writeText("outside edit")
                    true
                } else false
            }
            val result = run(dav, callbacks)

            assertTrue(injected.get())
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals("outside edit", dav.right.resolve("song.mp3").readText())
            val journal = callbacks.journals.values.single()
            assertEquals(source, File(dav.right, journal.stageRelativePath!!).readText())
            assertEquals(1, dav.requests.count { it.method == "PUT" })
            assertTrue(dav.requests.none { it.method == "MOVE" || it.method == "DELETE" })
        }
    }

    @Test fun retryRechecksTheSourceEvenWhenOnlyTheTargetReadFailed() {
        SyncDavTestServer().use { dav ->
            val (source, old) = files(dav)
            val callbacks = Callbacks()
            val injected = AtomicBoolean()
            val sourceReadsAfterStaging = AtomicInteger()
            dav.onRequest = { request ->
                if (callbacks.staged.get() && request.method == "GET" && request.path == "/left/song.mp3") {
                    sourceReadsAfterStaging.incrementAndGet()
                }
            }
            dav.truncateGetResponse = { request ->
                if (callbacks.staged.get() && request.path == "/right/song.mp3" &&
                    injected.compareAndSet(false, true)) {
                    dav.left.resolve("song.mp3").writeText(source.replace('l', 'x'))
                    true
                } else false
            }
            val result = run(dav, callbacks)

            assertTrue(injected.get())
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals(2, sourceReadsAfterStaging.get())
            assertEquals(old, dav.right.resolve("song.mp3").readText())
            val journal = callbacks.journals.values.single()
            assertEquals(source, File(dav.right, journal.stageRelativePath!!).readText())
            assertEquals(1, dav.requests.count { it.method == "PUT" })
            assertTrue(dav.requests.none { it.method == "MOVE" || it.method == "DELETE" })
        }
    }

    private fun files(dav: SyncDavTestServer): Pair<String, String> {
        val source = "left-new-content".repeat(1024)
        val old = "right-old-content".repeat(1024)
        dav.left.resolve("song.mp3").writeText(source)
        dav.right.resolve("song.mp3").writeText(old)
        return source to old
    }

    private fun run(dav: SyncDavTestServer, callbacks: Callbacks): SyncRunResult {
        val old = dav.right.resolve("song.mp3").readBytes()
        val digest = MessageDigest.getInstance("SHA-256").digest(old)
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val baseline = mapOf("song.mp3" to SyncEntry(false, old.size.toLong(), digest))
        return SyncRunner.run(dav.leftPath, dav.rightPath, SyncMode.TWO_WAY, baseline, null, callbacks)
    }

    private class Callbacks : SyncCallbacks {
        val staged = AtomicBoolean()
        val journals = linkedMapOf<String, SyncRecoveryJournal>()
        var completed = 0
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) { completed++ }
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        override fun onRecoveryJournal(journal: SyncRecoveryJournal) {
            journals[journal.id] = journal
            if (journal.phase == SyncRecoveryPhase.STAGED) staged.set(true)
        }
        override fun onRecoveryFinished(id: String) { journals.remove(id) }
    }
}
