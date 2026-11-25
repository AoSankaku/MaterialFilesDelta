/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.Parcel
import android.os.Parcelable
import androidx.lifecycle.LiveData
import androidx.lifecycle.MediatorLiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.map
import java8.nio.file.Path
import java8.nio.file.ClosedFileSystemException
import java.io.IOException
import java.io.InterruptedIOException
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScopeStack
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isSolidExplorerFolderLocation
import me.zhanghai.android.files.cryptomator.lockedVaultLocation
import me.zhanghai.android.files.cryptomator.physicalVaultLocation
import me.zhanghai.android.files.cryptomator.vaultLockNotice
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.filelist.FileSortOptions.By
import me.zhanghai.android.files.filelist.FileSortOptions.Order
import me.zhanghai.android.files.provider.archive.archiveRefresh
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.archive.DownloadedZipHandoff
import me.zhanghai.android.files.provider.archive.DownloadZipNames
import me.zhanghai.android.files.provider.archive.replaceArchiveSource
import me.zhanghai.android.files.provider.archive.ArchiveSourceReplacement
import me.zhanghai.android.files.provider.archive.prepareArchiveSourceReplacement
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingNotifications
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingState
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiveNameEncodingState
import me.zhanghai.android.files.provider.archive.belongsToArchive
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.use
import me.zhanghai.android.files.util.valueCompat
import java.io.Closeable

