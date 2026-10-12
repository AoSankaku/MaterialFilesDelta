/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.security.MessageDigest
import java.math.BigInteger
import java.util.concurrent.CancellationException
import me.zhanghai.android.files.TestFileSystemProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncScannerTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun reusedScanBufferHashesEveryByteOfLargeSmallAndEmptyFiles() {
        SyncDavTestServer().use { fixture ->
            val files = linkedMapOf(
                "a-large.bin" to ByteArray(128 * 1024 + 17) { (it * 31).toByte() },
                "b-small.bin" to byteArrayOf(0, 1, -1, 15),
                "c-empty.bin" to byteArrayOf()
            )
            files.forEach { (name, bytes) -> fixture.left.resolve(name).writeBytes(bytes) }
            val callbacks = Callbacks()

            val snapshot = SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT)

            assertEquals(files.keys, snapshot.keys)
            files.forEach { (name, bytes) ->
                assertEquals(expectedEntry(bytes), snapshot[name])
                assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/$name" })
            }
            assertEquals(files.values.sumOf { it.size.toLong() }, callbacks.scannedBytes)
        }
    }

    @Test fun runnerDiscoversBothSidesBeforeHashingAndReportsCombinedMonotonicProgress() {
        SyncDavTestServer().use { fixture ->
            val largeBytes = ByteArray(160 * 1024 + 17) { (it * 13).toByte() }
            for (root in listOf(fixture.left, fixture.right)) {
                root.resolve("folder").mkdirs()
                root.resolve("folder/empty.txt").writeBytes(byteArrayOf())
                root.resolve("folder/empty-directory").mkdirs()
                root.resolve("large.bin").writeBytes(largeBytes)
                root.resolve("empty.bin").writeBytes(byteArrayOf())
            }
            val progress = mutableListOf<SyncScanProgress>()
            var checkedStartedBeforeAnyGet = false
            val callbacks = object : Callbacks() {
                override fun onScanProgress(value: SyncScanProgress) {
                    progress += value
                    if (!checkedStartedBeforeAnyGet && !value.finalCheck &&
                        value.stage == SyncScanStage.CHECKING && value.completedEntries == 0
                    ) {
                        assertFalse(fixture.requests.any { it.method == "GET" })
                        checkedStartedBeforeAnyGet = true
                    }
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks)

            assertEquals(SyncStatus.COMPLETE, result.status)
            assertTrue(checkedStartedBeforeAnyGet)
            val firstPass = progress.filterNot { it.finalCheck }
            val checks = firstPass.filter { it.stage == SyncScanStage.CHECKING }
            assertEquals(10, checks.first().totalEntries)
            assertEquals(largeBytes.size.toLong() * 2, checks.first().totalBytes)
            assertTrue(firstPass.any { it.stage == SyncScanStage.DISCOVERING && it.side == SyncSide.LEFT })
            assertTrue(firstPass.any { it.stage == SyncScanStage.DISCOVERING && it.side == SyncSide.RIGHT })
            assertTrue(checks.any { it.side == SyncSide.LEFT })
            assertTrue(checks.any { it.side == SyncSide.RIGHT })
            checks.zipWithNext().forEach { (previous, next) ->
                assertTrue(next.checkedBytes >= previous.checkedBytes)
                assertTrue(next.completedEntries >= previous.completedEntries)
            }
            assertTrue(checks.zipWithNext().any { (previous, next) ->
                next.checkedBytes > previous.checkedBytes && next.completedEntries == previous.completedEntries
            })
            assertEquals(10, checks.last().completedEntries)
            assertEquals(largeBytes.size.toLong() * 2, checks.last().checkedBytes)
            assertTrue(checks.last().finished)
            assertTrue(checks.dropLast(1).none { it.finished })
            assertTrue(progress.any { it.finalCheck && it.stage == SyncScanStage.CHECKING })
        }
    }

    @Test fun emptyRightSideDoesNotFinishBeforeItsCheckingPassReturns() {
        SyncDavTestServer().use { fixture ->
            val contents = "left side only"
            fixture.left.resolve("left.txt").writeText(contents)
            val progress = mutableListOf<SyncScanProgress>()
            val callbacks = object : Callbacks() {
                override fun onScanProgress(value: SyncScanProgress) {
                    progress += value
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks)

            assertEquals(SyncStatus.COMPLETE, result.status)
            val firstPass = progress.filterNot { it.finalCheck }
            val emptyRightChecking = firstPass.first {
                it.stage == SyncScanStage.CHECKING && it.side == SyncSide.RIGHT
            }
            assertEquals(emptyRightChecking.totalEntries, emptyRightChecking.completedEntries)
            assertEquals(emptyRightChecking.totalBytes, emptyRightChecking.checkedBytes)
            assertFalse(emptyRightChecking.finished)
            val completion = firstPass.last { it.finished }
            assertEquals(SyncSide.RIGHT, completion.side)
            assertEquals(completion.totalEntries, completion.completedEntries)
            assertEquals(completion.totalBytes, completion.checkedBytes)
        }
    }

    @Test fun emptyInventoryPublishesCheckingCompletionOnlyAfterCacheFinalizes() {
        SyncDavTestServer().use { fixture ->
            val callbacks = object : Callbacks() {
                var cacheFinalized = false

                override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
                    super.onScanCache(side, state)
                    cacheFinalized = true
                    assertFalse(scanProgress.any { it.finished })
                }

                override fun onScanProgress(progress: SyncScanProgress) {
                    super.onScanProgress(progress)
                    if (progress.stage == SyncScanStage.CHECKING && progress.totalEntries == 0) {
                        if (progress.finished) assertTrue(cacheFinalized)
                    }
                }
            }

            SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))

            val checking = callbacks.scanProgress.filter { it.stage == SyncScanStage.CHECKING }
            assertEquals(2, checking.size)
            assertEquals(0, checking.first().completedEntries)
            assertEquals(0, checking.first().totalEntries)
            assertEquals(0L, checking.first().checkedBytes)
            assertEquals(0L, checking.first().totalBytes)
            assertFalse(checking.first().finished)
            assertTrue(checking.last().finished)
        }
    }

    @Test fun cancellationDuringInventoryStopsBeforeOpeningFileContents() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("file.bin").writeBytes(ByteArray(32) { it.toByte() })
            val callbacks = object : Callbacks() {
                override fun onScanProgress(progress: SyncScanProgress) {
                    if (progress.stage == SyncScanStage.DISCOVERING) throw CancellationException()
                }
            }

            try {
                SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT)
                throw AssertionError("Expected cancellation")
            } catch (_: CancellationException) {
                // Expected; discovery cancellation must not fall through into file hashing.
            }

            assertEquals(0, fixture.requests.count { it.method == "GET" })
        }
    }

    @Test fun metadataChangedAfterDiscoveryIsRejectedBeforeCacheOrContentRead() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("cached.txt")
            file.writeText("cached")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val warmCallbacks = Callbacks()
            SyncScanner.scan(fixture.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val state = warmCallbacks.cacheStates.getValue(SyncSide.LEFT)
            fixture.requests.clear()
            var mutated = false
            val callbacks = object : Callbacks() {
                override fun onScanProgress(progress: SyncScanProgress) {
                    if (!mutated && progress.stage == SyncScanStage.CHECKING && progress.totalEntries != null) {
                        fixture.left.resolve("cached.txt").writeText("changed")
                        assertTrue(fixture.left.resolve("cached.txt").setLastModified(1_800_000_000_000L))
                        fixture.refresh(fixture.leftPath.resolve("cached.txt"))
                        mutated = true
                    }
                }
            }

            try {
                SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT,
                    SyncDigestCache(fixture.leftPath, state))
                throw AssertionError("Expected the stale inventory to be rejected")
            } catch (_: SyncPathFailure) {
                // Expected before digest-cache lookup or file content access.
            }

            assertTrue(mutated)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
        }
    }

    @Test fun equalSizeAndTimestampNeverReuseAnOldContentDigest() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("same.txt")
            file.writeText("first")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val first = SyncScanner.scan(fixture.leftPath, Callbacks())
            file.writeText("later")
            assertTrue(file.setLastModified(1_700_000_000_000L))

            val second = SyncScanner.scan(fixture.leftPath, Callbacks())

            assertEquals(first.getValue("same.txt").size, second.getValue("same.txt").size)
            assertNotEquals(first.getValue("same.txt").digest, second.getValue("same.txt").digest)
            assertEquals(expectedEntry("later".toByteArray()), second["same.txt"])
            assertEquals(2, fixture.requests.count { it.method == "GET" && it.path == "/left/same.txt" })
        }
    }

    @Test fun finalRecheckDetectsContentChangesWithUnchangedSizeAndTimestamp() {
        SyncDavTestServer().use { fixture ->
            val source = fixture.left.resolve("same.txt")
            source.writeText("first")
            assertTrue(source.setLastModified(1_700_000_000_000L))
            var changed = false
            val callbacks = object : Callbacks() {
                override fun onLog(event: String, relativePath: String, details: String, flush: Boolean) {
                    if (!changed && event == "PHASE" &&
                        JSONObject(details).optString("stage") == "recheck_left") {
                        source.writeText("later")
                        assertTrue(source.setLastModified(1_700_000_000_000L))
                        changed = true
                    }
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY,
                emptyMap(), null, callbacks)

            assertTrue(changed)
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals("first", fixture.right.resolve("same.txt").readText())
            assertEquals("later", source.readText())
        }
    }

    @Test fun unchangedFilesReuseCachedDigestsAndCompletedScansPruneDeletedPaths() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("cached.txt")
            file.writeText("cached")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val firstCallbacks = Callbacks()

            val first = SyncScanner.scan(fixture.leftPath, firstCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val firstState = firstCallbacks.cacheStates.getValue(SyncSide.LEFT)
            assertEquals(expectedEntry("cached".toByteArray()), first["cached.txt"])
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/cached.txt" })

            fixture.requests.clear()
            val secondCallbacks = Callbacks()
            val second = SyncScanner.scan(fixture.leftPath, secondCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, firstState))
            assertEquals(first, second)
            assertEquals(0, secondCallbacks.scannedBytes)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
            val checked = secondCallbacks.scanProgress.last { it.stage == SyncScanStage.CHECKING }
            assertEquals(1, checked.totalEntries)
            assertEquals("cached".length.toLong(), checked.totalBytes)
            assertEquals(checked.totalBytes, checked.checkedBytes)

            fixture.right.resolve("cached.txt").writeText("cached")
            assertTrue(fixture.right.resolve("cached.txt").setLastModified(1_700_000_000_000L))
            fixture.requests.clear()
            SyncScanner.scan(fixture.rightPath, Callbacks(), SyncSide.RIGHT,
                SyncDigestCache(fixture.rightPath, firstState))
            assertEquals("A cache from the other root must not suppress a read", 1,
                fixture.requests.count { it.method == "GET" && it.path == "/right/cached.txt" })

            fixture.delete(fixture.leftPath.resolve("cached.txt"))
            val afterDeleteCallbacks = Callbacks()
            val afterDelete = SyncScanner.scan(fixture.leftPath, afterDeleteCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, secondCallbacks.cacheStates.getValue(SyncSide.LEFT)))
            assertTrue(afterDelete.isEmpty())
            assertTrue(afterDeleteCallbacks.cacheStates.getValue(SyncSide.LEFT).files.isEmpty())
        }
    }

    @Test fun changedOrUncertainModificationTimeForcesAContentRead() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("same-size.txt")
            file.writeText("first")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val initialCallbacks = Callbacks()
            SyncScanner.scan(fixture.leftPath, initialCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val initialState = initialCallbacks.cacheStates.getValue(SyncSide.LEFT)

            file.writeText("later")
            assertTrue(file.setLastModified(1_800_000_000_000L))
            fixture.refresh(fixture.leftPath.resolve("same-size.txt"))
            fixture.requests.clear()
            val changedCallbacks = Callbacks()
            val changed = SyncScanner.scan(fixture.leftPath, changedCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, initialState))
            assertEquals(expectedEntry("later".toByteArray()), changed["same-size.txt"])
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/same-size.txt" })

            assertTrue(file.setLastModified(0L))
            fixture.refresh(fixture.leftPath.resolve("same-size.txt"))
            fixture.requests.clear()
            val uncertainCallbacks = Callbacks()
            SyncScanner.scan(fixture.leftPath, uncertainCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, changedCallbacks.cacheStates.getValue(SyncSide.LEFT)))
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/same-size.txt" })
            assertTrue(uncertainCallbacks.cacheStates.getValue(SyncSide.LEFT).files.isEmpty())
        }
    }

    private fun expectedEntry(bytes: ByteArray): SyncEntry = SyncEntry(
        directory = false,
        size = bytes.size.toLong(),
        digest = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes))
            .toString(16).padStart(64, '0')
    )

    private open class Callbacks : SyncCallbacks {
        var scannedBytes = 0L
        val cacheStates = mutableMapOf<SyncSide, SyncDigestCacheState>()
        val scanProgress = mutableListOf<SyncScanProgress>()
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
            if (status == SyncStatus.SCANNING) scannedBytes = bytes
        }
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
            cacheStates[side] = state
        }
        override fun onScanProgress(progress: SyncScanProgress) {
            scanProgress += progress
        }
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
