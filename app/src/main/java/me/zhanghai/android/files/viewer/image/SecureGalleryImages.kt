package me.zhanghai.android.files.viewer.image

import android.app.Activity
import android.graphics.Bitmap
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.cryptomator.SecureImagePreview
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import org.deltavault.core.RemoteStore

/** Owns only the decoded frames for a foreground page and its immediate neighbors. */
internal class SecureGalleryImages(
    private val load: (Activity, Path, (Bitmap) -> Unit, (Exception) -> Unit) -> AutoCloseable,
    private val memoryBudget: (Activity) -> Long = { MAX_BYTES },
    private val imageChanged: (Path) -> Unit
) {
    private val bitmaps = mutableMapOf<Path, Bitmap>()
    private val failures = mutableMapOf<Path, Exception>()
    private var bytes = 0L
    private var budget = MAX_BYTES
    private var window = emptyList<Path>()
    private var pending: Request? = null

    fun bitmap(path: Path): Bitmap? = bitmaps[path]?.takeUnless { path.isLockedCryptomatorPath }

    fun failure(path: Path): Exception? = failures[path]

    /** The displayed image, if any, comes first, followed by the next and previous images. */
    fun update(activity: Activity?, paths: List<Path>) {
        if (activity != null) budget = memoryBudget(activity).coerceIn(MAX_FRAME_BYTES, MAX_BYTES)
        window = paths.distinct().take(MAX_FRAMES).filterNot { it.isLockedCryptomatorPath }
        val priority = window.firstOrNull()
        val request = pending
        if (request != null && (request.path !in window ||
                (priority != null && priority != request.path && priority !in bitmaps && priority !in failures))) {
            pending = null
            request.handle?.close()
        }

        (bitmaps.keys - window.toSet()).forEach(::evict)
        val reserve = if (priority != null && priority !in bitmaps && priority !in failures) {
            MAX_FRAME_BYTES
        } else 0
        for (path in window.asReversed()) {
            if (bytes + reserve <= budget) break
            if (path != priority) evict(path)
        }
        failures.keys.retainAll(window.toSet())
        if (activity != null) loadNext(activity)
    }

    fun clear() = update(null, emptyList())

    private fun evict(path: Path) {
        val bitmap = bitmaps.remove(path) ?: return
        bytes -= bitmap.allocationByteCount
        try {
            imageChanged(path)
        } finally {
            SecureImagePreview.wipe(bitmap)
        }
    }

    private fun loadNext(activity: Activity) {
        if (pending != null) return
        val path = window.firstOrNull {
            it !in bitmaps && it !in failures && !it.isLockedCryptomatorPath
        } ?: return
        if (path != window.first() && bytes + MAX_FRAME_BYTES > budget) return
        val request = Request(path)
        pending = request
        val handle = load(activity, path,
            { bitmap -> finish(activity, request, bitmap, null) },
            { error -> finish(activity, request, null, error) })
        if (pending === request) request.handle = handle else handle.close()
    }

    private fun finish(activity: Activity, request: Request, bitmap: Bitmap?, error: Exception?) {
        val path = request.path
        if (pending !== request) {
            bitmap?.let(SecureImagePreview::wipe)
            return
        }
        pending = null
        request.handle?.close()
        if (path !in window || path.isLockedCryptomatorPath) {
            bitmap?.let(SecureImagePreview::wipe)
            return
        }

        val size = bitmap?.allocationByteCount?.toLong() ?: 0
        if (bitmap != null && size > 0 && size <= MAX_FRAME_BYTES && bytes + size <= budget) {
            bitmaps[path] = bitmap
            bytes += size
        } else {
            bitmap?.let(SecureImagePreview::wipe)
            failures[path] = error ?: IOException()
        }
        imageChanged(path)
        loadNext(activity)
    }

    private class Request(val path: Path) {
        var handle: AutoCloseable? = null
    }

    private companion object {
        const val MAX_FRAMES = 3
        const val MAX_FRAME_BYTES = 16L * 1024 * 1024 // 2048 × 2048 ARGB_8888
        const val MAX_BYTES = MAX_FRAMES * MAX_FRAME_BYTES
    }
}

internal fun CoroutineScope.loadSecureGalleryImage(
    activity: Activity,
    path: Path,
    onDecoded: (Bitmap) -> Unit,
    onFailure: (Exception) -> Unit
): AutoCloseable {
    var preview: SecureImagePreview? = null
    val job = launch {
        // Cancellation can occur after the IO dispatcher returns a reader but before it
        // resumes this coroutine. Keep a reference until the one-shot renderer owns it.
        val pendingReader = AtomicReference<RemoteStore.Reader?>()
        try {
            runInterruptible(Dispatchers.IO) {
                CryptomatorFileSystemProvider.openMountedReader(path).also(pendingReader::set)
            }
            if (path.isLockedCryptomatorPath) throw IOException()
            preview = SecureImagePreview(
                activity, checkNotNull(pendingReader.get()), path.fileName.toString(),
                { bitmap -> onDecoded(bitmap) }, { onFailure(IOException()) }
            )
            pendingReader.set(null)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onFailure(error)
        } finally {
            pendingReader.getAndSet(null)?.close()
        }
    }
    return AutoCloseable {
        job.cancel()
        preview?.close()
    }
}
