/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.Fragment
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.lifecycleScope
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import dev.chrisbanes.insetter.applySystemWindowInsetsToPadding
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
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
import me.zhanghai.android.files.util.mediumAnimTime
import me.zhanghai.android.files.util.putState
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.systemuihelper.SystemUiHelper
import java.io.IOException

class ImageViewerFragment : Fragment(), ConfirmDeleteDialogFragment.Listener {
    private val args by args<Args>()

    private lateinit var paths: MutableList<Path>
    private var mimeTypesByPath: Map<Path, MimeType> = emptyMap()

    private lateinit var binding: ImageViewerFragmentBinding

    private lateinit var systemUiHelper: SystemUiHelper

    private lateinit var adapter: ImageViewerAdapter

    private lateinit var fileCache: ImageViewerFileCache
    private var lockListenerRegistered = false

    private val hasVaultPaths: Boolean
        get() = paths.any { it.isCryptomatorPath }

    private val lockListener = Runnable {
        if (isAdded) {
            if (::adapter.isInitialized) adapter.close()
            paths.clear()
            args.intent.extraPathList = emptyList()
            requireActivity().intent.extraPathList = emptyList()
            arguments?.clear()
            if (::binding.isInitialized) binding.toolbar.subtitle = null
            requireActivity().finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        paths = try {
            (savedInstanceState?.getState<State>()?.paths ?: args.intent.extraPathList).toMutableList()
        } catch (e: RuntimeException) {
            // A Cryptomator path URI stops resolving as soon as its mount is locked or the
            // process is restored without the in-memory vault session.
            e.printStackTrace()
            mutableListOf()
        }
        mimeTypesByPath = MediaViewerPolicy.mimeTypes(
            paths,
            ImageViewerActivity.mimeTypesFrom(args.intent),
            args.position,
            args.intent.type
        )
        if (paths.any { it.isCryptomatorContentPath && !it.isCryptomatorPath }) {
            paths.clear()
            mimeTypesByPath = emptyMap()
            requireActivity().finish()
        }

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

        if (paths.isEmpty()) {
            // TODO: Show a toast.
            finish()
            return
        }

        val activity = activity as AppCompatActivity
        activity.setSupportActionBar(binding.toolbar)
        activity.supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        // Our app bar will draw the status bar background.
        activity.window.statusBarColor = Color.TRANSPARENT
        binding.appBarLayout.applySystemWindowInsetsToPadding(left = true, top = true, right = true)
        systemUiHelper = SystemUiHelper(
            activity, SystemUiHelper.LEVEL_IMMERSIVE, SystemUiHelper.FLAG_IMMERSIVE_STICKY
        ) { visible: Boolean ->
            binding.appBarLayout.animate()
                .alpha(if (visible) 1f else 0f)
                .translationY(if (visible) 0f else -binding.appBarLayout.bottom.toFloat())
                .setDuration(mediumAnimTime.toLong())
                .setInterpolator(FastOutSlowInInterpolator())
                .start()
        }
        // This will set up window flags.
        systemUiHelper.show()
        fileCache = ImageViewerFileCache(requireContext())
        adapter = ImageViewerAdapter(
            viewLifecycleOwner,
            fileCache,
            mimeTypesByPath,
            { systemUiHelper.toggle() },
            { position -> binding.viewPager.setCurrentItem(position, true) },
            args.position
        ).apply {
            replace(paths)
        }
        binding.viewPager.apply {
            // 1 is the default for the old androidx.viewpager.widget.ViewPager.
            offscreenPageLimit = 1
            adapter = this@ImageViewerFragment.adapter
            // ViewPager saves its position and will restore it later.
            setCurrentItem(args.position, false)
            setPageTransformer(DepthPageTransformer)
            registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
                override fun onPageSelected(position: Int) {
                    this@ImageViewerFragment.adapter.setCurrentPosition(position)
                    updateTitle()
                    activity.invalidateOptionsMenu()
                }
            })
        }
        if (hasVaultPaths) {
            CryptomatorSessions.forApplication(requireActivity().application).addLockListener(lockListener)
            lockListenerRegistered = true
        }
    }

    override fun onViewStateRestored(savedInstanceState: Bundle?) {
        super.onViewStateRestored(savedInstanceState)

        if (paths.isEmpty()) {
            // We did finish the activity in onActivityCreated(), however we will still be called
            // here before the activity is actually finished.
            return
        }

        updateTitle()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)

        if (!hasVaultPaths) outState.putState(State(paths))
    }

    override fun onStart() {
        super.onStart()
        if (::adapter.isInitialized) adapter.setForeground(true)
    }

    override fun onStop() {
        if (::adapter.isInitialized) adapter.setForeground(false)
        super.onStop()
    }

    override fun onDestroyView() {
        if (lockListenerRegistered && isAdded) {
            CryptomatorSessions.forApplication(requireActivity().application).removeLockListener(lockListener)
            lockListenerRegistered = false
        }
        if (::adapter.isInitialized) adapter.close()
        super.onDestroyView()
    }

    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)

        inflater.inflate(R.menu.image_viewer, menu)
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)

        menu.findItem(R.id.action_delete)?.isVisible = paths.isNotEmpty()
            && !currentPath.isArchivePath
        menu.findItem(R.id.action_share)?.isVisible = paths.isNotEmpty()
            && !currentPath.isCryptomatorContentPath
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
            else -> super.onOptionsItemSelected(item)
        }

    private fun confirmDelete() {
        if (currentPath.isArchivePath) {
            return
        }
        ConfirmDeleteDialogFragment.show(currentPath, this)
    }

    override fun delete(path: Path) {
        if (path !in paths) return
        if (path.isRawVaultCiphertextPath) {
            MaterialAlertDialogBuilder(requireContext())
                .setTitle(R.string.raw_vault_warning_title)
                .setMessage(R.string.raw_vault_warning_message)
                .setPositiveButton(R.string.raw_vault_continue) { _, _ -> deleteConfirmed(path) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        deleteConfirmed(path)
    }

    private fun deleteConfirmed(path: Path) {
        if (path !in paths) return
        try {
            path.delete()
        } catch (e: IOException) {
            e.printStackTrace()
            showToast(e.toString())
            return
        }
        paths.removeAll(listOf(path))
        mimeTypesByPath = mimeTypesByPath - path
        if (paths.isEmpty()) {
            finish()
            return
        }
        adapter.replace(paths)
        // ViewPager only asynchronously sets current item to 0, which isn't a desirable behavior
        // for us and will make updateTitle() crash for index out of bounds.
        if (binding.viewPager.currentItem > paths.lastIndex) {
            binding.viewPager.currentItem = paths.lastIndex
        }
        updateTitle()
        activity?.invalidateOptionsMenu()
        // Work around blank screen due to ViewPager2.PageTransformer not being called (and thus the
        // next item keeps its 0 alpha) when we have offscreenPageLimit = 1.
        binding.viewPager.doOnPreDraw { binding.viewPager.requestTransform() }
    }

    private fun updateTitle() {
        val path = currentPath
        requireActivity().title = path.fileName.toString()
        val size = paths.size
        binding.toolbar.subtitle = if (size > 1) {
            getString(
                R.string.image_viewer_subtitle_format, binding.viewPager.currentItem + 1, size
            )
        } else {
            null
        }
    }

    private fun share() {
        val path = currentPath
        viewLifecycleOwner.lifecycleScope.launch {
            val resolvedPath = try {
                fileCache.resolve(path)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                showToast(e.toString())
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

    private val currentPath: Path
        get() = paths[binding.viewPager.currentItem]

    @Parcelize
    class Args(val intent: Intent, val position: Int) : ParcelableArgs

    @Parcelize
    private class State(val paths: @WriteWith<ParcelableListParceler> List<Path>) : ParcelableState
}
