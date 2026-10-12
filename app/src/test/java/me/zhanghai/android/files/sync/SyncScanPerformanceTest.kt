/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.io.File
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
class SyncScanPerformanceTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    /** A request budget avoids a timing assertion that depends on the test machine. */
    @Test fun unchangedNestedDavSyncBoundsMetadataRequestsWithoutReadingContent() {
        SyncDavTestServer().use { server ->
            for (root in listOf(server.left, server.right)) {
                val folder = File(root, "a/b").apply { mkdirs() }
                repeat(24) { index ->
                    File(folder, "file-$index.txt").apply {
                        writeText("unchanged-$index")
                        assertTrue(setLastModified(1_700_000_000_000L))
                    }
                }
            }
            val warm = Callbacks()
            val baseline = SyncScanner.scan(server.leftPath, warm, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))
            SyncScanner.scan(server.rightPath, warm, SyncSide.RIGHT,
                SyncDigestCache(server.rightPath, null))
            val label = System.getenv("SYNC_SCAN_BENCHMARK_LABEL") ?: "current"
            val delay = System.getenv("SYNC_SCAN_BENCHMARK_DELAY_MS")?.toLong() ?: 0L
            server.onRequest = { if (it.method == "PROPFIND" && delay > 0) Thread.sleep(delay) }
            val requestCounts = mutableListOf<Int>()
            repeat(2) { iteration ->
                server.requests.clear()
                val start = System.nanoTime()
                val result = SyncRunner.run(server.leftPath, server.rightPath, SyncMode.ONE_WAY,
                    baseline, null, Callbacks(), warm.cacheStates.toMap())
                val elapsedMillis = (System.nanoTime() - start) / 1_000_000
                assertEquals(SyncStatus.COMPLETE, result.status)
                assertEquals(baseline, result.baseline)
                assertTrue(result.plan.operations.isEmpty())
                val requests = synchronized(server.requests) { server.requests.toList() }
                assertEquals(0, requests.count { it.method == "GET" })
                val depth0 = requests.count { it.method == "PROPFIND" && it.depth == "0" }
                val depth1 = requests.count { it.method == "PROPFIND" && it.depth == "1" }
                requestCounts += depth0 + depth1
                val measurement = "$label,${iteration + 1},$delay,$elapsedMillis,$depth0,$depth1"
                println("SYNC_SCAN_BENCHMARK $measurement")
                File("build/sync-scan-benchmark.csv").apply {
                    parentFile?.mkdirs()
                    appendText("$measurement\n")
                }
            }
            assertTrue("Warm scan must batch directory metadata: $requestCounts",
                requestCounts.all { it <= 200 })
        }
    }

    private class Callbacks : SyncCallbacks {
        val cacheStates = mutableMapOf<SyncSide, SyncDigestCacheState>()
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) { cacheStates[side] = state }
    }
}
