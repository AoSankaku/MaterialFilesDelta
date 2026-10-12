/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Client
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncDavScanSnapshotTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun checkingUsesFreshDirectorySnapshotBeforeTrustingCachedDigest() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("cached.txt").writeText("cached")
            val warmCallbacks = RecordingCallbacks()
            SyncScanner.scan(fixture.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val cacheState = warmCallbacks.cacheState
            assertNotNull(cacheState)

            fixture.requests.clear()
            var changed = false
            val scanCallbacks = RecordingCallbacks(onProgress = { progress ->
                if (!changed && progress.stage == SyncScanStage.CHECKING && !progress.finished) {
                    fixture.left.resolve("new.txt").writeText("new")
                    changed = true
                }
            })

            val failure = scanFailure {
                SyncScanner.scan(fixture.leftPath, scanCallbacks, SyncSide.LEFT,
                    SyncDigestCache(fixture.leftPath, cacheState))
            }

            assertTrue(changed)
            assertTrue(failure.cause is java.io.IOException)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
            assertEquals(null, scanCallbacks.cacheState)
            assertFalse(scanCallbacks.progress.any { it.finished })
            assertTrue(fixture.requests.any { it.method == "PROPFIND" && it.path == "/left" && it.depth == "1" })
        }
    }

    @Test fun missingSelfResponseFailsClosed() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("file.txt").writeText("contents")
            fixture.transformPropfindResponse = { request, body ->
                if (request.path == "/left" && request.depth == "1") {
                    body.withResponses { href, response -> if (href == "/left/") "" else response }
                } else body
            }

            val failure = scanFailure { SyncScanner.scan(fixture.leftPath, RecordingCallbacks()) }

            assertEquals("", failure.relativePath)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
        }
    }

    @Test fun duplicateSelfResponseFailsClosed() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("file.txt").writeText("contents")
            fixture.transformPropfindResponse = { request, body ->
                if (request.path == "/left" && request.depth == "1") {
                    body.withResponses { href, response -> if (href == "/left/") response + response else response }
                } else body
            }

            val failure = scanFailure { SyncScanner.scan(fixture.leftPath, RecordingCallbacks()) }

            assertEquals("", failure.relativePath)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
        }
    }

    @Test fun duplicateMemberResponseFailsClosed() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("file.txt").writeText("contents")
            fixture.transformPropfindResponse = { request, body ->
                if (request.path == "/left" && request.depth == "1") {
                    body.withResponses { href, response ->
                        if (href == "/left/file.txt") response + response else response
                    }
                } else body
            }

            val failure = scanFailure { SyncScanner.scan(fixture.leftPath, RecordingCallbacks()) }

            assertEquals("", failure.relativePath)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
        }
    }

    @Test fun failedMemberPropertyResponsesAreNotTreatedAsMissingEntries() {
        for (status in listOf("403 Forbidden", "404 Not Found")) {
            SyncDavTestServer().use { fixture ->
                fixture.left.resolve("file.txt").writeText("contents")
                fixture.transformPropfindResponse = { request, body ->
                    if (request.path == "/left" && request.depth == "1") {
                        body.withResponses { href, response ->
                            if (href == "/left/file.txt") {
                                response.replace("HTTP/1.1 200 OK", "HTTP/1.1 $status")
                            } else response
                        }
                    } else body
                }

                val failure = scanFailure { SyncScanner.scan(fixture.leftPath, RecordingCallbacks()) }

                assertEquals("", failure.relativePath)
                assertEquals(0, fixture.requests.count { it.method == "GET" })
            }
        }
    }

    @Test fun missingLastModifiedAtEveryDepthUsesEpochAndPrunesDigestCache() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("file.txt")
            file.writeText("contents")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val warmCallbacks = RecordingCallbacks()
            SyncScanner.scan(fixture.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val initialCache = warmCallbacks.cacheState
            assertNotNull(initialCache)
            assertTrue(initialCache!!.files.containsKey("file.txt"))

            fixture.requests.clear()
            fixture.transformPropfindResponse = { request, body ->
                if ((request.path == "/left" && request.depth == "1") ||
                    (request.path == "/left/file.txt" && request.depth == "0")
                ) {
                    body.withResponses { href, response ->
                        if (href == "/left/file.txt") {
                            response.replace(Regex("<d:getlastmodified>.*?</d:getlastmodified>"), "")
                        } else response
                    }
                } else body
            }
            val callbacks = RecordingCallbacks()

            val result = SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, initialCache))

            assertEquals("contents".length.toLong(), result.getValue("file.txt").size)
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/file.txt" })
            assertFalse(callbacks.cacheState!!.files.containsKey("file.txt"))
        }
    }

    @Test fun missingSnapshotLastModifiedUsesFreshLeafAttributesForHashing() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("file.txt")
            file.writeText("contents")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val warmCallbacks = RecordingCallbacks()
            SyncScanner.scan(fixture.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val initialCache = warmCallbacks.cacheState
            assertNotNull(initialCache)

            fixture.requests.clear()
            fixture.transformPropfindResponse = { request, body ->
                if (request.path == "/left" && request.depth == "1") {
                    body.withResponses { href, response ->
                        if (href == "/left/file.txt") {
                            response.replace(Regex("<d:getlastmodified>.*?</d:getlastmodified>"), "")
                        } else response
                    }
                } else body
            }
            val callbacks = RecordingCallbacks()

            val result = SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, initialCache))

            assertEquals("contents".length.toLong(), result.getValue("file.txt").size)
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/file.txt" })
            assertFalse(callbacks.cacheState!!.files.containsKey("file.txt"))
        }
    }

    @Test fun missingSnapshotLastModifiedDoesNotConsumeUiCacheSeededDuringHash() {
        SyncDavTestServer().use { fixture ->
            val file = fixture.left.resolve("file.txt")
            file.writeText("contents")
            assertTrue(file.setLastModified(1_700_000_000_000L))
            val warmCallbacks = RecordingCallbacks()
            SyncScanner.scan(fixture.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val initialCache = warmCallbacks.cacheState
            assertNotNull(initialCache)

            fixture.requests.clear()
            fixture.transformPropfindResponse = { request, body ->
                if (request.path == "/left" && request.depth == "1") {
                    body.withResponses { href, response ->
                        if (href == "/left/file.txt") {
                            response.replace(Regex("<d:getlastmodified>.*?</d:getlastmodified>"), "")
                        } else response
                    }
                } else body
            }
            val clientLeftPath = fixture.leftPath as Client.Path
            val filePath = clientLeftPath.resolve("file.txt")
            var uiMembers: List<Client.Path>? = null
            val callbacks = RecordingCallbacks(onProgress = { progress ->
                if (progress.checkedBytes > 0 && uiMembers == null) {
                    uiMembers = Client.findCollectionMembers(clientLeftPath)
                }
            })

            val result = SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, initialCache))

            assertEquals("contents".length.toLong(), result.getValue("file.txt").size)
            assertEquals(1, fixture.requests.count { it.method == "GET" && it.path == "/left/file.txt" })
            assertFalse(callbacks.cacheState!!.files.containsKey("file.txt"))
            assertNotNull(uiMembers)
            assertTrue(uiMembers!!.contains(filePath))
            val leafRequestsBeforeCacheProbe = fixture.requests.count {
                it.method == "PROPFIND" && it.path == "/left/file.txt" && it.depth == "0"
            }
            Client.findProperties(filePath, noFollowLinks = true)
            assertEquals(leafRequestsBeforeCacheProbe, fixture.requests.count {
                it.method == "PROPFIND" && it.path == "/left/file.txt" && it.depth == "0"
            })
        }
    }

    @Test fun optionalCreationDatePropstatNotFoundDoesNotRejectMember() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("file.txt").writeText("contents")
            fixture.transformPropfindResponse = { request, body ->
                if (request.path == "/left" && request.depth == "1") {
                    body.withResponses { href, response ->
                        if (href == "/left/file.txt") {
                            val withoutCreationDate = response.replace(
                                Regex("<d:creationdate>.*?</d:creationdate>"), ""
                            )
                            withoutCreationDate.replace(
                                "</d:propstat></d:response>",
                                "</d:propstat><d:propstat><d:prop><d:creationdate/></d:prop>" +
                                    "<d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"
                            )
                        } else response
                    }
                } else body
            }

            val result = SyncScanner.scan(fixture.leftPath, RecordingCallbacks())

            assertEquals("contents".length.toLong(), result.getValue("file.txt").size)
        }
    }

    @Test fun folderResourceTypeMayContainAdditionalTypes() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("folder").mkdir()
            fixture.transformPropfindResponse = { request, body ->
                if (request.depth == "1") {
                    body.withResponses { href, response ->
                        if (href == "/left/folder/") {
                            response.replace("<d:collection/>",
                                "<d:collection/><x:custom xmlns:x=\"urn:example\"/>")
                        } else response
                    }
                } else body
            }

            val result = SyncScanner.scan(fixture.leftPath, RecordingCallbacks())

            assertTrue(result.getValue("folder").directory)
        }
    }

    @Test fun hrefMatchingUsesDecodedSegmentsForEscapedAndUnicodeNames() {
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve("a.txt").writeText("ascii")
            fixture.left.resolve("日本語.txt").writeText("unicode")
            fixture.transformPropfindResponse = { request, body ->
                if (request.depth == "1") {
                    body.withResponses { href, response ->
                        when {
                            href == "/left/a.txt" -> response.replace(
                                "<d:href>/left/a.txt</d:href>", "<d:href>/left/%61.txt</d:href>"
                            )
                            href.contains("%", ignoreCase = true) && href.endsWith(".txt") ->
                                response.replace(Regex("%[0-9A-Fa-f]{2}")) { it.value.lowercase() }
                            else -> response
                        }
                    }
                } else body
            }

            val result = SyncScanner.scan(fixture.leftPath, RecordingCallbacks())

            assertTrue(result.containsKey("a.txt"))
            assertTrue(result.containsKey("日本語.txt"))
        }
    }

    @Test fun additionBeforeDirectoryExitSnapshotInvalidatesScanAndCache() {
        SyncDavTestServer().use { fixture ->
            val nested = fixture.left.resolve("nested").apply { mkdir() }
            nested.resolve("captured.txt").writeText("captured")
            assertTrue(nested.resolve("captured.txt").setLastModified(1_700_000_000_000L))
            val warmCallbacks = RecordingCallbacks()
            SyncScanner.scan(fixture.leftPath, warmCallbacks, SyncSide.LEFT,
                SyncDigestCache(fixture.leftPath, null))
            val cacheState = warmCallbacks.cacheState
            assertNotNull(cacheState)

            fixture.requests.clear()
            var nestedListings = 0
            fixture.onRequest = { request ->
                if (request.method == "PROPFIND" && request.path == "/left/nested" && request.depth == "1") {
                    nestedListings++
                    if (nestedListings == 3) nested.resolve("added.txt").writeText("added")
                }
            }
            val callbacks = RecordingCallbacks()

            val failure = scanFailure {
                SyncScanner.scan(fixture.leftPath, callbacks, SyncSide.LEFT,
                    SyncDigestCache(fixture.leftPath, cacheState))
            }

            assertEquals("nested", failure.relativePath)
            assertEquals(3, nestedListings)
            assertTrue(nested.resolve("added.txt").exists())
            assertEquals(null, callbacks.cacheState)
            assertFalse(callbacks.progress.any { it.finished })
        }
    }

    private fun scanFailure(block: () -> Unit): SyncPathFailure {
        try {
            block()
            throw AssertionError("Expected the WebDAV snapshot to be rejected")
        } catch (exception: SyncPathFailure) {
            return exception
        }
    }

    private fun ByteArray.withResponses(transform: (href: String, response: String) -> String): ByteArray {
        val text = toString(Charsets.UTF_8)
        val responsePattern = Regex("<d:response>.*?</d:response>", RegexOption.DOT_MATCHES_ALL)
        val hrefPattern = Regex("<d:href>(.*?)</d:href>", RegexOption.DOT_MATCHES_ALL)
        val updated = responsePattern.replace(text) { match ->
            val response = match.value
            val href = hrefPattern.find(response)?.groupValues?.get(1)
                ?: throw AssertionError("Fixture response has no href")
            transform(href, response)
        }
        return updated.toByteArray(Charsets.UTF_8)
    }

    private class RecordingCallbacks(
        private val onProgress: (SyncScanProgress) -> Unit = {}
    ) : SyncCallbacks {
        var cacheState: SyncDigestCacheState? = null
        val progress = mutableListOf<SyncScanProgress>()

        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long,
                                totalBytes: Long) = Unit
        override fun onScanProgress(progress: SyncScanProgress) {
            this.progress += progress
            onProgress(progress)
        }
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) {
            cacheState = state
        }
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
