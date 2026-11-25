/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.app.Activity
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import coil.size.Size
import com.github.chrisbanes.photoview.PhotoView
import com.davemorrissey.labs.subscaleview.ImageSource
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView.DefaultOnImageEventListener
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.ensureActive
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.cryptomator.SecureImagePreview
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.coil.fadeIn
import me.zhanghai.android.files.databinding.ImageViewerItemBinding
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.fileaction.ArchivePasswordPrompt
import me.zhanghai.android.files.provider.common.AndroidFileTypeDetector
import me.zhanghai.android.files.provider.common.newInputStream
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.settings.ImageZoomSettings
import me.zhanghai.android.files.ui.ErrorContext
import me.zhanghai.android.files.ui.SimpleAdapter
import me.zhanghai.android.files.util.fadeInUnsafe
import me.zhanghai.android.files.util.fadeOutUnsafe
import me.zhanghai.android.files.util.layoutInflater
import me.zhanghai.android.files.util.shortAnimTime
import me.zhanghai.android.files.viewer.video.VideoPlaybackView
import me.zhanghai.android.files.viewer.video.VideoPlaybackInfo
import me.zhanghai.android.files.viewer.video.VideoPlaybackSnapshot
import me.zhanghai.android.files.viewer.video.VideoBrightnessSession
import org.deltavault.core.RemoteStore
import kotlin.math.max
import kotlin.math.min

