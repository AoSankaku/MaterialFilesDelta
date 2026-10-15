/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.text.Normalizer
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NextcloudUnicodeSyncTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun decomposedSourceAndComposedNextcloudTargetAreAlreadyInSync() {
        val decomposedName = "ほ\u3099くら.txt"
        val composedName = Normalizer.normalize(decomposedName, Normalizer.Form.NFC)
        SyncDavTestServer().use { spellingPreservingServer ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
                spellingPreservingServer.left.resolve(decomposedName).writeText("same content")
                nextcloudServer.right.resolve(composedName).writeText("same content")

                val result = SyncRunner.run(
                    spellingPreservingServer.leftPath, nextcloudServer.rightPath,
                    SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
                )

                assertEquals(SyncStatus.COMPLETE, result.status)
                assertEquals("same content", nextcloudServer.right.resolve(composedName).readText())
                assertFalse(nextcloudServer.requests.any { it.method in MUTATING_METHODS })
            }
        }
    }

    private class Callbacks : SyncCallbacks {
        override val loggingEnabled = false
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long,
                                totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }

    companion object {
        private val MUTATING_METHODS = setOf("PUT", "MOVE", "MKCOL", "DELETE", "PROPPATCH")
    }
}
