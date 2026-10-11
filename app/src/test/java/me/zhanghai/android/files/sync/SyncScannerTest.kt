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

    private fun expectedEntry(bytes: ByteArray): SyncEntry = SyncEntry(
        directory = false,
        size = bytes.size.toLong(),
        digest = BigInteger(1, MessageDigest.getInstance("SHA-256").digest(bytes))
            .toString(16).padStart(64, '0')
    )

    private open class Callbacks : SyncCallbacks {
        var scannedBytes = 0L
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
            if (status == SyncStatus.SCANNING) scannedBytes = bytes
        }
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
