/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.ParcelFileDescriptor
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import java.io.IOException
import java.net.URI
import java.util.concurrent.atomic.AtomicBoolean
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.OpenOption
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.zhanghai.android.files.cryptomator.AvifBitmapDecoder
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.provider.common.newInputStream
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia

internal enum class SyncMediaInspectionStatus {
    SAMPLE_OK,
    CORRUPTION_DETECTED,
    DECODE_FAILED,
    UNREADABLE,
    CHANGED,
    UNSUPPORTED,
    TIMEOUT
}

internal data class SyncMediaInspectionResult(
    val status: SyncMediaInspectionStatus,
    val actualDigest: String? = null
)

/** Performs a full content hash followed by a bounded, read-only media decode sample. */
internal object SyncMediaInspector {
    suspend fun inspect(
        context: Context,
        rootUri: String,
        relativePath: String,
        expected: SyncEntry,
        onBytes: (Long) -> Unit = {}
    ): SyncMediaInspectionResult = inspect(
        context, rootUri, relativePath, expected, null, onBytes
    )

    suspend fun inspect(
        context: Context,
        rootUri: String,
        relativePath: String,
        expected: SyncEntry,
        mimeTypeOverride: MimeType?,
        onBytes: (Long) -> Unit = {}
    ): SyncMediaInspectionResult = inspectWithDecoder(
        context, rootUri, relativePath, expected, mimeTypeOverride, onBytes,
        DefaultSyncMediaSampleDecoder
    )

    internal suspend fun inspectWithDecoder(
        context: Context,
        rootUri: String,
        relativePath: String,
        expected: SyncEntry,
        onBytes: (Long) -> Unit = {},
        sampleDecoder: SyncMediaSampleDecoder
    ): SyncMediaInspectionResult = inspectWithDecoder(
        context, rootUri, relativePath, expected, null, onBytes, sampleDecoder
    )

    internal suspend fun inspectWithDecoder(
        context: Context,
        rootUri: String,
        relativePath: String,
        expected: SyncEntry,
        mimeTypeOverride: MimeType?,
        onBytes: (Long) -> Unit = {},
        sampleDecoder: SyncMediaSampleDecoder
    ): SyncMediaInspectionResult = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        val callbacks = object : SyncCallbacks {
            override fun checkCancelled() = coroutineContext.ensureActive()
            override fun onProgress(
                status: SyncStatus,
                completed: Int,
                total: Int,
                bytes: Long,
                totalBytes: Long
            ) = Unit
            override fun onOperation(operation: SyncOperation) = Unit
            override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
        }

