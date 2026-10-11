/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.security.MessageDigest
import java.math.BigInteger
import me.zhanghai.android.files.TestFileSystemProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
            if (status == SyncStatus.SCANNING) scannedBytes = bytes
        }
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
            cacheStates[side] = state
        }
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