internal class ImageViewerAdapter(
    private val lifecycleOwner: LifecycleOwner,
    private val fileCache: ImageViewerFileCache,
    private val mimeTypesByPath: Map<Path, MimeType>,
    private val listener: (View) -> Unit,
    private val onNavigateToPosition: (Int) -> Unit,
    private val onVideoControlsVisibilityChanged: (Boolean) -> Unit,
    initialPosition: Int,
    private val requestArchivePassword: suspend (Throwable) -> Boolean = { false },
    private val playbackSnapshots: MutableMap<Path, VideoPlaybackSnapshot> = mutableMapOf(),
    private val onOpenWith: (Path) -> Unit = {},
    private val onMediaError: (Path) -> Unit = {}
) : SimpleAdapter<Path, ImageViewerAdapter.ViewHolder>() {
    private val boundHolders = linkedSetOf<ViewHolder>()
    private val videoBrightnessSession = VideoBrightnessSession()
    private var currentPosition = initialPosition
    private var foreground = false
    private var errorInsets = Rect()

    override val hasStableIds: Boolean
        get() = true

    override fun getItemId(position: Int): Long = getItem(position).hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(ImageViewerItemBinding.inflate(parent.context.layoutInflater, parent, false)).also {
            applyErrorInsets(it)
        }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.imageLoadJob?.cancel()
        disposeNativeViews(holder)
        val generation = ++holder.bindingGeneration
        holder.passwordPending = false
        val path = getItem(position)
        holder.path = path
        holder.hasMediaError = false
        val binding = holder.binding
        applyErrorInsets(holder)
        resetImageViews(binding, isLoading = true)
        boundHolders += holder
        binding.image.setOnPhotoTapListener { view, _, _ -> listener(view) }
        binding.largeImage.setOnClickListener(listener)
        if (path.isCryptomatorContentPath && !path.isCryptomatorPath) {
            showError(holder, null, ErrorContext.IMAGE)
            return
        }
        val mimeType = mimeTypeFor(path)
        if (mimeType.isVideo) {
            bindVideo(holder, path, mimeType, position, generation)
        } else if (path.isCryptomatorPath) {
            binding.progress.isVisible = position != currentPosition || !foreground
            if (position == currentPosition && foreground) loadVaultImage(holder, path, generation)
        } else {
            holder.imageLoadJob = loadImage(holder, path, generation)
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)

        holder.imageLoadJob?.cancel()
        holder.imageLoadJob = null
        ++holder.bindingGeneration
        holder.hasMediaError = false
        boundHolders -= holder
        disposeNativeViews(holder)
        resetImageViews(holder.binding, isLoading = false)
    }

    fun setCurrentPosition(position: Int) {
        currentPosition = position
        updateActivePages()
        notifyCurrentMediaError()
    }

    fun setForeground(foreground: Boolean) {
        this.foreground = foreground
        updateActivePages()
        if (foreground) notifyCurrentMediaError()
    }

    internal fun setErrorInsets(insets: Rect) {
        errorInsets = Rect(insets)
        boundHolders.forEach(::applyErrorInsets)
    }

    internal fun hasCurrentMediaError(): Boolean = boundHolders.any {
        it.bindingAdapterPosition == currentPosition && it.hasMediaError
    }

    private fun applyErrorInsets(holder: ViewHolder) {
        val params = holder.binding.errorText.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        params.setMargins(errorInsets.left, errorInsets.top, errorInsets.right, errorInsets.bottom)
        holder.binding.errorText.layoutParams = params
    }

    private fun notifyCurrentMediaError() {
        if (!foreground) return
        val holder = boundHolders.firstOrNull {
            it.bindingAdapterPosition == currentPosition && it.hasMediaError
        } ?: return
        holder.path?.let(onMediaError)
    }

    val currentVideoControlsVisible: Boolean?
        get() = currentVideoPlayer?.areControlsVisible

    val currentVideoPlaybackInfo: VideoPlaybackInfo?
        get() = currentVideoPlayer?.getPlaybackInfo()

    private val currentVideoPlayer: VideoPlaybackView?
        get() = boundHolders.firstOrNull {
            it.bindingAdapterPosition == currentPosition
        }?.videoPlayer

    fun close() {
        foreground = false
        boundHolders.toList().forEach { holder ->
            holder.imageLoadJob?.cancel()
            holder.imageLoadJob = null
            disposeNativeViews(holder)
        }
        boundHolders.clear()
        videoBrightnessSession.clear()
    }

    private fun updateActivePages() {
        for (holder in boundHolders) {
            val position = holder.bindingAdapterPosition
            val isActive = foreground && position == currentPosition
            holder.videoPlayer?.setActive(isActive && !holder.hasMediaError)
            val path = holder.path ?: continue
            if (isActive && holder.passwordPending) {
                onBindViewHolder(holder, position)
                continue
            }
            if (path.isCryptomatorPath && mimeTypeFor(path).isImage) {
                if (isActive && holder.securePreview == null) {
                    loadVaultImage(holder, path, holder.bindingGeneration)
                } else if (!isActive) {
                    holder.imageLoadJob?.cancel()
                    holder.imageLoadJob = null
                    closeSecurePreview(holder)
                }
            }
        }
    }

    private fun mimeTypeFor(path: Path): MimeType =
        mimeTypesByPath[path] ?: MimeType.guessFromPath(path.toString())

    private fun bindVideo(holder: ViewHolder, path: Path, mimeType: MimeType, position: Int, generation: Int) {
        val binding = holder.binding
        val player = VideoPlaybackView(binding.root.context, brightnessSession = videoBrightnessSession)
        val previousVideoPosition = VideoNavigationPolicy.findPosition(itemCount, position, -1) {
            mimeTypeFor(getItem(it)).isVideo
        }
        val nextVideoPosition = VideoNavigationPolicy.findPosition(itemCount, position, 1) {
            mimeTypeFor(getItem(it)).isVideo
        }
        player.onPreviousVideo = previousVideoPosition?.let { target -> { onNavigateToPosition(target) } }
        player.onNextVideo = nextVideoPosition?.let { target -> { onNavigateToPosition(target) } }
        player.onControlsVisibilityChanged = { visible ->
            if (holder.isBoundTo(generation) && foreground
                && holder.bindingAdapterPosition == currentPosition) {
                onVideoControlsVisibilityChanged(visible)
            }
        }
        player.onPlaybackError = { error ->
            if (holder.isBoundTo(generation)) showError(holder, error, ErrorContext.VIDEO)
        }
        holder.videoPlayer = player
        binding.videoContainer.addView(
            player, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        binding.videoContainer.isVisible = true
        holder.imageLoadJob = lifecycleOwner.lifecycleScope.launch {
            val resolvedPath = try {
                if (path.isCryptomatorPath) path else resolveWithPassword(holder, path, generation)
                    ?: return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                e.printStackTrace()
                if (holder.isBoundTo(generation)) showError(holder, e, ErrorContext.VIDEO)
                return@launch
            }
            if (holder.isBoundTo(generation)) {
                player.open(resolvedPath, mimeType,
                    playbackSnapshots[path] ?: VideoPlaybackSnapshot.DEFAULT)
                holder.hasVideoSource = true
            }
        }
        player.setActive(foreground && holder.bindingAdapterPosition == currentPosition)
        binding.progress.isVisible = false
        binding.image.isVisible = false
        binding.largeImage.isVisible = false
    }

    private fun loadVaultImage(holder: ViewHolder, path: Path, generation: Int) {
        if (!holder.isBoundTo(generation) || holder.securePreview != null || !foreground
            || holder.bindingAdapterPosition != currentPosition || holder.imageLoadJob?.isActive == true
            || path.isLockedCryptomatorPath) return
        val binding = holder.binding
        binding.progress.animate().cancel()
        binding.progress.isVisible = true
        binding.progress.alpha = 1f
        holder.imageLoadJob = lifecycleOwner.lifecycleScope.launch {
            // Dispatch to IO to open the reader, without reading it into a cache file or handing
            // the path to an image library. Cancellation may arrive before dispatching back.
            val pendingReader = AtomicReference<RemoteStore.Reader?>()
            try {
                runInterruptible(Dispatchers.IO) {
                    CryptomatorFileSystemProvider.openMountedReader(path).also(pendingReader::set)
                }
                if (!holder.isBoundTo(generation) || !foreground || path.isLockedCryptomatorPath ||
                    holder.bindingAdapterPosition != currentPosition) return@launch
                val activity = binding.root.context as Activity
                binding.image.configureZoom()
                binding.image.isSaveFromParentEnabled = false
                holder.securePreview = SecureImagePreview(
                    activity, checkNotNull(pendingReader.get()), path.fileName.toString(), binding.image,
                    {
                        if (path.isLockedCryptomatorPath) {
                            closeSecurePreview(holder)
                        } else {
                            binding.image.isVisible = true
                            binding.progress.fadeOutUnsafe()
                            holder.hasMediaError = false
                            binding.errorText.clear()
                        }
                    },
                    {
                        if (holder.isBoundTo(generation)) {
                            closeSecurePreview(holder)
                            showError(holder, null, ErrorContext.IMAGE)
                        }
                    }
                )
                pendingReader.set(null) // The renderer now owns the reader.
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (holder.isBoundTo(generation)) showError(holder, e)
            } finally {
                pendingReader.getAndSet(null)?.close()
            }
        }
    }

    private fun closeSecurePreview(holder: ViewHolder) {
        val preview = holder.securePreview ?: return
        holder.securePreview = null
        holder.binding.image.isVisible = false
        preview.close()
    }

    private fun disposeNativeViews(holder: ViewHolder) {
        closeSecurePreview(holder)
        holder.videoPlayer?.let { player ->
            // The original path identifies archive entries even when playback uses a cache file.
            // A source still being resolved must not overwrite its earlier resume position.
            if (holder.hasVideoSource) {
                holder.path?.let { playbackSnapshots[it] = player.getPlaybackSnapshot() }
            }
            player.onPlaybackError = null
            player.clearSource()
            holder.binding.videoContainer.removeView(player)
        }
        holder.videoPlayer = null
        holder.hasVideoSource = false
    }

    private fun resetImageViews(binding: ImageViewerItemBinding, isLoading: Boolean) {
        binding.image.dispose()
        binding.image.setImageDrawable(null)
        binding.image.isSaveFromParentEnabled = true
        binding.largeImage.recycle()
        binding.largeImage.setOnImageEventListener(null)
        binding.progress.animate().cancel()
        binding.errorText.animate().cancel()
        binding.progress.isVisible = isLoading
        binding.progress.alpha = 1f
        binding.errorText.alpha = 1f
        binding.errorText.clear()
        binding.image.isVisible = false
        binding.largeImage.isVisible = false
        binding.videoContainer.isVisible = false
        binding.videoContainer.removeAllViews()
        binding.image.alpha = 1f
        binding.largeImage.alpha = 1f
    }

    private fun loadImage(holder: ViewHolder, path: Path, generation: Int): Job =
        lifecycleOwner.lifecycleScope.launch {
            val binding = holder.binding
            val resolvedPath: Path
            val imageInfo: ImageInfo
            try {
                resolvedPath = resolveWithPassword(holder, path, generation) ?: return@launch
                imageInfo = runInterruptible(Dispatchers.IO) { resolvedPath.loadImageInfo() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                e.printStackTrace()
                if (holder.isBoundTo(generation)) {
                    showError(holder, e)
                }
                return@launch
            }
            if (holder.isBoundTo(generation)) {
                loadImageWithInfo(holder, resolvedPath, imageInfo, generation)
            }
        }

    private suspend fun resolveWithPassword(
        holder: ViewHolder, path: Path, generation: Int
    ): Path? {
        while (holder.isBoundTo(generation)) {
            try {
                return fileCache.resolve(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (ArchivePasswordPrompt.findPasswordRequest(e) == null) throw e
                if (!holder.isBoundTo(generation)) return null
                // Neighboring pages preload too. Only the page the user is viewing may prompt.
                if (!foreground || holder.bindingAdapterPosition != currentPosition) {
                    holder.passwordPending = true
                    holder.binding.progress.isVisible = false
                    return null
                }
                if (!requestArchivePassword(e)) return null
            }
        }
        return null
    }

    private fun Path.loadImageInfo(): ImageInfo {
        val attributes = readAttributes(BasicFileAttributes::class.java)
        val mimeType = AndroidFileTypeDetector.getMimeType(this, attributes).asMimeType()
        val bitmapOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        newInputStream().use { BitmapFactory.decodeStream(it, null, bitmapOptions) }
        val isAvif = mimeType.value.substringBefore(';').equals("image/avif", ignoreCase = true) ||
            fileName?.toString()?.endsWith(".avif", ignoreCase = true) == true
        return ImageInfo(
            attributes, bitmapOptions.outWidth, bitmapOptions.outHeight,
            if (isAvif) "image/avif".asMimeType() else bitmapOptions.outMimeType?.asMimeTypeOrNull() ?: mimeType
        )
    }

    private fun loadImageWithInfo(
        holder: ViewHolder,
        path: Path,
        imageInfo: ImageInfo,
        generation: Int
    ) {
        val binding = holder.binding
        if (!imageInfo.shouldUseLargeImageView) {
            binding.image.apply {
                isVisible = true
                configureZoom()
                load(path to imageInfo.attributes) {
                    size(Size.ORIGINAL)
                    fadeIn(context.shortAnimTime)
                    listener(
                        onSuccess = { _, _ ->
                            if (holder.isBoundTo(generation)) {
                                holder.hasMediaError = false
                                binding.errorText.clear()
                                binding.progress.fadeOutUnsafe()
                            }
                        },
                        onError = { _, result ->
                            if (holder.isBoundTo(generation)) {
                                showError(holder, result.throwable)
                            }
                        }
                    )
                }
            }
        } else {
            binding.largeImage.apply {
                setDoubleTapZoomDuration(300)
                orientation = SubsamplingScaleImageView.ORIENTATION_USE_EXIF
                // Otherwise OnImageEventListener.onReady() is never called.
                isVisible = true
                alpha = 0f
                setOnImageEventListener(object : DefaultOnImageEventListener() {
                    override fun onReady() {
                        if (holder.isBoundTo(generation)) {
                            holder.hasMediaError = false
                            binding.errorText.clear()
                            val maximumScale = minScale * ImageZoomSettings.maximumScale()
                            maxScale = maximumScale
                            setDoubleTapZoomScale(binding.largeImage.cropScale.coerceAtMost(maximumScale))
                            binding.progress.fadeOutUnsafe()
                            binding.largeImage.fadeInUnsafe(true)
                        }
                    }

                    override fun onImageLoadError(e: Exception) {
                        if (holder.isBoundTo(generation)) {
                            e.printStackTrace()
                            showError(holder, e)
                        }
                    }
                })
                setImageRestoringSavedState(ImageSource.uri(path.fileProviderUri))
            }
        }
    }

    private fun PhotoView.configureZoom() {
        val maximumScale = ImageZoomSettings.maximumScale()
        setScaleLevels(1f, min(1.75f, maximumScale), maximumScale)
    }

    private val ImageInfo.shouldUseLargeImageView: Boolean
        get() = shouldUseLargeImageView(width, height, mimeType)

    private val SubsamplingScaleImageView.cropScale: Float
        get() {
            val viewWidth = (width - paddingLeft - paddingRight)
            val viewHeight = (height - paddingTop - paddingBottom)
            val orientation = appliedOrientation
            val rotated90Or270 = orientation == SubsamplingScaleImageView.ORIENTATION_90
                || orientation == SubsamplingScaleImageView.ORIENTATION_270
            val imageWidth = if (rotated90Or270) sHeight else sWidth
            val imageHeight = if (rotated90Or270) sWidth else sHeight
            return max(viewWidth.toFloat() / imageWidth, viewHeight.toFloat() / imageHeight)
        }

    internal fun showError(
        holder: ViewHolder,
        throwable: Throwable?,
        errorContext: ErrorContext = ErrorContext.IMAGE
    ) {
        val binding = holder.binding
        binding.progress.fadeOutUnsafe()
        binding.errorText.showError(throwable, errorContext)
        val path = holder.path
        val generation = holder.bindingGeneration
        holder.hasMediaError = true
        holder.videoPlayer?.setActive(false)
        if (path != null && !path.isCryptomatorContentPath) {
            binding.errorText.setAction(binding.root.context.getString(R.string.media_open_with)) {
                if (holder.isBoundTo(generation) && holder.path == path) onOpenWith(path)
            }
        }
        binding.image.isVisible = false
        binding.largeImage.isVisible = false
        binding.videoContainer.isVisible = false
        if (foreground && holder.bindingAdapterPosition == currentPosition && path != null) {
            onMediaError(path)
        }
    }

    class ViewHolder(val binding: ImageViewerItemBinding) : RecyclerView.ViewHolder(binding.root) {
        internal var imageLoadJob: Job? = null
        internal var bindingGeneration = 0
        internal var path: Path? = null
        internal var passwordPending = false
        internal var videoPlayer: VideoPlaybackView? = null
        internal var hasVideoSource = false
        internal var securePreview: SecureImagePreview? = null
        internal var hasMediaError = false

        internal fun isBoundTo(generation: Int): Boolean = bindingGeneration == generation
    }

    private class ImageInfo(
        val attributes: BasicFileAttributes,
        val width: Int,
        val height: Int,
        val mimeType: MimeType
    )
}

internal fun shouldUseLargeImageView(width: Int, height: Int, mimeType: MimeType): Boolean {
    // AVIF uses Coil's bounded libavif decoder, which caps the decoded bitmap size.
    if (mimeType.value.substringBefore(';').equals("image/avif", ignoreCase = true) ||
        mimeType == MimeType.IMAGE_GIF) return false
    if (width <= 0 || height <= 0) return false
    // 4 bytes per pixel for ARGB_8888.
    if (width.toLong() * height > MAX_BITMAP_SIZE / 4) return true
    if (width > 2048 || height > 2048) {
        val ratio = width.toFloat() / height
        if (ratio < 0.5 || ratio > 2) return true
    }
    return false
}

// @see android.graphics.RecordingCanvas#MAX_BITMAP_SIZE
private const val MAX_BITMAP_SIZE = 100L * 1024 * 1024
