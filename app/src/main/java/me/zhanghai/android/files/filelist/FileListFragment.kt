/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import me.zhanghai.android.files.fileaction.ArchivePasswordPrompt
import me.zhanghai.android.files.fileaction.ArchiveNameEncodingPrompt
import me.zhanghai.android.files.fileaction.ArchiveNameEncodingSettingsDialogFragment
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingChange
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingPolicy
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiveNameEncodingState
import me.zhanghai.android.files.provider.archive.archiveTryApplyNameEncoding
import me.zhanghai.android.files.provider.archive.belongsToArchive

import android.app.Activity
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.animation.Animation
import android.view.animation.AnimationUtils
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.ContextThemeWrapper
import androidx.appcompat.view.menu.MenuBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.widget.SearchView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsAnimationCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePaddingRelative
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.leinardi.android.speeddial.SpeedDialView
import java.io.IOException
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlin.math.roundToInt
import kotlinx.parcelize.Parcelize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.CryptomatorCreateActivity
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.CryptomatorUnlockDialogFragment
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.cryptomator.vaultResumeDirectory
import me.zhanghai.android.files.cryptomator.SolidExplorerCreateDialogFragment
import me.zhanghai.android.files.cryptomator.VaultBackupDialogFragment
import me.zhanghai.android.files.cryptomator.VaultMigrationDialogFragment
import me.zhanghai.android.files.cryptomator.VaultExitPrompt
import me.zhanghai.android.files.cryptomator.LocalVaultAccess
import me.zhanghai.android.files.cryptomator.PdfViewerActivity
import me.zhanghai.android.files.cryptomator.VaultTextEditorActivity
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.cryptomator.isSolidExplorerFolderLocation
import me.zhanghai.android.files.cryptomator.supportsSolidExplorerWrites
import me.zhanghai.android.files.cryptomator.isSolidExplorerExportable
import me.zhanghai.android.files.cryptomator.isSolidExplorerPath
import me.zhanghai.android.files.cryptomator.lockedVaultLocation
import me.zhanghai.android.files.cryptomator.vaultLockNotice
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.app.clipboardManager
import me.zhanghai.android.files.compat.checkSelfPermissionCompat
import me.zhanghai.android.files.compat.setGroupDividerEnabledCompat
import me.zhanghai.android.files.databinding.FileListFragmentAppBarIncludeBinding
import me.zhanghai.android.files.databinding.FileListFragmentBinding
import me.zhanghai.android.files.databinding.FileListFragmentBottomBarIncludeBinding
import me.zhanghai.android.files.databinding.FileListFragmentContentIncludeBinding
import me.zhanghai.android.files.databinding.FileListFragmentIncludeBinding
import me.zhanghai.android.files.databinding.FileListFragmentSpeedDialIncludeBinding
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.file.asMimeTypeOrNull
import me.zhanghai.android.files.file.isEditableTextFileName
import me.zhanghai.android.files.file.extension
import me.zhanghai.android.files.file.fileProviderUri
import me.zhanghai.android.files.file.isApk
import me.zhanghai.android.files.file.isImage
import me.zhanghai.android.files.file.isVideo
import me.zhanghai.android.files.filejob.FileJobService
import me.zhanghai.android.files.filelist.FileSortOptions.By
import me.zhanghai.android.files.filelist.FileSortOptions.Order
import me.zhanghai.android.files.fileproperties.FilePropertiesDialogFragment
import me.zhanghai.android.files.navigation.BookmarkDirectories
import me.zhanghai.android.files.navigation.BookmarkDirectory
import me.zhanghai.android.files.navigation.NavigationFragment
import me.zhanghai.android.files.navigation.NavigationRootMapLiveData
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.linux.isLinuxPath
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.storage.StorageVolumeListLiveData
import me.zhanghai.android.files.terminal.Terminal
import me.zhanghai.android.files.terminal.TerminalSettings
import me.zhanghai.android.files.ui.AppBarLayoutExpandHackListener
import me.zhanghai.android.files.ui.CoordinatorAppBarLayout
import me.zhanghai.android.files.ui.DrawerLayoutOnBackPressedCallback
import me.zhanghai.android.files.ui.DoubleBackToExitOnBackPressedCallback
import me.zhanghai.android.files.ui.ErrorContext
import me.zhanghai.android.files.ui.ErrorView
import me.zhanghai.android.files.ui.showErrorSnackbar
import me.zhanghai.android.files.ui.FilePaneGestureLayout
import me.zhanghai.android.files.ui.FixQueryChangeSearchView
import me.zhanghai.android.files.ui.OverlayToolbarActionMode
import me.zhanghai.android.files.ui.PersistentBarLayout
import me.zhanghai.android.files.ui.PersistentBarLayoutToolbarActionMode
import me.zhanghai.android.files.ui.PersistentDrawerLayout
import me.zhanghai.android.files.ui.ScrollingViewOnApplyWindowInsetsListener
import me.zhanghai.android.files.ui.SpeedDialViewOnBackPressedCallback
import me.zhanghai.android.files.ui.ThemedFastScroller
import me.zhanghai.android.files.ui.ToolbarActionMode
import me.zhanghai.android.files.viewer.video.PartialMp4Probe
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity
import me.zhanghai.android.files.viewer.video.shouldOpenAudioPreview
import me.zhanghai.android.files.ui.classifyFilePaneGesture
import me.zhanghai.android.files.util.DebouncedRunnable
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.addOnBackPressedCallback
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.asFileName
import me.zhanghai.android.files.util.asFileNameOrNull
import me.zhanghai.android.files.util.checkSelfPermission
import me.zhanghai.android.files.util.copyText
import me.zhanghai.android.files.util.create
import me.zhanghai.android.files.util.createInstallPackageIntent
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.createManageAppAllFilesAccessPermissionIntent
import me.zhanghai.android.files.util.createSendStreamIntent
import me.zhanghai.android.files.util.createViewIntent
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.extraPathList
import me.zhanghai.android.files.util.fadeToVisibilityUnsafe
import me.zhanghai.android.files.util.getDimensionDp
import me.zhanghai.android.files.util.getQuantityString
import me.zhanghai.android.files.util.getParcelableSafe
import me.zhanghai.android.files.util.hasSw600Dp
import me.zhanghai.android.files.util.isOrientationLandscape
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.setOnEditorConfirmActionListener
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.supportsExternalStorageManager
import me.zhanghai.android.files.util.takeIfNotEmpty
import me.zhanghai.android.files.util.valueCompat
import me.zhanghai.android.files.util.viewModels
import me.zhanghai.android.files.viewer.text.TextEditorActivity
import me.zhanghai.android.files.util.withChooser
import me.zhanghai.android.files.viewer.image.ImageViewerActivity
import me.zhanghai.android.files.viewer.image.MediaViewerPolicy

