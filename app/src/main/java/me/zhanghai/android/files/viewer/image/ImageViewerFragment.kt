/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import me.zhanghai.android.files.fileaction.ArchivePasswordPrompt

import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnPreDraw
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.ViewModelProvider
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import dev.chrisbanes.insetter.applySystemWindowInsetsToPadding
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.databinding.ImageViewerFragmentBinding
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.delete
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.ui.ErrorContext
import me.zhanghai.android.files.ui.showUserErrorDialog
import me.zhanghai.android.files.ui.DepthPageTransformer
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableListParceler
import me.zhanghai.android.files.util.ParcelableState
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.createSendImageIntent
import me.zhanghai.android.files.util.createSendStreamIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.util.finish
import me.zhanghai.android.files.util.getState
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.mediumAnimTime
import me.zhanghai.android.files.util.putState
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.systemuihelper.SystemUiHelper
import me.zhanghai.android.files.viewer.video.createVideoDetailsDialog
import me.zhanghai.android.files.viewer.video.VideoBrightnessSession
import me.zhanghai.android.files.viewer.video.VideoOrientationSession
import java.io.IOException

class ImageViewerFragment : Fragment(), ConfirmDeleteDialogFragment.Listener,
    ImageAutoScrollDialogFragment.Listener {
    private val args by args<Args>()
    private val readOnlyPreview: Boolean
        get() = args.intent.getBooleanExtra(ImageViewerActivity.EXTRA_READ_ONLY_PREVIEW, false)

    private lateinit var paths: MutableList<Path>
    private var mimeTypesByPath: Map<Path, MimeType> = emptyMap()

    private lateinit var binding: ImageViewerFragmentBinding

    private lateinit var systemUiHelper: SystemUiHelper

    private lateinit var adapter: ImageViewerAdapter

    private lateinit var fileCache: ImageViewerFileCache
    private var lockListenerRegistered = false
    private var imageAppBarBackground: Drawable? = null
    private var videoDetailsJob: Job? = null
    private var videoDetailsDialog: AlertDialog? = null
    private var mediaOpenWithJob: Job? = null
    private var autoScrollIntervalSeconds = ImageAutoScrollController.DEFAULT_INTERVAL_SECONDS
    private val imageAutoScroll = ImageAutoScrollController(
        Handler(Looper.getMainLooper()),
        ::advanceToNextImage,
        ::onImageAutoScrollStateChanged
    )
    private val deletionModel by lazy { ViewModelProvider(this)[ImageDeletionViewModel::class.java] }
    private val playbackModel by lazy {
        ViewModelProvider(requireActivity())[ImageViewerPlaybackViewModel::class.java]
    }
    private val videoBrightnessSession by lazy {
        ViewModelProvider(requireActivity())[VideoBrightnessSession::class.java]
    }

    private val hasVaultPaths: Boolean
        get() = paths.any { it.isCryptomatorPath }

    private val lockListener = Runnable {
        if (isAdded) {
            val host = requireActivity()
            host.finish()
            imageAutoScroll.stop()
            dismissVideoDetails()
            if (::adapter.isInitialized) adapter.close()
            playbackModel.clear()
            videoBrightnessSession.clear()
            paths.clear()
            mimeTypesByPath = emptyMap()
            for (intent in listOf(args.intent, host.intent)) {
                intent.extraPath = null
                intent.extraPathList = emptyList()
            }
            host.setTitle(R.string.image_viewer_title)
            if (::binding.isInitialized) binding.toolbar.subtitle = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        autoScrollIntervalSeconds = savedInstanceState?.getInt(
            STATE_AUTO_SCROLL_INTERVAL_SECONDS,
            ImageAutoScrollController.DEFAULT_INTERVAL_SECONDS
        ) ?: ImageAutoScrollController.DEFAULT_INTERVAL_SECONDS
        val originalPaths: List<Path>
        try {
            originalPaths = args.intent.extraPathList
            paths = (savedInstanceState?.getState<State>()?.paths ?: originalPaths).toMutableList()
        } catch (e: RuntimeException) {
            // A Cryptomator path URI stops resolving as soon as its mount is locked or the
            // process is restored without the in-memory vault session.
            e.printStackTrace()
            paths = mutableListOf()
            return
        }
        if (paths.isEmpty() || paths.any { !it.isImageViewerFile }) {
            paths.clear()
            return
        }
        // The intent's MIME types are indexed by the original list, even after a deletion.
        mimeTypesByPath = MediaViewerPolicy.mimeTypes(
            originalPaths,
            ImageViewerActivity.mimeTypesFrom(args.intent),
            args.position,
            args.intent.type
        )
        setHasOptionsMenu(true)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        ImageViewerFragmentBinding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onActivityCreated(savedInstanceState: Bundle?) {
        super.onActivityCreated(savedInstanceState)

        if (activity?.isFinishing == true) return
        if (paths.isEmpty() || paths.any { !it.isImageViewerFile }) {
            finish()
            return
        }

        val activity = activity as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        // Our app bar will draw the status bar background.
        activity.window.statusBarColor = Color.TRANSPARENT
        binding.appBarLayout.applySystemWindowInsetsToPadding(left = true, top = true, right = true)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            mediaWindowInsets = insets
            updateImageErrorInsets()
            insets
        }
        binding.appBarLayout.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateImageErrorInsets()
        }
        imageAppBarBackground = binding.appBarLayout.background
        systemUiHelper = SystemUiHelper(
            activity, SystemUiHelper.LEVEL_IMMERSIVE, SystemUiHelper.FLAG_IMMERSIVE_STICKY
        ) { visible: Boolean ->
            // Revealing system bars with an edge swipe must not reveal a video title on its own.
            val appBarVisible = if (::adapter.isInitialized && adapter.hasCurrentMediaError()) {
                true
            } else if (isCurrentVideo && ::adapter.isInitialized) {
                adapter.currentVideoControlsVisible ?: true
            } else {
                visible
            }
            updateAppBarVisibility(appBarVisible)
        }
        // This will set up window flags.
        systemUiHelper.show()
        fileCache = ImageViewerFileCache(requireContext())
        val archivePasswordPrompt = ArchivePasswordPrompt(this)
        val initialPosition = paths.indexOf(playbackModel.currentPath).takeIf { it >= 0 }
            ?: args.position.coerceIn(paths.indices)
        playbackModel.currentPath = paths[initialPosition]
        adapter = ImageViewerAdapter(
            viewLifecycleOwner,
            fileCache,
            mimeTypesByPath,
            { systemUiHelper.toggle() },
            { position -> binding.viewPager.setCurrentItem(position, true) },
            ::onVideoControlsVisibilityChanged,
            initialPosition,
            { error -> archivePasswordPrompt.request(error).also { if (!it) finish() } },
            playbackSnapshots = playbackModel.snapshots,
            onOpenWith = ::openFailedMediaWith,
            onMediaError = ::showMediaError,
            videoBrightnessSession = videoBrightnessSession
        ).apply {
            replace(paths)
        }
        ViewCompat.requestApplyInsets(binding.root)
        updateImageErrorInsets()
        binding.viewPager.apply {
            // 1 is the default for the old androidx.viewpager.widget.ViewPager.
            offscreenPageLimit = 1
            adapter = this@ImageViewerFragment.adapter
            // ViewPager saves its position and will restore it later.
            setCurrentItem(initialPosition, false)
            setPageTransformer(DepthPageTransformer)
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    if (activity.isFinishing) return
                    val path = paths.getOrNull(position)?.takeIf { it.isImageViewerFile } ?: return
                    dismissVideoDetails()
                    playbackModel.currentPath = path
                    this@ImageViewerFragment.adapter.setCurrentPosition(position)
                    updateTitle()
                    if (isCurrentVideo) {
                        onVideoControlsVisibilityChanged(
                            this@ImageViewerFragment.adapter.currentVideoControlsVisible ?: true
                        )
                    } else {
                        systemUiHelper.show()
                        updateAppBarVisibility(true)
                    }
                    if (imageAutoScroll.isRunning) {
                        if (isCurrentVideo || position >= paths.lastIndex || isVideoAt(position + 1)) {
                            imageAutoScroll.stop()
                        } else {
                            imageAutoScroll.resetInterval()
                        }
                    }
                    activity.invalidateOptionsMenu()
                }
            })
        }
        if (hasVaultPaths) {
            CryptomatorSessions.forApplication(requireActivity().application).addLockListener(lockListener)
            lockListenerRegistered = true
        }
        deletionModel.completed.observe(viewLifecycleOwner) { completed ->
            if (completed.isEmpty()) return@observe
            completed.filter { it in paths }.forEach(::removeDeletedImage)
            deletionModel.acknowledge(completed)
        }
        deletionModel.failure.observe(viewLifecycleOwner) { error ->
            if (error == null) return@observe
            requireContext().showUserErrorDialog(error, ErrorContext.FILE_OPERATION)
            deletionModel.acknowledgeFailure(error)
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)

        updateTitle()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        outState.putInt(STATE_AUTO_SCROLL_INTERVAL_SECONDS, autoScrollIntervalSeconds)
        if (!hasVaultPaths) outState.putState(State(paths))
    }

    override fun onStart() {
        super.onStart()
        if (::adapter.isInitialized && activity?.isFinishing == false) adapter.setForeground(true)
    }

    override fun onPause() {
        imageAutoScroll.stop()
        super.onPause()
    }

    override fun onStop() {
        dismissVideoDetails()
        imageAutoScroll.stop()
        if (::adapter.isInitialized) adapter.setForeground(false)
        super.onStop()
    }

    override fun onDestroyView() {
        dismissVideoDetails()
        mediaOpenWithJob?.cancel()
        mediaOpenWithJob = null
        imageAutoScroll.stop()
        if (::binding.isInitialized) binding.viewPager.keepScreenOn = false
        if (lockListenerRegistered && isAdded) {
            CryptomatorSessions.forApplication(requireActivity().application).removeLockListener(lockListener)
            lockListenerRegistered = false
        }
        if (::adapter.isInitialized) adapter.close()
        imageAppBarBackground = null
        super.onDestroyView()
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)

        inflater.inflate(R.menu.image_viewer, menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)

        val path = currentPath
        val video = path != null && isCurrentVideo
        menu.findItem(R.id.action_delete)?.isVisible = path != null && canDeleteImage(path)
        menu.findItem(R.id.action_video_details)?.isVisible = video
        menu.findItem(R.id.action_share)?.isVisible = path != null && !path.isCryptomatorContentPath
        menu.findItem(R.id.action_image_auto_scroll)?.apply {
            isVisible = path != null && !video
            setTitle(if (imageAutoScroll.isRunning) {
                R.string.image_auto_scroll_stop
            } else {
                R.string.image_auto_scroll_title
            })
            isEnabled = imageAutoScroll.isRunning || canAutoAdvance()
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_delete -> {
                confirmDelete()
                true
            }
            R.id.action_share -> {
                share()
                true
            }
            R.id.action_video_details -> {
                showVideoDetails()
                true
            }
            R.id.action_image_auto_scroll -> {
                if (imageAutoScroll.isRunning) {
                    imageAutoScroll.stop()
                } else if (canAutoAdvance()) {
                    ImageAutoScrollDialogFragment.show(this, autoScrollIntervalSeconds)
                }
                true
            }
            else -> super.onOptionsItemSelected(item)
        }

    private fun canDeleteImage(path: Path): Boolean =
        !readOnlyPreview && !path.isCryptomatorPath && !path.isArchivePath &&
            !path.fileSystem.isReadOnly && !isVideo(path)

    private fun confirmDelete() {
        val path = currentPath ?: return
        if (!canDeleteImage(path)) return
        imageAutoScroll.stop()
        ConfirmDeleteDialogFragment.show(path, this)
    }

    override fun delete(path: Path, trash: Boolean) {
        if (path !in paths || !canDeleteImage(path)) return
        if (path.isRawVaultCiphertextPath) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.raw_vault_warning_title)
                .setMessage(R.string.raw_vault_warning_message)
                .setPositiveButton(R.string.raw_vault_continue) { _, _ -> deleteConfirmed(path, trash) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        deleteConfirmed(path, trash)
    }

    private fun deleteConfirmed(path: Path, trash: Boolean) {
        if (path !in paths || !canDeleteImage(path)) return
        imageAutoScroll.stop()
        if (trash) {
            deletionModel.trash(path)
            return
        }
        try {
            path.delete()
        } catch (e: IOException) {
            e.printStackTrace()
            requireContext().showUserErrorDialog(e, ErrorContext.FILE_OPERATION)
            return
        }
        removeDeletedImage(path)
    }

    private fun removeDeletedImage(path: Path) {
        val selected = currentPath
        val previousPosition = binding.viewPager.currentItem
        paths.removeAll { it == path }
        if (paths.isEmpty()) {
            finish()
            return
        }
        // A trash job can finish after the user has moved to another image.
        val position = paths.indexOf(selected).takeIf { it >= 0 }
            ?: previousPosition.coerceAtMost(paths.lastIndex)
        adapter.replace(paths)
        binding.viewPager.setCurrentItem(position, false)
        // Replacing the image at the same index does not trigger onPageSelected().
        playbackModel.currentPath = paths[position]
        updateTitle()
        activity?.invalidateOptionsMenu()
        // Work around blank screen due to ViewPager2.PageTransformer not being called (and thus the
        // next item keeps its 0 alpha) when we have offscreenPageLimit = 1.
        binding.viewPager.doOnPreDraw { binding.viewPager.requestTransform() }
    }

    private fun updateTitle() {
        val host = activity?.takeUnless { it.isFinishing } ?: return
        val title = currentPath?.fileName?.toString() ?: return
        val video = isCurrentVideo
        if (!video) {
            ViewModelProvider(host)[VideoOrientationSession::class.java].clearForNonVideo(host)
        }
        host.title = title
        val size = paths.size
        binding.toolbar.subtitle = if (size > 1) {
            getString(
                R.string.image_viewer_subtitle_format, binding.viewPager.currentItem + 1, size
            )
        } else {
            null
        }
        binding.appBarLayout.background = if (video) {
            requireContext().getDrawable(R.drawable.video_toolbar_gradient)
        } else {
            imageAppBarBackground
        }
    }

    private fun onVideoControlsVisibilityChanged(visible: Boolean) {
        if (!isCurrentVideo) return
        if (::adapter.isInitialized && adapter.hasCurrentMediaError()) {
            updateAppBarVisibility(true)
            systemUiHelper.show()
            return
        }
        updateAppBarVisibility(visible)
        if (visible) systemUiHelper.show() else systemUiHelper.hide()
    }

    private var mediaWindowInsets: WindowInsetsCompat? = null

    private fun updateImageErrorInsets() {
        if (!::adapter.isInitialized || !::binding.isInitialized) return
        val bars = mediaWindowInsets?.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        )
        val measuredAppBarHeight = binding.appBarLayout.height.takeIf { it > 0 }
            ?: binding.appBarLayout.measuredHeight.takeIf { it > 0 }
        val topInset = measuredAppBarHeight ?: run {
            val toolbarHeight = binding.toolbar.height.takeIf { it > 0 }
                ?: binding.toolbar.measuredHeight.takeIf { it > 0 }
                ?: binding.toolbar.layoutParams.height.takeIf { it > 0 }
                ?: 0
            val statusBarHeight = bars?.top?.takeIf { it > 0 } ?: resources.getIdentifier(
                "status_bar_height", "dimen", "android"
            ).takeIf { it > 0 }?.let { resources.getDimensionPixelSize(it) } ?: 0
            toolbarHeight + statusBarHeight
        }
        adapter.setErrorInsets(Rect(
            bars?.left ?: 0,
            topInset,
            bars?.right ?: 0,
            bars?.bottom ?: 0
        ))
    }

    private fun showMediaError(path: Path) {
        if (!isAdded || view == null || !isResumed || !::binding.isInitialized ||
            !::adapter.isInitialized || !isCurrentPath(path)) return
        imageAutoScroll.stop()
        updateAppBarVisibility(true)
        systemUiHelper.show()
    }

    private fun openFailedMediaWith(path: Path) {
        if (!isAdded || view == null || !isResumed || !isCurrentPath(path) ||
            path.isCryptomatorContentPath || mediaOpenWithJob != null) return
        val viewerView = view ?: return
        imageAutoScroll.stop()
        val mimeType = mimeTypesByPath[path] ?: MimeType.guessFromPath(path.toString())
        val job = viewLifecycleOwner.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            try {
                val resolvedPath = fileCache.resolve(path)
                if (!isAdded || view !== viewerView || !isResumed || !isCurrentPath(path)) return@launch
                val intent = createMediaOpenWithIntent(requireContext(), resolvedPath, mimeType)
                if (intent == null) {
                    showToast(R.string.media_open_with_unavailable)
                    return@launch
                }
                startActivitySafe(intent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                e.printStackTrace()
                if (isAdded && view === viewerView && isResumed && isCurrentPath(path)) {
                    Snackbar.make(binding.root, R.string.media_open_with_failed, Snackbar.LENGTH_LONG).show()
                }
            } finally {
                if (mediaOpenWithJob === coroutineContext[Job]) mediaOpenWithJob = null
            }
        }
        mediaOpenWithJob = job
        job.start()
    }

    private fun isCurrentPath(path: Path): Boolean = currentPath == path

    private fun updateAppBarVisibility(visible: Boolean) {
        binding.appBarLayout.animate().cancel()
        if (isCurrentVideo) {
            // Match the bottom controls immediately, including touch and accessibility visibility.
            binding.appBarLayout.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            binding.appBarLayout.alpha = if (visible) 1f else 0f
            binding.appBarLayout.translationY = 0f
        } else {
            binding.appBarLayout.visibility = View.VISIBLE
            binding.appBarLayout.animate()
                .alpha(if (visible) 1f else 0f)
                .translationY(if (visible) 0f else -binding.appBarLayout.bottom.toFloat())
                .setDuration(mediumAnimTime.toLong())
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        }
    }

    private fun showVideoDetails() {
        if (!isCurrentVideo || videoDetailsJob != null || videoDetailsDialog != null) return
        val path = currentPath ?: return
        val mimeType = mimeTypesByPath[path] ?: MimeType.guessFromPath(path.toString())
        val playbackInfo = adapter.currentVideoPlaybackInfo
        videoDetailsJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val size = try {
                    runInterruptible(Dispatchers.IO) {
                        path.readAttributes(BasicFileAttributes::class.java).size()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    null
                } catch (_: RuntimeException) {
                    // A vault mount can be revoked while its attributes are being read.
                    null
                }
                if (!isAdded || !isCurrentVideo || currentPath != path) return@launch
                val dialog = createVideoDetailsDialog(
                    requireContext(), path.fileName.toString(), mimeType, size, playbackInfo,
                    path.isCryptomatorContentPath
                )
                videoDetailsDialog = dialog
                dialog.setOnDismissListener {
                    if (videoDetailsDialog === dialog) videoDetailsDialog = null
                }
                dialog.show()
            } finally {
                if (videoDetailsJob === coroutineContext[Job]) videoDetailsJob = null
            }
        }
    }

    private fun dismissVideoDetails() {
        videoDetailsJob?.cancel()
        videoDetailsJob = null
        videoDetailsDialog?.dismiss()
        videoDetailsDialog = null
    }

    private val isCurrentVideo: Boolean
        get() = ::binding.isInitialized && isVideoAt(binding.viewPager.currentItem)

    private fun isVideoAt(position: Int): Boolean = paths.getOrNull(position)?.let(::isVideo) == true

    private fun isVideo(path: Path): Boolean =
        (mimeTypesByPath[path] ?: MimeType.guessFromPath(path.toString())).isVideo

    private fun canAutoAdvance(): Boolean {
        if (!::binding.isInitialized || paths.isEmpty()) return false
        val position = binding.viewPager.currentItem
        return !isVideoAt(position) && position < paths.lastIndex && !isVideoAt(position + 1)
    }

    private fun advanceToNextImage(): Boolean {
        if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
            || binding.viewPager.scrollState != ViewPager2.SCROLL_STATE_IDLE) {
            // Keep the timer alive while a manual swipe settles; its target is always revalidated.
            return true
        }
        if (!canAutoAdvance()) return false
        binding.viewPager.setCurrentItem(binding.viewPager.currentItem + 1, true)
        return true
    }

    private fun onImageAutoScrollStateChanged() {
        if (view != null && ::binding.isInitialized) {
            binding.viewPager.keepScreenOn = imageAutoScroll.isRunning
        }
        activity?.invalidateOptionsMenu()
    }

    override fun startImageAutoScroll(intervalSeconds: Int) {
        if (!isAdded || !isResumed || !canAutoAdvance()) return
        autoScrollIntervalSeconds = intervalSeconds
        imageAutoScroll.start(intervalSeconds)
    }

    private fun share() {
        val path = currentPath ?: return
        if (path.isCryptomatorContentPath) return
        imageAutoScroll.stop()
        viewLifecycleOwner.lifecycleScope.launch {
            val resolvedPath = try {
                fileCache.resolve(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                requireContext().showUserErrorDialog(e, ErrorContext.FILE_OPERATION)
                return@launch
            }
            val mimeType = mimeTypesByPath[path] ?: MimeType.guessFromPath(path.toString())
            val sendIntent = if (mimeType.isVideo) {
                resolvedPath.fileProviderUri.createSendStreamIntent(mimeType)
            } else {
                resolvedPath.fileProviderUri.createSendImageIntent()
            }
            val intent = sendIntent
                .apply { extraPath = resolvedPath }
                .withChooser()
            startActivitySafe(intent)
        }
    }

    private val currentPath: Path?
        get() = if (::binding.isInitialized) {
            paths.getOrNull(binding.viewPager.currentItem)?.takeIf { it.isImageViewerFile }
        } else {
            null
        }

    @Parcelize
    class Args(val intent: Intent, val position: Int) : ParcelableArgs

    companion object {
        private const val STATE_AUTO_SCROLL_INTERVAL_SECONDS = "image-auto-scroll-interval-seconds"
    }

    @Parcelize
    private class State(val paths: @WriteWith<ParcelableListParceler> List<Path>) : ParcelableState
}
