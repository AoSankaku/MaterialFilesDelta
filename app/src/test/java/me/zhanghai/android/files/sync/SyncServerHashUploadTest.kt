/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.security.MessageDigest
import java8.nio.file.Files
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.TestFileSystemProvider
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncServerHashUploadTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun verifiedStageSkipsOnlyItsReadbackAndPreservesTargetAndBackupChecks() {
        server().use { fixture ->
            fixture.left.resolve("file.txt").writeText("NEW")
            fixture.right.resolve("file.txt").writeText("OLD")
            var published = false
            var publishedTargetChecks = 0
            fixture.onRequest = { request ->
                if (request.method == "MOVE" && request.path.endsWith(".stage")) published = true
                if (published && request.method == "GET" && request.path == "${fixture.davRoot}/right/file.txt") {
                    publishedTargetChecks++
                }
            }
            val result = run(fixture, mapOf("file.txt" to entry("OLD")))
            assertEquals(SyncStatus.COMPLETE, result.status)
            assertEquals("NEW", fixture.right.resolve("file.txt").readText())
            assertEquals(0, stageGets(fixture))
            assertEquals(2, publishedTargetChecks)
            assertTrue(gets(fixture).count { it.path.endsWith(".backup") } >= 2)
            assertTrue(fixture.requests.any { it.method == "PUT" && it.requestedHash == "sha256" })
        }
    }

    @Test fun absentMalformedDuplicateOrUntrustedChecksumsUseFullStageReadback() {
        for (mode in listOf("missing", "malformed", "duplicate", "stored")) {
            server().use { fixture ->
                fixture.left.resolve("file.txt").writeText("NEW")
                fixture.transformPutHeaders = { _, headers ->
                    headers.toMutableMap().apply {
                        when (mode) {
                            "missing" -> remove("X-Hash-SHA256")
                            "malformed" -> put("X-Hash-SHA256", listOf("not-a-sha256"))
                            "duplicate" -> put("X-Hash-SHA256", listOf("0".repeat(64), entry("NEW").digest))
                            "stored" -> {
                                remove("X-Hash-SHA256")
                                put("OC-Checksum", listOf("SHA256:${entry("NEW").digest}"))
                            }
                        }
                    }
                }
                assertEquals(mode, SyncStatus.COMPLETE, run(fixture).status)
                assertEquals(mode, 1, stageGets(fixture))
            }
        }
    }

    @Test fun matchingOcEtagAndUppercaseComputedHashCanVerifyTheStage() {
        for (ocOnly in listOf(true, false)) {
            server().use { fixture ->
                fixture.left.resolve("file.txt").writeText("NEW")
                fixture.transformPutHeaders = { _, headers ->
                    headers.toMutableMap().apply {
                        put("OC-Etag", getValue("ETag"))
                        if (ocOnly) remove("ETag")
                        put("X-Hash-SHA256", getValue("X-Hash-SHA256").map { it.uppercase() })
                    }
                }
                assertEquals(SyncStatus.COMPLETE, run(fixture).status)
                assertEquals(0, stageGets(fixture))
                assertEquals("NEW", fixture.right.resolve("file.txt").readText())
            }
        }
    }

    @Test fun missingWeakOrConflictingReceiptVersionUsesFullStageReadback() {
        for (mode in listOf("missing", "weak", "conflicting", "duplicate")) {
            server().use { fixture ->
                fixture.left.resolve("file.txt").writeText("NEW")
                fixture.transformPutHeaders = { _, headers ->
                    headers.toMutableMap().apply {
                        when (mode) {
                            "missing" -> remove("ETag")
                            "weak" -> put("ETag", listOf("W/${getValue("ETag").single()}"))
                            "conflicting" -> put("OC-Etag", listOf("\"other-version\""))
                            "duplicate" -> put("ETag", getValue("ETag") + getValue("ETag"))
                        }
                    }
                }
                assertEquals(mode, SyncStatus.COMPLETE, run(fixture).status)
                assertEquals(mode, 1, stageGets(fixture))
            }
        }
    }

    @Test fun incorrectComputedHashFailsBeforePublishingEvenWithoutAnEtag() {
        server().use { fixture ->
            fixture.left.resolve("file.txt").writeText("NEW")
            fixture.right.resolve("file.txt").writeText("OLD")
            fixture.transformPutHeaders = { _, headers ->
                headers.toMutableMap().apply {
                    put("X-Hash-SHA256", listOf("0".repeat(64)))
                    remove("ETag")
                }
            }
            val result = run(fixture, mapOf("file.txt" to entry("OLD")))
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals("OLD", fixture.right.resolve("file.txt").readText())
            assertFalse(fixture.requests.any { it.method == "MOVE" })
            assertTrue(fixture.right.listFiles()!!.any { it.name.endsWith(".stage") })
        }
    }

    @Test fun stageMutationAfterReceiptCannotPublishUsingAnOldVersionProof() {
        server().use { fixture ->
            fixture.left.resolve("file.txt").writeText("NEW")
            fixture.right.resolve("file.txt").writeText("OLD")
            fixture.transformPutHeaders = { request, headers ->
                if (request.path.endsWith(".stage")) {
                    val stage = fixture.right.listFiles()!!.single { it.name.endsWith(".stage") }
                    val modified = stage.lastModified()
                    stage.writeText("BAD")
                    assertTrue(stage.setLastModified(modified))
                }
                headers
            }
            val result = run(fixture, mapOf("file.txt" to entry("OLD")))
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("OLD", fixture.right.resolve("file.txt").readText())
            assertFalse(fixture.requests.any { it.method == "MOVE" })
            assertEquals(1, stageGets(fixture))
        }
    }

    @Test fun finalChangedTargetIsHashedEvenIfTheServerReusesAnEtag() {
        server().use { fixture ->
            fixture.left.resolve("file.txt").writeText("NEW")
            fixture.entityTagOverride = { _, _ -> "\"fixed-version\"" }
            var changed = false
            val callbacks = object : Callbacks() {
                override fun onLog(event: String, relativePath: String, details: String, flush: Boolean) {
                    if (!changed && event == "PHASE" && JSONObject(details).optString("stage") == "recheck_right") {
                        val target = fixture.right.resolve("file.txt")
                        val modified = target.lastModified()
                        target.writeText("BAD")
                        assertTrue(target.setLastModified(modified))
                        changed = true
                    }
                }
            }
            val result = run(fixture, callbacks = callbacks)
            assertTrue(changed)
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals(0, stageGets(fixture))
        }
    }

    @Test fun ordinaryWebDavSyncAndBrowserUploadsDoNotRequestServerHashing() {
        SyncDavTestServer(emitEntityTags = true, computeUploadSha256 = true).use { fixture ->
            fixture.left.resolve("file.txt").writeText("NEW")
            assertEquals(SyncStatus.COMPLETE, run(fixture).status)
            assertEquals(1, stageGets(fixture))
            assertTrue(fixture.requests.filter { it.method == "PUT" }.all { it.requestedHash == null })
        }
        server().use { fixture ->
            Files.newOutputStream(fixture.rightPath.resolve("manual.txt"),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { it.write("NEW".toByteArray()) }
            assertEquals(null, fixture.requests.single { it.method == "PUT" }.requestedHash)
        }
    }

    private fun server() = SyncDavTestServer(emitEntityTags = true, computeUploadSha256 = true, nextcloudLayout = true)
    private fun run(fixture: SyncDavTestServer, baseline: Map<String, SyncEntry> = emptyMap(),
                    callbacks: SyncCallbacks = Callbacks()) =
        SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, baseline, null, callbacks)
    private fun gets(fixture: SyncDavTestServer) = fixture.requests.filter { it.method == "GET" }
    private fun stageGets(fixture: SyncDavTestServer) = gets(fixture).count { it.path.endsWith(".stage") }
    private fun entry(text: String) = SyncEntry(false, text.toByteArray().size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) })
    private open class Callbacks : SyncCallbacks {
        override val loggingEnabled = true
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