        val root = try {
            SyncScanner.validateRoot(Paths.get(URI.create(rootUri)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchFileException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        val rootSnapshot = try {
            readRootSnapshot(root)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        val path = try {
            SyncScanner.pathFor(root, relativePath)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        val beforeHash = try {
            readSafeAttributes(root, rootSnapshot, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ChangedMediaEntryException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: NoSuchFileException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        if (expected.directory || !beforeHash.isRegularFile) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        }

        var bytesHashed = 0L
        val digest = try {
            runInterruptible(Dispatchers.IO) {
                SyncScanner.hashFile(path, beforeHash, callbacks) { bytes ->
                    bytesHashed += bytes
                    onBytes(bytesHashed)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: NoSuchFileException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: IOException) {
            coroutineContext.ensureActive()
            val current = try {
                readSafeAttributes(root, rootSnapshot, path)
            } catch (_: ChangedMediaEntryException) {
                return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
            } catch (_: NoSuchFileException) {
                return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
            } catch (_: Exception) {
                return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
            }
            val status = if (!sameFileSnapshot(beforeHash, current)) SyncMediaInspectionStatus.CHANGED
                else SyncMediaInspectionStatus.UNREADABLE
            return@withContext SyncMediaInspectionResult(status)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        val afterHash = try {
            readSafeAttributes(root, rootSnapshot, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ChangedMediaEntryException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: NoSuchFileException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        if (!sameFileSnapshot(beforeHash, afterHash)) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        }
        if (beforeHash.size() != expected.size || digest != expected.digest) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED, digest)
        }

        val mimeType = mimeTypeOverride ?: MimeType.guessFromPath(path.toString())
        val mediaType = when (mimeType.type) {
            "image" -> SyncMediaKind.IMAGE
            "audio" -> SyncMediaKind.AUDIO
            "video" -> SyncMediaKind.VIDEO
            else -> null
        } ?: return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNSUPPORTED, digest)

        // The file may have been replaced after hashing. Repeat both root and leaf validation
        // immediately before handing the path to an image decoder or opening it through VLC.
        val beforeDecode = try {
            readSafeAttributes(root, rootSnapshot, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ChangedMediaEntryException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: NoSuchFileException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        if (!sameFileSnapshot(beforeHash, beforeDecode)) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        }

        val sampleStatus = try {
            sampleDecoder.decode(context, path, beforeHash, mimeType, mediaType)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncMediaInspectionStatus.DECODE_FAILED
        } catch (_: LinkageError) {
            SyncMediaInspectionStatus.DECODE_FAILED
        }

        val afterDecode = try {
            readSafeAttributes(root, rootSnapshot, path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: ChangedMediaEntryException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: NoSuchFileException) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        } catch (_: Exception) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE)
        }
        if (!sameFileSnapshot(beforeHash, afterDecode)) {
            return@withContext SyncMediaInspectionResult(SyncMediaInspectionStatus.CHANGED)
        }
        SyncMediaInspectionResult(sampleStatus, digest)
    }

    private fun readRootSnapshot(root: Path): BasicFileAttributes {
        val attributes = Files.readAttributes(
            root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        if (!attributes.isDirectory || attributes.isSymbolicLink || attributes.isOther) {
            throw ChangedMediaEntryException()
        }
        return attributes
    }

    private fun readSafeAttributes(
        root: Path,
        rootSnapshot: BasicFileAttributes,
        path: Path
    ): BasicFileAttributes {
        validateRootStillStable(root, rootSnapshot)
        // Validate ancestors separately so a changed leaf (including a new symlink) is reported
        // as CHANGED while symlinks in parent directories still fail closed as unreadable.
        SyncScanner.validateAncestors(root, path, includeLeaf = false)
        val attributes = Files.readAttributes(
            path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        if (!attributes.isRegularFile) throw ChangedMediaEntryException()
        SyncScanner.requireSafeAttributes(path, attributes)
        return attributes
    }

    private fun validateRootStillStable(root: Path, rootSnapshot: BasicFileAttributes) {
        val canonicalRoot = try {
            SyncScanner.validateRoot(root)
        } catch (e: CancellationException) {
            throw e
        } catch (e: NoSuchFileException) {
            throw ChangedMediaEntryException()
        }
        if (canonicalRoot != root) throw ChangedMediaEntryException()
        val current = readRootSnapshot(root)
        if ((rootSnapshot.fileKey() != null && rootSnapshot.fileKey() != current.fileKey()) ||
            (rootSnapshot.fileKey() == null &&
                rootSnapshot.lastModifiedTime() != current.lastModifiedTime())
        ) {
            throw ChangedMediaEntryException()
        }
    }

    private fun sameFileSnapshot(before: BasicFileAttributes, after: BasicFileAttributes): Boolean =
        before.isRegularFile && after.isRegularFile && before.size() == after.size() &&
            before.lastModifiedTime() == after.lastModifiedTime() &&
            (before.fileKey() == null || before.fileKey() == after.fileKey())

    private class ChangedMediaEntryException : IOException()
}

internal enum class SyncMediaKind { IMAGE, AUDIO, VIDEO }

/** Injectable seam keeps file identity/hash checks testable without loading native decoders. */
internal fun interface SyncMediaSampleDecoder {
    suspend fun decode(
        context: Context,
        path: Path,
        attributes: BasicFileAttributes,
        mimeType: MimeType,
        kind: SyncMediaKind
    ): SyncMediaInspectionStatus
}

private object DefaultSyncMediaSampleDecoder : SyncMediaSampleDecoder {
    override suspend fun decode(
        context: Context,
        path: Path,
        attributes: BasicFileAttributes,
        mimeType: MimeType,
        kind: SyncMediaKind
    ): SyncMediaInspectionStatus = when (kind) {
        SyncMediaKind.IMAGE -> decodeImage(context, path, attributes, mimeType)
        SyncMediaKind.AUDIO, SyncMediaKind.VIDEO -> decodeWithVlc(context, path, kind)
    }

    private suspend fun decodeImage(
        context: Context,
        path: Path,
        attributes: BasicFileAttributes,
        mimeType: MimeType
    ): SyncMediaInspectionStatus {
        if (attributes.size() > MAX_IMAGE_SOURCE_BYTES || attributes.size() < 0) {
            return SyncMediaInspectionStatus.UNSUPPORTED
        }
        if (mimeType.subtype.equals("avif", ignoreCase = true) &&
            attributes.size() > AvifBitmapDecoder.MAX_ENCODED_BYTES
        ) {
            return SyncMediaInspectionStatus.UNSUPPORTED
        }

        val isAvif = mimeType.subtype.equals("avif", ignoreCase = true) ||
            path.fileName?.toString()?.endsWith(".avif", ignoreCase = true) == true
        val isSvg = mimeType.subtype.contains("svg", ignoreCase = true) ||
            path.fileName?.toString()?.endsWith(".svg", ignoreCase = true) == true
        if (!isAvif && !isSvg) {
            val bounds = try {
                runInterruptible(Dispatchers.IO) {
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    path.newInputStream(LinkOption.NOFOLLOW_LINKS as OpenOption).use { input ->
                        BitmapFactory.decodeStream(input, null, options)
                    }
                    options
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return SyncMediaInspectionStatus.DECODE_FAILED
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                return SyncMediaInspectionStatus.DECODE_FAILED
            }
            if (bounds.outWidth > MAX_IMAGE_DIMENSION || bounds.outHeight > MAX_IMAGE_DIMENSION) {
                return SyncMediaInspectionStatus.UNSUPPORTED
            }
        }

        val request = ImageRequest.Builder(context)
            // This size deliberately bypasses PathAttributesFetcher's thumbnail-only branch.
            .data(path to attributes)
            .size(IMAGE_SAMPLE_SIZE, IMAGE_SAMPLE_SIZE)
            .allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED)
            .build()
        val result = Coil.imageLoader(context).execute(request)
        if (result !is SuccessResult) return SyncMediaInspectionStatus.DECODE_FAILED
        val drawable = result.drawable
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        if (width <= 0 || height <= 0 || width > MAX_IMAGE_DIMENSION || height > MAX_IMAGE_DIMENSION) {
            return SyncMediaInspectionStatus.UNSUPPORTED
        }
        val sample = Bitmap.createBitmap(IMAGE_SAMPLE_SIZE, IMAGE_SAMPLE_SIZE, Bitmap.Config.ARGB_8888)
        return try {
            drawable.setBounds(0, 0, IMAGE_SAMPLE_SIZE, IMAGE_SAMPLE_SIZE)
            drawable.draw(Canvas(sample))
            SyncMediaInspectionStatus.SAMPLE_OK
        } finally {
            sample.recycle()
        }
    }

    private suspend fun decodeWithVlc(
        context: Context,
        path: Path,
        kind: SyncMediaKind
    ): SyncMediaInspectionStatus {
        val result = withTimeoutOrNull(VLC_TIMEOUT_MILLIS) {
            withContext(Dispatchers.IO) {
                decodeWithVlcOnIo(context, path, kind)
            }
        }
        return result ?: SyncMediaInspectionStatus.TIMEOUT
    }

    private suspend fun decodeWithVlcOnIo(
        context: Context,
        path: Path,
        kind: SyncMediaKind
    ): SyncMediaInspectionStatus {
        var descriptor: ParcelFileDescriptor? = null
        var vlc: LibVLC? = null
        var media: Media? = null
        var player: MediaPlayer? = null
        val decoderFailed = AtomicBoolean(false)
        val reachedEnd = AtomicBoolean(false)
        try {
            val openedDescriptor = context.contentResolver.openFileDescriptor(path.fileProviderUri, "r")
                ?: return SyncMediaInspectionStatus.UNREADABLE
            descriptor = openedDescriptor
            val openedVlc = LibVLC(
                context,
                arrayListOf("--stats", "--aout=dummy", "--vout=dummy", "--no-video-title-show")
            )
            vlc = openedVlc
            val openedMedia = Media(openedVlc, openedDescriptor.fileDescriptor).apply {
                setHWDecoderEnabled(false, true)
            }
            media = openedMedia
            val openedPlayer = MediaPlayer(openedVlc).apply {
                // The dummy audio output is preferred; volume zero also protects devices where
                // the bundled VLC build has no dummy audio module.
                volume = 0
            }
            player = openedPlayer
            openedPlayer.setEventListener { event ->
                if (event.type == MediaPlayer.Event.EncounteredError) {
                    decoderFailed.set(true)
                } else if (event.type == MediaPlayer.Event.EndReached) {
                    reachedEnd.set(true)
                }
            }
            // The FD-backed `fd://` source does not reliably expose tracks through VLC's
            // asynchronous metadata parser. Start decoding directly and require an actual
            // decoded sample below instead of treating missing metadata as unsupported media.
            openedPlayer.media = openedMedia
            openedPlayer.play()

            while (true) {
                currentCoroutineContext().ensureActive()
                val currentMedia = openedMedia
                val stats = currentMedia.stats
                if (stats != null && stats.demuxCorrupted > 0) {
                    return SyncMediaInspectionStatus.CORRUPTION_DETECTED
                }
                if (decoderFailed.get() || currentMedia.state == IMedia.State.Error) {
                    return SyncMediaInspectionStatus.DECODE_FAILED
                }
                val decodedSample = when (kind) {
                    SyncMediaKind.AUDIO -> stats?.decodedAudio ?: 0
                    SyncMediaKind.VIDEO -> stats?.decodedVideo ?: 0
                    SyncMediaKind.IMAGE -> 0
                }
                if (decodedSample > 0) return SyncMediaInspectionStatus.SAMPLE_OK
                if (reachedEnd.get() || currentMedia.state == IMedia.State.Ended) {
                    return SyncMediaInspectionStatus.DECODE_FAILED
                }
                delay(VLC_POLL_MILLIS)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return SyncMediaInspectionStatus.UNREADABLE
        } catch (_: Exception) {
            return SyncMediaInspectionStatus.DECODE_FAILED
        } catch (_: LinkageError) {
            return SyncMediaInspectionStatus.DECODE_FAILED
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { player?.setEventListener(null) }
                runCatching { player?.stop() }
                runCatching { player?.release() }
                runCatching { media?.release() }
                runCatching { vlc?.release() }
                runCatching { descriptor?.close() }
            }
        }
    }

    private const val IMAGE_SAMPLE_SIZE = 512
    private const val MAX_IMAGE_SOURCE_BYTES = 64L * 1024 * 1024
    private const val MAX_IMAGE_DIMENSION = 32_768
    private const val VLC_TIMEOUT_MILLIS = 10_000L
    private const val VLC_POLL_MILLIS = 80L
}
