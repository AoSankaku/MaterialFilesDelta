/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.io.IOException
import java.security.MessageDigest
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavDirectorySnapshot
import me.zhanghai.android.files.provider.webdav.WebDavPath
import me.zhanghai.android.files.provider.webdav.client.Client
import me.zhanghai.android.files.provider.webdav.client.strongEntityTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncEntityTagCacheTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun strongEntityTagCachesEpochTimestampFileAcrossWarmScans() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertTrue(file.setLastModified(0L))
            assertEquals(0L, file.lastModified())
            val initialCallbacks = Callbacks()
            SyncScanner.scan(server.leftPath, initialCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))
            val cache = initialCallbacks.cacheState!!.files.getValue("file.bin")
            assertNotNull(cache.strongEntityTag)
            assertEquals("1970-01-01T00:00:00Z", cache.modifiedTime)

            server.requests.clear()
            val warmCallbacks = Callbacks()
            SyncScanner.scan(server.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, initialCallbacks.cacheState))

            assertEquals(0, server.requests.count { it.method == "GET" })
            assertEquals(0, server.requests.count {
                it.method == "PROPFIND" && it.path == "/left/file.bin" && it.depth == "0"
            })
            assertEquals(cache, warmCallbacks.cacheState!!.files.getValue("file.bin"))
        }
    }

    @Test fun oldClockOnlyCacheMissesAndUpgradesWhenStrongTagAppears() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes(byteArrayOf(1, 2, 3, 4))
            assertTrue(file.setLastModified(1_700_000_000_000L))
            server.entityTagOverride = { path, _ -> if (path == "/left/file.bin") null else "\"directory\"" }
            val initialCallbacks = Callbacks()
            SyncScanner.scan(server.leftPath, initialCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))
            val oldCache = initialCallbacks.cacheState!!.files.getValue("file.bin")
            assertEquals(null, oldCache.strongEntityTag)

            assertTrue(file.setLastModified(0L))
            server.entityTagOverride = { path, _ ->
                if (path == "/left/file.bin") "\"file-v1\"" else "\"directory\""
            }
            server.requests.clear()
            val updatedCallbacks = Callbacks()
            SyncScanner.scan(server.leftPath, updatedCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, initialCallbacks.cacheState))

            assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/left/file.bin" })
            assertEquals("\"file-v1\"", updatedCallbacks.cacheState!!.files
                .getValue("file.bin").strongEntityTag)
        }
    }

    @Test fun sameSizeAndTimeEditWithChangedEntityTagRehashesContent() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes("old".toByteArray())
            assertTrue(file.setLastModified(0L))
            val initialCallbacks = Callbacks()
            val initial = SyncScanner.scan(server.leftPath, initialCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))
            assertEquals(sha256("old".toByteArray()), initial.getValue("file.bin").digest)

            file.writeBytes("new".toByteArray())
            assertTrue(file.setLastModified(0L))
            server.requests.clear()
            val changedCallbacks = Callbacks()
            val changed = SyncScanner.scan(server.leftPath, changedCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, initialCallbacks.cacheState))

            assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/left/file.bin" })
            assertEquals(sha256("new".toByteArray()), changed.getValue("file.bin").digest)
            assertTrue(initialCallbacks.cacheState!!.files.getValue("file.bin").strongEntityTag !=
                changedCallbacks.cacheState!!.files.getValue("file.bin").strongEntityTag)
        }
    }

    @Test fun absentWeakAndMalformedCurrentTagsMissStrongCache() {
        for (currentTag in listOf(null, "W/\"weak\"", "\"bad\"quote\"")) {
            SyncDavTestServer(emitEntityTags = true).use { server ->
                val file = server.left.resolve("file.bin")
                file.writeBytes("same".toByteArray())
                assertTrue(file.setLastModified(0L))
                val initialCallbacks = Callbacks()
                SyncScanner.scan(server.leftPath, initialCallbacks, SyncSide.LEFT,
                    SyncDigestCache(server.leftPath, null))
                assertNotNull(initialCallbacks.cacheState!!.files.getValue("file.bin").strongEntityTag)

                server.entityTagOverride = { path, _ ->
                    if (path == "/left/file.bin") currentTag else "\"directory\""
                }
                server.requests.clear()
                val currentCallbacks = Callbacks()
                SyncScanner.scan(server.leftPath, currentCallbacks, SyncSide.LEFT,
                    SyncDigestCache(server.leftPath, initialCallbacks.cacheState))

                assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/left/file.bin" })
                assertFalse(currentCallbacks.cacheState!!.files.containsKey("file.bin"))
            }
        }
    }

    @Test fun tagChangeAfterInventoryInvalidatesBeforeContentRead() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes("same".toByteArray())
            assertTrue(file.setLastModified(0L))
            var currentTag = "\"before\""
            server.entityTagOverride = { path, _ ->
                if (path == "/left/file.bin") currentTag else "\"directory\""
            }
            val initialCallbacks = Callbacks()
            SyncScanner.scan(server.leftPath, initialCallbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))
            server.requests.clear()
            var changed = false
            val callbacks = Callbacks(onProgressCallback = { progress ->
                if (!changed && progress.stage == SyncScanStage.CHECKING) {
                    currentTag = "\"after-inventory\""
                    changed = true
                }
            })

            scanFailure { SyncScanner.scan(server.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, initialCallbacks.cacheState)) }

            assertTrue(changed)
            assertEquals(0, server.requests.count { it.method == "GET" })
            assertNull(callbacks.cacheState)
        }
    }

    @Test fun tagChangeWhileHashingFailsWithoutPublishingCache() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes(ByteArray(128 * 1024) { 7 })
            assertTrue(file.setLastModified(0L))
            var currentTag = "\"during-hash-before\""
            server.entityTagOverride = { path, _ ->
                if (path == "/left/file.bin") currentTag else "\"directory\""
            }
            var changed = false
            val callbacks = Callbacks(onProgressCallback = { progress ->
                if (!changed && progress.checkedBytes > 0) {
                    currentTag = "\"during-hash-after\""
                    changed = true
                }
            })

            scanFailure { SyncScanner.scan(server.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null)) }

            assertTrue(changed)
            assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/left/file.bin" })
            assertNull(callbacks.cacheState)
        }
    }

    @Test fun tagChangeBeforeDirectoryExitSnapshotFailsWithoutPublishingCache() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes("same".toByteArray())
            assertTrue(file.setLastModified(0L))
            var currentTag = "\"before-exit\""
            server.entityTagOverride = { path, _ ->
                if (path == "/left/file.bin") currentTag else "\"directory\""
            }
            var rootSnapshots = 0
            server.onRequest = { request ->
                if (request.method == "PROPFIND" && request.path == "/left" && request.depth == "1" &&
                    ++rootSnapshots == 3
                ) {
                    currentTag = "\"after-hash\""
                }
            }
            val callbacks = Callbacks()

            scanFailure { SyncScanner.scan(server.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null)) }

            assertEquals(3, rootSnapshots)
            assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/left/file.bin" })
            assertNull(callbacks.cacheState)
        }
    }

    @Test fun duplicateMatchingEntityTagPropertiesAreNotTrusted() {
        assertDuplicateEntityTagsAreNotTrusted(useDifferentTag = false)
    }

    @Test fun duplicateConflictingEntityTagPropertiesAreNotTrusted() {
        assertDuplicateEntityTagsAreNotTrusted(useDifferentTag = true)
    }

    @Test fun hashPostcheckBypassesAReseededUiMetadataCache() {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            val file = server.left.resolve("file.bin")
            file.writeBytes("same".toByteArray())
            assertTrue(file.setLastModified(0L))
            var currentTag = "\"before-hash\""
            server.entityTagOverride = { path, _ ->
                if (path == "/left/file.bin") currentTag else "\"directory\""
            }
            val path = server.leftPath.resolve("file.bin") as WebDavPath
            val initialAttributes = WebDavDirectorySnapshot.readFreshFileAttributes(path)
            var cacheSeeded = false
            var requestsBeforePostcheck = -1

            try {
                SyncScanner.hashFile(path, initialAttributes, Callbacks(), onBytes = {
                    if (!cacheSeeded) {
                        Client.findCollectionMembers(server.leftPath as Client.Path)
                        currentTag = "\"after-hash-started\""
                        cacheSeeded = true
                        requestsBeforePostcheck = server.requests.count { request ->
                            request.method == "PROPFIND" && request.path == "/left/file.bin" && request.depth == "0"
                        }
                    }
                })
                throw AssertionError("Expected the changed entity tag to fail the post-hash check")
            } catch (_: IOException) {
            }

            assertTrue(cacheSeeded)
            val requestsAfterHash = server.requests.count {
                it.method == "PROPFIND" && it.path == "/left/file.bin" && it.depth == "0"
            }
            assertEquals(requestsBeforePostcheck + 1, requestsAfterHash)
            assertEquals("\"before-hash\"", Client.findProperties(path, true).strongEntityTag?.rawValue)
            assertEquals(requestsAfterHash, server.requests.count {
                it.method == "PROPFIND" && it.path == "/left/file.bin" && it.depth == "0"
            })
        }
    }

    private fun assertDuplicateEntityTagsAreNotTrusted(useDifferentTag: Boolean) {
        SyncDavTestServer(emitEntityTags = true).use { server ->
            server.left.resolve("file.bin").writeText("content")
            server.transformPropfindResponse = { _, body ->
                val xml = body.toString(Charsets.UTF_8)
                val tagPattern = Regex("<d:getetag>(.*?)</d:getetag>")
                tagPattern.replace(xml) { match ->
                    val duplicateValue = if (useDifferentTag) "\"other-tag\"" else match.groupValues[1]
                    "${match.value}<d:getetag>$duplicateValue</d:getetag>"
                }.toByteArray(Charsets.UTF_8)
            }

            val callbacks = Callbacks()
            SyncScanner.scan(server.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(server.leftPath, null))

            assertNull(callbacks.cacheState!!.files.getValue("file.bin").strongEntityTag)
            assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/left/file.bin" })
        }
    }

    private fun scanFailure(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected the changed WebDAV entity tag to invalidate the scan")
        } catch (_: SyncPathFailure) {
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private class Callbacks(
        private val onProgressCallback: (SyncScanProgress) -> Unit = {}
    ) : SyncCallbacks {
        var cacheState: SyncDigestCacheState? = null

        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long,
                                totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) { cacheState = state }
        override fun onScanProgress(progress: SyncScanProgress) = onProgressCallback.invoke(progress)
    }
}
