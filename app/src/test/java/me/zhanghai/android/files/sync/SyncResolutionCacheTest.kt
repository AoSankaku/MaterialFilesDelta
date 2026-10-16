/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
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
class SyncResolutionCacheTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun resolutionVerificationRetainsFreshDigestsForTheFollowingOrdinaryRun() {
        SyncDavTestServer().use { fixture ->
            createFiles(fixture)
            val warmed = Callbacks()
            val comparison = scan(fixture, warmed).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("song.mp3" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left,
                comparison.right, comparison.baseline, resolution, comparison.identity)
            val verified = Callbacks()
            val resolved = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, verified, warmed.states, resolution)
            assertEquals(SyncStatus.COMPLETE, resolved.status)
            assertTrue("Reviewed files still require fresh reads", fixture.requests.any {
                it.method == "GET" && it.path == "/left/song.mp3" })
            fixture.requests.clear()

            val next = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                resolved.baseline, null, Callbacks(), verified.states)
            assertEquals(SyncStatus.COMPLETE, next.status)
            assertTrue(next.plan.operations.isEmpty())
            assertFalse("Verified metadata digests must survive review for later ordinary checks",
                fixture.requests.any { it.method == "GET" && it.path.endsWith("/other.mp3") })
        }
    }

    @Test fun selectedSubtreeIsReadAgainEvenWithAnUnchangedStrongTag() {
        SyncDavTestServer(emitEntityTags = true).use { fixture ->
            fixture.entityTagOverride = { _, _ -> "\"stable-test-etag\"" }
            fixture.left.resolve("album").mkdir()
            fixture.right.resolve("album").writeText("file")
            fixture.left.resolve("album/song.mp3").writeText("left")
            val warmed = Callbacks()
            val comparison = scan(fixture, warmed).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("album" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left,
                comparison.right, comparison.baseline, resolution, comparison.identity)
            val song = fixture.left.resolve("album/song.mp3")
            val modified = song.lastModified()
            song.writeText("edit")
            assertTrue(song.setLastModified(modified))
            fixture.refresh(fixture.leftPath.resolve("album/song.mp3"))
            fixture.requests.clear()

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, Callbacks(), warmed.states, resolution)

            assertEquals(SyncStatus.CONFLICT, result.status)
            assertEquals("resolution_stale", result.detail)
            assertTrue(fixture.requests.any { it.method == "GET" && it.path == "/left/album/song.mp3" })
            assertEquals("file", fixture.right.resolve("album").readText())
            assertNoWrites(fixture)
        }
    }

    @Test fun unrelatedMetadataOnlyCacheCannotHideSameSizeEditDuringApproval() {
        SyncDavTestServer().use { fixture ->
            createFiles(fixture)
            val warmed = Callbacks()
            val comparison = scan(fixture, warmed).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("song.mp3" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left,
                comparison.right, comparison.baseline, resolution, comparison.identity)
            val other = fixture.right.resolve("other.mp3")
            val modified = other.lastModified()
            other.writeText("edit")
            assertTrue(other.setLastModified(modified))
            fixture.refresh(fixture.rightPath.resolve("other.mp3"))
            fixture.requests.clear()

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, Callbacks(), warmed.states, resolution)

            assertEquals(SyncStatus.CONFLICT, result.status)
            assertEquals("resolution_stale", result.detail)
            assertEquals("rght", fixture.right.resolve("song.mp3").readText())
            assertNoWrites(fixture)
        }
    }

    @Test fun metadataOnlyEntryAddedDuringApprovalScanIsNotReusedInFinalScan() {
        SyncDavTestServer().use { fixture ->
            createFiles(fixture)
            val warmed = Callbacks()
            val comparison = scan(fixture, warmed).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint,
                mapOf("song.mp3" to SyncSide.LEFT))
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left,
                comparison.right, comparison.baseline, resolution, comparison.identity)
            val callbacks = object : Callbacks() {
                override fun onOperation(operation: SyncOperation) {
                    val other = fixture.left.resolve("other.mp3")
                    val modified = other.lastModified()
                    other.writeText("edit")
                    assertTrue(other.setLastModified(modified))
                    fixture.refresh(fixture.leftPath.resolve("other.mp3"))
                }
            }

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, callbacks, warmed.states, resolution)

            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("plan_changed", result.detail)
            assertEquals(setOf("song.mp3"), result.baseline.keys)
            assertEquals("left", fixture.right.resolve("song.mp3").readText())
            assertEquals("same", fixture.right.resolve("other.mp3").readText())
        }
    }

    @Test fun decomposedChoiceExcludesComposedNextcloudTargetFromCache() {
        val decomposed = "ほ\u3099くら.mp3"
        val composed = java.text.Normalizer.normalize(decomposed, java.text.Normalizer.Form.NFC)
        SyncDavTestServer(emitEntityTags = true).use { local ->
            SyncDavTestServer(emitEntityTags = true, nextcloudLayout = true, normalizeNfcLookup = true).use { cloud ->
                cloud.entityTagOverride = { _, _ -> "\"stable-test-etag\"" }
                local.left.resolve(decomposed).writeText("left")
                cloud.right.resolve(composed).writeText("rght")
                val warmed = Callbacks()
                val comparison = SyncRunner.run(local.leftPath, cloud.rightPath, SyncMode.TWO_WAY,
                    emptyMap(), null, warmed, emptyMap()).comparison!!
                val resolution = SyncResolution(comparison.originalPlanFingerprint,
                    mapOf(decomposed to SyncSide.LEFT))
                val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left,
                    comparison.right, comparison.baseline, resolution, comparison.identity)
                val target = cloud.right.resolve(composed)
                val modified = target.lastModified()
                target.writeText("edit")
                assertTrue(target.setLastModified(modified))
                cloud.refresh(cloud.rightPath.resolve(composed))
                cloud.requests.clear()

                val result = SyncRunner.run(local.leftPath, cloud.rightPath, SyncMode.TWO_WAY,
                    emptyMap(), preview.fingerprint, Callbacks(), warmed.states, resolution)

                assertEquals(SyncStatus.CONFLICT, result.status)
                assertEquals("resolution_stale", result.detail)
                assertEquals("edit", target.readText())
                assertNoWrites(cloud)
            }
        }
    }

    @Test fun mirrorResolutionStillReadsAllContentsWithStrongTags() {
        SyncDavTestServer(emitEntityTags = true).use { fixture ->
            createFiles(fixture)
            val warmed = Callbacks()
            val comparison = scan(fixture, warmed).comparison!!
            val resolution = SyncResolution(comparison.originalPlanFingerprint, mirrorSide = SyncSide.LEFT)
            val preview = SyncPlanner.resolve(SyncMode.TWO_WAY, comparison.left,
                comparison.right, comparison.baseline, resolution, comparison.identity)
            fixture.requests.clear()

            val result = SyncRunner.run(fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY,
                emptyMap(), preview.fingerprint, Callbacks(), warmed.states, resolution)

            assertEquals(SyncStatus.COMPLETE, result.status)
            assertTrue(fixture.requests.any { it.method == "GET" && it.path == "/left/other.mp3" })
            assertTrue(fixture.requests.any { it.method == "GET" && it.path == "/right/other.mp3" })
        }
    }

    private fun createFiles(fixture: SyncDavTestServer) {
        fixture.left.resolve("song.mp3").writeText("left")
        fixture.right.resolve("song.mp3").writeText("rght")
        fixture.left.resolve("other.mp3").writeText("same")
        fixture.right.resolve("other.mp3").writeText("same")
    }

    private fun scan(fixture: SyncDavTestServer, callbacks: Callbacks) = SyncRunner.run(
        fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY, emptyMap(), null, callbacks,
        emptyMap()
    )

    private fun assertNoWrites(fixture: SyncDavTestServer) {
        assertFalse(fixture.requests.any { it.method in setOf("PUT", "MOVE", "DELETE", "MKCOL") })
    }

    private open class Callbacks : SyncCallbacks {
        val states = mutableMapOf<SyncSide, SyncDigestCacheState>()
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        override fun onScanCache(side: SyncSide, state: SyncDigestCacheState) { states[side] = state }
    }
}