class FileListFragment : Fragment(), BreadcrumbLayout.Listener, FileListAdapter.Listener,
    ConfirmReplaceFileDialogFragment.Listener, OpenApkDialogFragment.Listener,
    ConfirmDeleteFilesDialogFragment.Listener, CreateArchiveDialogFragment.Listener,
    RenameFileDialogFragment.Listener, BatchRenameDialogFragment.Listener,
    CreateFileDialogFragment.Listener,
    CreateDirectoryDialogFragment.Listener, NavigateToPathDialogFragment.Listener,
    NavigationFragment.Listener, ShowRequestAllFilesAccessRationaleDialogFragment.Listener,
    ShowRequestNotificationPermissionRationaleDialogFragment.Listener,
    ShowRequestNotificationPermissionInSettingsRationaleDialogFragment.Listener,
    ShowRequestStoragePermissionRationaleDialogFragment.Listener,
    ShowRequestStoragePermissionInSettingsRationaleDialogFragment.Listener {
    private val requestAllFilesAccessLauncher = registerForActivityResult(
        RequestAllFilesAccessContract(), this::onRequestAllFilesAccessResult
    )
    private val requestStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(), this::onRequestStoragePermissionResult
    )
    private val requestStoragePermissionInSettingsLauncher = registerForActivityResult(
        RequestPermissionInSettingsContract(android.Manifest.permission.WRITE_EXTERNAL_STORAGE),
        this::onRequestStoragePermissionInSettingsResult
    )
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private val requestNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(), this::onRequestNotificationPermissionResult
    )
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private val requestNotificationPermissionInSettingsLauncher = registerForActivityResult(
        RequestPermissionInSettingsContract(android.Manifest.permission.POST_NOTIFICATIONS),
        this::onRequestNotificationPermissionInSettingsResult
    )
    private val createVaultLauncher = registerForActivityResult(
        CryptomatorCreateActivity.Contract(), this::onVaultCreated
    )

    private val args by args<Args>()
    private val argsPath by lazy {
        try {
            args.intent.extraPath
        } catch (exception: RuntimeException) {
            RecoveryStore(requireContext().applicationContext).recordRepair("initial_path", exception)
            Paths.get("/").also { args.intent.extraPath = it }
        }
    }
    internal val originalIntent: Intent
        get() = args.intent

    private val viewModel by viewModels { { FileListViewModel() } }
    private var archiveDownloadFailureJob: Job? = null
    private var pendingPartialMp4Open: Job? = null

    private val exitOnBackPressedCallback = DoubleBackToExitOnBackPressedCallback(
        showWarning = { showToast(R.string.file_list_press_back_again_to_exit) },
        onConfirmedBack = ::confirmRootBack
    )

    private lateinit var binding: Binding

    private lateinit var navigationFragment: NavigationFragment

    private lateinit var menuBinding: MenuBinding

    private lateinit var overlayActionMode: ToolbarActionMode

    private lateinit var bottomActionMode: ToolbarActionMode

    private enum class BottomActionModeType { SELECTION, PICK, PASTE }

    private var bottomActionModeType: BottomActionModeType? = null

    private lateinit var layoutManager: GridLayoutManager

    private lateinit var adapter: FileListAdapter
    private var initialPanePath: Path? = null
    private var isFileListInitialized = false
    private var pendingPickRequest: PendingPickRequest? = null
    private var pendingPickJob: Job? = null
    private var pickValidationDialog: AlertDialog? = null
    private var pickRequestGeneration = 0L

    internal val isPaneInitialized: Boolean
        get() = isFileListInitialized

    private val fallbackCurrentPath: Path by lazy {
        val intent = args.intent
        val path = if (intent.action == ACTION_VIEW_DOWNLOADS) {
            Paths.get(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path
            )
        } else {
            argsPath ?: Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat
        }
        path.lockedVaultLocation
    }

    private var currentVaultRoot: Path? = null
    private var currentVaultRootIsSolid = false
    private var lastVaultPanePath: Path? = null
    private var lastPaneShowingRecentFiles = false
    private val vaultExitPrompt = VaultExitPrompt(this)
    private var requestedInitialVaultUnlock: Path? = null
    private var requestedVaultReopen: VaultReopenLocation? = null
    private var cancellingVaultUnlock = false

    private fun requireOrdinaryDirectory(): Boolean {
        if (!isFileListInitialized) {
            showToast(R.string.loading)
            return false
        }
        if (isShowingRecentFiles) {
            showToast(R.string.recent_files_choose_directory)
            return false
        }
        if (viewModel.fileListStateful !is Success) {
            showToast(R.string.loading)
            return false
        }
        if (currentVaultRoot != null) {
            showToast(R.string.cryptomator_use_secure_browser)
            return false
        }
        return true
    }

    private fun requireWritableSolidExplorerTarget(path: Path): Boolean {
        if (!path.isSolidExplorerPath || !path.fileSystem.isReadOnly) return true
        showToast(if (path.supportsSolidExplorerWrites && !path.isLockedCryptomatorPath) {
            R.string.solid_explorer_write_required
        } else R.string.cryptomator_operation_unsupported)
        return false
    }

    private val debouncedSearchRunnable = DebouncedRunnable(Handler(Looper.getMainLooper()), 1000) {
        if (!isResumed || !viewModel.isSearchViewExpanded) {
            return@DebouncedRunnable
        }
        val query = viewModel.searchViewQuery
        if (query.isEmpty()) {
            return@DebouncedRunnable
        }
        viewModel.search(query)
    }

    private fun allowVaultOperation(paths: List<Path>): Boolean {
        if (paths.any { it.isCryptomatorContentPath }) {
            showToast(R.string.cryptomator_operation_unsupported)
            return false
        }
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        childFragmentManager.setFragmentResultListener(
            CryptomatorUnlockDialogFragment.RESULT_KEY, this
        ) { _, result ->
            val path = result.getParcelable<android.os.Parcelable>(CryptomatorUnlockDialogFragment.RESULT_PATH) as? Path
            if (path != null && this::layoutManager.isInitialized) onVaultUnlocked(path)
        }
        childFragmentManager.setFragmentResultListener(
            CryptomatorUnlockDialogFragment.RESULT_CANCELLED, this
        ) { _, result ->
            val root = result.getParcelableSafe<android.os.Parcelable>(
                CryptomatorUnlockDialogFragment.RESULT_PATH
            ) as? Path ?: return@setFragmentResultListener
            if (isFileListInitialized && !isShowingRecentFiles &&
                (currentPath == root || currentVaultRoot == root && currentPath.startsWith(root))) {
                val parent = root.parent ?: return@setFragmentResultListener
                cancellingVaultUnlock = true
                try {
                    viewModel.resetTo(parent)
                } finally {
                    cancellingVaultUnlock = false
                }
                (activity as? FileListActivity)?.saveFileListState(this, viewModel.saveState(null))
            }
        }
        childFragmentManager.setFragmentResultListener(
            CryptomatorUnlockDialogFragment.RESULT_RAW, this
        ) { _, result ->
            val path = result.getParcelableSafe<android.os.Parcelable>(
                CryptomatorUnlockDialogFragment.RESULT_PATH
            ) as? Path
            if (path != null && !path.isLockedCryptomatorPath && this::layoutManager.isInitialized) {
                if (viewModel.vaultReopenLocation?.root == path) viewModel.vaultReopenLocation = null
                layoutManager.onSaveInstanceState()?.let { viewModel.navigateIntoRawVault(it, path) }
            }
        }
        childFragmentManager.setFragmentResultListener(
            SolidExplorerCreateDialogFragment.RESULT_KEY, this
        ) { _, result ->
            val path = result.getParcelableSafe<android.os.Parcelable>(SolidExplorerCreateDialogFragment.RESULT_PATH) as? Path
            if (path != null) showVaultUnlock(path, solid = true)
        }
        childFragmentManager.setFragmentResultListener(
            VaultBackupDialogFragment.RESULT_KEY, this
        ) { _, result ->
            val path = result.getParcelableSafe<android.os.Parcelable>(
                VaultBackupDialogFragment.RESULT_PATH
            ) as? Path ?: return@setFragmentResultListener
            showVaultUnlock(path, solid = result.getBoolean(VaultBackupDialogFragment.RESULT_SOLID))
        }

        setHasOptionsMenu(true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (viewModel.hasTrail && this::layoutManager.isInitialized) {
            (activity as? FileListActivity)?.saveFileListState(
                this, viewModel.saveState(layoutManager.onSaveInstanceState())
            )
        }
        super.onSaveInstanceState(outState)
    }

    override fun onCreateAnimation(transit: Int, enter: Boolean, nextAnim: Int): Animation? {
        when (nextAnim) {
            R.anim.file_pane_enter_from_left, R.anim.file_pane_enter_from_right,
            R.anim.file_pane_exit_to_left, R.anim.file_pane_exit_to_right -> {
                // View animations do not automatically use the system animator duration scale.
                val scale = android.provider.Settings.Global.getFloat(
                    requireContext().contentResolver,
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f
                ).coerceAtLeast(0f)
                return AnimationUtils.loadAnimation(requireContext(), nextAnim).apply {
                    duration = (duration * scale).toLong()
                }
            }
            else -> return super.onCreateAnimation(transit, enter, nextAnim)
        }
    }

    override fun onDestroyView() {
        vaultExitPrompt.dismiss()
        archiveEncodingSnackbar?.dismiss()
        archiveEncodingSnackbar = null
        binding.archiveEncodingRecovery.clear()
        binding.archiveStatus.bind(false, null) {}
        archiveNameEncodingJob?.cancel()
        archiveNameEncodingJob = null
        archiveNameEncodingPath = null
        archivePasswordJob?.cancel()
        archivePasswordJob = null
        dismissViewSortMenu()
        isFileListInitialized = false
        lastVaultPanePath = null
        lastPaneShowingRecentFiles = false
        invalidatePendingPickRequest()
        debouncedSearchRunnable.cancel()
        if (this::layoutManager.isInitialized && viewModel.hasTrail) {
            viewModel.saveScrollState(layoutManager.onSaveInstanceState())
        }
        viewModel.clearRawVaultBrowseScope()
        if (this::adapter.isInitialized) {
            adapter.clear()
        }
        (binding.root as FilePaneGestureLayout).clearGestureCallbacks()
        super.onDestroyView()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View =
        Binding.inflate(inflater, container, false)
            .also { binding = it }
            .root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        navigationFragment = childFragmentManager.findFragmentById(R.id.navigationFragment)
            as? NavigationFragment ?: NavigationFragment().also {
                childFragmentManager.commit { add(R.id.navigationFragment, it) }
            }
        navigationFragment.listener = this
        val activity = requireActivity() as AppCompatActivity
        activity.setTitle(R.string.file_list_title)
        activity.setSupportActionBar(binding.toolbar)
        // Route predictive Back through the pane. Legacy Back may still go through AppCompat.
        binding.toolbar.setBackInvokedCallbackEnabled(false)
        binding.paneSelector.setOnClickListener {
            (activity as FileListActivity).showPaneMenu(it)
        }
        overlayActionMode = OverlayToolbarActionMode(binding.overlayToolbar, binding.toolbar)
        bottomActionMode = PersistentBarLayoutToolbarActionMode(
            binding.persistentBarLayout, binding.bottomBarLayout, binding.bottomToolbar
        )
        val contentLayoutInitialPaddingBottom = binding.contentLayout.paddingBottom
        binding.appBarLayout.addOnOffsetChangedListener { _, verticalOffset ->
            binding.contentLayout.updatePaddingRelative(
                bottom = contentLayoutInitialPaddingBottom +
                    binding.appBarLayout.totalScrollRange + verticalOffset
            )
        }
        binding.appBarLayout.syncBackgroundColorTo(binding.overlayToolbar)
        binding.breadcrumbLayout.setListener(this)
        if (!(activity.hasSw600Dp && activity.isOrientationLandscape)) {
            binding.swipeRefreshLayout.setProgressViewEndTarget(
                true, binding.swipeRefreshLayout.progressViewEndOffset
            )
        }
        binding.swipeRefreshLayout.setOnRefreshListener { this.refresh() }
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            viewModel.fileListLiveData.value is Loading ||
                binding.recyclerView.canScrollVertically(-1)
        }
        layoutManager = GridLayoutManager(activity, 1)
        binding.recyclerView.layoutManager = layoutManager
        adapter = FileListAdapter(this, viewLifecycleOwner.lifecycleScope)
        binding.recyclerView.adapter = adapter
        val fastScroller = ThemedFastScroller.create(binding.recyclerView)
        binding.recyclerView.setOnApplyWindowInsetsListener(
            ScrollingViewOnApplyWindowInsetsListener(binding.recyclerView, fastScroller)
        )
        binding.speedDialView.inflate(R.menu.file_list_speed_dial)
        binding.fileMoveProgress.bind(
            viewLifecycleOwner, binding.swipeRefreshLayout, binding.speedDialView
        )
        binding.speedDialView.setOnActionSelectedListener {
            if (!isFileListInitialized) {
                showToast(R.string.loading)
                binding.speedDialView.close()
                return@setOnActionSelectedListener true
            }
            when (it.id) {
                R.id.action_create_file -> showCreateFileDialog()
                R.id.action_create_directory -> showCreateDirectoryDialog()
                R.id.action_create_vault -> createVault()
                R.id.action_create_solid_explorer -> createSolidExplorerFolder()
            }
            // Returning false causes the speed dial to close without animation.
            //return false
            binding.speedDialView.close()
            true
        }

        setUpPaneGestures()
        installExitOnBackPressedCallbackBeforeRestore()
        viewLifecycleOwner.lifecycleScope.launch {
            if (!viewModel.hasTrail) {
                setListSubtitle(getString(R.string.loading))
                binding.progress.fadeToVisibilityUnsafe(true)
                (activity as? FileListActivity)?.readFileListState(this@FileListFragment)?.let {
                    try {
                        viewModel.restoreState(it)
                    } catch (exception: CancellationException) {
                        throw exception
                    } catch (exception: RuntimeException) {
                        // Keep the pane and its requested folder; only abandon its unusable
                        // browsing snapshot. A directory/network error is handled by the loader.
                        (activity as? FileListActivity)?.discardFileListState(this@FileListFragment)
                        RecoveryStore(requireContext().applicationContext)
                            .recordRepair("pane_restore", exception)
                        viewModel.resetTo(fallbackCurrentPath)
                        viewModel.stopSearching()
                        viewModel.selectFiles(viewModel.selectedFiles, false)
                    }
                }
            }
            initializeFileListAfterRestore()
        }
    }

    private fun installExitOnBackPressedCallbackBeforeRestore() {
        val isPickerAction = when (args.intent.action) {
            Intent.ACTION_GET_CONTENT, Intent.ACTION_OPEN_DOCUMENT,
            Intent.ACTION_CREATE_DOCUMENT, Intent.ACTION_OPEN_DOCUMENT_TREE -> true
            else -> false
        }
        exitOnBackPressedCallback.isEnabled = !isPickerAction && !viewModel.isSearchViewExpanded
        // Register before pane restoration can suspend on disk I/O. Callbacks installed after this
        // one retain priority for folder navigation and transient UI.
        addOnBackPressedCallback(exitOnBackPressedCallback)
    }

    private fun initializeFileListAfterRestore() {
        val viewLifecycleOwner = viewLifecycleOwner
        // Restoration may resume after STARTED, when registering an observer delivers its value
        // immediately. Establish the requested/default trail before any dependent observer runs.
        run {
            var path = argsPath
            val intent = args.intent
            var pickOptions: PickOptions? = null
            when (val action = intent.action) {
                Intent.ACTION_GET_CONTENT, Intent.ACTION_OPEN_DOCUMENT,
                Intent.ACTION_CREATE_DOCUMENT -> {
                    val mode = if (action == Intent.ACTION_CREATE_DOCUMENT) {
                        PickOptions.Mode.CREATE_FILE
                    } else {
                        PickOptions.Mode.OPEN_FILE
                    }
                    val mimeType = intent.type?.asMimeTypeOrNull() ?: MimeType.ANY
                    val fileName = if (mode == PickOptions.Mode.CREATE_FILE) {
                        intent.getStringExtra(Intent.EXTRA_TITLE)?.asFileNameOrNull()?.value
                            ?: mimeType.extension?.let { "file.$it" } ?: "file"
                    } else {
                        null
                    }
                    val readOnly = action == Intent.ACTION_GET_CONTENT
                    val extraMimeTypes = if (mode == PickOptions.Mode.OPEN_FILE) {
                        intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)
                            ?.mapNotNull { it.asMimeTypeOrNull() }?.takeIfNotEmpty()
                    } else {
                        null
                    }
                    val mimeTypes = extraMimeTypes ?: listOf(mimeType)
                    val localOnly = intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false)
                    val allowMultiple = mode != PickOptions.Mode.CREATE_FILE &&
                        intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
                    pickOptions =
                        PickOptions(mode, fileName, readOnly, mimeTypes, localOnly, allowMultiple)
                }
                Intent.ACTION_OPEN_DOCUMENT_TREE -> {
                    val localOnly = intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false)
                    pickOptions = PickOptions(
                        PickOptions.Mode.OPEN_DIRECTORY, null, false, emptyList(), localOnly, false
                    )
                }
                ACTION_VIEW_DOWNLOADS ->
                    path = Paths.get(
                        Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        ).path
                    )
                else ->
                    if (path != null) {
                        val mimeType = intent.type?.asMimeTypeOrNull()
                        if (mimeType != null && path.isArchiveFile(mimeType)) {
                            path = path.createArchiveRootPath()
                        }
                    }
            }
            if (path == null) {
                path = Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat
            }
            path = path.lockedVaultLocation
            if (!viewModel.hasTrail) {
                viewModel.resetTo(path)
            }
            viewModel.pickOptions = pickOptions
        }
        viewModel.pickOptionsLiveData.observe(viewLifecycleOwner) {
            updateExitOnBackPressedCallback()
        }
        addOnBackPressedCallback(
            object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    navigateUp()
                }
            }
                .also { callback ->
                    viewModel.recentFilesLiveData.observe(viewLifecycleOwner) {
                        callback.isEnabled = viewModel.canNavigateUpBreadcrumb
                    }
                    viewModel.breadcrumbLiveData.observe(viewLifecycleOwner) {
                        callback.isEnabled = viewModel.canNavigateUpBreadcrumb
                    }
                }
        )
        addOnBackPressedCallback(
            object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    if (this@FileListFragment::menuBinding.isInitialized) {
                        menuBinding.searchItem.collapseActionView()
                    }
                }
            }.also { callback ->
                viewModel.searchViewExpandedLiveData.observe(viewLifecycleOwner) {
                    callback.isEnabled = it
                }
            }
        )
        addOnBackPressedCallback(overlayActionMode.onBackPressedCallback)
        addOnBackPressedCallback(SpeedDialViewOnBackPressedCallback(binding.speedDialView))
        binding.drawerLayout?.let {
            addOnBackPressedCallback(DrawerLayoutOnBackPressedCallback(it))
        }
        viewModel.currentPathLiveData.observe(viewLifecycleOwner) { onCurrentPathChanged(it) }
        viewModel.searchViewExpandedLiveData.observe(viewLifecycleOwner) {
            onSearchViewExpandedChanged(it)
        }
        viewModel.breadcrumbLiveData.observe(viewLifecycleOwner) {
            binding.breadcrumbLayout.setData(it)
        }
        viewModel.viewTypeLiveData.observe(viewLifecycleOwner) { onViewTypeChanged(it) }
        // Live data only calls observeForever() on its sources when it is active, so we have to
        // make view type live data active first (so that it can load its initial value) before we
        // register another observer that needs to get the view type.
        if (binding.persistentDrawerLayout != null) {
            Settings.FILE_LIST_PERSISTENT_DRAWER_OPEN.observe(viewLifecycleOwner) {
                onPersistentDrawerOpenChanged(it)
            }
        }
        viewModel.sortOptionsLiveData.observe(viewLifecycleOwner) { onSortOptionsChanged(it) }
        Settings.FILE_LIST_NAME_PRIORITY_SYMBOLS.observe(viewLifecycleOwner) {
            adapter.refreshSort()
        }
        viewModel.viewSortPathSpecificLiveData.observe(viewLifecycleOwner) {
            onViewSortPathSpecificChanged(it)
        }
        viewModel.pickOptionsLiveData.observe(viewLifecycleOwner) { onPickOptionsChanged(it) }
        viewModel.selectedFilesLiveData.observe(viewLifecycleOwner) { onSelectedFilesChanged(it) }
        viewModel.pasteStateLiveData.observe(viewLifecycleOwner) { onPasteStateChanged(it) }
        Settings.FILE_NAME_ELLIPSIZE.observe(viewLifecycleOwner) { onFileNameEllipsizeChanged(it) }
        Settings.FILE_LIST_USE_STORAGE_NAMES.observe(viewLifecycleOwner) { refreshPaneTitle() }
        StorageVolumeListLiveData.observe(viewLifecycleOwner) { refreshPaneTitle() }
        me.zhanghai.android.files.settings.FileDateTimeSettings.DATE_FORMAT.observe(viewLifecycleOwner) {
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
        }
        Settings.SHOW_CRYPTOMATOR_THUMBNAIL.observe(viewLifecycleOwner) {
            adapter.notifyItemRangeChanged(0, adapter.itemCount)
        }
        initialPanePath = currentPath.takeIf { supportsPanes && !isShowingRecentFiles }
        TerminalSettings.CONFIGURATION.observe(viewLifecycleOwner) {
            requireActivity().invalidateOptionsMenu()
        }
        viewModel.fileListLiveData.observe(viewLifecycleOwner) { onFileListChanged(it) }
        viewModel.recentFilesLiveData.observe(viewLifecycleOwner) {
            binding.breadcrumbLayout.isVisible = !it
            binding.speedDialView.isVisible = !it
            onCurrentPathChanged(currentPath)
            updateViewSortMenuItems()
            requireActivity().invalidateOptionsMenu()
        }
        Settings.FILE_LIST_SHOW_HIDDEN_FILES.observe(viewLifecycleOwner) {
            onShowHiddenFilesChanged(it)
        }
        isFileListInitialized = true
        if (this::menuBinding.isInitialized) setUpSearchView()
        updateViewSortMenuItems()
        updateSelectAllMenuItem()
        updateShowHiddenFilesMenuItem()
        requireActivity().invalidateOptionsMenu()
        if (isResumed) ensurePermissions()
        viewLifecycleOwner.monitorArchiveDownloads(
            viewModel.currentPathLiveData,
            viewModel::findCompletedDownloadedArchive,
            onCompleted = ::onDownloadedArchiveCompleted,
            shouldMonitor = { !isShowingRecentFiles }
        )
        (activity as? FileListActivity)?.showRecoveryNotice()
        showPendingCreatedVault()
    }

    private suspend fun onDownloadedArchiveCompleted(source: Path, completed: Path) {
        if (isShowingRecentFiles) return
        val trail = viewModel.archiveDownloadTrail
        val paths = viewModel.archiveDownloadPaths()
        val prepared = runInterruptible(Dispatchers.IO) {
            viewModel.prepareCompletedDownloadedArchive(source, completed, paths)
        } ?: return
        if (viewModel.archiveDownloadTrail !== trail || isShowingRecentFiles) return
        val firstPosition = layoutManager.findFirstVisibleItemPosition()
        val anchorFile = adapter.list.getOrNull(firstPosition)?.path
        val anchorView = layoutManager.findViewByPosition(firstPosition)
        val anchorOffset = anchorView?.let {
            layoutManager.getDecoratedTop(it) - binding.recyclerView.paddingTop
        } ?: 0
        if (viewModel.switchToCompletedArchive(source, completed,
                layoutManager.onSaveInstanceState(), prepared) && anchorFile != null) {
            viewModel.archiveDownloadScrollAnchor = ArchiveDownloadScrollAnchor(
                currentPath, prepared.map(anchorFile), anchorOffset
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (isFileListInitialized) {
            resetLockedVault()
            val state = viewModel.fileListStateful
            if (state is Failure && isMissingPanePathFailure(state.throwable) &&
                currentPath.downloadedZipSourceOrNull() != null) onFileListChanged(state)
            if (currentPath.isSolidExplorerPath) {
                updateVaultStatus(currentPath)
                updateOverlayToolbar()
                updateBottomToolbar()
            }
        }
        requireActivity().invalidateOptionsMenu()

        if (isFileListInitialized) ensurePermissions()
        showPendingCreatedVault()
        showPendingVaultReopen()
    }

    private fun ensurePermissions() {
        if (!viewModel.isNotificationPermissionRequested) ensureStorageAccess()
        if (!viewModel.isStorageAccessRequested) ensureNotificationPermission()
    }

    override fun onPause() {
        cancelPendingPartialMp4Open()
        super.onPause()
    }

    override fun onStop() {
        vaultExitPrompt.dismiss()
        archiveDownloadFailureJob?.cancel()
        archiveDownloadFailureJob = null
        dismissViewSortMenu()
        exitOnBackPressedCallback.reset()
        super.onStop()
    }

    @SuppressLint("RestrictedApi")
    override fun onCreateOptionsMenu(menu: Menu, inflater: MenuInflater) {
        super.onCreateOptionsMenu(menu, inflater)

        dismissViewSortMenu()
        val popupContext = ContextThemeWrapper(binding.toolbar.context, binding.toolbar.popupTheme)
        menuBinding = MenuBinding.inflate(menu, inflater, popupContext)
        (menu as? MenuBuilder)?.setOptionalIconsVisible(true)
        menuBinding.viewSortMenu.setGroupDividerEnabledCompat(true)
        if (isFileListInitialized) setUpSearchView()
    }

    private fun setUpSearchView() {
        val searchView = menuBinding.searchItem.actionView as FixQueryChangeSearchView
        val ime = WindowInsetsCompat.Type.ime()
        var imeHideAnimation: WindowInsetsAnimationCompat? = null
        ViewCompat.setWindowInsetsAnimationCallback(
            searchView, object : WindowInsetsAnimationCompat.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                override fun onPrepare(animation: WindowInsetsAnimationCompat) {
                    if (animation.typeMask and ime != 0 &&
                        ViewCompat.getRootWindowInsets(searchView)?.isVisible(ime) == true
                    ) {
                        imeHideAnimation = animation
                    }
                }

                override fun onProgress(
                    insets: WindowInsetsCompat, runningAnimations: List<WindowInsetsAnimationCompat>
                ) = insets

                override fun onEnd(animation: WindowInsetsAnimationCompat) {
                    if (imeHideAnimation === animation) imeHideAnimation = null
                }
            }
        )
        // MenuItem.OnActionExpandListener.onMenuItemActionExpand() is called before SearchView
        // resets the query.
        searchView.setOnSearchClickListener {
            viewModel.isSearchViewExpanded = true
            searchView.setQuery(viewModel.searchViewQuery, false)
            debouncedSearchRunnable()
        }
        // SearchView.OnCloseListener.onClose() is not always called.
        menuBinding.searchItem.setOnActionExpandListener(object : MenuItem.OnActionExpandListener {
            override fun onMenuItemActionExpand(item: MenuItem): Boolean = true

            override fun onMenuItemActionCollapse(item: MenuItem): Boolean {
                // Legacy Back can reach AppCompat after Android has already started hiding the IME.
                if (!isLeavingSearch && (imeHideAnimation != null ||
                        ViewCompat.getRootWindowInsets(searchView)?.isVisible(ime) == true)
                ) {
                    WindowCompat.getInsetsController(requireActivity().window, searchView).hide(ime)
                    return false
                }
                viewModel.isSearchViewExpanded = false
                viewModel.stopSearching()
                return true
            }
        })
        searchView.setOnQueryTextListener(object : SearchView.OnQueryTextListener {
            override fun onQueryTextSubmit(query: String): Boolean {
                debouncedSearchRunnable.cancel()
                viewModel.search(query)
                return true
            }

            override fun onQueryTextChange(query: String): Boolean {
                if (searchView.shouldIgnoreQueryChange) {
                    return false
                }
                viewModel.searchViewQuery = query
                debouncedSearchRunnable()
                return false
            }
        })
        if (viewModel.isSearchViewExpanded) {
            menuBinding.searchItem.expandActionView()
        }
    }

    private var isLeavingSearch = false

    private fun collapseSearchView() {
        if (this::menuBinding.isInitialized && menuBinding.searchItem.isActionViewExpanded) {
            isLeavingSearch = true
            try {
                menuBinding.searchItem.collapseActionView()
            } finally {
                isLeavingSearch = false
            }
        }
    }

    override fun onPrepareOptionsMenu(menu: Menu) {
        super.onPrepareOptionsMenu(menu)

        if (!isFileListInitialized) {
            for (index in 0..<menu.size()) menu.getItem(index).isVisible = false
            return
        }

        menu.findItem(R.id.action_lock_vaults).isVisible =
            CryptomatorSessions.forApplication(requireActivity().application).hasLockableVaults()
        val vaultActions = canUseVaultActions()
        menu.findItem(R.id.action_vault_unlock_method).isVisible =
            vaultActions && currentPath.isCryptomatorPath && !currentPath.isLockedCryptomatorPath
        menu.findItem(R.id.action_migrate_vault).isVisible =
            vaultActions && VaultMigrationDialogFragment.isAvailable(currentPath)
        menu.findItem(R.id.action_backup_vault).isVisible = vaultActions && localVaultBackupRoot() != null
        menu.findItem(R.id.action_restore_vault).isVisible = vaultActions && canRestoreVaultHere()
        listOf(R.id.action_share, R.id.action_copy_path, R.id.action_open_in_terminal, R.id.action_navigate_to,
            R.id.action_add_bookmark, R.id.action_create_shortcut).forEach {
            menu.findItem(it)?.isVisible = !isShowingRecentFiles && !currentPath.isCryptomatorPath
        }
        menu.findItem(R.id.action_open_in_terminal)?.isVisible =
            !isShowingRecentFiles && !currentPath.isCryptomatorPath &&
                TerminalSettings.isConfigured(requireContext())
        menu.findItem(R.id.action_archive_name_encoding).isVisible =
            !isShowingRecentFiles && currentPath.isArchivePath

        updateViewSortMenuItems()
        updateSelectAllMenuItem()
        updateShowHiddenFilesMenuItem()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_archive_name_encoding) {
            if (isFileListInitialized) showArchiveNameEncodingSettings()
            return true
        }
        if (!isFileListInitialized && item.itemId !in setOf(
                android.R.id.home, R.id.action_lock_vaults
            )) return true
        if (isShowingRecentFiles && item.itemId in listOf(R.id.action_share, R.id.action_copy_path,
                R.id.action_open_in_terminal, R.id.action_add_bookmark, R.id.action_create_shortcut,
                R.id.action_navigate_to)) return true
        return when (item.itemId) {
            R.id.action_vault_unlock_method -> {
                val path = currentPath
                if (canUseVaultActions() && path.isCryptomatorPath && !path.isLockedCryptomatorPath) {
                    CryptomatorUnlockDialogFragment.showSettings(this, path.cryptomatorVaultRoot,
                        path.isSolidExplorerPath)
                }
                true
            }
            R.id.action_migrate_vault -> {
                if (canUseVaultActions() && VaultMigrationDialogFragment.isAvailable(currentPath)) {
                    VaultMigrationDialogFragment.show(this, currentPath)
                }
                true
            }
            R.id.action_backup_vault -> {
                if (canUseVaultActions()) localVaultBackupRoot()?.let { root ->
                    val solid = if (currentPath.isCryptomatorPath) currentPath.isSolidExplorerPath
                    else root.isSolidExplorerFolderLocation && !CryptomatorVault.isVaultRoot(root)
                    VaultBackupDialogFragment.show(this, root, solid)
                }
                true
            }
            R.id.action_restore_vault -> {
                if (canUseVaultActions() && canRestoreVaultHere()) {
                    VaultBackupDialogFragment.showRestore(this, currentPath)
                }
                true
            }
            R.id.action_lock_vaults -> {
                CryptomatorSessions.forApplication(requireActivity().application).lockAll()
                true
            }
            android.R.id.home -> {
                binding.drawerLayout?.openDrawer(GravityCompat.START)
                if (binding.persistentDrawerLayout != null) {
                    Settings.FILE_LIST_PERSISTENT_DRAWER_OPEN.putValue(
                        !Settings.FILE_LIST_PERSISTENT_DRAWER_OPEN.valueCompat
                    )
                }
                true
            }
            R.id.action_view_sort -> {
                showViewSortMenu()
                true
            }
            R.id.action_view_list -> {
                viewModel.viewType = FileViewType.LIST
                true
            }
            R.id.action_view_grid -> {
                viewModel.viewType = FileViewType.GRID
                true
            }
            R.id.action_sort_by_name -> {
                viewModel.setSortBy(By.NAME)
                true
            }
            R.id.action_sort_by_type -> {
                viewModel.setSortBy(By.TYPE)
                true
            }
            R.id.action_sort_by_size -> {
                viewModel.setSortBy(By.SIZE)
                true
            }
            R.id.action_sort_by_last_modified -> {
                viewModel.setSortBy(By.LAST_MODIFIED)
                true
            }
            R.id.action_sort_order_ascending -> {
                viewModel.setSortOrder(
                    if (!menuBinding.sortOrderAscendingItem.isChecked) {
                        Order.ASCENDING
                    } else {
                        Order.DESCENDING
                    }
                )
                true
            }
            R.id.action_sort_directories_first -> {
                viewModel.setSortDirectoriesFirst(!menuBinding.sortDirectoriesFirstItem.isChecked)
                true
            }
            R.id.action_view_sort_path_specific -> {
                viewModel.isViewSortPathSpecific = !menuBinding.viewSortPathSpecificItem.isChecked
                true
            }
            R.id.action_navigate_up -> {
                navigateUp()
                true
            }
            R.id.action_navigate_to -> {
                showNavigateToPathDialog()
                true
            }
            R.id.action_refresh -> {
                refresh()
                true
            }
            R.id.action_select_all -> {
                selectAllFiles()
                true
            }
            R.id.action_show_hidden_files -> {
                setShowHiddenFiles(!menuBinding.showHiddenFilesItem.isChecked)
                true
            }
            R.id.action_share -> {
                share()
                true
            }
            R.id.action_copy_path -> {
                copyPath()
                true
            }
            R.id.action_open_in_terminal -> {
                openInTerminal()
                true
            }
            R.id.action_add_bookmark -> {
                addBookmark()
                true
            }
            R.id.action_create_shortcut -> {
                createShortcut()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean {
        if (bottomActionMode.isActive) {
            val menu = bottomActionMode.menu
            menu.setQwertyMode(
                KeyCharacterMap.load(event.deviceId).keyboardType != KeyCharacterMap.NUMERIC
            )
            if (menu.performShortcut(keyCode, event, 0)) {
                return true
            }
        }
        if (overlayActionMode.isActive) {
            val menu = overlayActionMode.menu
            menu.setQwertyMode(
                KeyCharacterMap.load(event.deviceId).keyboardType != KeyCharacterMap.NUMERIC
            )
            if (menu.performShortcut(keyCode, event, 0)) {
                return true
            }
        }
        return false
    }

    private fun onPersistentDrawerOpenChanged(open: Boolean) {
        binding.persistentDrawerLayout?.let {
            if (open) {
                it.openDrawer(GravityCompat.START)
            } else {
                it.closeDrawer(GravityCompat.START)
            }
        }
        updateSpanCount()
    }

    private fun onCurrentPathChanged(path: Path) {
        val pathChanged = lastVaultPanePath != path
        val recentFilesChanged = lastPaneShowingRecentFiles != isShowingRecentFiles
        if (pathChanged || recentFilesChanged) cancelPendingPartialMp4Open()
        if (viewModel.vaultLockNotice?.first != path) viewModel.vaultLockNotice = null
        if (requestedInitialVaultUnlock != path) requestedInitialVaultUnlock = null
        if (requestedVaultReopen?.root != path) requestedVaultReopen = null
        if (lastVaultPanePath != null && pathChanged) {
            (childFragmentManager.findFragmentByTag(CryptomatorUnlockDialogFragment.RESULT_KEY)
                as? CryptomatorUnlockDialogFragment)?.closeInline()
        }
        lastVaultPanePath = path
        lastPaneShowingRecentFiles = isShowingRecentFiles
        viewModel.rememberArchiveNameEncoding(path)
        binding.archiveEncodingRecovery.clear()
        binding.swipeRefreshLayout.isVisible = true
        updateArchiveStatus()
        requireActivity().invalidateOptionsMenu()
        archiveDownloadFailureJob?.cancel()
        archiveDownloadFailureJob = null
        if (viewModel.archiveDownloadScrollAnchor?.directory != path) {
            viewModel.archiveDownloadScrollAnchor = null
        }
        pendingPickRequest?.takeIf { it.currentPath != path }?.let {
            invalidatePendingPickRequest(it)
        }
        exitOnBackPressedCallback.reset()
        currentVaultRoot = null
        updateVaultStatus(path)
        binding.root.isSaveFromParentEnabled = !path.isCryptomatorPath
        if (path.isCryptomatorPath) {
            requireActivity().window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
        val host = requireActivity() as FileListActivity
        host.onPanePathChanged(this, path)
        if ((pathChanged || recentFilesChanged) && !cancellingVaultUnlock &&
            viewModel.rawVaultScope == null && viewModel.pickOptions == null) {
            val vaultDirectory = path.vaultResumeDirectory()
            if (vaultDirectory == null) {
                host.checkpointPaneLocation(this) { viewModel.saveState(null) }
            } else if (pathChanged && !isShowingRecentFiles && viewModel.vaultReopenLocation?.root != path) {
                host.checkpointVaultDirectory(this, vaultDirectory, viewModel.saveState(null))
            }
        }
        updateOverlayToolbar()
        updateBottomToolbar()
    }

    private fun refreshPaneTitle() {
        (requireActivity() as FileListActivity).onPanePathChanged(this, currentPath)
    }

    private fun onSearchViewExpandedChanged(expanded: Boolean) {
        updateExitOnBackPressedCallback()
        updateViewSortMenuItems()
    }

    private fun updateExitOnBackPressedCallback() {
        exitOnBackPressedCallback.reset()
        exitOnBackPressedCallback.isEnabled =
            viewModel.pickOptions == null && !viewModel.isSearchViewExpanded
    }

    private fun onFileListChanged(stateful: Stateful<List<FileItem>>, allowDownloadRetry: Boolean = true) {
        if (currentPath.vaultLockNotice() != null) {
            resetLockedVault()
            return
        }
        binding.archiveEncodingRecovery.clear()
        binding.swipeRefreshLayout.isVisible = true
        updateArchiveStatus()
        if (stateful !is Failure) {
            archiveDownloadFailureJob?.cancel()
            archiveDownloadFailureJob = null
        }
        if (allowDownloadRetry && stateful is Failure &&
            isMissingPanePathFailure(stateful.throwable) && currentPath.downloadedZipSourceOrNull() != null) {
            // A rename can briefly remove the old name before the completed name is visible.
            // Keep the displayed rows until the foreground monitor has had time to follow it.
            if (archiveDownloadFailureJob == null) {
                val failedPath = currentPath
                archiveDownloadFailureJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(5_000)
                    archiveDownloadFailureJob = null
                    val latest = viewModel.fileListStateful
                    if (currentPath == failedPath && latest is Failure) {
                        onFileListChanged(latest, allowDownloadRetry = false)
                    }
                }
            }
            return
        }
        if (archiveNameEncodingPath != null && archiveNameEncodingPath != currentPath) {
            archiveNameEncodingJob?.cancel()
            archiveNameEncodingJob = null
            archiveNameEncodingPath = null
        }
        val encodingRequest = (stateful as? Failure)?.throwable?.let {
            ArchiveNameEncodingPrompt.findRequest(it)
        }
        if (stateful is Failure && encodingRequest != null &&
            !viewModel.isArchiveNameEncodingCancelled(encodingRequest)) {
            binding.errorText.clear()
            binding.emptyView.fadeToVisibilityUnsafe(false)
            binding.progress.fadeToVisibilityUnsafe(true)
            setListSubtitle(getString(R.string.loading))
            if (archiveNameEncodingJob == null) {
                val requestedPath = currentPath
                archiveNameEncodingPath = requestedPath
                archiveNameEncodingJob = viewLifecycleOwner.lifecycleScope.launch(
                    start = kotlinx.coroutines.CoroutineStart.LAZY
                ) {
                    var renderLatestAfterCancel = false
                    try {
                        val accepted = archiveNameEncodingPrompt.request(stateful.throwable)
                        if (currentPath == requestedPath) {
                            if (accepted) {
                                val root = encodingRequest.path.root ?: encodingRequest.path
                                if (!viewModel.onArchiveNameEncodingChanged(root)) {
                                    viewModel.retryArchiveNameEncoding(root)
                                }
                            } else {
                                // Another load can have emitted a newer failure while the dialog
                                // was open. Render that failure only after clearing this job.
                                viewModel.cancelArchiveNameEncoding(encodingRequest)
                                renderLatestAfterCancel = true
                            }
                        }
                    } finally {
                        if (archiveNameEncodingJob === coroutineContext[Job]) {
                            archiveNameEncodingJob = null
                            archiveNameEncodingPath = null
                        }
                        if (renderLatestAfterCancel && view != null && currentPath == requestedPath) {
                            onFileListChanged(viewModel.fileListStateful)
                        }
                    }
                }
                // The prompt can return immediately when another pane already chose an encoding.
                // Establish ownership before its finally block can clear this field.
                archiveNameEncodingJob?.start()
            }
            return
        }
        if (stateful is Failure && encodingRequest != null &&
            viewModel.isArchiveNameEncodingCancelled(encodingRequest)) {
            showArchiveNameEncodingRecovery(encodingRequest)
            return
        }
        if (archivePasswordPath != null && archivePasswordPath != currentPath) {
            archivePasswordJob?.cancel()
            archivePasswordJob = null
            archivePasswordPath = null
        }
        if (stateful is Failure &&
            ArchivePasswordPrompt.findPasswordRequest(stateful.throwable) != null) {
            binding.errorText.clear()
            binding.emptyView.fadeToVisibilityUnsafe(false)
            binding.progress.fadeToVisibilityUnsafe(true)
            setListSubtitle(getString(R.string.loading))
            if (archivePasswordJob == null) {
                val requestedPath = currentPath
                archivePasswordPath = requestedPath
                archivePasswordJob = viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        val accepted = archivePasswordPrompt.request(stateful.throwable)
                        if (currentPath == requestedPath) {
                            if (accepted) viewModel.reload() else navigateUp()
                        }
                    } finally {
                        archivePasswordJob = null
                        archivePasswordPath = null
                    }
                }
            }
            return
        }
        adapter.setDirectoryContentsSharedCacheEnabled(viewModel.rawVaultScope == null)
        if (stateful is Success) initialPanePath = null
        if (stateful is Failure) {
            if (currentPath.isLockedCryptomatorPath) {
                resetLockedVault()
                return
            }
            // Missing archive entries or volumes do not prove the pane's folder was deleted.
            if (!currentPath.isArchivePath && isMissingPanePathFailure(stateful.throwable)) {
                // App mutations can remove this pane's directory after its initial load too.
                initialPanePath = currentPath
                recoverInitialPaneIfNeeded()
            } else initialPanePath = null
        }
        val files = stateful.value
        val isSearching = viewModel.searchState.isSearching
        if (stateful is Success && (!isSearching || stateful.value.any { it.isCryptomatorVault })) {
            val launcher = stateful.value.singleOrNull()?.takeIf {
                it.isVaultLauncher
            }
            currentVaultRoot = launcher?.path
            currentVaultRootIsSolid = launcher?.isSolidExplorerFolder == true && !launcher.isCryptomatorVault
            updateVaultStatus(currentPath)
            requireActivity().invalidateOptionsMenu()
            showPendingVaultReopen()
            updateBottomToolbar()
        }
        if (files != null) {
            val hasCommittedFiles = adapter.itemCount > 0
            binding.swipeRefreshLayout.isRefreshing =
                stateful is Loading && (hasCommittedFiles || isSearching)
            val isPreparingInitialList = stateful is Success && !hasCommittedFiles
            binding.progress.fadeToVisibilityUnsafe(
                stateful is Loading && !(hasCommittedFiles || isSearching) || isPreparingInitialList
            )
            binding.errorText.fadeToVisibilityUnsafe(false)
            if (stateful is Failure) {
                setListSubtitle(getString(R.string.error))
            } else if (stateful is Loading && !isSearching || isPreparingInitialList) {
                setListSubtitle(getString(R.string.loading))
            }
            binding.emptyView.fadeToVisibilityUnsafe(false)
            updateAdapterFileList(stateful, files)
        } else {
            // This resets animation as well.
            adapter.clear()
            updateListStateAfterCommit(stateful, emptyList(), isSearching)
        }
    }

    private val archivePasswordPrompt by lazy { ArchivePasswordPrompt(this) }
    private val archiveNameEncodingPrompt by lazy { ArchiveNameEncodingPrompt(this) }
    private var archiveNameEncodingJob: Job? = null
    private var archiveNameEncodingPath: Path? = null
    private var archiveEncodingSnackbar: Snackbar? = null
    private var archivePasswordJob: Job? = null
    private var archivePasswordPath: Path? = null

    internal fun canChangeArchiveNameEncoding(path: Path): Boolean {
        if (!isFileListInitialized || isShowingRecentFiles || !currentPath.belongsToArchive(path.root ?: path)) {
            return false
        }
        if (FileJobService.hasArchiveReadJob(path.root ?: path)) {
            Snackbar.make(binding.root, R.string.archive_name_encoding_busy, Snackbar.LENGTH_LONG).show()
            return false
        }
        return true
    }

    private fun showArchiveNameEncodingSettings() {
        if (!currentPath.isArchivePath || !canChangeArchiveNameEncoding(currentPath)) return
        ArchiveNameEncodingSettingsDialogFragment.show(this, currentPath.root ?: currentPath)
    }

    internal fun onArchiveNameEncodingApplied(
        change: ArchiveNameEncodingChange,
        restoreAutomaticDetectionOnUndo: Boolean
    ) {
        if (view == null || !isFileListInitialized || !currentPath.belongsToArchive(change.root)) return
        viewModel.clearArchiveNameEncodingCancellation()
        viewModel.onArchiveNameEncodingChanged(change.root)
        updateArchiveStatus()
        archiveEncodingSnackbar?.dismiss()
        archiveEncodingSnackbar = Snackbar.make(
            binding.root, R.string.archive_name_encoding_changed, Snackbar.LENGTH_LONG
        ).setAction(R.string.archive_name_encoding_undo) {
            if (!canChangeArchiveNameEncoding(change.root)) return@setAction
            if (change.undo(restoreAutomaticDetectionOnUndo)) {
                FileListCache.refresh(change.root)
                viewModel.clearArchiveNameEncodingCancellation()
                viewModel.onArchiveNameEncodingChanged(change.root)
                updateArchiveStatus()
            } else {
                Snackbar.make(binding.root, R.string.archive_name_encoding_undo_unavailable,
                    Snackbar.LENGTH_LONG).show()
            }
        }.also { it.show() }
    }

    private fun updateArchiveStatus() {
        if (!isFileListInitialized || isShowingRecentFiles || !currentPath.isArchivePath) {
            binding.archiveStatus.bind(false, null) {}
            return
        }
        val state = currentPath.archiveNameEncodingState
        binding.archiveStatus.bind(
            downloading = currentPath.downloadedZipSourceOrNull() != null,
            charsetName = state.policy.charsetName,
            completed = viewModel.isCompletedArchiveVisible,
            onChange = ::showArchiveNameEncodingSettings
        )
    }

    private fun showArchiveNameEncodingRecovery(request: ArchiveNameEncodingRequiredException) {
        binding.errorText.clear()
        binding.emptyView.isVisible = false
        binding.progress.isVisible = false
        binding.swipeRefreshLayout.isRefreshing = false
        binding.swipeRefreshLayout.isVisible = false
        setListSubtitle(getString(R.string.archive_name_encoding_waiting))
        val requestedPath = currentPath
        binding.archiveEncodingRecovery.show(
            onRetry = {
                if (view != null && currentPath == requestedPath) {
                    viewModel.clearArchiveNameEncodingCancellation()
                    onFileListChanged(viewModel.fileListStateful)
                }
            },
            onKeep = {
                if (view != null && currentPath == requestedPath) {
                    val state = request.path.archiveNameEncodingState
                    val change = if (!state.policy.hasDecision) {
                        request.path.archiveTryApplyNameEncoding(
                            ArchiveNameEncodingPolicy.APP_DEFAULT, request.revision)
                    } else null
                    val latest = if (change == null) request.path.archiveNameEncodingState else null
                    if (change == null && latest?.policy?.hasDecision == false &&
                        latest.revision == request.revision && request.path.fileSystem.isOpen) {
                        // An index read owns the decoder. Keep the explicit cancellation state
                        // and let the user retry rather than blocking Main in archiveRefresh().
                        showArchiveNameEncodingRecovery(request)
                        Snackbar.make(binding.root, R.string.archive_name_encoding_read_busy,
                            Snackbar.LENGTH_LONG).show()
                        return@show
                    }
                    viewModel.clearArchiveNameEncodingCancellation()
                    if (change != null) onArchiveNameEncodingApplied(change, false)
                    else if (!viewModel.onArchiveNameEncodingChanged(request.path.root ?: request.path)) {
                        viewModel.retryArchiveNameEncoding(request.path.root ?: request.path)
                    }
                }
            }
        )
    }

    private fun updateListStateAfterCommit(
        stateful: Stateful<List<FileItem>>,
        visibleFiles: List<FileItem>,
        isSearching: Boolean
    ) {
        val hasFiles = visibleFiles.isNotEmpty()
        binding.swipeRefreshLayout.isRefreshing = stateful is Loading && (hasFiles || isSearching)
        binding.progress.fadeToVisibilityUnsafe(stateful is Loading && !(hasFiles || isSearching))
        binding.errorText.fadeToVisibilityUnsafe(stateful is Failure && !hasFiles)
        binding.emptyView.fadeToVisibilityUnsafe(stateful is Success && !hasFiles)
        when {
            stateful is Failure -> setListSubtitle(getString(R.string.error))
            stateful is Loading && !isSearching -> setListSubtitle(getString(R.string.loading))
            else -> setListSubtitle(getSubtitle(visibleFiles))
        }
        val throwable = (stateful as? Failure)?.throwable
        if (throwable != null) {
            throwable.printStackTrace()
            if (hasFiles) {
                binding.errorText.clear()
                binding.root.showErrorSnackbar(throwable, ErrorContext.DIRECTORY)
            } else {
                binding.errorText.showError(throwable, ErrorContext.DIRECTORY)
            }
        } else {
            binding.errorText.clear()
        }
    }

    private fun getSubtitle(files: List<FileItem>): String {
        val directoryCount = files.count { it.attributes.isDirectory }
        val fileCount = files.size - directoryCount
        val directoryCountText = if (directoryCount > 0) {
            getQuantityString(
                R.plurals.file_list_subtitle_directory_count_format, directoryCount, directoryCount
            )
        } else {
            null
        }
        val fileCountText = if (fileCount > 0) {
            getQuantityString(
                R.plurals.file_list_subtitle_file_count_format, fileCount, fileCount
            )
        } else {
            null
        }
        return when {
            !directoryCountText.isNullOrEmpty() && !fileCountText.isNullOrEmpty() ->
                (directoryCountText + getString(R.string.file_list_subtitle_separator)
                    + fileCountText)
            !directoryCountText.isNullOrEmpty() -> directoryCountText
            !fileCountText.isNullOrEmpty() -> fileCountText
            else -> getString(R.string.empty)
        }
    }

    private fun onViewTypeChanged(viewType: FileViewType) {
        updateSpanCount()
        adapter.viewType = viewType
        updateViewSortMenuItems()
    }

    private fun updateSpanCount() {
        layoutManager.spanCount = when (viewModel.viewType) {
            FileViewType.LIST -> 1
            FileViewType.GRID -> {
                var widthDp = resources.configuration.screenWidthDp
                val persistentDrawerLayout = binding.persistentDrawerLayout
                if (persistentDrawerLayout != null &&
                    persistentDrawerLayout.isDrawerOpen(GravityCompat.START)) {
                    widthDp -= getDimensionDp(R.dimen.navigation_max_width).roundToInt()
                }
                (widthDp / 180).coerceAtLeast(2)
            }
        }
    }

    private fun onSortOptionsChanged(sortOptions: FileSortOptions) {
        adapter.sortOptions = sortOptions
        updateViewSortMenuItems()
    }

    private fun onViewSortPathSpecificChanged(pathSpecific: Boolean) {
        updateViewSortMenuItems()
    }

    private fun updateViewSortMenuItems() {
        if (!isFileListInitialized || !this::menuBinding.isInitialized) {
            return
        }
        val searchViewExpanded = viewModel.isSearchViewExpanded
        menuBinding.viewSortItem.isVisible = !searchViewExpanded
        if (searchViewExpanded) {
            return
        }
        val viewType = viewModel.viewType
        val checkedViewTypeItem = when (viewType) {
            FileViewType.LIST -> menuBinding.viewListItem
            FileViewType.GRID -> menuBinding.viewGridItem
        }
        checkedViewTypeItem.isChecked = true
        val sortOptions = viewModel.sortOptions
        val checkedSortByItem = when (sortOptions.by) {
            By.NAME -> menuBinding.sortByNameItem
            By.TYPE -> menuBinding.sortByTypeItem
            By.SIZE -> menuBinding.sortBySizeItem
            By.LAST_MODIFIED -> menuBinding.sortByLastModifiedItem
        }
        checkedSortByItem.isChecked = true
        menuBinding.sortOrderAscendingItem.isChecked = sortOptions.order == Order.ASCENDING
        menuBinding.sortDirectoriesFirstItem.isChecked = sortOptions.isDirectoriesFirst
        menuBinding.viewSortPathSpecificItem.isChecked = viewModel.isViewSortPathSpecific
        menuBinding.viewSortPathSpecificItem.isVisible = !isShowingRecentFiles && !currentPath.isCryptomatorPath
        menuBinding.viewSortMenu.setGroupVisible(R.id.group_sort, !isShowingRecentFiles)
        viewSortPopup?.refresh()
    }

    private var viewSortPopup: FileViewSortPopup? = null

    private fun showViewSortMenu() {
        dismissViewSortMenu()
        val popup = FileViewSortPopup(
            menuBinding.viewSortMenu.context, binding.toolbar, menuBinding.viewSortMenu,
            ::onOptionsItemSelected
        )
        viewSortPopup = popup
        popup.setOnDismissListener {
            if (viewSortPopup === popup) viewSortPopup = null
        }
        // Let the overflow menu close before transferring focus to the sort menu.
        binding.toolbar.post {
            if (viewSortPopup === popup &&
                viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                popup.show()
            }
        }
    }

    private fun dismissViewSortMenu() {
        viewSortPopup?.dismiss()
        viewSortPopup = null
    }

    private fun navigateUp() {
        if (!isFileListInitialized) {
            showToast(R.string.loading)
            return
        }
        val destination = if (isShowingRecentFiles) currentPath
        else viewModel.parentBreadcrumbPath ?: return
        navigateAfterVaultExit(destination) {
            collapseSearchView()
            viewModel.navigateUp()
        }
    }

    private fun showNavigateToPathDialog() {
        if (!allowVaultOperation(listOf(currentPath))) return
        NavigateToPathDialogFragment.show(currentPath, this)
    }

    override fun refresh() {
        if (!isFileListInitialized) {
            showToast(R.string.loading)
            return
        }
        viewModel.reload()
    }

    private fun setShowHiddenFiles(showHiddenFiles: Boolean) {
        if (!isFileListInitialized) return
        Settings.FILE_LIST_SHOW_HIDDEN_FILES.putValue(showHiddenFiles)
    }

    private fun onShowHiddenFilesChanged(showHiddenFiles: Boolean) {
        onFileListChanged(viewModel.fileListStateful)
        updateShowHiddenFilesMenuItem()
    }

    private fun recoverInitialPaneIfNeeded() {
        val invalidPath = initialPanePath ?: return
        initialPanePath = null
        if (currentPath != invalidPath || isShowingRecentFiles ||
            viewModel.searchState.isSearching || invalidPath.isCryptomatorPath) return
        val internalStorage = Paths.get(Environment.getExternalStorageDirectory().absolutePath)
        val message = getString(R.string.file_pane_path_recovered, invalidPath.toUserFriendlyString())
        viewLifecycleOwner.lifecycleScope.launch {
            val coroutineContext = currentCoroutineContext()
            val recoveredPath = runInterruptible(Dispatchers.IO) {
                if (invalidPath.isRawVaultCiphertextPath) return@runInterruptible null
                recoverPanePath(invalidPath, internalStorage) {
                    !coroutineContext.isActive || Thread.currentThread().isInterrupted
                }
            } ?: return@launch
            if (currentPath != invalidPath || isShowingRecentFiles ||
                viewModel.searchState.isSearching) return@launch
            clearSelectedFiles()
            viewModel.resetTo(recoveredPath)
            Snackbar.make(binding.root, message, Snackbar.LENGTH_LONG).show()
        }
    }

    private fun updateAdapterFileList(stateful: Stateful<List<FileItem>>, files: List<FileItem>) {
        adapter.isShowingRecentFiles = isShowingRecentFiles
        val submittedPath = currentPath
        val submittedSearchState = viewModel.searchState
        val submittedRecentState = isShowingRecentFiles
        adapter.replaceListAndIsSearching(
            files,
            submittedSearchState.isSearching || submittedRecentState,
            Settings.FILE_LIST_SHOW_HIDDEN_FILES.valueCompat,
            invalidateDirectoryContents = stateful is Success && !submittedSearchState.isSearching
        ) { visibleFiles ->
            if (currentPath != submittedPath || viewModel.searchState != submittedSearchState ||
                isShowingRecentFiles != submittedRecentState ||
                viewModel.fileListStateful !== stateful) return@replaceListAndIsSearching
            updateListStateAfterCommit(
                stateful, visibleFiles, submittedSearchState.isSearching
            )
            if (stateful is Success) {
                try {
                    viewModel.pendingState?.let { layoutManager.onRestoreInstanceState(it) }
                    viewModel.archiveDownloadScrollAnchor?.let { anchor ->
                        if (anchor.directory == submittedPath) {
                            layoutManager.restoreArchiveDownloadAnchor(anchor, visibleFiles)
                        }
                        viewModel.archiveDownloadScrollAnchor = null
                    }
                } catch (exception: RuntimeException) {
                    RecoveryStore(requireContext().applicationContext)
                        .recordRepair("scroll_restore", exception)
                    (activity as? FileListActivity)?.showRecoveryNotice()
                }
                if (viewModel.consumeArchiveDownloadNotice(submittedPath)) {
                    Snackbar.make(binding.root, R.string.archive_download_completed, Snackbar.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun updateShowHiddenFilesMenuItem() {
        if (!this::menuBinding.isInitialized) {
            return
        }
        val showHiddenFiles = Settings.FILE_LIST_SHOW_HIDDEN_FILES.valueCompat
        menuBinding.showHiddenFilesItem.isChecked = showHiddenFiles
    }

    private fun share() {
        shareFile(currentPath, MimeType.DIRECTORY)
    }

    private fun copyPath() {
        copyPath(currentPath)
    }

    private fun openInTerminal() {
        val path = currentPath
        if (path.isLinuxPath) {
            Terminal.open(path.toFile().path, requireContext())
        } else {
            // TODO
        }
    }

    override fun navigateTo(path: Path) {
        if (!isFileListInitialized) {
            showToast(R.string.loading)
            return
        }
        if (path.isLockedCryptomatorPath) {
            resetLockedVault()
            return
        }
        navigateAfterVaultExit(path) {
            collapseSearchView()
            val state = layoutManager.onSaveInstanceState()
            viewModel.navigateTo(state!!, path)
        }
    }

    private fun navigateAfterVaultExit(destination: Path?, navigate: () -> Unit) {
        val source = currentPath
        vaultExitPrompt.proceed(source, destination, valid = {
            isFileListInitialized && isAdded && currentPath == source
        }, onLock = {
            viewModel.vaultReopenLocation = VaultReopenLocation.capture(source, viewModel.vaultReopenLocation, it)
        }, navigate = navigate)
    }

    internal fun confirmCloseVaultPane(path: Path, destination: Path?, valid: () -> Boolean, close: () -> Unit) {
        vaultExitPrompt.proceed(path, destination, valid, navigate = close)
    }

    private fun confirmRootBack() {
        val goBack: () -> Unit = {
            val wasEnabled = exitOnBackPressedCallback.isEnabled
            exitOnBackPressedCallback.isEnabled = false
            try {
                requireActivity().onBackPressedDispatcher.onBackPressed()
            } finally {
                exitOnBackPressedCallback.isEnabled = wasEnabled
            }
        }
        if (isFileListInitialized && !isShowingRecentFiles && currentPath.isCryptomatorContentPath) {
            navigateAfterVaultExit(null, goBack)
        } else {
            goBack()
        }
    }

    internal fun resetLockedVault() {
        if (!viewModel.hasTrail) return
        val lockedState = viewModel.saveState(null).afterVaultLock() ?: return
        val root = lockedState.trailData.currentPath
        viewModel.vaultReopenLocation = lockedState.vaultReopenLocation
        viewModel.vaultLockNotice = lockedState.vaultLockReason?.let { root to it }
        if (isFileListInitialized) adapter.clear()
        viewModel.selectFiles(viewModel.selectedFiles, false)
        viewModel.clearPasteState()
        viewModel.stopSearching()
        collapseSearchView()
        viewModel.resetTo(root)
    }

    private fun showPendingVaultReopen() {
        val root = currentVaultRoot ?: return
        if (!isResumed || viewModel.pickOptions != null || root != currentPath && argsPath != currentPath) return
        val pending = viewModel.vaultReopenLocation?.takeIf { it.root == root }
        fun alreadyRequested(): Boolean =
            if (pending == null) requestedInitialVaultUnlock == root else requestedVaultReopen === pending
        if (alreadyRequested()) return
        binding.root.post {
            if (!isResumed || childFragmentManager.isStateSaved || alreadyRequested() ||
                currentVaultRoot != root || viewModel.vaultReopenLocation?.takeIf { it.root == root } !== pending) {
                return@post
            }
            val focusPassword = pending == null && viewModel.vaultLockNotice == null
            if (showVaultUnlock(root, solid = currentVaultRootIsSolid, focusPassword = focusPassword)) {
                if (pending == null) requestedInitialVaultUnlock = root else requestedVaultReopen = pending
            }
        }
    }

    private fun showVaultUnlock(root: Path, solid: Boolean = false, focusPassword: Boolean = true): Boolean {
        if (!CryptomatorUnlockDialogFragment.show(this, root, solid, focusPassword)) return false
        if (view != null) binding.appBarLayout.setExpanded(true)
        return true
    }

    private fun onVaultUnlocked(root: Path) {
        if (root.isLockedCryptomatorPath) return
        val host = requireActivity() as FileListActivity
        val previous = viewModel.vaultReopenLocation
        val pending = previous?.takeIf { it.root == root.cryptomatorVaultRoot }
        val from = currentPath
        val fromRecentFiles = isShowingRecentFiles
        viewLifecycleOwner.lifecycleScope.launch {
            val reopen = host.readVaultReopen(this@FileListFragment, root, pending)
            val destination = reopen?.directoryIn(root) ?: root
            val available = runInterruptible(Dispatchers.IO) {
                generateSequence(destination) { it.parent }.first { it == root || Files.isDirectory(it) }
            }
            if (root.isLockedCryptomatorPath || viewModel.vaultReopenLocation !== previous ||
                currentPath != from || isShowingRecentFiles != fromRecentFiles) return@launch
            viewModel.vaultReopenLocation = reopen?.afterOpening(available)?.takeIf { available == destination }
            navigateTo(available)
            if (available != destination) showToast(R.string.vault_reopen_directory_missing)
        }
    }

    override fun copyPath(path: Path) {
        if (!allowVaultOperation(listOf(path))) return
        clipboardManager.copyText(path.toUserFriendlyString(), requireContext())
    }

    private fun onPickOptionsChanged(pickOptions: PickOptions?) {
        pendingPickRequest?.takeIf { it.pickOptions !== pickOptions }?.let {
            invalidatePendingPickRequest(it)
        }
        val title = if (pickOptions == null) {
            getString(R.string.file_list_title)
        } else {
            val count = if (pickOptions.allowMultiple) Int.MAX_VALUE else 1
            when (pickOptions.mode) {
                PickOptions.Mode.OPEN_FILE ->
                    getQuantityString(R.plurals.file_list_title_open_file, count)
                PickOptions.Mode.CREATE_FILE -> getString(R.string.file_list_title_create_file)
                PickOptions.Mode.OPEN_DIRECTORY ->
                    getQuantityString(R.plurals.file_list_title_open_directory, count)
            }
        }
        requireActivity().title = title
        (requireActivity() as AppCompatActivity).supportActionBar
            ?.setDisplayShowTitleEnabled(pickOptions != null)
        binding.paneSelector.isVisible = pickOptions == null
        binding.toolbar.subtitle = null
        updateSelectAllMenuItem()
        updateOverlayToolbar()
        updateBottomToolbar()
        adapter.pickOptions = pickOptions
    }

    private fun updateSelectAllMenuItem() {
        if (!this::menuBinding.isInitialized) {
            return
        }
        val pickOptions = viewModel.pickOptions
        menuBinding.selectAllItem.isVisible = pickOptions == null || pickOptions.allowMultiple
    }

    private fun pickFiles(files: FileItemSet) {
        pickPaths(files.mapTo(linkedSetOf()) { it.path })
    }

    private fun pickPaths(paths: LinkedHashSet<Path>) {
        invalidatePendingPickRequest()
        val selectedPaths = LinkedHashSet(paths)
        if (viewModel.fileListStateful !is Success) {
            showToast(R.string.loading)
            return
        }
        if (currentVaultRoot != null || selectedPaths.any { it.isCryptomatorContentPath } ||
            viewModel.fileListStateful.value?.any {
                it.path in selectedPaths && it.isCryptomatorVault
            } == true) {
            showToast(R.string.cryptomator_vault_not_pickable)
            return
        }
        val pickOptions = viewModel.pickOptions ?: return
        if (pickOptions.readOnly) {
            completePickPaths(selectedPaths, pickOptions)
            return
        }
        val request = PendingPickRequest(
            ++pickRequestGeneration, selectedPaths, pickOptions, currentPath, viewLifecycleOwner
        )
        pendingPickRequest = request
        showPickValidationProgress(request)
        pendingPickJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val containsRawVaultPath = hasRawVaultCiphertextPath(request.paths)
                if (!isPendingPickRequestCurrent(request)) return@launch
                dismissPickValidationProgress()
                if (containsRawVaultPath) {
                    showRawVaultPickWarning(request)
                } else {
                    completePendingPick(request)
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: Exception) {
                if (isPendingPickRequestCurrent(request)) {
                    invalidatePendingPickRequest(request)
                    showToast(R.string.file_list_pick_validation_failed)
                }
            } finally {
                if (pendingPickRequest === request) {
                    pendingPickJob = null
                    dismissPickValidationProgress()
                }
            }
        }
    }

    private fun showPickValidationProgress(request: PendingPickRequest) {
        pickValidationDialog = MaterialAlertDialogBuilder(requireContext())
            .setView(R.layout.file_list_pick_validation_progress)
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                invalidatePendingPickRequest(request)
            }
            .setOnCancelListener { invalidatePendingPickRequest(request) }
            .show()
    }

    private fun dismissPickValidationProgress() {
        pickValidationDialog?.dismiss()
        pickValidationDialog = null
    }

    private fun showRawVaultPickWarning(request: PendingPickRequest) {
        if (!isPendingPickRequestCurrent(request)) return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.raw_vault_warning_title)
            .setMessage(R.string.raw_vault_warning_message)
            .setPositiveButton(R.string.raw_vault_continue) { _, _ ->
                completePendingPick(request)
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                invalidatePendingPickRequest(request)
            }
            .setOnCancelListener { invalidatePendingPickRequest(request) }
            .show()
    }

    private fun completePendingPick(request: PendingPickRequest) {
        if (!isPendingPickRequestCurrent(request)) return
        dismissPickValidationProgress()
        pendingPickRequest = null
        pendingPickJob = null
        completePickPaths(request.paths, request.pickOptions)
    }

    private fun isPendingPickRequestCurrent(request: PendingPickRequest): Boolean {
        if (pendingPickRequest !== request || request.generation != pickRequestGeneration ||
            request.viewLifecycleOwner.lifecycle.currentState == Lifecycle.State.DESTROYED ||
            !isAdded) return false
        val activity = activity ?: return false
        return !activity.isFinishing && viewModel.pickOptions === request.pickOptions &&
            currentPath == request.currentPath
    }

    private fun invalidatePendingPickRequest(request: PendingPickRequest? = null) {
        if (request != null && pendingPickRequest !== request) return
        ++pickRequestGeneration
        pendingPickRequest = null
        pendingPickJob?.cancel()
        pendingPickJob = null
        dismissPickValidationProgress()
    }

    private fun completePickPaths(paths: LinkedHashSet<Path>, pickOptions: PickOptions) {
        val intent = Intent().apply {
            if (paths.size == 1) {
                val path = paths.single()
                data = path.fileProviderUri
                extraPath = path
            } else {
                val mimeTypes = pickOptions.mimeTypes.map { it.value }
                val items = paths.map { ClipData.Item(it.fileProviderUri) }
                clipData = ClipData::class.create(null, mimeTypes, items)
                extraPathList = paths.toList()
            }
            var flags =
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            if (!pickOptions.readOnly) {
                flags = flags or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            }
            if (pickOptions.mode == PickOptions.Mode.OPEN_DIRECTORY) {
                flags = flags or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            }
            addFlags(flags)
        }
        requireActivity().run {
            setResult(Activity.RESULT_OK, intent)
            finish()
        }
    }

    private fun onSelectedFilesChanged(files: FileItemSet) {
        updateOverlayToolbar()
        updateBottomToolbar()
        adapter.replaceSelectedFiles(files)
    }

    private fun updateOverlayToolbar() {
        val files = viewModel.selectedFiles
        if (files.isEmpty()) {
            if (overlayActionMode.isActive) {
                overlayActionMode.finish()
            }
            return
        }
        val pickOptions = viewModel.pickOptions
        if (pickOptions != null) {
            overlayActionMode.title = getString(R.string.file_list_select_title_format, files.size)
            overlayActionMode.setMenuResource(R.menu.file_list_pick)
            val menu = overlayActionMode.menu
            val isOpen = when (pickOptions.mode) {
                PickOptions.Mode.OPEN_FILE, PickOptions.Mode.OPEN_DIRECTORY -> true
                PickOptions.Mode.CREATE_FILE -> false
            }
            menu.findItem(R.id.action_open).isVisible = isOpen
            menu.findItem(R.id.action_create).isVisible = !isOpen
            menu.findItem(R.id.action_select_all).isVisible = pickOptions.allowMultiple
        } else {
            overlayActionMode.title = getString(R.string.file_list_select_title_format, files.size)
            overlayActionMode.setMenuResource(R.menu.file_list_select)
            val menu = overlayActionMode.menu
            val areAllFilesArchiveFiles = files.all { it.isArchiveFile }
            menu.findItem(R.id.action_extract).isVisible = areAllFilesArchiveFiles
            val isCurrentPathReadOnly = viewModel.currentPath.fileSystem.isReadOnly
            menu.findItem(R.id.action_archive).isVisible = !isShowingRecentFiles && !isCurrentPathReadOnly
            if (files.any { it.path.isCryptomatorContentPath }) {
                listOf(R.id.action_archive, R.id.action_extract,
                    R.id.action_share, R.id.action_copy_path)
                    .forEach { menu.findItem(it)?.isVisible = false }
            }
        }
        if (!overlayActionMode.isActive) {
            binding.appBarLayout.setExpanded(true)
            binding.appBarLayout.addOnOffsetChangedListener(
                AppBarLayoutExpandHackListener(binding.recyclerView)
            )
            overlayActionMode.start(object : ToolbarActionMode.Callback {
                override fun onToolbarActionModeMenuItemClicked(
                    toolbarActionMode: ToolbarActionMode,
                    item: MenuItem
                ): Boolean = onSelectionActionModeMenuItemClicked(item)

                override fun onToolbarActionModeFinished(toolbarActionMode: ToolbarActionMode) {
                    onOverlayActionModeFinished()
                }
            })
        }
    }

    private fun onSelectionActionModeMenuItemClicked(item: MenuItem): Boolean =
        when (item.itemId) {
            R.id.action_open -> {
                pickFiles(viewModel.selectedFiles)
                true
            }
            R.id.action_create -> {
                confirmReplaceFile(viewModel.selectedFiles.single())
                true
            }
            R.id.action_cut -> {
                cutFiles(viewModel.selectedFiles)
                true
            }
            R.id.action_copy -> {
                copyFiles(viewModel.selectedFiles)
                true
            }
            R.id.action_delete -> {
                confirmDeleteFiles(viewModel.selectedFiles)
                true
            }
            R.id.action_rename -> {
                val files = viewModel.selectedFiles
                if (files.size == 1) {
                    showRenameFileDialog(files.single())
                } else if (files.size > 1) {
                    showBatchRenameDialog(files)
                }
                true
            }
            R.id.action_extract -> {
                extractFiles(viewModel.selectedFiles)
                true
            }
            R.id.action_archive -> {
                showCreateArchiveDialog(viewModel.selectedFiles)
                true
            }
            R.id.action_share -> {
                shareFiles(viewModel.selectedFiles)
                true
            }
            R.id.action_select_all -> {
                selectAllFiles()
                true
            }
            else -> false
        }

    private fun onOverlayActionModeFinished() {
        viewModel.clearSelectedFiles()
    }

    private fun confirmReplaceFile(file: FileItem, setFileName: Boolean = true) {
        if (setFileName) {
            val fileName = file.name
            binding.bottomCreateFileNameEdit.setText(fileName)
            binding.bottomCreateFileNameEdit.setSelection(
                0, fileName.asFileName().baseName.length
            )
        }
        ConfirmReplaceFileDialogFragment.show(file, this)
    }

    override fun replaceFile(file: FileItem) {
        pickFiles(fileItemSetOf(file))
    }

    private fun cutFiles(files: FileItemSet) {
        if (!allowVaultOperation(files.map { it.path })) return
        viewModel.addToPasteState(false, files)
        viewModel.selectFiles(files, false)
    }

    private fun copyFiles(files: FileItemSet) {
        val export = files.isNotEmpty() && files.all { it.path.isSolidExplorerExportable }
        if (!export && !allowVaultOperation(files.map { it.path })) return
        if (viewModel.pasteState.files.any { it.path.isSolidExplorerExportable != export }) {
            viewModel.clearPasteState()
        }
        viewModel.addToPasteState(true, files)
        viewModel.selectFiles(files, false)
    }

    private fun confirmDeleteFiles(files: FileItemSet) {
        if (!allowVaultOperation(files.map { it.path })) return
        ConfirmDeleteFilesDialogFragment.show(files, this)
    }

    override fun deleteFiles(files: FileItemSet, trashFiles: FileItemSet) {
        if (!allowVaultOperation(files.map { it.path })) return
        if (trashFiles.isNotEmpty()) {
            FileJobService.trash(makePathListForJob(trashFiles), requireContext())
        }
        val permanentFiles = files.filterTo(fileItemSetOf()) { it !in trashFiles }
        if (permanentFiles.isNotEmpty()) {
            FileJobService.delete(makePathListForJob(permanentFiles), requireContext())
        }
        viewModel.selectFiles(files, false)
    }

    private fun extractFiles(files: FileItemSet) {
        copyFiles(
            files.selectRarVolumesForExtraction()
                .mapTo(fileItemSetOf()) { it.createDummyArchiveRoot() }
        )
        viewModel.selectFiles(files, false)
    }

    private fun showCreateArchiveDialog(files: FileItemSet) {
        if (!requireOrdinaryDirectory()) return
        if (!allowVaultOperation(files.map { it.path } + listOf(currentPath))) return
        CreateArchiveDialogFragment.show(files, this)
    }

    override fun archive(
        files: FileItemSet,
        name: String,
        format: Int,
        filter: Int,
        password: String?,
        compressionLevel: Int
    ) {
        if (!allowVaultOperation(files.map { it.path } + listOf(currentPath))) return
        if (!requireOrdinaryDirectory()) return
        val archiveFile = viewModel.currentPath.resolve(name)
        FileJobService.archive(
            makePathListForJob(files), archiveFile, format, filter, password, requireContext(),
            compressionLevel
        )
        viewModel.selectFiles(files, false)
    }

    private fun shareFiles(files: FileItemSet) {
        shareFiles(files.map { it.path }, files.map { it.mimeType })
        viewModel.selectFiles(files, false)
    }

    private fun selectAllFiles() {
        adapter.selectAllFiles()
    }

    private fun onPasteStateChanged(pasteState: PasteState) {
        updateBottomToolbar()
    }

    private fun updateBottomToolbar() {
        val pickOptions = viewModel.pickOptions
        val selectedFiles = viewModel.selectedFiles
        val isSelectingFiles = pickOptions == null && selectedFiles.isNotEmpty()
        if (!isSelectingFiles && (currentVaultRoot != null || isShowingRecentFiles &&
                pickOptions?.mode != PickOptions.Mode.OPEN_FILE)) {
            finishBottomActionMode()
            return
        }
        if (isSelectingFiles) {
            bottomActionModeType = BottomActionModeType.SELECTION
            bottomActionMode.title = null
            binding.bottomCreateFileNameEdit.isVisible = false
            bottomActionMode.setMenuResource(R.menu.file_list_select_bottom)
            updateSelectionBottomMenu(selectedFiles, bottomActionMode.menu)
        } else if (pickOptions != null) {
            bottomActionModeType = BottomActionModeType.PICK
            bottomActionMode.setMenuResource(R.menu.file_list_pick_bottom)
            val menu = bottomActionMode.menu
            when (pickOptions.mode) {
                PickOptions.Mode.CREATE_FILE -> {
                    bottomActionMode.title = null
                    binding.bottomCreateFileNameEdit.isVisible = true
                    val createMenuItem = menu.findItem(R.id.action_create)
                    binding.bottomCreateFileNameEdit.setOnEditorConfirmActionListener {
                        onBottomActionModeMenuItemClicked(createMenuItem)
                    }
                    if (!viewModel.isCreateFileNameEditInitialized) {
                        val fileName = pickOptions.fileName!!
                        binding.bottomCreateFileNameEdit.setText(fileName)
                        binding.bottomCreateFileNameEdit.setSelection(
                            0, fileName.asFileName().baseName.length
                        )
                        binding.bottomCreateFileNameEdit.requestFocus()
                        viewModel.isCreateFileNameEditInitialized = true
                    }
                    menu.findItem(R.id.action_open).isVisible = false
                    createMenuItem.isVisible = true
                }
                PickOptions.Mode.OPEN_DIRECTORY -> {
                    val path = viewModel.currentPath
                    val navigationRoot = NavigationRootMapLiveData.valueCompat[path]
                    val name = navigationRoot?.getName(requireContext()) ?: path.name
                    bottomActionMode.title =
                        getString(R.string.file_list_open_current_directory_format, name)
                    binding.bottomCreateFileNameEdit.isVisible = false
                    menu.findItem(R.id.action_open).isVisible = true
                    menu.findItem(R.id.action_create).isVisible = false
                }
                else -> {
                    finishBottomActionMode()
                    return
                }
            }
        } else {
            val pasteState = viewModel.pasteState
            val files = pasteState.files
            if (files.isEmpty()) {
                finishBottomActionMode()
                return
            }
            bottomActionModeType = BottomActionModeType.PASTE
            val areAllFilesArchivePaths = files.all { it.path.isArchivePath }
            bottomActionMode.title = getString(
                if (pasteState.copy) {
                    if (files.all { it.path.isSolidExplorerExportable }) {
                        R.string.solid_explorer_export_count
                    } else if (areAllFilesArchivePaths) {
                        R.string.file_list_paste_extract_title_format
                    } else {
                        R.string.file_list_paste_copy_title_format
                    }
                } else {
                    R.string.file_list_paste_move_title_format
                }, files.size
            )
            binding.bottomCreateFileNameEdit.isVisible = false
            bottomActionMode.setMenuResource(R.menu.file_list_paste)
            val isCurrentPathReadOnly = viewModel.currentPath.fileSystem.isReadOnly
            bottomActionMode.menu.findItem(R.id.action_paste)
                .setTitle(
                    when {
                        areAllFilesArchivePaths -> R.string.file_list_paste_action_extract_here
                        files.all { it.path.isSolidExplorerExportable } && !currentPath.isCryptomatorPath ->
                            R.string.solid_explorer_export_action
                        else -> R.string.paste
                    }
                )
                .isEnabled = !isCurrentPathReadOnly
        }
        if (!bottomActionMode.isActive) {
            bottomActionMode.start(object : ToolbarActionMode.Callback {
                override fun onToolbarNavigationIconClicked(toolbarActionMode: ToolbarActionMode) {
                    onBottomToolbarNavigationIconClicked()
                }

                override fun onToolbarActionModeMenuItemClicked(
                    toolbarActionMode: ToolbarActionMode,
                    item: MenuItem
                ): Boolean = onBottomActionModeMenuItemClicked(item)

                override fun onToolbarActionModeFinished(toolbarActionMode: ToolbarActionMode) {
                    onBottomActionModeFinished()
                }
            })
        }
    }

    private fun updateSelectionBottomMenu(files: FileItemSet, menu: Menu) {
        val isAnyFileReadOnly = files.any { it.path.fileSystem.isReadOnly || it.path.isCryptomatorPath }
        menu.findItem(R.id.action_cut).isVisible = !isAnyFileReadOnly
        menu.findItem(R.id.action_delete).isVisible = !isAnyFileReadOnly
        val areAllFilesArchivePaths = files.all { it.path.isArchivePath }
        menu.findItem(R.id.action_copy)
            .setIcon(
                if (areAllFilesArchivePaths) R.drawable.extract_icon_control_normal_24dp
                else R.drawable.copy_icon_control_normal_24dp
            )
            .setTitle(when {
                areAllFilesArchivePaths -> R.string.file_list_select_action_extract
                files.all { it.path.isSolidExplorerExportable } -> R.string.solid_explorer_export_action
                else -> R.string.copy
            })
            .isVisible = files.all { it.path.isSolidExplorerExportable } ||
                files.none { it.path.isCryptomatorContentPath }
        val hasSameParent = files.map { it.path.parent }.distinct().size == 1
        val canRenameVaultEntry = files.singleOrNull()?.path?.canRenameVaultEntry == true
        val canRename = !isShowingRecentFiles && (canRenameVaultEntry || !isAnyFileReadOnly &&
            (files.size == 1 || (!viewModel.searchState.isSearching && hasSameParent)))
        menu.findItem(R.id.action_rename)
            .setTitle(if (files.size > 1) R.string.batch_rename_title else R.string.rename)
            .isVisible = canRename
    }

    private fun finishBottomActionMode() {
        if (bottomActionMode.isActive) bottomActionMode.finish()
        else bottomActionModeType = null
    }

    private fun onBottomToolbarNavigationIconClicked() {
        val pickOptions = viewModel.pickOptions
        if (bottomActionModeType == BottomActionModeType.SELECTION) {
            viewModel.clearSelectedFiles()
        } else if (pickOptions != null) {
            requireActivity().finish()
        } else {
            bottomActionMode.finish()
        }
    }

    private fun onBottomActionModeMenuItemClicked(item: MenuItem): Boolean {
        if (bottomActionModeType == BottomActionModeType.SELECTION) {
            return onSelectionActionModeMenuItemClicked(item)
        }
        return when (item.itemId) {
            R.id.action_open -> {
                pickPaths(linkedSetOf(viewModel.currentPath))
                true
            }
            R.id.action_create -> {
                if (!requireOrdinaryDirectory()) return true
                val fileName = binding.bottomCreateFileNameEdit.text.toString()
                if (fileName.isEmpty()) {
                    showToast(R.string.file_list_create_file_name_error_empty)
                } else if (fileName.asFileNameOrNull() == null) {
                    showToast(R.string.file_list_create_file_name_error_invalid)
                } else {
                    val file = getFileWithName(fileName)
                    if (file != null) {
                        confirmReplaceFile(file, false)
                    } else {
                        val path = viewModel.currentPath.resolve(fileName)
                        pickPaths(linkedSetOf(path))
                    }
                }
                true
            }
            R.id.action_paste -> {
                pasteFiles(currentPath)
                true
            }
            else -> false
        }
    }

    private fun onBottomActionModeFinished() {
        val mode = bottomActionModeType
        bottomActionModeType = null
        if (mode == BottomActionModeType.SELECTION) {
            viewModel.clearSelectedFiles()
            return
        }
        val pickOptions = viewModel.pickOptions
        if (mode == BottomActionModeType.PASTE && pickOptions == null &&
            currentVaultRoot == null && !isShowingRecentFiles) {
            viewModel.clearPasteState()
        }
    }

    private fun pasteFiles(targetDirectory: Path) {
        if (!requireOrdinaryDirectory()) return
        if (!requireWritableSolidExplorerTarget(targetDirectory)) return
        val pasteState = viewModel.pasteState
        if (pasteState.copy && pasteState.files.isNotEmpty() &&
            pasteState.files.all { it.path.isSolidExplorerExportable }
        ) {
            val sources = makePathListForJob(pasteState.files)
            if (targetDirectory.isCryptomatorPath) {
                FileJobService.copy(sources, targetDirectory, requireContext())
                viewModel.clearPasteState()
            } else if (!targetDirectory.isLinuxPath) {
                showToast(R.string.solid_explorer_export_location)
            } else {
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(R.string.solid_explorer_export_action)
                    .setMessage(R.string.solid_explorer_export_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.solid_explorer_export_action) { _, _ ->
                        if (sources.all { it.isSolidExplorerExportable }) {
                            FileJobService.exportSolidExplorer(sources, targetDirectory, requireContext())
                        } else showToast(R.string.solid_explorer_unlock_error)
                        viewModel.clearPasteState()
                    }
                    .show()
            }
            return
        }
        if (pasteState.files.any { it.path.isCryptomatorContentPath }) {
            showToast(R.string.cryptomator_operation_unsupported)
            viewModel.clearPasteState()
            return
        }
        if (viewModel.pasteState.copy) {
            FileJobService.copy(
                makePathListForJob(pasteState.files), targetDirectory, requireContext()
            )
        } else {
            FileJobService.move(
                makePathListForJob(pasteState.files), targetDirectory, requireContext()
            )
        }
        viewModel.clearPasteState()
    }

    private fun makePathListForJob(files: FileItemSet): List<Path> =
        files.map { it.path }.sortedBy { it.toUri() }

    private fun onFileNameEllipsizeChanged(fileNameEllipsize: TextUtils.TruncateAt) {
        adapter.nameEllipsize = fileNameEllipsize
    }

    override fun clearSelectedFiles() {
        viewModel.clearSelectedFiles()
    }

    override fun selectFile(file: FileItem, selected: Boolean) {
        viewModel.selectFile(file, selected)
    }

    override fun selectFiles(files: FileItemSet, selected: Boolean) {
        viewModel.selectFiles(files, selected)
    }

    override fun openFile(file: FileItem) {
        cancelPendingPartialMp4Open()
        if (file.isCryptomatorVault) {
            if (viewModel.pickOptions == null) {
                if (Build.VERSION.SDK_INT < 26) showToast(R.string.cryptomator_requires_android_8)
                else showVaultUnlock(file.path)
            } else {
                showToast(R.string.cryptomator_vault_not_pickable)
            }
            return
        }
        val pickOptions = viewModel.pickOptions
        if (pickOptions != null) {
            if (file.attributes.isDirectory) {
                if (file.isVaultLauncher && file.path.isSolidExplorerFolderLocation) {
                    val state = layoutManager.onSaveInstanceState() ?: return
                    viewModel.navigateIntoRawVault(state, file.path)
                } else navigateTo(file.path)
            } else {
                when (pickOptions.mode) {
                    PickOptions.Mode.OPEN_FILE -> pickFiles(fileItemSetOf(file))
                    PickOptions.Mode.CREATE_FILE -> confirmReplaceFile(file)
                    PickOptions.Mode.OPEN_DIRECTORY -> {}
                }
            }
            return
        }
        if (file.isSolidExplorerFolder) {
            showVaultUnlock(file.path, solid = true)
            return
        }
        if (file.path.isCryptomatorPath && !file.attributes.isDirectory) {
            openFileWithIntent(file, false)
            return
        }
        if (file.mimeType.isApk) {
            openApk(file)
            return
        }
        if (file.isListable) {
            navigateTo(file.listablePath)
            return
        }
        openFileWithIntent(file, false)
    }

    override fun openAsOrdinaryFolder(file: FileItem) {
        if (!file.isCryptomatorVault || !CryptomatorVault.isVaultRoot(file.path)) return
        val lastState = layoutManager.onSaveInstanceState() ?: return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(R.string.raw_vault_warning_title)
            .setMessage(R.string.raw_vault_warning_message)
            .setPositiveButton(R.string.raw_vault_open_action) { _, _ ->
                viewModel.navigateIntoRawVault(lastState, file.path)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun backUpEncryptedFolder(file: FileItem) {
        val path = file.path
        if (!canUseVaultActions() || !path.isSharedVaultStorageDirectory() ||
            !file.attributesNoFollowLinks.isDirectory) return
        val solid = !file.isCryptomatorVault && path.isSolidExplorerFolderLocation
        if (solid || file.isCryptomatorVault) VaultBackupDialogFragment.show(this, path, solid)
    }

    private fun openApk(file: FileItem) {
        if (!file.isListable) {
            installApk(file)
            return
        }
        when (Settings.OPEN_APK_DEFAULT_ACTION.valueCompat) {
            OpenApkDefaultAction.INSTALL -> installApk(file)
            OpenApkDefaultAction.VIEW -> viewApk(file)
            OpenApkDefaultAction.ASK -> OpenApkDialogFragment.show(file, this)
        }
    }

    override fun installApk(file: FileItem) {
        val path = file.path
        val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (!path.isArchivePath) path.fileProviderUri else null
        } else {
            // PackageInstaller only supports file URI before N.
            if (path.isLinuxPath) Uri.fromFile(path.toFile()) else null
        }
        if (uri != null) {
            startActivitySafe(uri.createInstallPackageIntent())
        } else {
            FileJobService.installApk(path, requireContext())
        }
    }

    override fun viewApk(file: FileItem) {
        navigateTo(file.listablePath)
    }

    override fun openFileWith(file: FileItem) {
        cancelPendingPartialMp4Open()
        if (file.isCryptomatorVault) {
            openFile(file)
            return
        }
        openFileWithIntent(file, true)
    }

    private fun openFileWithIntent(file: FileItem, withChooser: Boolean) {
        if (withChooser || !file.attributes.isRegularFile ||
            !PartialMp4Probe.isDownloadName(file.name)) {
            launchFileIntent(file, withChooser)
            return
        }

        val path = file.path
        val origin = currentPath
        pendingPartialMp4Open = viewLifecycleOwner.lifecycleScope.launch {
            val isMp4 = runInterruptible(Dispatchers.IO) {
                try {
                    if (path.isCryptomatorContentPath && !path.isCryptomatorPath) {
                        return@runInterruptible false
                    }
                    !path.isRawVaultCiphertextPath && Files.isRegularFile(path) &&
                        PartialMp4Probe.inspect(path) != null
                } catch (_: IOException) {
                    false
                } catch (_: SecurityException) {
                    false
                } catch (_: UnsupportedOperationException) {
                    false
                }
            }
            if (!isResumed || !isFileListInitialized || currentPath != origin ||
                viewModel.pickOptions != null || parentFragmentManager.isStateSaved) {
                return@launch
            }
            if (isMp4) {
                val video = "video/mp4".asMimeType()
                startActivitySafe(VideoPreviewActivity.createIntent(requireContext(), path, video))
            } else {
                launchFileIntent(file, withChooser = false)
            }
        }
    }

    private fun cancelPendingPartialMp4Open() {
        pendingPartialMp4Open?.cancel()
        pendingPartialMp4Open = null
    }

    private fun launchFileIntent(file: FileItem, withChooser: Boolean) {
        val path = file.path
        val mimeType = file.mimeType
        if (path.isCryptomatorContentPath && !path.isCryptomatorPath) {
            showToast(R.string.cryptomator_operation_unsupported)
            return
        }
        if ((!withChooser || path.isCryptomatorPath) && file.attributes.isRegularFile &&
            PdfViewerActivity.canPreview(path, mimeType)) {
            startActivitySafe(PdfViewerActivity.createIntent(requireContext(), path))
            return
        }
        if (shouldOpenAudioPreview(mimeType, withChooser, path.isCryptomatorPath)) {
            startActivitySafe(VideoPreviewActivity.createIntent(requireContext(), path, mimeType))
            return
        }
        if ((mimeType.isImage || mimeType.isVideo) && (!withChooser || path.isCryptomatorPath)) {
            val intent = Intent(requireContext(), ImageViewerActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setType(mimeType.value)
                .apply {
                    extraPath = path
                    maybeAddImageViewerActivityExtras(this, path, mimeType)
                }
            startActivitySafe(intent)
            return
        }
        if (path.isCryptomatorPath) {
            if (file.attributes.isRegularFile && mimeType.isEditableTextFileName(file.name)) {
                startActivitySafe(VaultTextEditorActivity.createIntent(requireContext(), path))
            } else {
                me.zhanghai.android.files.cryptomator.CryptomatorFileDialogFragment.show(this, path)
            }
            return
        }
        if (!withChooser && !path.isArchivePath && file.attributes.isRegularFile &&
            mimeType.isEditableTextFileName(file.name) &&
            !path.isRawVaultCiphertextPath) {
            startActivitySafe(TextEditorActivity.createIntent(requireContext(), path, mimeType))
            return
        }
        if (path.isArchivePath) {
            val imageViewerExtras = if (mimeType.isImage) {
                Intent().apply { maybeAddImageViewerActivityExtras(this, path, mimeType) }.extras
            } else {
                null
            }
            FileJobService.open(
                path, mimeType, withChooser, requireContext(), imageViewerExtras
            )
        } else {
            val intent = path.fileProviderUri.createViewIntent(mimeType)
                .apply {
                    if (!path.isRawVaultCiphertextPath) {
                        addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                    }
                }
                .apply {
                    extraPath = path
                    maybeAddImageViewerActivityExtras(this, path, mimeType)
                }
                .let {
                    if (withChooser) {
                        it.withChooser(
                            EditFileActivity::class.createIntent()
                                .putArgs(EditFileActivity.Args(path, mimeType)),
                            OpenFileAsDialogActivity::class.createIntent()
                                .putArgs(OpenFileAsDialogFragment.Args(path))
                        )
                    } else {
                        it
                    }
                }
            startActivitySafe(intent)
        }
    }

    private fun maybeAddImageViewerActivityExtras(intent: Intent, path: Path, mimeType: MimeType) {
        if (!mimeType.isImage && !mimeType.isVideo) {
            return
        }
        val combineImagesAndVideos = Settings.MEDIA_VIEWER_INCLUDE_VIDEOS.valueCompat
        var paths = mutableListOf<Path>()
        var mimeTypes = mutableListOf<String>()
        // We need the ordered list from our adapter instead of the list from FileListLiveData.
        for (index in 0..<adapter.itemCount) {
            val file = adapter.getItem(index)
            val filePath = file.path
            if (path.isSolidExplorerPath && filePath.parent != path.parent) continue
            if (filePath == path || MediaViewerPolicy.includes(
                    file.mimeType, mimeType, combineImagesAndVideos
                )) {
                paths.add(filePath)
                mimeTypes.add(if (filePath == path) mimeType.value else file.mimeType.value)
            }
        }
        var position = paths.indexOf(path)
        if (position == -1) {
            return
        }
        // HACK: Don't send too many paths to avoid TransactionTooLargeException.
        if (paths.size > IMAGE_VIEWER_ACTIVITY_PATH_LIST_SIZE_MAX) {
            val start = (position - IMAGE_VIEWER_ACTIVITY_PATH_LIST_SIZE_MAX / 2)
                .coerceIn(0, paths.size - IMAGE_VIEWER_ACTIVITY_PATH_LIST_SIZE_MAX)
            paths = paths.subList(start, start + IMAGE_VIEWER_ACTIVITY_PATH_LIST_SIZE_MAX)
            mimeTypes = mimeTypes.subList(start, start + IMAGE_VIEWER_ACTIVITY_PATH_LIST_SIZE_MAX)
            position -= start
        }
        ImageViewerActivity.putExtras(intent, paths, position, mimeTypes)
    }

    override fun cutFile(file: FileItem) {
        cutFiles(fileItemSetOf(file))
    }

    override fun copyFile(file: FileItem) {
        copyFiles(fileItemSetOf(file))
    }

    override fun confirmDeleteFile(file: FileItem) {
        confirmDeleteFiles(fileItemSetOf(file))
    }

    override fun showRenameFileDialog(file: FileItem) {
        if (isShowingRecentFiles) {
            showToast(R.string.recent_files_choose_directory)
            return
        }
        if (!file.path.canRenameVaultEntry && !allowVaultOperation(listOf(file.path))) return
        RenameFileDialogFragment.show(file, this)
    }

    private fun showBatchRenameDialog(files: FileItemSet) {
        if (isShowingRecentFiles) {
            showToast(R.string.recent_files_choose_directory)
            return
        }
        if (viewModel.searchState.isSearching || files.map { it.path.parent }.distinct().size != 1) {
            showToast(R.string.batch_rename_choose_directory)
            return
        }
        if (files.any { it.path.fileSystem.isReadOnly || it.path.isCryptomatorPath }) return
        if (!allowVaultOperation(files.map { it.path })) return
        BatchRenameDialogFragment.show(files, this)
    }

    override fun getBatchRenameExistingNames(): Set<String> =
        (viewModel.fileListStateful as? Success)?.value?.mapTo(mutableSetOf()) { it.name }
            ?: emptySet()

    override fun renameFiles(files: FileItemSet, newNames: List<String>) {
        if (files.size != newNames.size) return
        if (!allowVaultOperation(files.map { it.path })) return
        FileJobService.renameBatch(files.map { it.path }, newNames, requireContext())
        viewModel.selectFiles(files, false)
    }

    override fun hasFileWithName(name: String): Boolean = getFileWithName(name) != null

    internal fun hasSiblingNamed(path: Path, name: String): Boolean {
        val parent = path.parent
        return (viewModel.fileListStateful as? Success)?.value?.any {
            it.name == name && it.path.parent == parent
        } == true
    }

    private fun getFileWithName(name: String): FileItem? {
        val fileListData = viewModel.fileListStateful
        if (fileListData !is Success) {
            return null
        }
        return fileListData.value.find { it.name == name }
    }

    override fun renameFile(file: FileItem, newName: String) {
        val path = file.path
        if (path.canRenameVaultEntry) {
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    runInterruptible(Dispatchers.IO) {
                        CryptomatorFileSystemProvider.renameVaultEntry(path, newName)
                    }
                    viewModel.selectFile(file, false)
                } catch (_: FileAlreadyExistsException) {
                    if (!path.isLockedCryptomatorPath) {
                        showToast(R.string.file_name_error_already_exists)
                    }
                } catch (_: IOException) {
                    if (!path.isLockedCryptomatorPath) {
                        showToast(R.string.cryptomator_operation_failed)
                    }
                }
            }
        } else if (allowVaultOperation(listOf(path))) {
            FileJobService.rename(path, newName, requireContext())
            viewModel.selectFile(file, false)
        }
    }

    override fun extractFile(file: FileItem) {
        copyFile(file.createDummyArchiveRoot())
    }

    override fun showCreateArchiveDialog(file: FileItem) {
        showCreateArchiveDialog(fileItemSetOf(file))
    }

    override fun shareFile(file: FileItem) {
        shareFile(file.path, file.mimeType)
    }

    private fun shareFile(path: Path, mimeType: MimeType) {
        shareFiles(listOf(path), listOf(mimeType))
    }

    private fun shareFiles(paths: List<Path>, mimeTypes: List<MimeType>) {
        if (!allowVaultOperation(paths)) return
        val uris = paths.map { it.fileProviderUri }
        val intent = uris.createSendStreamIntent(mimeTypes)
            .withChooser()
        startActivitySafe(intent)
    }

    override fun copyPath(file: FileItem) {
        copyPath(file.path)
    }

    override fun addBookmark(file: FileItem) {
        addBookmark(file.path)
    }

    private fun addBookmark() {
        addBookmark(currentPath)
    }

    private fun addBookmark(path: Path) {
        if (!allowVaultOperation(listOf(path))) return
        BookmarkDirectories.add(BookmarkDirectory(null, path))
        showToast(R.string.file_add_bookmark_success)
    }

    override fun createShortcut(file: FileItem) {
        createShortcut(file.path, file.mimeType)
    }

    private fun createShortcut() {
        createShortcut(currentPath, MimeType.DIRECTORY)
    }

    private fun createShortcut(path: Path, mimeType: MimeType) {
        if (!allowVaultOperation(listOf(path))) return
        val context = requireContext()
        val isDirectory = mimeType == MimeType.DIRECTORY
        val shortcutInfo = ShortcutInfoCompat.Builder(context, path.toString())
            .setShortLabel(path.name)
            .setIntent(
                if (isDirectory) {
                    FileListActivity.createViewIntent(path)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                } else {
                    OpenFileActivity.createIntent(path, mimeType)
                }
            )
            .setIcon(
                IconCompat.createWithResource(
                    context, if (isDirectory) {
                        R.mipmap.directory_shortcut_icon
                    } else {
                        R.mipmap.file_shortcut_icon
                    }
                )
            )
            .build()
        ShortcutManagerCompat.requestPinShortcut(context, shortcutInfo, null)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            showToast(R.string.shortcut_created)
        }
    }

    override fun showPropertiesDialog(file: FileItem) {
        if (!allowVaultOperation(listOf(file.path))) return
        FilePropertiesDialogFragment.show(file, this)
    }

    private fun showCreateFileDialog() {
        if (!requireOrdinaryDirectory()) return
        if (!requireWritableSolidExplorerTarget(currentPath)) return
        CreateFileDialogFragment.show(this)
    }

    override fun createFile(name: String) {
        if (!requireOrdinaryDirectory()) return
        if (!requireWritableSolidExplorerTarget(currentPath)) return
        val path = currentPath.resolve(name)
        FileJobService.create(path, false, requireContext())
    }

    private fun createVault() {
        if (!requireOrdinaryDirectory()) return
        if (!CryptomatorCreateActivity.isSupported(currentPath)) {
            showToast(R.string.cryptomator_create_unsupported)
            return
        }
        createVaultLauncher.launch(CryptomatorCreateActivity.createIntent(requireContext(), currentPath))
    }

    private fun createSolidExplorerFolder() {
        if (!requireOrdinaryDirectory()) return
        if (Build.VERSION.SDK_INT < 26 || !currentPath.isLinuxPath) {
            showToast(R.string.cryptomator_create_unsupported)
            return
        }
        if (!SolidExplorerWriteSettings.get(requireContext()).isAllowed) {
            showToast(R.string.solid_explorer_write_required)
            return
        }
        SolidExplorerCreateDialogFragment.show(this, currentPath)
    }

    override fun encryptFolder(file: FileItem) {
        if (!requireOrdinaryDirectory()) return
        if (!CryptomatorCreateActivity.isSupported(file.path) ||
            file.path.parent?.let { CryptomatorCreateActivity.isSupported(it) } != true) {
            showToast(R.string.cryptomator_create_unsupported)
            return
        }
        createVaultLauncher.launch(CryptomatorCreateActivity.encryptIntent(requireContext(), file.path))
    }

    internal fun onVaultCreated(path: Path?) {
        if (path == null) return
        viewModel.pendingCreatedVault = path
        showPendingCreatedVault()
    }

    private fun showPendingCreatedVault() {
        if (!isAdded || !isResumed || !isFileListInitialized || parentFragmentManager.isStateSaved) return
        val path = viewModel.pendingCreatedVault ?: return
        viewModel.pendingCreatedVault = null
        showVaultUnlock(path)
    }

    private fun showCreateDirectoryDialog() {
        if (!requireOrdinaryDirectory()) return
        if (!requireWritableSolidExplorerTarget(currentPath)) return
        CreateDirectoryDialogFragment.show(this)
    }

    override fun createDirectory(name: String) {
        if (!requireOrdinaryDirectory()) return
        if (!requireWritableSolidExplorerTarget(currentPath)) return
        val path = currentPath.resolve(name)
        FileJobService.create(path, true, requireContext())
    }

    override val currentPath: Path
        get() = viewModel.currentPathLiveData.value ?: fallbackCurrentPath

    val supportsPanes: Boolean
        get() = viewModel.pickOptions == null

    fun setPaneTitle(title: String, path: String) {
        binding.paneTitleText.text = title
        binding.paneSelector.contentDescription =
            "${getString(R.string.file_pane_switch)}, $title, $path"
    }

    private fun canUseVaultActions(): Boolean = Build.VERSION.SDK_INT >= 26 &&
        !isShowingRecentFiles && viewModel.pickOptions == null && viewModel.rawVaultScope == null &&
        viewModel.fileListStateful is Success

    private fun localVaultBackupRoot(): Path? {
        val path = currentPath
        val root = if (path.isCryptomatorPath && path == path.root) path.cryptomatorVaultRoot
        else currentVaultRoot ?: return null
        return root.takeIf { it.isSharedVaultStorageDirectory() }
    }

    private fun canRestoreVaultHere(): Boolean =
        currentVaultRoot == null && currentPath.isSharedVaultStorageDirectory()

    private fun Path.isSharedVaultStorageDirectory(): Boolean = isLinuxPath && runCatching {
        LocalVaultAccess.documentIdForPath(toAbsolutePath().normalize().toString())
    }.isSuccess

    private fun updateVaultStatus(path: Path) {
        val reason = viewModel.vaultLockNotice?.takeIf { it.first == path }?.second
        val message = when {
            isShowingRecentFiles || viewModel.pickOptions != null || viewModel.rawVaultScope != null -> null
            reason == CryptomatorSessions.LockReason.BACKGROUND_TIMEOUT ->
                R.string.vault_status_auto_locked
            reason == CryptomatorSessions.LockReason.SCREEN_OFF ->
                R.string.vault_status_screen_off_locked
            reason == CryptomatorSessions.LockReason.STORAGE_CHANGED ->
                R.string.vault_status_storage_changed
            reason == CryptomatorSessions.LockReason.MANUAL -> R.string.vault_status_reopen_locked
            currentVaultRoot != null || path.isLockedCryptomatorPath -> R.string.vault_status_locked
            !path.isCryptomatorPath -> null
            !path.fileSystem.isReadOnly -> R.string.vault_status_writable
            path.cryptomatorVaultRoot.isCryptomatorPath -> R.string.vault_status_nested
            path.isSolidExplorerPath && !path.cryptomatorVaultRoot.isLinuxPath ->
                R.string.vault_status_provider
            path.supportsSolidExplorerWrites -> R.string.solid_explorer_write_status
            path.isSolidExplorerPath -> R.string.vault_status_legacy
            else -> R.string.vault_status_read_only
        }
        binding.vaultStatus.isVisible = message != null
        if (message != null) binding.vaultStatus.setText(message)
    }

    private fun setListSubtitle(subtitle: CharSequence) {
        if (supportsPanes) {
            binding.paneSubtitleText.text = subtitle
        } else {
            binding.toolbar.subtitle = subtitle
        }
    }

    private fun openNavigationDrawer() {
        binding.drawerLayout?.openDrawer(GravityCompat.START)
        if (binding.persistentDrawerLayout != null) {
            Settings.FILE_LIST_PERSISTENT_DRAWER_OPEN.putValue(true)
        }
    }

    private fun setUpPaneGestures() {
        val root = binding.root as FilePaneGestureLayout
        root.gestureRegion = { x, y ->
            if (binding.drawerLayout?.isDrawerVisible(GravityCompat.START) == true
                || binding.speedDialView.isOpen) {
                null
            } else {
                val toolbar = if (binding.overlayToolbar.isVisible) {
                    binding.overlayToolbar
                } else {
                    binding.toolbar
                }
                val excludedViews = mutableListOf(
                    binding.breadcrumbLayout,
                    binding.archiveStatus,
                    binding.vaultUnlockPanel,
                    binding.archiveEncodingRecovery,
                    binding.root.findViewById<View>(R.id.navigationFragment),
                    binding.bottomToolbar
                )
                if (this::menuBinding.isInitialized) {
                    menuBinding.searchItem.actionView?.let { excludedViews.add(it) }
                }
                classifyFilePaneGesture(
                    root, x, y, toolbar, binding.speedDialView.mainFab, binding.contentLayout,
                    excludedViews, (16 * resources.displayMetrics.density).toInt()
                )
            }
        }
        root.onSwipe = null
        root.onSwipeProgress = { distanceX, startTranslationX ->
            (requireActivity() as FileListActivity).previewPaneSwipe(distanceX, startTranslationX)
        }
        root.onSwipeEnd = { direction, openDrawer, distanceX, startTranslationX ->
            when {
                openDrawer -> {
                    openNavigationDrawer()
                    true
                }
                supportsPanes -> {
                    val activity = requireActivity() as FileListActivity
                    if (direction == FilePaneGestureLayout.DIRECTION_PREVIOUS &&
                        !activity.hasAdjacentPane(direction)) {
                        root.setPaneContentTranslation(0f)
                        openNavigationDrawer()
                        true
                    } else activity.finishPaneSwipe(direction, distanceX, startTranslationX)
                }
                else -> false
            }
        }
        root.onSwipeCancelled = { root.settlePaneContent() }
    }

    override val isShowingRecentFiles: Boolean get() = viewModel.isShowingRecentFiles

    val paneDisplayTitle: String get() = if (isShowingRecentFiles)
        getString(R.string.navigation_recent_files) else currentPath.getStorageDisplayName(requireContext())

    val paneDisplayPath: String get() = if (isShowingRecentFiles) "" else currentPath.toUserFriendlyString()

    override fun showRecentFiles() {
        if (!isFileListInitialized) {
            showToast(R.string.loading)
            return
        }
        navigateAfterVaultExit(null) {
            collapseSearchView()
            viewModel.showRecentFiles(layoutManager.onSaveInstanceState())
        }
    }

    override fun navigateToRoot(path: Path) {
        if (!isFileListInitialized) {
            showToast(R.string.loading)
            return
        }
        navigateAfterVaultExit(path) {
            collapseSearchView()
            viewModel.resetTo(path.lockedVaultLocation)
        }
    }

    override fun navigateToDefaultRoot() {
        navigateToRoot(Settings.FILE_LIST_DEFAULT_DIRECTORY.valueCompat)
    }

    override fun observeCurrentPath(owner: LifecycleOwner, observer: (Path) -> Unit) {
        viewModel.currentPathLiveData.observe(owner, observer)
        viewModel.recentFilesLiveData.observe(owner) { observer(currentPath) }
    }

    override fun closeNavigationDrawer() {
        binding.drawerLayout?.closeDrawer(GravityCompat.START)
    }

    private fun ensureStorageAccess() {
        if (viewModel.isStorageAccessRequested) {
            return
        }
        if (Environment::class.supportsExternalStorageManager()) {
            if (!Environment.isExternalStorageManager()) {
                ShowRequestAllFilesAccessRationaleDialogFragment.show(this)
                viewModel.isStorageAccessRequested = true
            }
        } else if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (shouldShowRequestPermissionRationale(
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                )) {
                ShowRequestStoragePermissionRationaleDialogFragment.show(this)
            } else {
                requestStoragePermission()
            }
            viewModel.isStorageAccessRequested = true
        }
    }

    override fun onShowRequestAllFilesAccessRationaleResult(shouldRequest: Boolean) {
        if (shouldRequest) {
            requestAllFilesAccess()
        } else {
            viewModel.isStorageAccessRequested = false
            // This isn't an onActivityResult() callback so it's not delivered before calling
            // onResume(), and we need to do this manually.
            ensureNotificationPermission()
        }
    }

    private fun requestAllFilesAccess() {
        requestAllFilesAccessLauncher.launch(Unit)
    }

    private fun onRequestAllFilesAccessResult(isGranted: Boolean) {
        viewModel.isStorageAccessRequested = false
        if (isGranted) {
            refresh()
        }
    }

    override fun onShowRequestStoragePermissionRationaleResult(shouldRequest: Boolean) {
        if (shouldRequest) {
            requestStoragePermission()
        } else {
            viewModel.isStorageAccessRequested = false
        }
    }

    private fun requestStoragePermission() {
        requestStoragePermissionLauncher.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
    }

    private fun onRequestStoragePermissionResult(isGranted: Boolean) {
        if (isGranted) {
            viewModel.isStorageAccessRequested = false
            refresh()
        } else if (shouldShowRequestPermissionRationale(
            android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        )) {
            ShowRequestStoragePermissionRationaleDialogFragment.show(this)
        } else {
            ShowRequestStoragePermissionInSettingsRationaleDialogFragment.show(this)
        }
    }

    override fun onShowRequestStoragePermissionInSettingsRationaleResult(shouldRequest: Boolean) {
        if (shouldRequest) {
            requestStoragePermissionInSettings()
        } else {
            viewModel.isStorageAccessRequested = false
        }
    }

    private fun requestStoragePermissionInSettings() {
        requestStoragePermissionInSettingsLauncher.launch(Unit)
    }

    private fun onRequestStoragePermissionInSettingsResult(isGranted: Boolean) {
        viewModel.isStorageAccessRequested = false
        if (isGranted) {
            refresh()
        }
    }

    private fun ensureNotificationPermission() {
        if (viewModel.isNotificationPermissionRequested) {
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED) {
                if (shouldShowRequestPermissionRationale(
                        android.Manifest.permission.POST_NOTIFICATIONS
                    )) {
                    ShowRequestNotificationPermissionRationaleDialogFragment.show(this)
                } else {
                    requestNotificationPermission()
                }
                viewModel.isNotificationPermissionRequested = true
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onShowRequestNotificationPermissionRationaleResult(shouldRequest: Boolean) {
        if (shouldRequest) {
            requestNotificationPermission()
        } else {
            viewModel.isNotificationPermissionRequested = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun requestNotificationPermission() {
        requestNotificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun onRequestNotificationPermissionResult(isGranted: Boolean) {
        if (isGranted) {
            viewModel.isNotificationPermissionRequested = false
        } else if (shouldShowRequestPermissionRationale(
            android.Manifest.permission.POST_NOTIFICATIONS
        )) {
            ShowRequestNotificationPermissionRationaleDialogFragment.show(this)
        } else {
            ShowRequestNotificationPermissionInSettingsRationaleDialogFragment.show(this)
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onShowRequestNotificationPermissionInSettingsRationaleResult(
        shouldRequest: Boolean
    ) {
        if (shouldRequest) {
            requestNotificationPermissionInSettings()
        } else {
            viewModel.isNotificationPermissionRequested = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun requestNotificationPermissionInSettings() {
        requestNotificationPermissionInSettingsLauncher.launch(Unit)
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun onRequestNotificationPermissionInSettingsResult(isGranted: Boolean) {
        if (isGranted) {
            viewModel.isNotificationPermissionRequested = false
        }
    }

    companion object {
        private const val ACTION_VIEW_DOWNLOADS =
            "me.zhanghai.android.files.intent.action.VIEW_DOWNLOADS"

        private const val IMAGE_VIEWER_ACTIVITY_PATH_LIST_SIZE_MAX = 1000
    }

    private data class PendingPickRequest(
        val generation: Long,
        val paths: LinkedHashSet<Path>,
        val pickOptions: PickOptions,
        val currentPath: Path,
        val viewLifecycleOwner: LifecycleOwner
    )

    private class RequestAllFilesAccessContract : ActivityResultContract<Unit, Boolean>() {
        @RequiresApi(Build.VERSION_CODES.R)
        override fun createIntent(context: Context, input: Unit): Intent =
            Environment::class.createManageAppAllFilesAccessPermissionIntent(context.packageName)

        @RequiresApi(Build.VERSION_CODES.R)
        override fun parseResult(resultCode: Int, intent: Intent?): Boolean =
            Environment.isExternalStorageManager()
    }

    private class RequestPermissionInSettingsContract(private val permissionName: String)
        : ActivityResultContract<Unit, Boolean>() {
        override fun createIntent(context: Context, input: Unit): Intent =
            Intent(
                android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", context.packageName, null)
            )

        override fun parseResult(resultCode: Int, intent: Intent?): Boolean =
            application.checkSelfPermissionCompat(permissionName) ==
                PackageManager.PERMISSION_GRANTED
    }

    @Parcelize
    class Args(val intent: Intent) : ParcelableArgs

    private class Binding private constructor(
        val root: View,
        val drawerLayout: DrawerLayout? = null,
        val persistentDrawerLayout: PersistentDrawerLayout? = null,
        val persistentBarLayout: PersistentBarLayout,
        val appBarLayout: CoordinatorAppBarLayout,
        val toolbar: Toolbar,
        val paneSelector: View,
        val paneTitleText: TextView,
        val paneSubtitleText: TextView,
        val overlayToolbar: Toolbar,
        val breadcrumbLayout: BreadcrumbLayout,
        val archiveStatus: ArchiveStatusView,
        val vaultStatus: TextView,
        val vaultUnlockPanel: View,
        val contentLayout: ViewGroup,
        val progress: ProgressBar,
        val errorText: ErrorView,
        val emptyView: View,
        val archiveEncodingRecovery: ArchiveNameEncodingRecoveryView,
        val swipeRefreshLayout: SwipeRefreshLayout,
        val recyclerView: RecyclerView,
        val fileMoveProgress: FileMoveProgressView,
        val bottomBarLayout: ViewGroup,
        val bottomToolbar: Toolbar,
        val bottomCreateFileNameEdit: EditText,
        val speedDialView: SpeedDialView
    ) {
        companion object {
            fun inflate(
                inflater: LayoutInflater,
                root: ViewGroup?,
                attachToRoot: Boolean
            ): Binding {
                val binding = FileListFragmentBinding.inflate(inflater, root, attachToRoot)
                val bindingRoot = binding.root
                val includeBinding = FileListFragmentIncludeBinding.bind(bindingRoot)
                val appBarBinding = FileListFragmentAppBarIncludeBinding.bind(bindingRoot)
                val contentBinding = FileListFragmentContentIncludeBinding.bind(bindingRoot)
                val bottomBarBinding = FileListFragmentBottomBarIncludeBinding.bind(bindingRoot)
                val speedDialBinding = FileListFragmentSpeedDialIncludeBinding.bind(bindingRoot)
                // Retained panes share view IDs, so resolve the overlay within this pane.
                speedDialBinding.speedDialView.overlayLayout = speedDialBinding.speedDialOverlayLayout
                return Binding(
                    bindingRoot, includeBinding.drawerLayout, includeBinding.persistentDrawerLayout,
                    includeBinding.persistentBarLayout, appBarBinding.appBarLayout,
                    appBarBinding.toolbar, appBarBinding.paneSelector,
                    appBarBinding.paneTitleText, appBarBinding.paneSubtitleText,
                    appBarBinding.overlayToolbar,
                    appBarBinding.breadcrumbLayout, appBarBinding.archiveStatus, appBarBinding.vaultStatus,
                    appBarBinding.vaultUnlockPanel,
                    contentBinding.contentLayout,
                    contentBinding.progress, contentBinding.errorText, contentBinding.emptyView,
                    contentBinding.archiveEncodingRecovery,
                    contentBinding.swipeRefreshLayout, contentBinding.recyclerView,
                    contentBinding.fileMoveProgress,
                    bottomBarBinding.bottomBarLayout, bottomBarBinding.bottomToolbar,
                    bottomBarBinding.bottomCreateFileNameEdit, speedDialBinding.speedDialView
                )
            }
        }
    }

    private class MenuBinding private constructor(
        val menu: Menu,
        val searchItem: MenuItem,
        val viewSortItem: MenuItem,
        val viewSortMenu: MenuBuilder,
        val viewListItem: MenuItem,
        val viewGridItem: MenuItem,
        val sortByNameItem: MenuItem,
        val sortByTypeItem: MenuItem,
        val sortBySizeItem: MenuItem,
        val sortByLastModifiedItem: MenuItem,
        val sortOrderAscendingItem: MenuItem,
        val sortDirectoriesFirstItem: MenuItem,
        val viewSortPathSpecificItem: MenuItem,
        val selectAllItem: MenuItem,
        val showHiddenFilesItem: MenuItem
    ) {
        companion object {
            fun inflate(menu: Menu, inflater: MenuInflater, popupContext: Context): MenuBinding {
                inflater.inflate(R.menu.file_list, menu)
                val viewSortMenu = MenuBuilder(popupContext)
                inflater.inflate(R.menu.file_list_view_sort, viewSortMenu)
                return MenuBinding(
                    menu, menu.findItem(R.id.action_search), menu.findItem(R.id.action_view_sort),
                    viewSortMenu,
                    viewSortMenu.findItem(R.id.action_view_list), viewSortMenu.findItem(R.id.action_view_grid),
                    viewSortMenu.findItem(R.id.action_sort_by_name),
                    viewSortMenu.findItem(R.id.action_sort_by_type),
                    viewSortMenu.findItem(R.id.action_sort_by_size),
                    viewSortMenu.findItem(R.id.action_sort_by_last_modified),
                    viewSortMenu.findItem(R.id.action_sort_order_ascending),
                    viewSortMenu.findItem(R.id.action_sort_directories_first),
                    viewSortMenu.findItem(R.id.action_view_sort_path_specific),
                    menu.findItem(R.id.action_select_all),
                    menu.findItem(R.id.action_show_hidden_files)
                )
            }
        }
    }
}
