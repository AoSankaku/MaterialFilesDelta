/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.io.File
import java.security.MessageDigest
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
class NextcloudVerificationPerformanceTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun strongVersionTagsAvoidRepeatedContentReadsWhenModificationTimeIsUnavailable() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val bytes = ByteArray(256 * 1024) { (it * 17).toByte() }
            repeat(4) { index ->
                File(server.left, "file-$index.bin").apply {
                    writeBytes(bytes)
                    assertTrue(setLastModified(0))
                }
            }
            var callbacks = Callbacks()
            val expected = SyncScanner.scan(server.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))
            val counts = mutableListOf<Int>()
            repeat(2) { iteration ->
                val state = callbacks.states.getValue(SyncSide.LEFT)
                callbacks = Callbacks()
                server.requests.clear()
                server.downloadedBytes.set(0)
                val started = System.nanoTime()
                val scanned = SyncScanner.scan(server.leftPath, callbacks, SyncSide.LEFT,
                    SyncDigestCache(server.leftPath, state))
                val elapsed = (System.nanoTime() - started) / 1_000_000
                assertEquals(expected, scanned)
                val gets = server.requests.count { it.method == "GET" }
                counts += gets
                record("etag", iteration, elapsed, gets, server.downloadedBytes.get(), 0)
            }
            assertEquals(listOf(0, 0), counts)
        }
    }

    @Test fun serverComputedUploadHashRemovesOnlyTheStageReadback() {
        val counts = mutableListOf<Int>()
        val stages = mutableListOf<Int>()
        val requestedHashes = mutableListOf<Boolean>()
        repeat(2) { iteration ->
            SyncDavTestServer(emitEntityTags = true, computeUploadSha256 = true,
                nextcloudLayout = true).use { server ->
                val bytes = ByteArray(1024 * 1024) { (it * 31).toByte() }
                server.left.resolve("file.bin").writeBytes(bytes)
                val expectedDigest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val started = System.nanoTime()
                val result = SyncRunner.run(server.leftPath, server.rightPath, SyncMode.ONE_WAY,
                    emptyMap(), null, Callbacks())
                val elapsed = (System.nanoTime() - started) / 1_000_000
                assertEquals(SyncStatus.COMPLETE, result.status)
                assertEquals(SyncEntry(false, bytes.size.toLong(), expectedDigest), result.baseline["file.bin"])
                assertArrayEquals(bytes, server.right.resolve("file.bin").readBytes())
                val destinationGets = server.requests.filter {
                    it.method == "GET" && it.path.startsWith("${server.davRoot}/right/")
                }
                val stageGets = destinationGets.count { it.path.endsWith(".stage") }
                counts += destinationGets.size
                stages += stageGets
                requestedHashes += server.requests.any { it.method == "PUT" && it.requestedHash == "sha256" }
                record("upload", iteration, elapsed, destinationGets.size,
                    destinationGets.size.toLong() * bytes.size, stageGets)
            }
        }
        assertEquals(listOf(2, 2), counts) // Published target and final verification still read the file.
        assertEquals(listOf(0, 0), stages)
        assertEquals(listOf(true, true), requestedHashes)
    }

    private fun record(case: String, iteration: Int, elapsed: Long, gets: Int, bytes: Long, stageGets: Int) {
        val label = System.getenv("NEXTCLOUD_VERIFICATION_BENCHMARK_LABEL") ?: "current"
        val row = "$label,$case,${iteration + 1},$elapsed,$gets,$bytes,$stageGets"
        println("NEXTCLOUD_VERIFICATION_BENCHMARK $row")
        File("build/nextcloud-verification-benchmark.csv").apply {
            parentFile?.mkdirs()
            appendText("$row\n")
        }
    }

    private class Callbacks : SyncCallbacks {
        val states = mutableMapOf<SyncSide, SyncDigestCacheState>()
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) { states[side] = state }
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
