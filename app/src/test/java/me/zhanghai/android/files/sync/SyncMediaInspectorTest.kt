/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.nio.file.Files as JavaFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.util.toHexString
import java8.nio.file.Paths
import java8.nio.file.spi.FileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNoException
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncMediaInspectorTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        if (FileSystemProvider.installedProviders().none { it.scheme.equals("dav", ignoreCase = true) }) {
            FileSystemProvider.installProvider(WebDavFileSystemProvider)
        }
        context = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, context)
    }

    @Test
    fun matchingSnapshotReturnsFullHashAndCumulativeProgress() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val bytes = "valid for injected decoder".toByteArray()
            fixture.left.resolve("sample.png").writeBytes(bytes)
            val progress = mutableListOf<Long>()
            var decoderCalled = false

            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                fixture.leftPath.toUri().toString(),
                "sample.png",
                entry(bytes),
                onBytes = { progress += it },
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, mimeType, kind ->
                    decoderCalled = true
                    assertEquals("image/png", mimeType.value)
                    assertEquals(SyncMediaKind.IMAGE, kind)
                    SyncMediaInspectionStatus.SAMPLE_OK
                }
            )

            assertEquals(SyncMediaInspectionStatus.SAMPLE_OK, result.status)
            assertEquals(sha256(bytes), result.actualDigest)
            assertTrue(decoderCalled)
            assertTrue(progress.isNotEmpty())
            assertEquals(bytes.size.toLong(), progress.last())
            assertTrue(progress.zipWithNext().all { (before, after) -> after >= before })
        }
    }

    @Test
    fun recoveryStageInspectionUsesTheMappedOriginalMimeType() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val bytes = "audio-looking stage".toByteArray()
            fixture.left.resolve(".materialfiles-sync-abc.stage").writeBytes(bytes)
            var decoderCalled = false
            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                fixture.leftPath.toUri().toString(),
                ".materialfiles-sync-abc.stage",
                entry(bytes),
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, mimeType, kind ->
                    decoderCalled = true
                    assertEquals("audio/mpeg", mimeType.value)
                    assertEquals(SyncMediaKind.AUDIO, kind)
                    SyncMediaInspectionStatus.SAMPLE_OK
                },
                mimeTypeOverride = MimeType("audio/mpeg")
            )
            assertEquals(SyncMediaInspectionStatus.SAMPLE_OK, result.status)
            assertEquals(sha256(bytes), result.actualDigest)
            assertTrue(decoderCalled)
        }
    }

    @Test
    fun changedHashIsReportedBeforeDecoderRuns() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val bytes = "new content".toByteArray()
            fixture.left.resolve("sample.mp3").writeBytes(bytes)
            var decoderCalled = false

            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                fixture.leftPath.toUri().toString(),
                "sample.mp3",
                entry("old content".toByteArray()),
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                    decoderCalled = true
                    SyncMediaInspectionStatus.SAMPLE_OK
                }
            )

            assertEquals(SyncMediaInspectionStatus.CHANGED, result.status)
            assertEquals(sha256(bytes), result.actualDigest)
            assertFalse(decoderCalled)
        }
    }

    @Test
    fun unsupportedFilesStillReceiveAHashWithoutCallingDecoder() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val bytes = "document contents".toByteArray()
            fixture.left.resolve("notes.txt").writeBytes(bytes)
            var decoderCalled = false

            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                fixture.leftPath.toUri().toString(),
                "notes.txt",
                entry(bytes),
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                    decoderCalled = true
                    SyncMediaInspectionStatus.SAMPLE_OK
                }
            )

            assertEquals(SyncMediaInspectionStatus.UNSUPPORTED, result.status)
            assertEquals(sha256(bytes), result.actualDigest)
            assertFalse(decoderCalled)
        }
    }

    @Test
    fun decoderClassificationsArePreservedAlongsideTheDigest() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val bytes = "audio sample".toByteArray()
            fixture.left.resolve("sample.wav").writeBytes(bytes)

            for (status in listOf(
                SyncMediaInspectionStatus.CORRUPTION_DETECTED,
                SyncMediaInspectionStatus.DECODE_FAILED,
                SyncMediaInspectionStatus.TIMEOUT
            )) {
                val result = SyncMediaInspector.inspectWithDecoder(
                    context,
                    fixture.leftPath.toUri().toString(),
                    "sample.wav",
                    entry(bytes),
                    sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ -> status }
                )

                assertEquals(status, result.status)
                assertEquals(sha256(bytes), result.actualDigest)
            }
        }
    }

    @Test
    fun sourceIoFailureIsDistinctFromDecoderFailure() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val bytes = "unreadable after metadata".toByteArray()
            fixture.left.resolve("unreadable.png").writeBytes(bytes)
            fixture.onRequest = { request ->
                if (request.method == "GET" && request.path == "/left/unreadable.png") {
                    fixture.forbiddenPaths += request.path
                }
            }

            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                fixture.leftPath.toUri().toString(),
                "unreadable.png",
                entry(bytes),
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                    error("decoder must not run when the source cannot be read")
                }
            )

            assertEquals(SyncMediaInspectionStatus.UNREADABLE, result.status)
        }
    }

    @Test
    fun cancellationDuringHashIsPropagated() {
        SyncDavTestServer().use { fixture ->
            val bytes = ByteArray(128 * 1024) { it.toByte() }
            fixture.left.resolve("large.wav").writeBytes(bytes)

            assertThrows(CancellationException::class.java) {
                runBlocking {
                    SyncMediaInspector.inspectWithDecoder(
                        context,
                        fixture.leftPath.toUri().toString(),
                        "large.wav",
                        entry(bytes),
                        onBytes = { throw CancellationException("test cancellation") },
                        sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                            error("decoder must not run after cancellation")
                        }
                    )
                }
            }
        }
    }

    @Test
    fun metadataChangeDuringDecodeInvalidatesTheOldDigestResult() = runBlocking {
        SyncDavTestServer().use { fixture ->
            val original = "original image".toByteArray()
            fixture.left.resolve("sample.jpg").writeBytes(original)

            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                fixture.leftPath.toUri().toString(),
                "sample.jpg",
                entry(original),
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                    fixture.left.resolve("sample.jpg").writeBytes("replaced".toByteArray())
                    fixture.refresh(fixture.leftPath.resolve("sample.jpg"))
                    SyncMediaInspectionStatus.SAMPLE_OK
                }
            )

            assertEquals(SyncMediaInspectionStatus.CHANGED, result.status)
            assertEquals(null, result.actualDigest)
        }
    }

    @Test
    fun rootReplacedBySymlinkAfterHashNeverReachesDecoder() = runBlocking {
        val parent = File.createTempFile("sync-media-root-guard", "").apply { delete(); mkdir() }
        val root = File(parent, "left").apply { mkdir() }
        val movedRoot = File(parent, "left-original")
        val symlinkTarget = File(parent, "alternate").apply { mkdir() }
        val file = File(root, "sample.png")
        val bytes = "root guard sample".toByteArray()
        file.writeBytes(bytes)
        val probeLink = File(parent, "symlink-probe")
        try {
            try {
                JavaFiles.createSymbolicLink(probeLink.toPath(), symlinkTarget.toPath())
                JavaFiles.delete(probeLink.toPath())
            } catch (exception: Exception) {
                assumeNoException(exception)
            }

            val rootPath = Paths.get(root.toURI())
            var replaced = false
            var decoderCalled = false
            val result = SyncMediaInspector.inspectWithDecoder(
                context,
                rootPath.toUri().toString(),
                "sample.png",
                entry(bytes),
                onBytes = {
                    if (!replaced) {
                        assertTrue(root.renameTo(movedRoot))
                        JavaFiles.createSymbolicLink(root.toPath(), movedRoot.toPath())
                        replaced = true
                    }
                },
                sampleDecoder = SyncMediaSampleDecoder { _, _, _, _, _ ->
                    decoderCalled = true
                    SyncMediaInspectionStatus.SAMPLE_OK
                }
            )

            assertTrue(replaced)
            assertTrue(
                result.status == SyncMediaInspectionStatus.CHANGED ||
                    result.status == SyncMediaInspectionStatus.UNREADABLE
            )
            assertFalse(decoderCalled)
        } finally {
            if (JavaFiles.isSymbolicLink(root.toPath())) JavaFiles.deleteIfExists(root.toPath())
            parent.deleteRecursively()
        }
    }

    private fun entry(bytes: ByteArray) =
        SyncEntry(directory = false, size = bytes.size.toLong(), digest = sha256(bytes))

    private fun sha256(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString().lowercase(Locale.ROOT)
}
