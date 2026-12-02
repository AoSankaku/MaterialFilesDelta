/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.video

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.text.TextUtils
import android.util.AttributeSet
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Space
import android.widget.TextView
import androidx.annotation.MainThread
import androidx.lifecycle.Observer
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStoreOwner
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.TooltipCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import dev.chrisbanes.insetter.applySystemWindowInsetsToPadding
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import java.io.FileNotFoundException
import java.io.IOException
import kotlin.math.abs
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.SecureVideoSource
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.isAudio
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.ui.ErrorContext
import me.zhanghai.android.files.ui.ErrorView
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

/** Cached playback metadata used by the viewer's video-details action. */
data class VideoPlaybackInfo(
    val durationMs: Long,
    val width: Int?,
    val height: Int?,
    val sizeBytes: Long? = null
)

/** Playback state retained by the activity across configuration changes. */
data class VideoPlaybackSnapshot(
    val positionMs: Long,
    val playbackRate: Float,
    val shouldPlay: Boolean
) {
    companion object {
        val DEFAULT = VideoPlaybackSnapshot(0, VideoPlaybackRate.DEFAULT, true)
    }
}

/** A lifecycle-owned libVLC surface and controls for one video page. */
class VideoPlaybackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    private val brightnessSession: VideoBrightnessSession = VideoBrightnessSession()
) : FrameLayout(context, attrs) {
    private val main = Handler(Looper.getMainLooper())
    private val openingScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val videoLayout = VLCVideoLayout(context)
    private val audioIdentity = LinearLayout(context)
    private val audioIcon = ImageView(context)
    private val audioTitle = TextView(context)
    private val audioSubtitle = TextView(context)
    private val gestureSurface = View(context)
    private val playbackErrorView = ErrorView(context)
    private val previousButton = controlButton(R.drawable.video_control_previous, R.string.video_controls_previous_video)
    private val seekBackButton = controlButton(R.drawable.video_control_back_10, R.string.video_controls_seek_back)
    private val playPauseButton = controlButton(R.drawable.video_control_play, R.string.video_preview_play, isPrimary = true)
    private val seekForwardButton = controlButton(R.drawable.video_control_forward_10, R.string.video_controls_seek_forward)
    private val nextButton = controlButton(R.drawable.video_control_next, R.string.video_controls_next_video)
    private val rotateButton = controlButton(R.drawable.video_control_rotate, R.string.video_controls_rotate)
    private val speedButton = speedButton()
    private val resetSpeedButton = controlButton(
        R.drawable.video_control_reset_speed, R.string.video_controls_reset_speed
    )
    private val elapsedTimeLabel = TextView(context)
    private val durationLabel = TextView(context)
    private val gestureFeedback = TextView(context)
    private val seekBar = SeekBar(context, null, 0, R.style.Widget_MaterialFiles_VideoSeekBar)
    private val controls = LinearLayout(context)
    private val buttonRow = LinearLayout(context)
    private val speedRow = LinearLayout(context)
    private val zoomDetector: ScaleGestureDetector
    private val gestureDetector: GestureDetector
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var boundPath: Path? = null
    private var mimeType: MimeType? = null
    private var isAudioMode = false
    private var active = false
    private var libVlc: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var sourceDescriptor: ParcelFileDescriptor? = null
    private var vaultSource: SecureVideoSource? = null
    private var sourceOpenJob: kotlinx.coroutines.Job? = null
    private var partialGrowthJob: kotlinx.coroutines.Job? = null
    private var partialMp4: PartialMp4Info? = null
    private var partialFileKey: Any? = null
    private var avformatSize: Long? = null
    private var waitingForPartialMp4 = false
    private var lastPlaybackPositionMs = 0L
    private var playedPartialThroughMs = 0L
    private var playbackGeneration = 0
    private var hasPrepared = false
    private var userWantsPlayback = true
    private var savedPositionMs = 0L
    private val playbackState = VideoPlaybackState()
    private var playbackRate = VideoPlaybackRate.DEFAULT
    private var cachedVideoWidth: Int? = null
    private var cachedVideoHeight: Int? = null
    private var videoIsLandscape: Boolean? = null
    private val orientationOwner = Any()
    private val orientationSession by lazy {
        (activity as? ViewModelStoreOwner)?.let { ViewModelProvider(it)[VideoOrientationSession::class.java] }
    }
    private var observingOrientationPreference = false
    private val orientationPreferenceObserver = Observer<Boolean> { updateAutomaticOrientation() }
    private var cachedVideoSizeBytes: Long? = null
    private var speedDialog: AlertDialog? = null
    private var secureActivity: Activity? = null
    private var originalWindowSecureFlag: Boolean? = null
    private var seeking = false
    private var zoomScale = 1f
    private var translationX = 0f
    private var translationY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var gestureStartX = 0f
    private var gestureStartY = 0f
    private var gestureStartPositionMs = 0L
    private var gestureSeekPositionMs = 0L
    private var gestureStartVolume = 0
    private var gestureStartBrightness = 0.5f
    private var gestureMode = VideoGestureMath.Gesture.UNDECIDED
    private var lastAppliedVolume = -1
    private var gestureStartBrightnessAdjustment: Float? = null
    private var transformPending = false
    private val applyTransform = Runnable {
        transformPending = false
        applyVideoTransform()
    }

    /** Optional navigation to the neighboring video in a mixed gallery. */
    var onPreviousVideo: (() -> Unit)? = null
        set(value) {
            field = value
            previousButton.visibility = if (value == null) View.INVISIBLE else View.VISIBLE
        }
    var onNextVideo: (() -> Unit)? = null
        set(value) {
            field = value
            nextButton.visibility = if (value == null) View.INVISIBLE else View.VISIBLE
        }

    /** Observes playback failures while the view keeps its own error details visible. */
    var onPlaybackError: ((Throwable?) -> Unit)? = null

    internal var onDownloadFinalized: ((Path) -> Unit)? = null

    /** Reports control visibility only while this page is the foreground page. */
    var onControlsVisibilityChanged: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            if (active) value?.invoke(areControlsVisible)
        }

    val areControlsVisible: Boolean
        get() = controls.visibility == View.VISIBLE

    /** Return the duration and the dimensions of the currently cached video track. */
    fun getPlaybackInfo(): VideoPlaybackInfo {
        val player = mediaPlayer
        if (player != null) {
            cachePlaybackInfo(player)
        }
        cacheVideoSize()
        return VideoPlaybackInfo(
            playbackState.durationMs, cachedVideoWidth, cachedVideoHeight, cachedVideoSizeBytes
        )
    }

    private val updateProgress = object : Runnable {
        override fun run() {
            val player = mediaPlayer ?: return
            if (playbackState.isCompleted) {
                renderProgress(playbackState.durationMs, playbackState.durationMs)
                return
            }
            if (hasPrepared && !seeking && gestureMode != VideoGestureMath.Gesture.SEEK) updateProgress(player)
            if (active && player.isPlaying) main.postDelayed(this, PROGRESS_INTERVAL_MS)
        }
    }

    private val hideControls = Runnable {
        if (shouldAutoHidePlaybackControls(isAudioMode, active, isPlaybackRunning)
            && !seeking && gestureMode != VideoGestureMath.Gesture.SEEK && speedDialog?.isShowing != true) {
            setControlsVisible(false)
        }
    }
    private val hideGestureFeedback = Runnable { gestureFeedback.visibility = View.GONE }

    init {
        isSaveEnabled = false
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        videoLayout.isSaveEnabled = false
        audioIdentity.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(28), dp(24), dp(28), dp(24))
            setBackgroundColor(Color.rgb(22, 22, 22))
            visibility = View.GONE
            isSaveEnabled = false
        }
        audioIcon.apply {
            setImageResource(R.drawable.audio_icon_white_24dp)
            contentDescription = context.getString(R.string.audio_preview_icon_description)
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(80)).apply {
                bottomMargin = dp(24)
            }
            isSaveEnabled = false
        }
        audioTitle.apply {
            gravity = Gravity.CENTER
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Title)
            setTextColor(Color.WHITE)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.MIDDLE
            isSaveEnabled = false
        }
        audioSubtitle.apply {
            gravity = Gravity.CENTER
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Body1)
            setTextColor(0xFFCCCCCC.toInt())
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(8), 0, 0)
            isSaveEnabled = false
        }
        audioIdentity.addView(audioIcon)
        audioIdentity.addView(audioTitle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        audioIdentity.addView(audioSubtitle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        playbackErrorView.isSaveEnabled = false
        playPauseButton.setOnClickListener { togglePlayback() }
        previousButton.setOnClickListener { onPreviousVideo?.invoke() }
        nextButton.setOnClickListener { onNextVideo?.invoke() }
        seekBackButton.setOnClickListener { skipBy(-DOUBLE_TAP_SEEK_MS) }
        seekForwardButton.setOnClickListener { skipBy(DOUBLE_TAP_SEEK_MS) }
        speedButton.setOnClickListener { showPlaybackSpeedDialog() }
        resetSpeedButton.setOnClickListener { setPlaybackRate(VideoPlaybackRate.DEFAULT) }
        rotateButton.setOnClickListener {
            activity?.let { orientationSession?.rotate(orientationOwner, it) }
            showControls()
        }
        listOf(previousButton, seekBackButton, playPauseButton, seekForwardButton, nextButton,
            speedButton, resetSpeedButton, rotateButton, seekBar).forEach(::protectControlTouch)
        previousButton.visibility = View.INVISIBLE
        nextButton.visibility = View.INVISIBLE
        TooltipCompat.setTooltipText(rotateButton, context.getString(R.string.video_controls_rotate))
        elapsedTimeLabel.apply {
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            textSize = 12f
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            isSaveEnabled = false
            setPadding(dp(8), 0, dp(4), 0)
            contentDescription = context.getString(R.string.video_controls_elapsed_time)
        }
        durationLabel.apply {
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.WHITE)
            textSize = 12f
            fontFeatureSettings = "tnum"
            includeFontPadding = false
            isSaveEnabled = false
            setPadding(dp(4), 0, dp(8), 0)
            contentDescription = context.getString(R.string.video_controls_duration)
        }
        gestureFeedback.apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = feedbackBackground(0xCC151515.toInt())
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            isSaveEnabled = false
        }
        gestureSurface.apply {
            isClickable = true
            isFocusable = false
            isSaveEnabled = false
            setOnTouchListener(::onVideoTouch)
        }
        seekBar.apply {
            max = SEEK_MAX
            progressDrawable = seekTrackDrawable()
            thumb = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setSize(dp(8), dp(8))
            }
            isSaveEnabled = false
            contentDescription = context.getString(R.string.video_controls_seek_position)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) showTimeForProgress(progress)
                }

                override fun onStartTrackingTouch(bar: SeekBar) {
                    seeking = true
                    main.removeCallbacks(hideControls)
                    setControlsVisible(true)
                }

                override fun onStopTrackingTouch(bar: SeekBar) {
                    seeking = false
                    val length = playbackState.duration(mediaPlayer?.length ?: 0)
                    if (hasPrepared && length > 0) seekTo(length * bar.progress / SEEK_MAX)
                    mediaPlayer?.let(::updateProgress)
                    scheduleControlsHide()
                }
            })
        }
        buttonRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isSaveEnabled = false
            addView(previousButton, buttonLayoutParams())
            addView(seekBackButton, buttonLayoutParams())
            addView(playPauseButton, buttonLayoutParams(isPrimary = true))
            addView(seekForwardButton, buttonLayoutParams())
            addView(nextButton, buttonLayoutParams())
        }
        speedRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isSaveEnabled = false
            addView(elapsedTimeLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
            addView(durationLabel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))
            addView(Space(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(speedButton, buttonLayoutParams())
            addView(resetSpeedButton, buttonLayoutParams())
            addView(rotateButton, buttonLayoutParams())
        }
        controls.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(8))
            background = resources.getDrawable(R.drawable.video_controls_gradient, context.theme)
            isSaveEnabled = false
            applySystemWindowInsetsToPadding(left = true, right = true, bottom = true)
            addView(buttonRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
            addView(speedRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)))
            addView(seekBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
        }
        addView(videoLayout, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(audioIdentity, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        videoLayout.addOnLayoutChangeListener { view, left, top, right, bottom, _, _, _, _ ->
            view.pivotX = (right - left) / 2f
            view.pivotY = (bottom - top) / 2f
            clampTranslation()
            updateVideoTransform()
        }
        addView(gestureSurface, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(controls, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setControlsVisible(false)
        updateSpeedControls()
        addView(gestureFeedback, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        addView(playbackErrorView, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        zoomDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                beginPinch()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomScale = (zoomScale * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                clampTranslation()
                updateVideoTransform()
                return true
            }
        })
        gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
                if (isAudioMode) showControls() else toggleControls()
                return true
            }

            override fun onDoubleTap(event: MotionEvent): Boolean {
                if (zoomScale == MIN_ZOOM && !VideoGestureMath.isPagerEdge(
                        event.x, gestureSurface.width.toFloat(), dp(PAGER_EDGE_WIDTH_DP).toFloat(), zoomed = false
                    )) {
                    val forward = event.x >= width / 2f
                    skipBy(if (forward) DOUBLE_TAP_SEEK_MS else -DOUBLE_TAP_SEEK_MS)
                }
                return true
            }
        })
        resetZoom()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateWindowSecureFlag()
    }

    /** Bind a source without opening it until this page becomes active. */
    @MainThread
    fun open(path: Path) = open(path, MimeType.guessFromPath(path.toString()))

    /** Bind a source without opening it until this page becomes active. */
    @MainThread
    fun open(path: Path, mimeType: MimeType) = open(path, mimeType, VideoPlaybackSnapshot.DEFAULT)

    /** Bind a source and restore playback state saved by the hosting activity. */
    @MainThread
    fun open(path: Path, mimeType: MimeType, snapshot: VideoPlaybackSnapshot) {
        dismissSpeedDialog()
        releasePlayback()
        boundPath = path
        this.mimeType = mimeType
        partialMp4 = null
        partialFileKey = null
        avformatSize = null
        waitingForPartialMp4 = false
        isAudioMode = mimeType.isAudio
        rotateButton.visibility = if (isAudioMode) View.GONE else View.VISIBLE
        videoLayout.visibility = if (isAudioMode) View.GONE else View.VISIBLE
        audioIdentity.visibility = if (isAudioMode) View.VISIBLE else View.GONE
        audioTitle.text = path.fileName?.toString() ?: path.toString()
        audioSubtitle.text = context.getString(R.string.audio_preview_identity_format, mimeType.subtype)
        userWantsPlayback = snapshot.shouldPlay
        savedPositionMs = snapshot.positionMs.coerceAtLeast(0)
        playbackState.resetForNewSource()
        if (savedPositionMs > 0) playbackState.prepareSeek(savedPositionMs)
        playbackRate = VideoPlaybackRate.normalize(snapshot.playbackRate)
        cachedVideoWidth = null
        cachedVideoHeight = null
        videoIsLandscape = null
        cachedVideoSizeBytes = null
        playedPartialThroughMs = savedPositionMs
        updateSpeedControls()
        updateWindowSecureFlag()
        playbackErrorView.clear()
        gestureSurface.isEnabled = true
        setControlsVisible(true)
        resetZoom()
        if (active) {
            if (isAudioMode) stopAutomaticOrientation(clear = true)
            else {
                startAutomaticOrientation()
                brightnessSession.activate(this, activity?.window)
            }
            startPlayback()
        }
    }

    /** Only the selected, foreground page should hold a native decoder. */
    @MainThread
    fun setActive(active: Boolean) {
        if (this.active == active) return
        this.active = active
        if (active) {
            if (!isAudioMode) {
                startAutomaticOrientation()
                brightnessSession.activate(this, activity?.window)
            }
            if (waitingForPartialMp4) {
                watchPartialMp4Growth()
                return
            }
            gestureSurface.isEnabled = true
            val controlsWereVisible = areControlsVisible
            showControls()
            if (controlsWereVisible) onControlsVisibilityChanged?.invoke(true)
            if (boundPath != null && mediaPlayer == null) startPlayback()
        } else {
            stopAutomaticOrientation(clear = false)
            dismissSpeedDialog()
            setControlsVisible(false)
            brightnessSession.deactivate(this)
            main.removeCallbacks(hideControls)
            main.removeCallbacks(hideGestureFeedback)
            releasePlayback(preservePosition = true)
        }
    }

    @MainThread
    fun releasePlayback() = releasePlayback(preservePosition = true)

    /** Drop the path reference as well as every decoder and descriptor. */
    @MainThread
    fun clearSource() {
        stopAutomaticOrientation(clear = true)
        active = false
        dismissSpeedDialog()
        releasePlayback(preservePosition = false)
        boundPath = null
        mimeType = null
        partialMp4 = null
        partialFileKey = null
        avformatSize = null
        waitingForPartialMp4 = false
        isAudioMode = false
        audioIdentity.visibility = View.GONE
        playbackState.resetForNewSource()
        playbackRate = VideoPlaybackRate.DEFAULT
        cachedVideoWidth = null
        cachedVideoHeight = null
        videoIsLandscape = null
        cachedVideoSizeBytes = null
        playedPartialThroughMs = 0
        playbackErrorView.clear()
        updateSpeedControls()
        setControlsVisible(false)
        onPlaybackError = null
        onDownloadFinalized = null
        onPreviousVideo = null
        onNextVideo = null
        brightnessSession.deactivate(this)
        restoreWindowSecureFlag()
        openingScope.cancel()
    }

    val isPlaying: Boolean
        get() = mediaPlayer?.isPlaying == true

    /** Capture the current position and play state before an activity recreation. */
    fun getPlaybackSnapshot(): VideoPlaybackSnapshot {
        val position = playbackState.pendingSeekPositionMs ?: run {
            val playerPosition = try {
                mediaPlayer?.time?.takeIf { it >= 0 }
            } catch (_: RuntimeException) {
                null
            }
            playerPosition ?: savedPositionMs
        }
        return VideoPlaybackSnapshot(
            positionMs = position.coerceAtLeast(0),
            playbackRate = playbackRate,
            shouldPlay = userWantsPlayback && !playbackState.isCompleted
        )
    }

    private fun startPlayback(tryAvformat: Boolean = false) {
        val path = boundPath ?: return
        if (!active || mediaPlayer != null || sourceOpenJob?.isActive == true) return
        val inspectMp4 = mimeType?.value == "video/mp4" &&
            (path.isLinuxPath || PartialMp4Probe.isDownloadName(path.fileName?.toString().orEmpty()))
        val previousPartial = partialMp4
        val previousKey = partialFileKey
        waitingForPartialMp4 = false
        partialGrowthJob?.cancel()
        partialGrowthJob = null
        lastPlaybackPositionMs = savedPositionMs
        resetErrorForPlaybackAttempt()
        val generation = playbackGeneration
        val result = AtomicReference<PlaybackSource?>()
        sourceOpenJob = openingScope.launch {
            try {
                val opened = withContext(Dispatchers.IO) {
                    runInterruptible {
                        val observed = previousKey?.let { resolveDownload(path, it) }
                        val actualPath = observed?.path ?: path
                        val info = if (inspectMp4) inspectPartialMp4(actualPath) else null
                        val fileKey = if (info != null && path.isLinuxPath) {
                            observed?.key ?: try { readDownloadFile(actualPath).key } catch (_: IOException) { null }
                        } else null
                        val source = if (info != null && (!info.hasMoov || !info.hasMediaData)) {
                            null
                        } else {
                            openSource(actualPath).also(result::set)
                        }
                        OpenedPlayback(actualPath, source, info, fileKey, observed?.size)
                    }
                }
                if (!active || generation != playbackGeneration || boundPath != path) {
                    opened.source?.close()
                    result.set(null)
                    return@launch
                }
                result.set(null)
                sourceOpenJob = null
                if (opened.path != path) {
                    boundPath = opened.path
                    onDownloadFinalized?.invoke(opened.path)
                }
                if (previousPartial != null && opened.observedSize?.let { it < previousPartial.size } == true) {
                    playbackState.resetForNewSource()
                    savedPositionMs = 0
                    lastPlaybackPositionMs = 0
                    playedPartialThroughMs = 0
                }
                val info = opened.partial
                partialMp4 = info
                partialFileKey = opened.fileKey
                cachedVideoSizeBytes = info?.size
                val source = opened.source
                if (source == null) {
                    waitForPartialMp4(checkNotNull(info).waitingMessage)
                } else {
                    val avformat = info != null && info.supportsAvformatRetry &&
                        (tryAvformat || avformatSize == info.size)
                    if (avformat) avformatSize = info?.size
                    startNativePlayback(source, generation, avformat)
                }
            } catch (e: CancellationException) {
                result.getAndSet(null)?.close()
            } catch (e: Exception) {
                result.getAndSet(null)?.close()
                if (generation == playbackGeneration && active) {
                    if (previousPartial != null && (e is NoSuchFileException || e is FileNotFoundException)) {
                        waitForPartialMp4(previousPartial.waitingMessage)
                    } else {
                        e.printStackTrace()
                        showPlaybackError(e)
                    }
                }
            } catch (e: LinkageError) {
                result.getAndSet(null)?.close()
                if (generation == playbackGeneration && active) {
                    e.printStackTrace()
                    showPlaybackError(e)
                }
            }
        }
    }

    private fun inspectPartialMp4(path: Path): PartialMp4Info? = try {
        val downloadName = PartialMp4Probe.isDownloadName(path.fileName?.toString().orEmpty())
        PartialMp4Probe.inspect(path)?.takeIf {
            !it.hasMoov || !it.hasMediaData || it.isTruncated ||
                (downloadName && it.isFragmented && !it.hasFinalFragmentIndex)
        }
    } catch (error: IOException) {
        if (Thread.currentThread().isInterrupted) throw error
        null
    }

    private val PartialMp4Info.supportsAvformatRetry: Boolean
        get() = hasMoov && hasMediaData && isTruncated && !isFragmented

    private val PartialMp4Info.waitingMessage: Int
        get() = if (hasMoov) R.string.video_partial_data_needed else R.string.video_partial_index_missing

    private fun onPartialMp4Stopped(info: PartialMp4Info) {
        if (info.supportsAvformatRetry && avformatSize != info.size) {
            // Reopen the same prefix at the last playback time using LibVLC's alternative demuxer.
            preservePartialPosition()
            startPlayback(tryAvformat = true)
        } else {
            waitForPartialMp4(info.waitingMessage)
        }
    }

    private fun waitForPartialMp4(message: Int) {
        preservePartialPosition()
        waitingForPartialMp4 = true
        gestureSurface.isEnabled = false
        setControlsVisible(false)
        playbackErrorView.showMessage(R.string.video_partial_waiting, message)
        playbackErrorView.setAction(context.getText(R.string.retry)) { startPlayback() }
        watchPartialMp4Growth()
    }

    private fun preservePartialPosition() {
        val resumeAt = playbackState.pendingSeekPositionMs ?: lastPlaybackPositionMs
        releasePlayback(preservePosition = false)
        savedPositionMs = resumeAt
        playbackState.prepareSeek(resumeAt)
    }

    private fun watchPartialMp4Growth() {
        val path = boundPath ?: return
        val previousSize = partialMp4?.size ?: return
        val expectedKey = partialFileKey
        if (!active || !waitingForPartialMp4 || !path.isLinuxPath || partialGrowthJob?.isActive == true) {
            return
        }
        partialGrowthJob = openingScope.launch {
            while (true) {
                delay(PARTIAL_MP4_RECHECK_MS)
                val observed = withContext(Dispatchers.IO) {
                    runInterruptible {
                        try { resolveDownload(path, expectedKey) } catch (_: IOException) { null }
                    }
                }
                if (!active || !waitingForPartialMp4 || boundPath != path) return@launch
                if (observed != null && (observed.size > previousSize || observed.path != path)) {
                    partialGrowthJob = null
                    startPlayback()
                    return@launch
                }
            }
        }
    }

    private fun resolveDownload(path: Path, expectedKey: Any?): DownloadFile {
        val file = try {
            readDownloadFile(path)
        } catch (error: NoSuchFileException) {
            val name = path.fileName?.toString() ?: throw error
            val completedName = name.substringBeforeLast('.')
            if (expectedKey == null || !PartialMp4Probe.isDownloadName(name) ||
                !completedName.endsWith(".mp4", ignoreCase = true)
            ) throw error
            readDownloadFile(path.resolveSibling(completedName))
        }
        if (expectedKey != null && file.key != expectedKey) {
            throw NoSuchFileException(path.toString())
        }
        return file
    }

    private fun readDownloadFile(path: Path): DownloadFile {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isRegularFile) throw NoSuchFileException(path.toString())
        return DownloadFile(path, attributes.size(), attributes.fileKey())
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

    private fun startNativePlayback(source: PlaybackSource, generation: Int, avformat: Boolean) {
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
                            cachePlaybackInfo(player)
                            applyPlaybackRate(player)
                            applyPendingSeek(player)
                            if (!userWantsPlayback) player.pause()
                            updatePlayPauseControls()
                            updateProgress(player)
                            main.removeCallbacks(updateProgress)
                            if (player.isPlaying && !playbackState.isCompleted) main.post(updateProgress)
                            scheduleControlsHide()
                        }
                        MediaPlayer.Event.Paused, MediaPlayer.Event.Stopped -> {
                            updatePlayPauseControls()
                            showControls()
                        }
                        MediaPlayer.Event.EndReached -> {
                            val partial = partialMp4
                            if (partial != null) {
                                onPartialMp4Stopped(partial)
                                return@post
                            }
                            playbackState.markCompleted(player.length)
                            savedPositionMs = playbackState.durationMs
                            userWantsPlayback = false
                            updatePlayPauseControls()
                            main.removeCallbacks(updateProgress)
                            renderProgress(playbackState.durationMs, playbackState.durationMs)
                            showControls()
                        }
                        MediaPlayer.Event.TimeChanged -> {
                            if (partialMp4 != null && hasPrepared &&
                                playbackState.pendingSeekPositionMs == null && event.timeChanged >= 0
                            ) {
                                recordPartialProgress(event.timeChanged)
                            }
                        }
                        MediaPlayer.Event.SeekableChanged -> applyPendingSeek(player)
                        MediaPlayer.Event.Vout, MediaPlayer.Event.ESSelected -> cachePlaybackInfo(player)
                        MediaPlayer.Event.EncounteredError -> {
                            val partial = partialMp4
                            if (partial != null) {
                                onPartialMp4Stopped(partial)
                            } else {
                                showPlaybackError()
                                releasePlayback(preservePosition = true)
                            }
                        }
                    }
                }
            }
            player.setEventListener(listener)
            if (!isAudioMode) player.attachViews(videoLayout, null, false, true)
            sourceDescriptor = source.descriptor
            cacheVideoSize()
            vaultSource = source.vaultSource
            val media = Media(vlc, source.descriptor.fileDescriptor)
            if (avformat) media.addOption(":demux=avformat")
            player.media = media
            media.release()
            applyPlaybackRate(player)
            player.play()
            updatePlayPauseControls()
        } catch (e: Exception) {
            source.close()
            e.printStackTrace()
            showPlaybackError(e)
            releasePlayback(preservePosition = true)
        } catch (e: LinkageError) {
            source.close()
            e.printStackTrace()
            showPlaybackError(e)
            releasePlayback(preservePosition = true)
        }
    }

    private fun togglePlayback() {
        if (playbackState.isCompleted && playbackState.pendingSeekPositionMs == null) {
            restartPlaybackAt(0)
            return
        }
        val player = mediaPlayer
        if (playbackState.pendingSeekPositionMs != null && player != null) {
            userWantsPlayback = !userWantsPlayback
            if (userWantsPlayback) player.play() else if (player.isPlaying) player.pause()
            updatePlayPauseControls()
            showControls()
            return
        }
        if (player == null) {
            userWantsPlayback = !userWantsPlayback
            if (active && boundPath != null) startPlayback()
            updatePlayPauseControls()
            showControls()
            return
        }
        if (player.isPlaying) {
            savedPositionMs = player.time.coerceAtLeast(0)
            userWantsPlayback = false
            player.pause()
            showControls()
        } else {
            userWantsPlayback = true
            player.play()
            scheduleControlsHide()
        }
        updatePlayPauseControls()
    }

    private fun seekTo(requestedPositionMs: Long): Boolean {
        val length = playbackState.duration(mediaPlayer?.length ?: 0)
        if (!hasPrepared || length <= 0) return false
        val target = clampSeekPosition(requestedPositionMs)
        if (playbackState.isCompleted) {
            restartPlaybackAt(target)
            return true
        }
        val player = mediaPlayer ?: return false
        player.time = target
        savedPositionMs = target
        lastPlaybackPositionMs = target
        renderProgress(target, length)
        return true
    }

    private fun restartPlaybackAt(positionMs: Long) {
        val target = playbackState.clampPosition(positionMs)
        releasePlayback(preservePosition = false)
        // Set this after release: releasing an old EOF player must not replace the selected target.
        playbackState.prepareSeek(target)
        savedPositionMs = target
        userWantsPlayback = true
        renderProgress(target, playbackState.durationMs)
        showControls()
        if (active && boundPath != null) startPlayback()
        updatePlayPauseControls()
    }

    private fun releasePlayback(preservePosition: Boolean) {
        playbackGeneration++
        sourceOpenJob?.cancel()
        sourceOpenJob = null
        partialGrowthJob?.cancel()
        partialGrowthJob = null
        main.removeCallbacks(updateProgress)
        main.removeCallbacks(hideControls)
        removeCallbacks(applyTransform)
        transformPending = false
        main.removeCallbacks(hideGestureFeedback)
        gestureFeedback.visibility = View.GONE
        gestureMode = VideoGestureMath.Gesture.UNDECIDED
        seeking = false
        val oldPlayer = mediaPlayer
        if (preservePosition && oldPlayer != null) {
            try {
                val hasPendingSeek = playbackState.pendingSeekPositionMs != null
                savedPositionMs = playbackState.positionForRelease(
                    oldPlayer.time.coerceAtLeast(0), oldPlayer.length
                )
                playbackState.prepareSeek(savedPositionMs)
                if (!hasPendingSeek) userWantsPlayback = oldPlayer.isPlaying || userWantsPlayback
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
        if (playbackState.durationMs > 0) {
            renderProgress(savedPositionMs, playbackState.durationMs)
        } else {
            seekBar.progress = 0
        }
        updatePlayPauseControls()
    }

    private fun showPlaybackError(throwable: Throwable? = null) {
        videoIsLandscape = null
        if (active) activity?.let { orientationSession?.update(orientationOwner, it, false) }
        gestureSurface.isEnabled = false
        setControlsVisible(false)
        main.removeCallbacks(hideControls)
        brightnessSession.deactivate(this)
        playbackErrorView.showError(throwable, ErrorContext.VIDEO)
        val errorCallback = onPlaybackError
        errorCallback?.invoke(throwable)
    }

    private fun resetErrorForPlaybackAttempt() {
        playbackErrorView.clear()
        gestureSurface.isEnabled = true
    }

    private fun updatePlayPauseControls() {
        val playing = isPlaying
        keepScreenOn = active && playing && userWantsPlayback && !isAudioMode &&
            !playbackState.isCompleted && boundPath?.isCryptomatorPath == true
        val label = context.getString(
            if (playing || (mediaPlayer == null && userWantsPlayback)) {
                R.string.video_preview_pause
            } else {
                R.string.video_preview_play
            }
        )
        playPauseButton.setImageResource(
            if (label == context.getString(R.string.video_preview_pause)) {
                R.drawable.video_control_pause
            } else {
                R.drawable.video_control_play
            }
        )
        playPauseButton.contentDescription = label
    }

    private fun showPlaybackSpeedDialog() {
        if (speedDialog?.isShowing == true) return
        main.removeCallbacks(hideControls)
        setControlsVisible(true)

        val speedValue = TextView(context).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            setTextAppearance(androidx.appcompat.R.style.TextAppearance_AppCompat_Title)
            text = formatPlaybackRate(playbackRate)
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            contentDescription = context.getString(
                R.string.video_controls_playback_speed_current, formatPlaybackRate(playbackRate)
            )
        }
        val slider = Slider(context).apply {
            valueFrom = VideoPlaybackRate.MIN
            valueTo = VideoPlaybackRate.MAX
            stepSize = VideoPlaybackRate.STEP
            value = playbackRate
            setLabelFormatter { formatPlaybackRate(it) }
            contentDescription = context.getString(R.string.video_controls_playback_speed)
            isSaveEnabled = false
            isSaveFromParentEnabled = false
        }
        slider.addOnChangeListener { _, value, _ ->
            setPlaybackRate(VideoPlaybackRate.normalize(value))
            speedValue.text = formatPlaybackRate(playbackRate)
            speedValue.contentDescription = context.getString(
                R.string.video_controls_playback_speed_current, formatPlaybackRate(playbackRate)
            )
        }
        val resetButton = MaterialButton(context).apply {
            text = context.getString(R.string.video_controls_reset_speed_dialog)
            isAllCaps = false
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            setOnClickListener { slider.value = VideoPlaybackRate.DEFAULT }
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), 0)
            isSaveEnabled = false
            isSaveFromParentEnabled = false
            addView(speedValue, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)))
            addView(slider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)))
            addView(resetButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            })
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.video_controls_playback_speed)
            .setView(content)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        speedDialog = dialog
        dialog.setOnDismissListener {
            if (speedDialog === dialog) speedDialog = null
            scheduleControlsHide()
        }
        val activityFlags = activity?.window?.attributes?.flags ?: 0
        val activityIsSecure = activityFlags and WindowManager.LayoutParams.FLAG_SECURE != 0
        if (boundPath?.isCryptomatorPath == true || activityIsSecure) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dialog.show()
    }

    private fun dismissSpeedDialog() {
        speedDialog?.dismiss()
        speedDialog = null
    }

    private fun setPlaybackRate(rate: Float) {
        playbackRate = VideoPlaybackRate.normalize(rate)
        mediaPlayer?.let(::applyPlaybackRate)
        updateSpeedControls()
    }

    private fun applyPlaybackRate(player: MediaPlayer) {
        try {
            player.rate = playbackRate
        } catch (_: RuntimeException) { }
    }

    private fun updateSpeedControls() {
        speedButton.text = formatPlaybackRate(playbackRate)
        speedButton.contentDescription = context.getString(
            R.string.video_controls_playback_speed_current, formatPlaybackRate(playbackRate)
        )
        resetSpeedButton.visibility = if (abs(playbackRate - VideoPlaybackRate.DEFAULT) >= RATE_EPSILON) {
            View.VISIBLE
        } else {
            View.GONE
        }
        TooltipCompat.setTooltipText(resetSpeedButton, context.getString(R.string.video_controls_reset_speed))
    }

    private fun formatPlaybackRate(rate: Float): String =
        context.getString(R.string.video_controls_speed_value, rate)

    private fun updateProgress(player: MediaPlayer) {
        if (!hasPrepared) return
        val length = playbackState.duration(player.length)
        val position = if (playbackState.isCompleted) length else player.time.coerceAtLeast(0)
        if (partialMp4 != null && playbackState.pendingSeekPositionMs == null && position > 0) {
            recordPartialProgress(position)
        }
        renderProgress(position, length)
    }

    private fun recordPartialProgress(positionMs: Long) {
        lastPlaybackPositionMs = maxOf(lastPlaybackPositionMs, positionMs)
        playedPartialThroughMs = maxOf(playedPartialThroughMs, positionMs)
    }

    private fun clampSeekPosition(requestedMs: Long): Long =
        playbackState.clampPosition(requestedMs).let {
            if (partialMp4 != null) it.coerceAtMost(playedPartialThroughMs) else it
        }

    private fun renderProgress(positionMs: Long, lengthMs: Long) {
        val length = lengthMs.coerceAtLeast(0)
        val position = positionMs.coerceIn(0, length)
        if (!seeking && length > 0) {
            seekBar.progress = (position.toDouble() * SEEK_MAX / length).toInt().coerceIn(0, SEEK_MAX)
        }
        elapsedTimeLabel.text = formatTime(position)
        durationLabel.text = formatTime(length)
    }

    private fun showTimeForProgress(progress: Int) {
        val length = playbackState.duration(mediaPlayer?.length ?: 0)
        if (length > 0) {
            elapsedTimeLabel.text = formatTime(clampSeekPosition(length * progress / SEEK_MAX))
            durationLabel.text = formatTime(length)
        }
    }

    private fun cachePlaybackInfo(player: MediaPlayer) {
        playbackState.duration(player.length)
        try {
            player.currentVideoTrack?.let { track ->
                updateVideoTrack(track)
            }
        } catch (_: RuntimeException) { }
    }

    private fun updateVideoTrack(track: IMedia.VideoTrack) {
        if (track.width <= 0 || track.height <= 0) return
        cachedVideoWidth = track.width
        cachedVideoHeight = track.height
        videoIsLandscape = isLandscapeVideo(track.width, track.height,
            track.sarNum, track.sarDen, track.orientation)
        updateAutomaticOrientation()
    }

    private fun startAutomaticOrientation() {
        val host = activity ?: return
        orientationSession?.activate(orientationOwner, host, Settings.VIDEO_AUTO_LANDSCAPE.valueCompat)
        if (!observingOrientationPreference) {
            observingOrientationPreference = true
            Settings.VIDEO_AUTO_LANDSCAPE.observeForever(orientationPreferenceObserver)
        }
    }

    private fun stopAutomaticOrientation(clear: Boolean) {
        if (observingOrientationPreference) {
            Settings.VIDEO_AUTO_LANDSCAPE.removeObserver(orientationPreferenceObserver)
            observingOrientationPreference = false
        }
        if (clear) activity?.let { orientationSession?.clear(orientationOwner, it) }
        else orientationSession?.deactivate(orientationOwner)
    }

    private fun updateAutomaticOrientation() {
        if (!active) return
        val host = activity ?: return
        val landscape = if (isAudioMode || !Settings.VIDEO_AUTO_LANDSCAPE.valueCompat) false
            else videoIsLandscape ?: return
        orientationSession?.update(orientationOwner, host, landscape)
    }

    private fun cacheVideoSize() {
        if (cachedVideoSizeBytes != null) return
        cachedVideoSizeBytes = try {
            sourceDescriptor?.statSize?.takeIf { it >= 0 }
        } catch (_: Exception) {
            null
        }
    }

    private fun applyPendingSeek(player: MediaPlayer) {
        if (!player.isSeekable) return
        val target = playbackState.pendingSeekPositionMs ?: return
        try {
            player.time = target
            playbackState.markPendingSeekApplied()
            savedPositionMs = target
            renderProgress(target, playbackState.duration(player.length))
            if (active && player.isPlaying) {
                main.removeCallbacks(updateProgress)
                main.post(updateProgress)
            }
        } catch (_: RuntimeException) {
            // Keep playback alive if the native player temporarily rejects a seek.
            playbackState.prepareSeek(target)
        }
    }

    private fun formatTime(milliseconds: Long): String {
        val seconds = (milliseconds / 1000).coerceAtLeast(0)
        val hours = seconds / 3600
        val minutes = seconds % 3600 / 60
        val remainder = seconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, remainder)
        else "%d:%02d".format(minutes, remainder)
    }

    private fun onVideoTouch(view: View, event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        if (isAudioMode) return true
        zoomDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pagerEdge = VideoGestureMath.isPagerEdge(
                    event.x, gestureSurface.width.toFloat(), dp(PAGER_EDGE_WIDTH_DP).toFloat(),
                    zoomed = zoomScale > MIN_ZOOM
                )
                gestureMode = if (pagerEdge) VideoGestureMath.Gesture.PAGER
                    else VideoGestureMath.Gesture.UNDECIDED
                gestureStartX = event.x
                gestureStartY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                gestureStartPositionMs = if (playbackState.isCompleted) {
                    playbackState.durationMs
                } else {
                    mediaPlayer?.time?.coerceAtLeast(0) ?: savedPositionMs
                }
                gestureSeekPositionMs = gestureStartPositionMs
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                gestureStartVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                lastAppliedVolume = gestureStartVolume
                gestureStartBrightness = currentScreenBrightness()
                gestureStartBrightnessAdjustment = brightnessSession.brightness
                parent?.requestDisallowInterceptTouchEvent(!pagerEdge)
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                beginPinch()
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (zoomDetector.isInProgress || event.pointerCount > 1) {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    return true
                }
                if (zoomScale > MIN_ZOOM) {
                    gestureMode = VideoGestureMath.Gesture.PAN
                    translationX += event.x - lastTouchX
                    translationY += event.y - lastTouchY
                    clampTranslation()
                    updateVideoTransform()
                    lastTouchX = event.x
                    lastTouchY = event.y
                    return true
                }
                if (gestureMode == VideoGestureMath.Gesture.UNDECIDED) {
                    gestureMode = VideoGestureMath.classify(
                        gestureStartX, gestureStartY,
                        event.x - gestureStartX, event.y - gestureStartY,
                        width.toFloat(), height.toFloat(), touchSlop.toFloat(), zoomScale > MIN_ZOOM,
                        dp(PAGER_EDGE_WIDTH_DP).toFloat()
                    )
                    when (gestureMode) {
                        VideoGestureMath.Gesture.SEEK -> {
                            seeking = true
                            main.removeCallbacks(hideControls)
                            showControls()
                        }
                        else -> Unit
                    }
                }
                when (gestureMode) {
                    VideoGestureMath.Gesture.SEEK -> updateGestureSeek(event.x)
                    VideoGestureMath.Gesture.BRIGHTNESS -> updateGestureBrightness(event.y)
                    VideoGestureMath.Gesture.VOLUME -> updateGestureVolume(event.y)
                    else -> Unit
                }
                lastTouchX = event.x
                lastTouchY = event.y
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val remainingIndex = if (event.actionIndex == 0) 1 else 0
                if (event.pointerCount > 1) {
                    lastTouchX = event.getX(remainingIndex)
                    lastTouchY = event.getY(remainingIndex)
                    gestureStartX = lastTouchX
                    gestureStartY = lastTouchY
                    gestureMode = if (zoomScale > MIN_ZOOM) {
                        VideoGestureMath.Gesture.PAN
                    } else {
                        VideoGestureMath.Gesture.IGNORED
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (gestureMode == VideoGestureMath.Gesture.SEEK) {
                    seeking = false
                    finishGestureSeek()
                }
                gestureMode = VideoGestureMath.Gesture.UNDECIDED
                parent?.requestDisallowInterceptTouchEvent(false)
                scheduleControlsHide()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelGestureAdjustment()
                if (gestureMode == VideoGestureMath.Gesture.SEEK) {
                    seeking = false
                    mediaPlayer?.let { updateProgress(it) }
                }
                gestureMode = VideoGestureMath.Gesture.UNDECIDED
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return true
    }

    private fun beginPinch() {
        if (gestureMode == VideoGestureMath.Gesture.PINCH) return
        cancelGestureAdjustment()
        if (gestureMode == VideoGestureMath.Gesture.SEEK) {
            seeking = false
            mediaPlayer?.let { updateProgress(it) }
        }
        gestureMode = VideoGestureMath.Gesture.PINCH
        main.removeCallbacks(hideGestureFeedback)
        gestureFeedback.visibility = View.GONE
    }

    private fun updateGestureSeek(currentX: Float) {
        val player = mediaPlayer ?: return
        val length = playbackState.duration(player.length)
        if (!hasPrepared || length <= 0) return
        gestureSeekPositionMs = VideoGestureMath.seekTarget(
            gestureStartPositionMs, currentX - gestureStartX, width.toFloat(), length
        )
        val difference = gestureSeekPositionMs - gestureStartPositionMs
        val signedDifference = (if (difference >= 0) "+" else "−") + formatTime(kotlin.math.abs(difference))
        elapsedTimeLabel.text = formatTime(gestureSeekPositionMs)
        showGestureFeedback(context.getString(
            R.string.video_controls_seek_feedback, signedDifference, formatTime(gestureSeekPositionMs)
        ))
    }

    private fun finishGestureSeek() {
        if (!hasPrepared || gestureSeekPositionMs == gestureStartPositionMs) return
        if (seekTo(gestureSeekPositionMs)) {
            mediaPlayer?.let(::updateProgress)
            scheduleControlsHide()
        }
    }

    private fun updateGestureBrightness(currentY: Float) {
        if (activity?.window == null) return
        val brightness = VideoGestureMath.brightnessTarget(
            gestureStartBrightness, currentY - gestureStartY, height.toFloat()
        )
        brightnessSession.setBrightness(this, brightness)
        showGestureFeedback(context.getString(R.string.video_controls_brightness, (brightness * 100).toInt()))
    }

    private fun updateGestureVolume(currentY: Float) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val maximum = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = VideoGestureMath.levelTarget(
            gestureStartVolume, currentY - gestureStartY, height.toFloat(), maximum
        )
        if (target != lastAppliedVolume) {
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
            lastAppliedVolume = target
        }
        val percentage = if (maximum > 0) target * 100 / maximum else 0
        showGestureFeedback(context.getString(R.string.video_controls_volume, percentage))
    }

    private fun cancelGestureAdjustment() {
        when (gestureMode) {
            VideoGestureMath.Gesture.BRIGHTNESS -> {
                brightnessSession.setBrightness(this, gestureStartBrightnessAdjustment)
            }
            VideoGestureMath.Gesture.VOLUME -> {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                audioManager.setStreamVolume(
                    AudioManager.STREAM_MUSIC,
                    gestureStartVolume,
                    AudioManager.FLAG_SHOW_UI
                )
            }
            else -> Unit
        }
    }

    private fun skipBy(deltaMs: Long) {
        val player = mediaPlayer ?: return
        val length = playbackState.duration(player.length)
        if (!hasPrepared || length <= 0) return
        val position = if (playbackState.isCompleted) length else player.time.coerceAtLeast(0)
        val target = VideoGestureMath.doubleTapTarget(position, deltaMs >= 0, length)
        if (!seekTo(target)) return
        val delta = target - position
        val signedDelta = (if (delta >= 0) "+" else "−") + formatTime(kotlin.math.abs(delta))
        showGestureFeedback(context.getString(
            R.string.video_controls_seek_feedback, signedDelta, formatTime(target)
        ))
        showControls()
    }

    private fun toggleControls() {
        if (areControlsVisible) {
            main.removeCallbacks(hideControls)
            setControlsVisible(false)
        } else {
            showControls()
        }
    }

    private fun showControls() {
        setControlsVisible(true)
        scheduleControlsHide()
    }

    private fun scheduleControlsHide() {
        main.removeCallbacks(hideControls)
        if (shouldAutoHidePlaybackControls(isAudioMode, active, isPlaybackRunning)
            && !seeking && gestureMode != VideoGestureMath.Gesture.SEEK && speedDialog?.isShowing != true) {
            main.postDelayed(hideControls, CONTROLS_HIDE_DELAY_MS)
        }
    }

    private fun setControlsVisible(visible: Boolean) {
        val visibility = if (visible) View.VISIBLE else View.GONE
        val changed = controls.visibility != visibility
        controls.visibility = visibility
        if (changed && active) onControlsVisibilityChanged?.invoke(visible)
    }

    private fun showGestureFeedback(text: String) {
        gestureFeedback.text = text
        gestureFeedback.visibility = View.VISIBLE
        main.removeCallbacks(hideGestureFeedback)
        main.postDelayed(hideGestureFeedback, GESTURE_FEEDBACK_DURATION_MS)
    }

    private val isPlaybackRunning: Boolean
        get() = mediaPlayer?.isPlaying == true

    private fun currentScreenBrightness(): Float {
        val brightness = activity?.window?.attributes?.screenBrightness ?: -1f
        return if (brightness >= 0f) brightness else {
            android.provider.Settings.System.getInt(context.contentResolver,
                android.provider.Settings.System.SCREEN_BRIGHTNESS, (DEFAULT_BRIGHTNESS * 255).toInt())
                .coerceIn(0, 255) / 255f
        }
    }

    private fun updateWindowSecureFlag() {
        val targetActivity = activity
        if (secureActivity != null && secureActivity !== targetActivity) restoreWindowSecureFlag()
        if (boundPath?.isCryptomatorPath == true && targetActivity != null) {
            val window = targetActivity.window
            if (secureActivity !== targetActivity) {
                originalWindowSecureFlag = window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                secureActivity = targetActivity
            }
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            restoreWindowSecureFlag()
        }
    }

    private fun restoreWindowSecureFlag() {
        val targetActivity = secureActivity ?: return
        val wasSecure = originalWindowSecureFlag == true
        if (wasSecure) {
            targetActivity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            targetActivity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        secureActivity = null
        originalWindowSecureFlag = null
    }

    private val activity: Activity?
        get() {
            var wrappedContext = context
            while (wrappedContext is ContextWrapper) {
                if (wrappedContext is Activity) return wrappedContext
                wrappedContext = wrappedContext.baseContext
            }
            return wrappedContext as? Activity
        }

    private fun updateVideoTransform() {
        if (transformPending) return
        transformPending = true
        postOnAnimation(applyTransform)
    }

    private fun applyVideoTransform() {
        videoLayout.pivotX = videoLayout.width / 2f
        videoLayout.pivotY = videoLayout.height / 2f
        videoLayout.scaleX = zoomScale
        videoLayout.scaleY = zoomScale
        videoLayout.translationX = translationX
        videoLayout.translationY = translationY
    }

    private fun clampTranslation() {
        val horizontalLimit = videoLayout.width * (zoomScale - 1f) / 2f
        val verticalLimit = videoLayout.height * (zoomScale - 1f) / 2f
        translationX = translationX.coerceIn(-horizontalLimit, horizontalLimit)
        translationY = translationY.coerceIn(-verticalLimit, verticalLimit)
    }

    private fun resetZoom() {
        zoomScale = 1f
        translationX = 0f
        translationY = 0f
        removeCallbacks(applyTransform)
        transformPending = false
        applyVideoTransform()
    }

    private fun controlButton(drawable: Int, description: Int, isPrimary: Boolean = false): ImageButton =
        ImageButton(context).apply {
            setImageResource(drawable)
            contentDescription = context.getString(description)
            scaleType = ImageView.ScaleType.CENTER
            background = if (isPrimary) primaryButtonBackground() else rippleBackground()
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            if (isPrimary) {
                minimumWidth = dp(56)
                minimumHeight = dp(56)
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            isSaveEnabled = false
            isFocusable = true
        }

    private fun speedButton(): TextView = TextView(context).apply {
        gravity = Gravity.CENTER
        textSize = 12f
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        includeFontPadding = false
        background = rippleBackground()
        minWidth = dp(48)
        minHeight = dp(48)
        isClickable = true
        isFocusable = true
        isSaveEnabled = false
        setPadding(dp(2), 0, dp(2), 0)
        TooltipCompat.setTooltipText(this, context.getString(R.string.video_controls_playback_speed))
    }

    private fun feedbackBackground(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(12).toFloat()
        setColor(color)
    }

    private fun buttonLayoutParams(isPrimary: Boolean = false): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(dp(if (isPrimary) 56 else 48), dp(if (isPrimary) 56 else 48))

    private fun rippleBackground(): android.graphics.drawable.Drawable {
        val attributes = context.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
        return try {
            attributes.getDrawable(0) ?: GradientDrawable()
        } finally {
            attributes.recycle()
        }
    }

    private fun primaryButtonBackground(): android.graphics.drawable.Drawable {
        val circle = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x55FFFFFF)
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
        }
        return android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x66FFFFFF), circle, mask
        )
    }

    private fun seekTrackDrawable(): LayerDrawable {
        val background = GradientDrawable().apply {
            setColor(0x66FFFFFF)
            cornerRadius = dp(1).toFloat()
            setSize(dp(1), dp(2))
        }
        val progress = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(1).toFloat()
            setSize(dp(1), dp(2))
        }
        return LayerDrawable(arrayOf(
            background,
            ClipDrawable(progress, Gravity.LEFT, ClipDrawable.HORIZONTAL)
        )).apply {
            setLayerHeight(0, dp(2))
            setLayerGravity(0, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
            setLayerHeight(1, dp(2))
            setLayerGravity(1, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
            setId(0, android.R.id.background)
            setId(1, android.R.id.progress)
        }
    }

    private fun protectControlTouch(view: View) {
        view.setOnTouchListener { touchedView, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> touchedView.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    touchedView.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private data class OpenedPlayback(
        val path: Path,
        val source: PlaybackSource?,
        val partial: PartialMp4Info?,
        val fileKey: Any?,
        val observedSize: Long?
    )

    private data class DownloadFile(val path: Path, val size: Long, val key: Any?)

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
        const val PARTIAL_MP4_RECHECK_MS = 2_000L
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 5f
        const val DOUBLE_TAP_SEEK_MS = 10_000L
        const val DEFAULT_BRIGHTNESS = 0.5f
        const val CONTROLS_HIDE_DELAY_MS = 3_500L
        const val GESTURE_FEEDBACK_DURATION_MS = 1_000L
        const val PAGER_EDGE_WIDTH_DP = 24
        const val RATE_EPSILON = 0.0001f
    }
}
