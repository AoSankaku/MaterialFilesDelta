/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.AsyncTask
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.lifecycle.Observer
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.Path
import java8.nio.file.NoSuchFileException
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.cryptomator.isAllowedRawVaultPath
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.isSolidExplorerFolderLocation
import me.zhanghai.android.files.cryptomator.isSolidExplorerPath
import me.zhanghai.android.files.cryptomator.isLockedCryptomatorPath
import me.zhanghai.android.files.cryptomator.isVaultStorageChange
import me.zhanghai.android.files.cryptomator.physicalVaultLocation
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.FileItemMetadata
import me.zhanghai.android.files.file.asMimeType
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.file.loadFileItemMetadata
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.provider.common.AndroidFileTypeDetector
import me.zhanghai.android.files.provider.document.resolver.DocumentResolver
import me.zhanghai.android.files.provider.webdav.isWebDavPath
import me.zhanghai.android.files.settings.PathSettings
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat
import java.io.IOException
import java.text.Collator
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

internal class FileListLiveData(
    private val path: Path,
    private val rawVaultScope: RawVaultBrowseScope?,
    private val executor: ExecutorService = AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService
) : CloseableLiveData<Stateful<List<FileItem>>>() {
    private var future: Future<Unit>? = null
    private var cancellationToken: AtomicBoolean? = null
    private var currentCancellationSignal: CancellationSignal? = null
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var closed = false
    private var refreshOnPaneSwitch = Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.valueCompat
    private var observer: PathObserver? = null
    private var pendingAppChangeRunnable: Runnable? = null
    private var pendingAppChangeReload = false
    private var pendingAppChangeDuringLoading = false
    private var needsReloadAfterLoading = false
    private var lastCompletedFiles: List<FileItem>? = null

    @Volatile
    private var isChangedWhileInactive = false

    private val settingsObserver = Observer<Boolean> { onRefreshSettingChanged(it) }
    private val cacheListener: (Path, Boolean) -> Unit = ::onFileChange

    init {
        FileListCache.addListener(cacheListener)
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.observeForever(settingsObserver)
        updatePathObserver()
        val cachedFiles = if (!refreshOnPaneSwitch && isCacheEligible) {
            FileListCache.get(path)
        } else {
            null
        }
        if (cachedFiles != null) {
            lastCompletedFiles = cachedFiles
            value = Success(cachedFiles)
        } else {
            if (refreshOnPaneSwitch && isCacheEligible) FileListCache.refresh(path)
            startLoad()
        }
    }

    @MainThread
    fun loadValue() {
        if (closed) return
        if (isCacheEligible) FileListCache.refresh(path)
        startLoad()
    }

    @MainThread
    private fun startLoad() {
        if (closed) return
        cancelPendingAppChange()
        needsReloadAfterLoading = false
        val request = ++generation
        val displayedFiles = value?.value
        val previousCompletedFiles = lastCompletedFiles
        val retainedCompletedFiles = previousCompletedFiles?.takeIf { it.isNotEmpty() }
        val sortOptions = PathSettings.getFileListSortOptions(path).valueCompat
            ?: Settings.FILE_LIST_SORT_OPTIONS.valueCompat
        cancelCurrentLoad()
        value = Loading(retainedCompletedFiles ?: displayedFiles)
        val requestRevision = if (isCacheEligible) FileListCache.revision(path) else 0L
        val cancellation = AtomicBoolean()
        val cancellationSignal = CancellationSignal()
        cancellationToken = cancellation
        currentCancellationSignal = cancellationSignal
        future = executor.submit<Unit> {
            val fileList = mutableListOf<FileItem>()
            val webDavLoader = if (path.isWebDavPath) WebDavFileListLoader() else null
            val progressState = ProgressState()
            val loadStartedAt = SystemClock.uptimeMillis()
            var lastProgressAt: Long? = null

            fun publishProgress(force: Boolean = false) {
                if (retainedCompletedFiles != null || fileList.isEmpty()) return
                val now = SystemClock.uptimeMillis()
                val shouldPublish = if (lastProgressAt == null) {
                    force || fileList.size >= INITIAL_PROGRESS_ITEM_COUNT ||
                        now - loadStartedAt >= INITIAL_PROGRESS_DELAY_MILLIS
                } else {
                    force || now - lastProgressAt!! >= PROGRESS_INTERVAL_MILLIS
                }
                if (shouldPublish && postProgress(
                        request, requestRevision, fileList, progressState, cancellation, force
                    )
                ) {
                    lastProgressAt = now
                }
            }

            val result = try {
                checkRequestActive(cancellation, cancellationSignal)
                if (rawVaultScope != null && !isAllowedRawVaultPath(path, rawVaultScope)) {
                    Success(emptyList())
                } else {
                    val vaultRoot = if (isAllowedRawVaultPath(path, rawVaultScope)) {
                        null
                    } else if (webDavLoader != null) {
                        webDavLoader.findContainingVault(path) {
                            checkRequestActive(cancellation, cancellationSignal)
                        }
                    } else {
                        CryptomatorVault.findContainingVault(path) ?: path.takeIf {
                            (Build.VERSION.SDK_INT >= 26 && it.isSolidExplorerFolderLocation) ||
                                (it.isSolidExplorerPath &&
                                    CryptomatorFileSystemProvider.hasNestedCryptomatorMarkers(it))
                        }
                    }
                    checkRequestActive(cancellation, cancellationSignal)
                    if (vaultRoot != null) {
                        // A dedicated launcher replaces the raw ciphertext directory contents.
                        val launcher = vaultRoot.loadFileItem().copy(isVaultLauncher = true)
                        checkRequestActive(cancellation, cancellationSignal)
                        Success(listOf(launcher))
                    } else if (path.isCryptomatorPath) {
                        val collator = Collator.getInstance()
                        CryptomatorFileSystemProvider.visitFileList(path) { child, attributes, nestedVault ->
                            checkRequestActive(cancellation, cancellationSignal)
                            fileList += FileItem(
                                child, collator.getCollationKeyForFileName(child.name), attributes,
                                null, null, child.name.startsWith("."),
                                AndroidFileTypeDetector.getMimeType(child, attributes).asMimeType(),
                                isCryptomatorVault = nestedVault
                            )
                        }
                        checkRequestActive(cancellation, cancellationSignal)
                        Success(fileList.toList())
                    } else if (path is DocumentResolver.Path) {
                        DocumentFileListLoader(sortOptions).load(
                            path, cancellationSignal, fileList,
                            { checkRequestActive(cancellation, cancellationSignal) },
                            ::publishProgress
                        )
                        checkRequestActive(cancellation, cancellationSignal)
                        Success(fileList.toList())
                    } else path.newDirectoryStream().use { directoryStream ->
                        val iterator = directoryStream.iterator()
                        val comparator = sortOptions.createComparator()
                        val metadataBatch = ArrayList<SortableFileItemMetadata>(
                            INITIAL_PROGRESS_ITEM_COUNT
                        )
                        var batchStartedAt = loadStartedAt

                        fun processBatch() {
                            if (metadataBatch.isEmpty()) return
                            val processingBatch = metadataBatch.toMutableList()
                            metadataBatch.clear()
                            processingBatch.sortWith { first, second ->
                                comparator.compare(first.sortItem, second.sortItem)
                            }
                            if (webDavLoader != null) {
                                webDavLoader.loadFileItems(
                                    processingBatch.map { it.metadata },
                                    { checkRequestActive(cancellation, cancellationSignal) },
                                    onLoaded = {
                                        checkRequestActive(cancellation, cancellationSignal)
                                        fileList += it
                                        publishProgress()
                                    },
                                    onIOException = { it.printStackTrace() }
                                )
                            } else {
                                for (entry in processingBatch) {
                                    checkRequestActive(cancellation, cancellationSignal)
                                    try {
                                        fileList += entry.metadata.loadFileItem()
                                        publishProgress()
                                    } catch (e: IOException) {
                                        e.printStackTrace()
                                    }
                                }
                            }
                            batchStartedAt = SystemClock.uptimeMillis()
                            publishProgress()
                        }

                        try {
                            while (true) {
                                checkRequestActive(cancellation, cancellationSignal)
                                if (!iterator.hasNext()) break
                                checkRequestActive(cancellation, cancellationSignal)
                                val childPath = iterator.next()
                                checkRequestActive(cancellation, cancellationSignal)
                                try {
                                    val metadata = childPath.loadFileItemMetadata()
                                    metadataBatch += SortableFileItemMetadata(
                                        metadata, metadata.toSortFileItem()
                                    )
                                } catch (e: DirectoryIteratorException) {
                                    // TODO: Ignoring such a file can be misleading and we need to
                                    // support files without information.
                                    e.printStackTrace()
                                } catch (e: IOException) {
                                    e.printStackTrace()
                                }

                                checkRequestActive(cancellation, cancellationSignal)
                                if (!sortOptions.isDirectoriesFirst &&
                                    (metadataBatch.size >= INITIAL_PROGRESS_ITEM_COUNT ||
                                        metadataBatch.isNotEmpty() &&
                                        SystemClock.uptimeMillis() - batchStartedAt >=
                                        INITIAL_PROGRESS_DELAY_MILLIS)
                                ) {
                                    processBatch()
                                }
                            }
                        } catch (e: Exception) {
                            if (!cancellation.get() && !Thread.currentThread().isInterrupted &&
                                !cancellationSignal.isCanceled
                            ) {
                                processBatch()
                            }
                            throw e
                        }
                        processBatch()
                        checkRequestActive(cancellation, cancellationSignal)
                        Success(fileList.toList())
                    }
                }
            } catch (e: Exception) {
                val failureFiles = if (path.isLockedCryptomatorPath || e.isVaultStorageChange()) emptyList()
                else retainedCompletedFiles
                    ?: fileList.takeIf { it.isNotEmpty() }
                    ?: displayedFiles?.takeIf { it.isNotEmpty() }
                    ?: previousCompletedFiles.orEmpty()
                Failure(failureFiles, e)
            }
            main.post {
                if (closed || request != generation) return@post
                if (needsReloadAfterLoading) {
                    startLoad()
                    return@post
                }
                if (isCacheEligible && requestRevision != FileListCache.revision(path)) {
                    // A refresh or mutation happened while the provider was reading this path.
                    startLoad()
                    return@post
                }
                if (result is Success && !refreshOnPaneSwitch && isCacheEligible) {
                    if (!FileListCache.put(
                            path, result.value, requestRevision
                        )
                    ) {
                        startLoad()
                        return@post
                    }
                }
                if (result is Success) lastCompletedFiles = result.value
                value = result
            }
        }
    }

    private fun postProgress(
        request: Int,
        requestRevision: Long,
        fileList: List<FileItem>,
        progressState: ProgressState,
        cancellation: AtomicBoolean,
        force: Boolean
    ): Boolean {
        if (fileList.isEmpty()) return false
        var shouldPost = false
        synchronized(progressState.lock) {
            if (progressState.callbackPosted) {
                if (!force) return false
                // A forced snapshot boundary must include every item even when an earlier
                // progress callback is still queued on the main looper.
                progressState.snapshot = fileList.toList()
            } else {
                // Check pending before copying: slow listings can be large while main is busy.
                progressState.snapshot = fileList.toList()
                progressState.callbackPosted = true
                shouldPost = true
            }
        }
        if (!shouldPost) return true
        val posted = main.post {
            val snapshot = synchronized(progressState.lock) {
                progressState.snapshot.also {
                    progressState.snapshot = null
                    progressState.callbackPosted = false
                }
            } ?: return@post
            if (closed || request != generation || cancellation.get() || needsReloadAfterLoading) {
                return@post
            }
            if (isCacheEligible && requestRevision != FileListCache.revision(path)) {
                return@post
            }
            if (value is Loading) value = Loading(snapshot)
        }
        if (!posted) synchronized(progressState.lock) {
            progressState.snapshot = null
            progressState.callbackPosted = false
        }
        return posted
    }

    private fun checkRequestActive(
        cancellation: AtomicBoolean,
        cancellationSignal: CancellationSignal
    ) {
        if (cancellation.get() || Thread.currentThread().isInterrupted || cancellationSignal.isCanceled) {
            throw InterruptedException("Directory listing was cancelled")
        }
        cancellationSignal.throwIfCanceled()
    }

    private fun cancelCurrentLoad() {
        cancellationToken?.set(true)
        cancellationToken = null
        currentCancellationSignal?.cancel()
        currentCancellationSignal = null
        future?.cancel(true)
        future = null
    }

    @MainThread
    private fun onRefreshSettingChanged(value: Boolean) {
        if (closed || refreshOnPaneSwitch == value) return
        refreshOnPaneSwitch = value
        updatePathObserver()
        if (value) {
            // Entering fresh mode must not leave an older reusable snapshot for a later pane.
            if (isCacheEligible) FileListCache.refresh(path)
            startLoad()
        }
    }

    private fun updatePathObserver() {
        val shouldObserve = refreshOnPaneSwitch || rawVaultScope != null ||
            path.isCryptomatorContentPath || path.isCryptomatorPath
        if (shouldObserve && observer == null) {
            observer = PathObserver(path) { onChangeObserved() }
        } else if (!shouldObserve && observer != null) {
            observer?.close()
            observer = null
        }
    }

    private fun onChangeObserved() {
        if (closed || observer == null ||
            !(refreshOnPaneSwitch || rawVaultScope != null || path.isCryptomatorContentPath ||
                path.isCryptomatorPath)
        ) return
        if (hasActiveObservers()) {
            if (isCacheEligible) FileListCache.refresh(path)
            startLoad()
        } else {
            isChangedWhileInactive = true
        }
    }

    override fun onActive() {
        if (!closed && isChangedWhileInactive) {
            if (isCacheEligible) FileListCache.refresh(path)
            startLoad()
            isChangedWhileInactive = false
        }
    }

    @MainThread
    private fun onFileChange(changedPath: Path, removed: Boolean) {
        if (closed) return
        if (removed && isAffectedByRemoval(changedPath)) {
            cancelPendingAppChange()
            needsReloadAfterLoading = false
            lastCompletedFiles = null
            ++generation
            cancelCurrentLoad()
            value = Failure(emptyList(), NoSuchFileException(path.toString()))
            return
        }

        if (removed && path == changedPath.parent) {
            cancelPendingAppChange()
            needsReloadAfterLoading = false
            lastCompletedFiles = lastCompletedFiles?.filterNot { it.path == changedPath }
            // FileListCache keeps the parent snapshot with the removed child filtered out.
            val cachedFiles = FileListCache.get(path)
            if (cachedFiles != null) {
                lastCompletedFiles = cachedFiles
                ++generation
                cancelCurrentLoad()
                value = Success(cachedFiles)
            } else {
                startLoad()
            }
        } else if (!removed && (path == changedPath || path == changedPath.parent)) {
            scheduleAppChange(reload = true)
        } else if (isAncestorOfChange(changedPath)) {
            scheduleAppChange(reload = false)
        }
    }

    private fun scheduleAppChange(reload: Boolean) {
        // Cacheable reads retry on revision changes; other reads need an explicit dirty marker.
        if (value is Loading) {
            if (reload && path is DocumentResolver.Path) {
                needsReloadAfterLoading = true
                pendingAppChangeReload = true
                pendingAppChangeDuringLoading = true
                currentCancellationSignal?.cancel()
                schedulePendingAppChange()
            } else if (reload && !isCacheEligible) {
                needsReloadAfterLoading = true
            }
            return
        }
        pendingAppChangeReload = pendingAppChangeReload || reload
        schedulePendingAppChange()
    }

    private fun schedulePendingAppChange() {
        if (pendingAppChangeRunnable != null) return
        val runnable = Runnable {
            pendingAppChangeRunnable = null
            val shouldReload = pendingAppChangeReload
            val canRestartWhileLoading = pendingAppChangeDuringLoading
            pendingAppChangeReload = false
            pendingAppChangeDuringLoading = false
            if (!closed && (value !is Loading || canRestartWhileLoading)) {
                if (shouldReload) {
                    startLoad()
                } else {
                    val current = value
                    if (current is Success) value = Success(current.value)
                }
            }
        }
        pendingAppChangeRunnable = runnable
        main.post(runnable)
    }

    private fun cancelPendingAppChange() {
        pendingAppChangeRunnable?.let(main::removeCallbacks)
        pendingAppChangeRunnable = null
        pendingAppChangeReload = false
        pendingAppChangeDuringLoading = false
    }

    private fun isAffectedByRemoval(removedPath: Path): Boolean {
        if (isSameOrDescendant(path, removedPath)) return true
        var source = path
        while (source.isArchivePath) {
            source = source.archiveFile
            if (isSameOrDescendant(source, removedPath)) return true
        }
        return source.isCryptomatorPath &&
            isSameOrDescendant(source.physicalVaultLocation, removedPath)
    }

    private fun isAncestorOfChange(changedPath: Path): Boolean =
        isSameOrDescendant(changedPath, path) && changedPath != path

    private fun isSameOrDescendant(candidate: Path, root: Path): Boolean =
        candidate.fileSystem == root.fileSystem &&
            (candidate == root || candidate.startsWith(root))

    private val isCacheEligible: Boolean
        get() = rawVaultScope == null && FileListCache.isCacheablePath(path)

    private data class SortableFileItemMetadata(
        val metadata: FileItemMetadata,
        val sortItem: FileItem
    )

    private class ProgressState {
        val lock = Any()
        var callbackPosted = false
        var snapshot: List<FileItem>? = null
    }

    override fun close() {
        if (closed) return
        closed = true
        ++generation
        cancelPendingAppChange()
        needsReloadAfterLoading = false
        cancelCurrentLoad()
        observer?.close()
        observer = null
        FileListCache.removeListener(cacheListener)
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.removeObserver(settingsObserver)
    }

    private companion object {
        const val INITIAL_PROGRESS_ITEM_COUNT = 16
        const val INITIAL_PROGRESS_DELAY_MILLIS = 100L
        const val PROGRESS_INTERVAL_MILLIS = 250L
    }
}
