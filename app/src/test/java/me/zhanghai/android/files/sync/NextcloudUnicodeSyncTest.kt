/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.security.MessageDigest
import java.text.Normalizer
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
                    SyncMode.ONE_WAY, mapOf(composedName to entry("same content")), null, Callbacks()
                )

                assertEquals("detail=${result.detail}, failure=${result.failure}",
                    SyncStatus.COMPLETE, result.status)
                assertTrue(result.plan.operations.isEmpty())
                assertEquals("same content", nextcloudServer.right.resolve(composedName).readText())
                assertFalse(nextcloudServer.requests.any { it.method in MUTATING_METHODS })
            }
        }
    }

    @Test fun decomposedDirectoryCopiesOnceAndNextcloudDeletionUsesComposedBaseline() {
        val decomposedDirectory = "ほ\u3099くら"
        val composedDirectory = Normalizer.normalize(decomposedDirectory, Normalizer.Form.NFC)
        val decomposedName = "$decomposedDirectory/file.txt"
        val composedName = "$composedDirectory/file.txt"
        SyncDavTestServer().use { spellingPreservingServer ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
                spellingPreservingServer.left.resolve(decomposedDirectory).mkdir()
                spellingPreservingServer.left.resolve(decomposedName).writeText("initial")

                val first = run(spellingPreservingServer, nextcloudServer, SyncMode.TWO_WAY, emptyMap())

                assertEquals("detail=${first.detail}, failure=${first.failure}", SyncStatus.COMPLETE, first.status)
                assertEquals("initial", nextcloudServer.right.resolve(composedName).readText())
                assertTrue(nextcloudServer.right.resolve(composedDirectory).isDirectory)
                assertEquals(setOf(decomposedDirectory, decomposedName), first.baseline.keys)
                assertTrue(nextcloudServer.requests.any { it.method == "PUT" })

                nextcloudServer.requests.clear()
                val second = run(spellingPreservingServer, nextcloudServer, SyncMode.TWO_WAY, first.baseline)

                assertEquals("detail=${second.detail}, failure=${second.failure}", SyncStatus.COMPLETE, second.status)
                assertTrue(second.plan.operations.isEmpty())
                assertEquals("initial", nextcloudServer.right.resolve(composedName).readText())
                assertFalse(nextcloudServer.requests.any { it.method in MUTATING_METHODS })
            }
        }
    }

    @Test fun legacyComposedBaselinePropagatesNextcloudDeletionToDecomposedLocalPath() {
        val decomposedName = "ほ\u3099くら.txt"
        val composedName = Normalizer.normalize(decomposedName, Normalizer.Form.NFC)
        SyncDavTestServer().use { spellingPreservingServer ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
                spellingPreservingServer.left.resolve(decomposedName).writeText("same content")
                nextcloudServer.right.resolve(composedName).writeText("same content")
                val legacyBaseline = mapOf(composedName to entry("same content"))
                nextcloudServer.delete(nextcloudServer.rightPath.resolve(composedName))

                val result = run(
                    spellingPreservingServer, nextcloudServer, SyncMode.TWO_WAY, legacyBaseline
                )

                assertEquals("detail=${result.detail}, failure=${result.failure}",
                    SyncStatus.DELETION_REVIEW, result.status)
                assertEquals(listOf(SyncOperationKind.DELETE), result.plan.operations.map { it.kind })
                assertEquals(SyncSide.LEFT, result.plan.operations.single().side)
                assertTrue(spellingPreservingServer.left.resolve(decomposedName).exists())
                val approved = SyncRunner.run(
                    spellingPreservingServer.leftPath,
                    nextcloudServer.rightPath,
                    SyncMode.TWO_WAY,
                    legacyBaseline,
                    result.plan.fingerprint,
                    Callbacks()
                )
                assertEquals("detail=${approved.detail}, failure=${approved.failure}",
                    SyncStatus.COMPLETE, approved.status)
                assertFalse(spellingPreservingServer.left.resolve(decomposedName).exists())
                assertFalse(nextcloudServer.right.resolve(composedName).exists())
            }
        }
    }

    @Test fun updatesFlowBothWaysAcrossComposedNextcloudAndDecomposedLocalNames() {
        val decomposedName = "ほ\u3099くら.txt"
        val composedName = Normalizer.normalize(decomposedName, Normalizer.Form.NFC)
        SyncDavTestServer().use { spellingPreservingServer ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
                spellingPreservingServer.left.resolve(decomposedName).writeText("same")
                nextcloudServer.right.resolve(composedName).writeText("same")
                val baseline = mapOf(composedName to entry("same"))

                nextcloudServer.right.resolve(composedName).writeText("remote edit")
                nextcloudServer.refresh(nextcloudServer.rightPath.resolve(composedName))
                val fromNextcloud = run(
                    spellingPreservingServer, nextcloudServer, SyncMode.TWO_WAY, baseline
                )
                assertEquals("detail=${fromNextcloud.detail}, failure=${fromNextcloud.failure}",
                    SyncStatus.COMPLETE, fromNextcloud.status)
                assertEquals(SyncSide.RIGHT, fromNextcloud.plan.operations.single().sourceSide)
                assertEquals("remote edit", spellingPreservingServer.left.resolve(decomposedName).readText())
                assertEquals(setOf(decomposedName), fromNextcloud.baseline.keys)

                spellingPreservingServer.left.resolve(decomposedName).writeText("local edit")
                val fromLocal = run(
                    spellingPreservingServer, nextcloudServer, SyncMode.TWO_WAY, fromNextcloud.baseline
                )
                assertEquals("detail=${fromLocal.detail}, failure=${fromLocal.failure}",
                    SyncStatus.COMPLETE, fromLocal.status)
                assertEquals(SyncSide.LEFT, fromLocal.plan.operations.single().sourceSide)
                assertEquals("local edit", nextcloudServer.right.resolve(composedName).readText())
                assertEquals(setOf(decomposedName), fromLocal.baseline.keys)
            }
        }
    }

    @Test fun nextcloudRejectsCanonicalCollisionsInSnapshotAndBaselineWithoutMutation() {
        val decomposedName = "ほ\u3099くら.txt"
        val composedName = Normalizer.normalize(decomposedName, Normalizer.Form.NFC)
        SyncDavTestServer().use { spellingPreservingServer ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
                spellingPreservingServer.left.resolve(decomposedName).writeText("decomposed")
                spellingPreservingServer.left.resolve(composedName).writeText("composed")

                val collision = run(spellingPreservingServer, nextcloudServer, SyncMode.ONE_WAY, emptyMap())

                assertEquals(SyncStatus.ERROR, collision.status)
                assertFalse(nextcloudServer.requests.any { it.method in MUTATING_METHODS })
                assertEquals(listOf(decomposedName, composedName).toSet(),
                    spellingPreservingServer.left.listFiles()!!.map { it.name }.toSet())
            }
        }
        SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
            val collisionBaseline = mapOf(
                decomposedName to entry("decomposed"),
                composedName to entry("composed")
            )

            val result = SyncRunner.run(
                nextcloudServer.leftPath, nextcloudServer.rightPath, SyncMode.ONE_WAY,
                collisionBaseline, null, Callbacks()
            )

            assertEquals(SyncStatus.ERROR, result.status)
            assertFalse(nextcloudServer.requests.any { it.method in MUTATING_METHODS })
        }
    }

    @Test fun genericDavKeepsNfdAndNfcNamesDistinct() {
        val decomposedName = "ほ\u3099くら.txt"
        val composedName = Normalizer.normalize(decomposedName, Normalizer.Form.NFC)
        SyncDavTestServer().use { fixture ->
            fixture.left.resolve(decomposedName).writeText("decomposed")
            fixture.right.resolve(composedName).writeText("composed")

            val result = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.ONE_WAY, emptyMap(), null, Callbacks()
            )

            assertEquals("detail=${result.detail}, failure=${result.failure}", SyncStatus.COMPLETE, result.status)
            assertEquals("composed", fixture.right.resolve(composedName).readText())
            assertEquals("decomposed", fixture.right.resolve(decomposedName).readText())
        }
    }

    @Test fun nextcloudDirectoryReplacementJournalHashesPhysicalNfcSubtreePaths() {
        val decomposedName = "ほ\u3099くら.txt"
        val composedName = Normalizer.normalize(decomposedName, Normalizer.Form.NFC)
        SyncDavTestServer().use { spellingPreservingServer ->
            SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true).use { nextcloudServer ->
                spellingPreservingServer.left.resolve("item").writeText("local file")
                nextcloudServer.right.resolve("item").mkdir()
                nextcloudServer.right.resolve("item/$composedName").writeText("Nextcloud child")
                val baseline = mapOf(
                    "item" to SyncEntry(directory = true),
                    "item/$decomposedName" to entry("old child")
                )
                val comparison = SyncRunner.run(
                    spellingPreservingServer.leftPath, nextcloudServer.rightPath,
                    SyncMode.TWO_WAY, baseline, null, Callbacks()
                ).comparison!!
                val resolution = SyncResolution(
                    comparison.originalPlanFingerprint,
                    choices = mapOf("item" to SyncSide.RIGHT)
                )
                val review = SyncRunner.run(
                    spellingPreservingServer.leftPath, nextcloudServer.rightPath,
                    SyncMode.TWO_WAY, baseline, null, Callbacks(), resolution = resolution
                )
                assertEquals(SyncStatus.DELETION_REVIEW, review.status)

                val journals = mutableListOf<SyncRecoveryJournal>()
                val callbacks = object : Callbacks() {
                    override fun onRecoveryJournal(journal: SyncRecoveryJournal) {
                        journals += journal
                    }
                }
                val result = SyncRunner.run(
                    spellingPreservingServer.leftPath, nextcloudServer.rightPath,
                    SyncMode.TWO_WAY, baseline, review.plan.fingerprint, callbacks, resolution = resolution
                )

                assertEquals("detail=${result.detail}, failure=${result.failure}", SyncStatus.COMPLETE, result.status)
                assertEquals("Nextcloud child", spellingPreservingServer.left.resolve("item/$decomposedName").readText())
                assertEquals("Nextcloud child", nextcloudServer.right.resolve("item/$composedName").readText())
                val replacementJournal = journals.first {
                    it.kind == SyncRecoveryKind.DELETE && it.expectedSource?.directory == true
                }
                val physicalSnapshot = mapOf(
                    "item" to SyncEntry(directory = true),
                    "item/$composedName" to entry("Nextcloud child")
                )
                assertEquals("item", replacementJournal.relativePath)
                assertEquals("item", replacementJournal.sourceRelativePath)
                assertEquals(
                    SyncRecoveryEngine.snapshotSubtreeSha256("item", physicalSnapshot),
                    replacementJournal.expectedSourceSha256
                )
            }
        }
    }

    private fun run(
        spellingPreservingServer: SyncDavTestServer,
        nextcloudServer: SyncDavTestServer,
        mode: SyncMode,
        baseline: Map<String, SyncEntry>
    ) = SyncRunner.run(
        spellingPreservingServer.leftPath, nextcloudServer.rightPath, mode, baseline, null, Callbacks()
    )

    private fun entry(content: String): SyncEntry {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return SyncEntry(directory = false, size = bytes.size.toLong(), digest = digest)
    }

    private open class Callbacks : SyncCallbacks {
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
