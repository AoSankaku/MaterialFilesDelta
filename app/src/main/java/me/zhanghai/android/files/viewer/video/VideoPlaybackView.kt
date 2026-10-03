/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.content.Context
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.AttributeSet
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.MainThread
import java8.nio.file.Path
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.SecureVideoSource
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/** A lifecycle-owned libVLC surface and controls for one video page. */
class VideoPlaybackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {
    private val main = Handler(Looper.getMainLooper())
    private val openingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val videoLayout = VLCVideoLayout(context)
    private val message = TextView(context)
    private val playPauseButton = Button(context)
    private val timeLabel = TextView(context)
    private val seekBar = SeekBar(context)
    private val textureTransform = Matrix()
    private val controls = LinearLayout(context)
    private val zoomDetector: ScaleGestureDetector

    private var boundPath: Path? = null
    private var mimeType: MimeType? = null
    private var active = false
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var sourceDescriptor: ParcelFileDescriptor? = null
    private var vaultSource: SecureVideoSource? = null
    private var sourceOpenJob: kotlinx.coroutines.Job? = null
    private var playbackGeneration = 0
    private var hasPrepared = false
    private var userWantsPlayback = true
    private var savedPositionMs = 0L
    private var seeking = false
    private var zoomScale = 1f
    private var translationX = 0f
    private var translationY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var textureView: TextureView? = null

    /** Receives a user-friendly playback failure while keeping this page open. */
    var onPlaybackError: (() -> Unit)? = null