// TODO: Use SavedStateHandle to save state.
class FileListViewModel internal constructor(
    private val createListSource: ((Path) -> CloseableLiveData<Stateful<List<FileItem>>>)? = null,
    private val captureDownloadedZip: (Path) -> DownloadedZipHandoff? = DownloadedZipHandoff::capture
) : ViewModel() {
    private val trailLiveData = TrailLiveData()
    private val downloadedZipHandoffs = mutableMapOf<Path, DownloadedZipHandoff>()
    internal var archiveDownloadScrollAnchor: ArchiveDownloadScrollAnchor? = null
    private var archiveDownloadNotice: Pair<TrailData, Path>? = null
    private var completedArchiveStatusRoot: Path? = null
    internal val isCompletedArchiveVisible: Boolean
        get() = hasTrail && !isShowingRecentFiles &&
            completedArchiveStatusRoot?.let { currentPath.belongsToArchive(it) } == true
    private val handledEncodingStates = java.util.WeakHashMap<Path, ArchiveNameEncodingState>()
    private var cancelledEncodingRequest: Pair<Path, Long>? = null
    // Physical encrypted root only; retain pending navigation through rotation, not on disk.
    internal var pendingCreatedVault: Path? = null
    internal var vaultLockNotice: Pair<Path, CryptomatorSessions.LockReason>? = null
    internal val archiveDownloadTrail: TrailData?
        get() = trailLiveData.value

    internal fun archiveDownloadPaths(): List<Path> =
        trailLiveData.value?.trail.orEmpty() + selectedFiles.map { it.path } +
            _fileListLiveData.value?.value.orEmpty().map { it.path }
    private val _recentFilesLiveData = MutableLiveData(false)
    val recentFilesLiveData: LiveData<Boolean> = _recentFilesLiveData
    val isShowingRecentFiles: Boolean get() = _recentFilesLiveData.valueCompat
    private var recentLayoutState: Parcelable? = null

    fun showRecentFiles(layoutState: Parcelable?) {
        if (isShowingRecentFiles) return
        clearArchiveNameEncodingCancellation()
        archiveDownloadNotice = null
        completedArchiveStatusRoot = null
        trailLiveData.saveScrollState(layoutState)
        clearRawVaultBrowseScope()
        var source = currentPath
        while (source.isArchivePath) source = source.archiveFile
        if (source.isCryptomatorPath) trailLiveData.resetTo(source.physicalVaultLocation)
        stopSearching()
        selectFiles(selectedFiles, false)
        _recentFilesLiveData.value = true
    }
    val hasTrail: Boolean
        get() = trailLiveData.value != null

    fun saveState(layoutState: Parcelable?): FileListSavedState {
        val scope = rawVaultScope
        val isRawBrowsing = scope != null
        val trailData = if (isRawBrowsing) {
            val root = checkNotNull(rawVaultScopeStack.outermost).root
            TrailData.of(root.parent ?: root)
        } else {
            checkNotNull(trailLiveData.saveState(if (isShowingRecentFiles) null else layoutState))
        }
        return FileListSavedState(
            trailData = trailData,
            isSearching = !isRawBrowsing && searchState.isSearching,
            searchQuery = if (isRawBrowsing) "" else searchState.query,
            isSearchViewExpanded = !isRawBrowsing && isSearchViewExpanded,
            searchViewQuery = if (isRawBrowsing) "" else searchViewQuery,
            selectedFiles = fileItemSetOf().apply {
                if (!isRawBrowsing) addAll(selectedFiles)
            },
            isStorageAccessRequested = isStorageAccessRequested,
            isNotificationPermissionRequested = isNotificationPermissionRequested,
            isShowingRecentFiles = !isRawBrowsing && isShowingRecentFiles,
            recentLayoutState = if (isShowingRecentFiles) layoutState ?: recentLayoutState else null,
            vaultLockReason = vaultLockNotice?.takeIf { it.first == trailData.currentPath }?.second
        )
    }

    suspend fun restoreState(state: FileListSavedState) {
        if (hasTrail) return
        require(state.isValid()) { "Invalid saved browsing state" }
        // Raw browsing is an explicit, transient grant and must never survive restoration.
        val restoredPath = state.trailData.currentPath
        // Restoration only copies state. Metadata and vault routing belong to the list worker,
        // so an offline remote folder cannot delay or prevent the UI from becoming usable.
        clearRawVaultScopes()
        val lockedPath = state.trailData.trail.firstOrNull { it.isLockedCryptomatorPath }
        val restoredState = if (lockedPath != null) {
            val notice = restoredPath.vaultLockNotice()
            val path = notice?.first ?: restoredPath.lockedVaultLocation
            FileListSavedState(
                TrailData.of(path), false, "", false, "", fileItemSetOf(),
                state.isStorageAccessRequested, state.isNotificationPermissionRequested,
                vaultLockReason = notice?.second
            )
        } else state
        vaultLockNotice = restoredState.vaultLockReason?.let { restoredState.trailData.currentPath to it }
        trailLiveData.restoreState(restoredState.trailData)
        _searchStateLiveData.value = SearchState(restoredState.isSearching, restoredState.searchQuery)
        recentLayoutState = restoredState.recentLayoutState
        _recentFilesLiveData.value = restoredState.isShowingRecentFiles
        isSearchViewExpanded = restoredState.isSearchViewExpanded
        searchViewQuery = restoredState.searchViewQuery
        _selectedFilesLiveData.value = fileItemSetOf().apply { addAll(restoredState.selectedFiles) }
        isStorageAccessRequested = restoredState.isStorageAccessRequested
        isNotificationPermissionRequested = restoredState.isNotificationPermissionRequested
    }

    fun saveScrollState(layoutState: Parcelable?) {
        if (isShowingRecentFiles) recentLayoutState = layoutState
        else trailLiveData.saveScrollState(layoutState)
    }

    val pendingState: Parcelable?
        get() {
            val state = if (isShowingRecentFiles) {
                recentLayoutState.also { recentLayoutState = null }
            } else trailLiveData.valueCompat.pendingState
            // LayoutManager mutates a restored SavedState. Keep its private copy separate from
            // the cached pane state and the snapshot being written on the background queue.
            return state?.copyForLayoutRestore()
        }

    fun navigateTo(lastState: Parcelable, path: Path) {
        clearEncodingCancellationOutside(path)
        if (isShowingRecentFiles) {
            recentLayoutState = lastState
            resetTo(path)
            return
        }
        trailLiveData.navigateTo(lastState, path)
        updateRawVaultScope(path)
    }

    fun resetTo(path: Path) {
        clearEncodingCancellationOutside(path)
        _recentFilesLiveData.value = false
        trailLiveData.resetTo(path)
        updateRawVaultScope(path)
    }

    internal val parentBreadcrumbPath: Path?
        get() = trailLiveData.value?.navigateUp()?.currentPath

    fun navigateUp(): Boolean {
        if (isShowingRecentFiles) {
            stopSearching()
            _recentFilesLiveData.value = false
            return true
        }
        val navigated = trailLiveData.navigateUp()
        if (navigated) {
            clearEncodingCancellationOutside(currentPath)
            updateRawVaultScope(currentPath)
        }
        return navigated
    }

    private val _rawVaultScopeLiveData = MutableLiveData<RawVaultBrowseScope?>(null)
    private val rawVaultScopeStack = RawVaultBrowseScopeStack()
    internal val rawVaultScope: RawVaultBrowseScope?
        get() = _rawVaultScopeLiveData.value

    fun navigateIntoRawVault(lastState: Parcelable, vaultRoot: Path) {
        if (!vaultRoot.isSolidExplorerFolderLocation && !CryptomatorVault.isVaultRoot(vaultRoot)) return
        val scope = RawVaultBrowseScope.create(vaultRoot) ?: return
        if (!rawVaultScopeStack.push(scope)) return
        _rawVaultScopeLiveData.value = rawVaultScopeStack.active
        trailLiveData.navigateTo(lastState, vaultRoot)
    }

    internal fun clearRawVaultBrowseScope() {
        val root = rawVaultScopeStack.outermost?.root ?: return
        trailLiveData.resetTo(root.parent ?: root)
        clearRawVaultScopes()
    }

    private fun clearRawVaultScopes() {
        rawVaultScopeStack.clear()
        _rawVaultScopeLiveData.value = null
    }

    private fun updateRawVaultScope(path: Path) {
        rawVaultScopeStack.retainScopesContaining(path)
        _rawVaultScopeLiveData.value = rawVaultScopeStack.active
    }

    val currentPathLiveData = trailLiveData.map { it.currentPath }
    val currentPath: Path
        get() = currentPathLiveData.valueCompat

    private val _searchStateLiveData = MutableLiveData(SearchState(false, ""))
    val searchStateLiveData: LiveData<SearchState> = _searchStateLiveData
    val searchState: SearchState
        get() = _searchStateLiveData.valueCompat

    fun search(query: String) {
        val searchState = _searchStateLiveData.valueCompat
        if (searchState.isSearching && searchState.query == query) {
            return
        }
        _searchStateLiveData.value = SearchState(true, query)
    }

    fun stopSearching() {
        val searchState = _searchStateLiveData.valueCompat
        if (!searchState.isSearching) {
            return
        }
        _searchStateLiveData.value = SearchState(false, "")
    }

    private val _fileListLiveData =
        FileListSwitchMapLiveData(currentPathLiveData, _searchStateLiveData, _rawVaultScopeLiveData,
            _recentFilesLiveData, createListSource)
    val fileListLiveData: LiveData<Stateful<List<FileItem>>>
        get() = _fileListLiveData
    val fileListStateful: Stateful<List<FileItem>>
        get() = _fileListLiveData.valueCompat

    fun reload() {
        if (_fileListLiveData.value is Loading) return
        val path = currentPath
        if (path.isArchivePath) {
            path.archiveRefresh()
        }
        _fileListLiveData.reload()
    }

    /** Filename changes invalidate virtual paths, including names inside nested archives. */
    internal fun onArchiveNameEncodingChanged(root: Path): Boolean {
        if (!root.fileSystem.isOpen) return false
        val state = try {
            root.archiveNameEncodingState
        } catch (_: ClosedFileSystemException) {
            return false
        }
        val previous = handledEncodingStates[root]
        if (previous?.revision == state.revision) return false
        handledEncodingStates[root] = state
        if (cancelledEncodingRequest?.first?.belongsToArchive(root) == true) {
            clearArchiveNameEncodingCancellation()
        }
        FileListCache.refresh(root)
        val namesChanged = state.nameMappingRevision != (previous?.nameMappingRevision ?: 0L)
        if (namesChanged) {
            replaceSelectedFiles(FileItemSet().apply {
                addAll(selectedFiles.filterNot { it.path.belongsToArchive(root) })
            })
            val paste = _pasteStateLiveData.valueCompat
            if (paste.files.removeAll { it.path.belongsToArchive(root) }) {
                _pasteStateLiveData.value = paste
            }
        }
        if (!hasTrail || isShowingRecentFiles || !currentPath.belongsToArchive(root)) return false
        archiveDownloadNotice = null
        if (namesChanged) {
            archiveDownloadScrollAnchor = null
            stopSearching()
            resetTo(root)
        } else {
            // Keep the committed rows during Loading, so RecyclerView does not lose its anchor.
            _fileListLiveData.prepareArchiveHandoff { it }
        }
        // Unlike ordinary reload, this must cancel and restart an in-flight old-name listing.
        _fileListLiveData.restart()
        return true
    }

    internal fun rememberArchiveNameEncoding(path: Path, replaceExisting: Boolean = false) {
        clearEncodingCancellationOutside(path)
        var current = path
        while (current.isArchivePath) {
            val root = checkNotNull(current.root)
            try {
                if (replaceExisting || root !in handledEncodingStates) {
                    handledEncodingStates[root] = root.archiveNameEncodingState
                }
            } catch (_: ClosedFileSystemException) {
                return
            }
            current = current.archiveFile
        }
    }

    internal fun consumeArchiveDownloadNotice(path: Path): Boolean {
        val notice = archiveDownloadNotice ?: return false
        archiveDownloadNotice = null
        return !isShowingRecentFiles && trailLiveData.value === notice.first && path == notice.second
    }

    internal fun cancelArchiveNameEncoding(request: ArchiveNameEncodingRequiredException) {
        if (request.path.archiveNameEncodingState.revision == request.revision) {
            cancelledEncodingRequest = (request.path.root ?: request.path) to request.revision
        }
    }

    internal fun isArchiveNameEncodingCancelled(request: ArchiveNameEncodingRequiredException): Boolean =
        cancelledEncodingRequest == ((request.path.root ?: request.path) to request.revision) &&
            request.path.archiveNameEncodingState.revision == request.revision

    internal fun clearArchiveNameEncodingCancellation() {
        cancelledEncodingRequest = null
    }

    internal fun retryArchiveNameEncoding(root: Path) {
        if (!hasTrail || isShowingRecentFiles || !currentPath.belongsToArchive(root)) return
        FileListCache.refresh(root)
        _fileListLiveData.prepareArchiveHandoff { it }
        // The next worker read uses the current policy. Never wait for a reader lock on Main.
        _fileListLiveData.restart()
    }

    private fun clearEncodingCancellationOutside(path: Path) {
        if (completedArchiveStatusRoot?.let { !path.belongsToArchive(it) } == true) {
            completedArchiveStatusRoot = null
        }
        if (cancelledEncodingRequest?.first?.let { !path.belongsToArchive(it) } == true) {
            clearArchiveNameEncodingCancellation()
        }
    }

    /** Called serially on the IO dispatcher by the foreground monitor. */
    @Synchronized
    internal fun findCompletedDownloadedArchive(source: Path): Path? {
        val handoff = captureDownloadedZip(source)?.also { downloadedZipHandoffs[source] = it }
            ?: downloadedZipHandoffs[source]
        return handoff?.completedPath()
    }

    @Synchronized
    internal fun prepareCompletedDownloadedArchive(
        source: Path, completed: Path, paths: Collection<Path>
    ): ArchiveSourceReplacement? {
        val handoff = downloadedZipHandoffs[source] ?: return null
        val prepared = try {
            prepareArchiveSourceReplacement(paths, source, completed)
        } catch (exception: IOException) {
            if (exception is InterruptedIOException) throw exception
            return null
        } catch (_: ClosedFileSystemException) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return prepared.takeIf { handoff.completedPath() == completed }
    }

    internal fun switchToCompletedArchive(
        source: Path,
        completed: Path,
        layoutState: Parcelable?,
        prepared: ArchiveSourceReplacement? = null
    ): Boolean {
        if (!hasTrail || isShowingRecentFiles || currentPath.downloadedZipSourceOrNull() != source ||
            completed.parent != source.parent || completed.fileName?.toString() !in
            DownloadZipNames.completedNames(source.fileName?.toString().orEmpty())) return false
        if (prepared != null && (prepared.source != source || prepared.replacement != completed)) return false
        val mapPath: (Path) -> Path = prepared?.let { it::map }
            ?: { it.replaceArchiveSource(source, completed) }
        _fileListLiveData.prepareArchiveHandoff(mapPath)
        replaceSelectedFiles(FileItemSet().apply {
            addAll(selectedFiles.map { it.copy(path = mapPath(it.path)) })
        })
        completedArchiveStatusRoot = completed.createArchiveRootPath()
        rememberArchiveNameEncoding(mapPath(currentPath), replaceExisting = true)
        trailLiveData.replaceArchiveSource(source, completed, layoutState, mapPath)
        archiveDownloadNotice = checkNotNull(trailLiveData.value).let { it to it.currentPath }
        return true
    }

    val searchViewExpandedLiveData = MutableLiveData(false)
    var isSearchViewExpanded: Boolean
        get() = searchViewExpandedLiveData.valueCompat
        set(value) {
            if (searchViewExpandedLiveData.valueCompat == value) {
                return
            }
            searchViewExpandedLiveData.value = value
        }

    private val _searchViewQueryLiveData = MutableLiveData("")
    var searchViewQuery: String
        get() = _searchViewQueryLiveData.valueCompat
        set(value) {
            if (_searchViewQueryLiveData.valueCompat == value) {
                return
            }
            _searchViewQueryLiveData.value = value
        }

    val breadcrumbLiveData: LiveData<BreadcrumbData> = BreadcrumbLiveData(trailLiveData)
    val canNavigateUpBreadcrumb: Boolean
        // Recent's observer can run before the breadcrumb MediatorLiveData becomes active.
        get() = isShowingRecentFiles || (breadcrumbLiveData.value?.selectedIndex ?: 0) > 0

    private val _viewTypeLiveData = FileViewTypeLiveData(currentPathLiveData)
    val viewTypeLiveData: LiveData<FileViewType> = _viewTypeLiveData
    var viewType: FileViewType
        get() = _viewTypeLiveData.valueCompat
        set(value) {
            _viewTypeLiveData.putValue(value)
        }

    private val _sortOptionsLiveData = FileSortOptionsLiveData(currentPathLiveData)
    val sortOptionsLiveData: LiveData<FileSortOptions> = _sortOptionsLiveData
    val sortOptions: FileSortOptions
        get() = _sortOptionsLiveData.valueCompat

    fun setSortBy(by: By) = _sortOptionsLiveData.putBy(by)

    fun setSortOrder(order: Order) = _sortOptionsLiveData.putOrder(order)

    fun setSortDirectoriesFirst(isDirectoriesFirst: Boolean) =
        _sortOptionsLiveData.putIsDirectoriesFirst(isDirectoriesFirst)

    private val _viewSortPathSpecificLiveData =
        FileViewSortPathSpecificLiveData(currentPathLiveData)
    val viewSortPathSpecificLiveData: LiveData<Boolean>
        get() = _viewSortPathSpecificLiveData
    var isViewSortPathSpecific: Boolean
        get() = _viewSortPathSpecificLiveData.valueCompat
        set(value) {
            _viewSortPathSpecificLiveData.putValue(value)
        }

    private val _pickOptionsLiveData = MutableLiveData<PickOptions?>()
    val pickOptionsLiveData: LiveData<PickOptions?>
        get() = _pickOptionsLiveData
    var pickOptions: PickOptions?
        get() = _pickOptionsLiveData.value
        set(value) {
            _pickOptionsLiveData.value = value
        }

    var isCreateFileNameEditInitialized: Boolean = false

    private val _selectedFilesLiveData = MutableLiveData(fileItemSetOf())
    val selectedFilesLiveData: LiveData<FileItemSet>
        get() = _selectedFilesLiveData
    val selectedFiles: FileItemSet
        get() = _selectedFilesLiveData.valueCompat

    fun selectFile(file: FileItem, selected: Boolean) {
        selectFiles(fileItemSetOf(file), selected)
    }

    fun selectFiles(files: FileItemSet, selected: Boolean) {
        val selectedFiles = _selectedFilesLiveData.valueCompat
        if (selectedFiles === files) {
            if (!selected && selectedFiles.isNotEmpty()) {
                selectedFiles.clear()
                _selectedFilesLiveData.value = selectedFiles
            }
            return
        }
        var changed = false
        for (file in files) {
            changed = changed or if (selected) {
                selectedFiles.add(file)
            } else {
                selectedFiles.remove(file)
            }
        }
        if (changed) {
            _selectedFilesLiveData.value = selectedFiles
        }
    }

    fun replaceSelectedFiles(files: FileItemSet) {
        val selectedFiles = _selectedFilesLiveData.valueCompat
        if (selectedFiles == files) {
            return
        }
        selectedFiles.clear()
        selectedFiles.addAll(files)
        _selectedFilesLiveData.value = selectedFiles
    }

    fun clearSelectedFiles() {
        val selectedFiles = _selectedFilesLiveData.valueCompat
        if (selectedFiles.isEmpty()) {
            return
        }
        selectedFiles.clear()
        _selectedFilesLiveData.value = selectedFiles
    }

    val pasteStateLiveData: LiveData<PasteState> = _pasteStateLiveData
    val pasteState: PasteState
        get() = _pasteStateLiveData.valueCompat

    fun addToPasteState(copy: Boolean, files: FileItemSet) {
        val pasteState = _pasteStateLiveData.valueCompat
        var changed = false
        if (pasteState.copy != copy) {
            changed = pasteState.files.isNotEmpty()
            pasteState.files.clear()
            pasteState.copy = copy
        }
        changed = changed or pasteState.files.addAll(files)
        if (changed) {
            _pasteStateLiveData.value = pasteState
        }
    }

    fun clearPasteState() {
        val pasteState = _pasteStateLiveData.valueCompat
        if (pasteState.files.isEmpty()) {
            return
        }
        pasteState.files.clear()
        _pasteStateLiveData.value = pasteState
    }

    private val _isRequestingStorageAccessLiveData = MutableLiveData(false)
    var isStorageAccessRequested: Boolean
        get() = _isRequestingStorageAccessLiveData.valueCompat
        set(value) {
            _isRequestingStorageAccessLiveData.value = value
        }

    private val _isRequestingNotificationPermissionLiveData = MutableLiveData(false)
    var isNotificationPermissionRequested: Boolean
        get() = _isRequestingNotificationPermissionLiveData.valueCompat
        set(value) {
            _isRequestingNotificationPermissionLiveData.value = value
        }

    private val fileChangeListener: (Path, Boolean) -> Unit = { removedPath, removed ->
        if (removed && hasTrail && searchState.isSearching && !isShowingRecentFiles) {
            var source = currentPath
            while (source.isArchivePath) source = source.archiveFile
            if (source.isCryptomatorPath) source = source.physicalVaultLocation
            if (source.fileSystem == removedPath.fileSystem &&
                (source == removedPath || source.startsWith(removedPath))) {
                // A deleted search root must leave search mode so normal pane recovery can run.
                clearSelectedFiles()
                stopSearching()
            }
        }
    }

    private val archiveNameEncodingListener: (Path) -> Unit = { root ->
        onArchiveNameEncodingChanged(root)
    }

    init {
        FileChangeNotifications.addListener(fileChangeListener)
        ArchiveNameEncodingNotifications.addListener(archiveNameEncodingListener)
    }

    override fun onCleared() {
        FileChangeNotifications.removeListener(fileChangeListener)
        ArchiveNameEncodingNotifications.removeListener(archiveNameEncodingListener)
        handledEncodingStates.clear()
        clearRawVaultScopes()
        _fileListLiveData.close()
    }

    companion object {
        private val _pasteStateLiveData = MutableLiveData(PasteState())

        internal fun clearLockedVaultPasteState() {
            val state = _pasteStateLiveData.valueCompat
            if (state.files.removeAll { it.path.isLockedCryptomatorPath }) {
                _pasteStateLiveData.value = state
            }
        }
    }

    private class FileListSwitchMapLiveData(
        private val pathLiveData: LiveData<Path>,
        private val searchStateLiveData: LiveData<SearchState>,
        private val rawVaultScopeLiveData: LiveData<RawVaultBrowseScope?>,
        private val recentFilesLiveData: LiveData<Boolean>,
        private val createSource: ((Path) -> CloseableLiveData<Stateful<List<FileItem>>>)? = null
    ) : MediatorLiveData<Stateful<List<FileItem>>>(), Closeable {
        private var liveData: CloseableLiveData<Stateful<List<FileItem>>>? = null
        private var archiveHandoffFiles: List<FileItem>? = null
        private var needsRestart = false

        fun prepareArchiveHandoff(mapPath: (Path) -> Path) {
            archiveHandoffFiles = value?.value?.map {
                it.copy(path = mapPath(it.path))
            }
        }

        init {
            addSource(pathLiveData) { updateSource() }
            addSource(searchStateLiveData) { updateSource() }
            addSource(rawVaultScopeLiveData) { updateSource() }
            addSource(recentFilesLiveData) { updateSource() }
        }

        private fun updateSource() {
            needsRestart = false
            liveData?.let {
                removeSource(it)
                it.close()
            }
            val path = pathLiveData.valueCompat
            val searchState = searchStateLiveData.valueCompat
            val rawVaultScope = rawVaultScopeLiveData.value
            val liveData = createSource?.invoke(path) ?: if (recentFilesLiveData.valueCompat) {
                RecentFileListLiveData(if (searchState.isSearching) searchState.query else "")
            } else if (searchState.isSearching) {
                SearchFileListLiveData(path, searchState.query, rawVaultScope)
            } else {
                FileListLiveData(path, rawVaultScope)
            }
            this.liveData = liveData
            var retainedFiles = archiveHandoffFiles
            archiveHandoffFiles = null
            addSource(liveData) { state ->
                value = if (state is Loading && state.value == null && retainedFiles != null) {
                    Loading(retainedFiles!!)
                } else {
                    if (state !is Loading) retainedFiles = null
                    state
                }
            }
        }

        fun reload() {
            when (val liveData = liveData) {
                is FileListLiveData -> liveData.loadValue()
                is SearchFileListLiveData -> liveData.loadValue()
                is RecentFileListLiveData -> liveData.loadValue()
            }
        }

        fun restart() {
            if (hasActiveObservers()) updateSource() else needsRestart = true
        }

        override fun onActive() {
            super.onActive()
            if (needsRestart) updateSource()
        }

        override fun close() {
            liveData?.let {
                removeSource(it)
                it.close()
                this.liveData = null
            }
        }
    }
}

internal data class ArchiveDownloadScrollAnchor(val directory: Path, val file: Path, val offset: Int)

@Suppress("DEPRECATION")
private fun Parcelable.copyForLayoutRestore(): Parcelable = Parcel.obtain().use { parcel ->
    parcel.writeParcelable(this, 0)
    parcel.setDataPosition(0)
    checkNotNull(parcel.readParcelable<Parcelable>(javaClass.classLoader))
}