    private val updateProgress = object : Runnable {
        override fun run() {
            val player = mediaPlayer ?: return
            if (hasPrepared && !seeking) updateProgress(player)
            if (active && player.isPlaying) main.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    init {
        isSaveEnabled = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        videoLayout.isSaveEnabled = false
        message.apply {
            text = context.getString(R.string.video_preview_failed)
            gravity = Gravity.CENTER
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Title)
            visibility = View.GONE
            isSaveEnabled = false
        }
        playPauseButton.apply {
            isAllCaps = false
            isSaveEnabled = false
            setOnClickListener { togglePlayback() }
        }
        timeLabel.apply {
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(android.graphics.Color.WHITE)
            isSaveEnabled = false
            setPadding(dp(8), 0, dp(8), 0)
        }
        seekBar.apply {
            max = SEEK_MAX
            isSaveEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) showTimeForProgress(progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar) { seeking = true }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    seeking = false
                    val player = mediaPlayer ?: return
                    val length = player.length
                    if (hasPrepared && length > 0) {
                        val target = length * bar.progress / SEEK_MAX
                        player.time = target
                        savedPositionMs = target
                    }
                    updateProgress(player)
                }
            })
        }
        controls.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(0x99000000.toInt())
            isSaveEnabled = false
            addView(playPauseButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(seekBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(timeLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addView(videoLayout, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(message, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(controls, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        zoomDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomScale = (zoomScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                clampTranslation()
                updateTextureTransform()
                return true
            }
        })
        videoLayout.setOnTouchListener(::onVideoTouch)
        resetZoom()
    }

    /** Bind a source without opening it until this page becomes active. */
    @MainThread
    fun open(path: Path) = open(path, MimeType.guessFromPath(path.toString()))

    /** Bind a source without opening it until this page becomes active. */
    @MainThread
    fun open(path: Path, mimeType: MimeType) {
        releasePlayback()
        boundPath = path
        this.mimeType = mimeType
        userWantsPlayback = true
        savedPositionMs = 0
        message.visibility = View.GONE
        controls.visibility = View.VISIBLE
        resetZoom()
        if (active) startPlayback()
    }

    /** Only the selected, foreground page should hold a native decoder. */
    @MainThread
    fun setActive(active: Boolean) {
        if (this.active == active) return
        this.active = active
        if (active) {
            if (boundPath != null && mediaPlayer == null) startPlayback()
        } else {
            releasePlayback(preservePosition = true)
        }
    }

    @MainThread
    fun releasePlayback() = releasePlayback(preservePosition = true)

    /** Drop the path reference as well as every decoder and descriptor. */
    @MainThread
    fun clearSource() {
        active = false
        releasePlayback(preservePosition = false)
        boundPath = null
        mimeType = null
        onPlaybackError = null
        openingScope.cancel()
    }

    val isPlaying: Boolean
        get() = mediaPlayer?.isPlaying == true

    private fun startPlayback() {
        val path = boundPath ?: return
        if (!active || mediaPlayer != null || sourceOpenJob?.isActive == true) return
        val generation = playbackGeneration
        val result = AtomicReference<PlaybackSource?>()
        sourceOpenJob = openingScope.launch {
            try {
                val opened = withContext(Dispatchers.IO) {
                    runInterruptible { openSource(path).also(result::set) }
                }
                if (!active || generation != playbackGeneration || boundPath != path) {
                    opened.close()
                    result.set(null)
                    return@launch
                }
                result.set(null)
                sourceOpenJob = null
                startNativePlayback(opened, generation)
            } catch (e: CancellationException) {
                result.getAndSet(null)?.close()
            } catch (e: Exception) {
                result.getAndSet(null)?.close()
                if (generation == playbackGeneration && active) {
                    e.printStackTrace()
                    showPlaybackError()
                }
            } catch (e: LinkageError) {
                result.getAndSet(null)?.close()
                if (generation == playbackGeneration && active) {
                    e.printStackTrace()
                    showPlaybackError()
                }
            }
        }
    }

    private fun openSource(path: Path): PlaybackSource {
        if (path.isCryptomatorPath) {
            val source = SecureVideoSource.open(context, path)
            return PlaybackSource(source.descriptor, source)
        }
        val descriptor = context.contentResolver.openFileDescriptor(path.fileProviderUri, "r")
            ?: throw IOException("Could not open video")
        return PlaybackSource(descriptor, null)
    }

    private fun startNativePlayback(source: PlaybackSource, generation: Int) {
        try {
            val vlc = LibVLC(context, arrayListOf("--no-video-title-show"))
            libVlc = vlc
            val player = MediaPlayer(vlc)
            mediaPlayer = player
            val listener = MediaPlayer.EventListener { event ->
                main.post {
                    if (mediaPlayer !== player || playbackGeneration != generation) return@post
                    when (event.type) {
                        MediaPlayer.Event.Playing -> {
                            hasPrepared = true
                            if (savedPositionMs > 0) {
                                player.time = savedPositionMs
                                savedPositionMs = 0
                            }
                            if (!userWantsPlayback) player.pause()
                            updatePlayPauseLabel()
                            updateProgress(player)
                            main.removeCallbacks(updateProgress)
                            main.post(updateProgress)
                        }
                        MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> updatePlayPauseLabel()
                        MediaPlayer.Event.EndReached -> {
                            userWantsPlayback = false
                            updatePlayPauseLabel()
                            updateProgress(player)
                        }
                        MediaPlayer.Event.EncounteredError -> {
                            showPlaybackError()
                            releasePlayback(preservePosition = true)
                        }
                        MediaPlayer.Event.TimeChanged -> if (!seeking) updateProgress(player)
                    }
                }
            }
            player.setEventListener(listener)
            player.attachViews(videoLayout, null, false, true)
            videoLayout.post { findTextureView(videoLayout)?.let(::installTextureView) }
            sourceDescriptor = source.descriptor
            vaultSource = source.vaultSource
            val media = Media(vlc, source.descriptor.fileDescriptor)
            player.media = media
            media.release()
            player.play()
            updatePlayPauseLabel()
        } catch (e: Exception) {
            source.close()
            e.printStackTrace()
            showPlaybackError()
            releasePlayback(preservePosition = true)
        } catch (e: LinkageError) {
            source.close()
            e.printStackTrace()
            showPlaybackError()
            releasePlayback(preservePosition = true)
        }
    }

    private fun togglePlayback() {
        val player = mediaPlayer
        if (player == null) {
            userWantsPlayback = true
            if (active && boundPath != null) startPlayback()
            return
        }
        if (player.isPlaying) {
            savedPositionMs = player.time.coerceAtLeast(0)
            userWantsPlayback = false
            player.pause()
        } else {
            userWantsPlayback = true
            player.play()
        }
        updatePlayPauseLabel()
    }

    private fun releasePlayback(preservePosition: Boolean) {
        playbackGeneration++
        sourceOpenJob?.cancel()
        sourceOpenJob = null
        main.removeCallbacks(updateProgress)
        val oldPlayer = mediaPlayer
        if (preservePosition && oldPlayer != null) {
            try {
                savedPositionMs = oldPlayer.time.coerceAtLeast(0)
                userWantsPlayback = oldPlayer.isPlaying || userWantsPlayback
            } catch (_: RuntimeException) { }
        }
        mediaPlayer = null
        hasPrepared = false
        try { oldPlayer?.setEventListener(null) } catch (_: RuntimeException) { }
        try { oldPlayer?.stop() } catch (_: RuntimeException) { }
        try { oldPlayer?.detachViews() } catch (_: RuntimeException) { }
        try { oldPlayer?.release() } catch (_: RuntimeException) { }
        try { sourceDescriptor?.close() } catch (_: IOException) { }
        sourceDescriptor = null
        try { vaultSource?.close() } catch (_: RuntimeException) { }
        vaultSource = null
        try { libVlc?.release() } catch (_: RuntimeException) { }
        libVlc = null
        textureView = null
        seekBar.progress = 0
        updatePlayPauseLabel()
    }

    private fun showPlaybackError() {
        message.visibility = View.VISIBLE
        controls.visibility = View.GONE
        onPlaybackError?.invoke()
    }

    private fun updatePlayPauseLabel() {
        val label = context.getString(
            if (mediaPlayer?.isPlaying == true || (mediaPlayer == null && userWantsPlayback)) {
                R.string.video_preview_pause
            } else {
                R.string.video_preview_play
            }
        )
        playPauseButton.text = label
        playPauseButton.contentDescription = label
    }

    private fun updateProgress(player: MediaPlayer) {
        if (!hasPrepared) return
        val length = player.length.coerceAtLeast(0)
        val position = player.time.coerceAtLeast(0)
        if (!seeking && length > 0) seekBar.progress = (position * SEEK_MAX / length).toInt().coerceIn(0, SEEK_MAX)
        timeLabel.text = "${formatTime(position)} / ${formatTime(length)}"
    }

    private fun showTimeForProgress(progress: Int) {
        val length = mediaPlayer?.length ?: return
        if (length > 0) timeLabel.text = "${formatTime(length * progress / SEEK_MAX)} / ${formatTime(length)}"
    }

    private fun formatTime(milliseconds: Long): String {
        val seconds = (milliseconds / 1000).coerceAtLeast(0)
        val hours = seconds / 3600
        val minutes = seconds % 3600 / 60
        val remainder = seconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, remainder)
        else "%d:%02d".format(minutes, remainder)
    }

    private fun findTextureView(group: ViewGroup): TextureView? {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is TextureView) return child
            if (child is ViewGroup) findTextureView(child)?.let { return it }
        }
        return null
    }

    private fun installTextureView(view: TextureView) {
        textureView = view
        view.isSaveEnabled = false
        view.setOnTouchListener(::onVideoTouch)
        updateTextureTransform()
    }

    private fun onVideoTouch(view: View, event: MotionEvent): Boolean {
        zoomDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                if (zoomScale > 1f) parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!zoomDetector.isInProgress && zoomScale > 1f && event.pointerCount == 1) {
                    translationX += event.x - lastTouchX
                    translationY += event.y - lastTouchY
                    clampTranslation()
                    updateTextureTransform()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remainingIndex = if (event.actionIndex == 0) 1 else 0
                lastTouchX = event.getX(remainingIndex)
                lastTouchY = event.getY(remainingIndex)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun updateTextureTransform() {
        val view = textureView ?: return
        val width = view.width.toFloat()
        val height = view.height.toFloat()
        if (width <= 0f || height <= 0f) return
        textureTransform.reset()
        textureTransform.setScale(zoomScale, zoomScale, width / 2f, height / 2f)
        textureTransform.postTranslate(translationX, translationY)
        view.setTransform(textureTransform)
    }

    private fun clampTranslation() {
        val view = textureView ?: return
        val horizontalLimit = view.width * (zoomScale - 1f) / 2f
        val verticalLimit = view.height * (zoomScale - 1f) / 2f
        translationX = translationX.coerceIn(-horizontalLimit, horizontalLimit)
        translationY = translationY.coerceIn(-verticalLimit, verticalLimit)
    }

    private fun resetZoom() {
        zoomScale = 1f
        translationX = 0f
        translationY = 0f
        updateTextureTransform()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private data class PlaybackSource(
        val descriptor: ParcelFileDescriptor,
        val vaultSource: SecureVideoSource?
    ) : AutoCloseable {
        override fun close() {
            try { descriptor.close() } catch (_: IOException) { }
            try { vaultSource?.close() } catch (_: RuntimeException) { }
        }
    }

    private companion object {
        const val SEEK_MAX = 1000
        const val PROGRESS_INTERVAL_MS = 500L
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 5f
    }
}
