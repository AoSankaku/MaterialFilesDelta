/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.AsyncTask
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import androidx.lifecycle.Observer
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.Path
import java8.nio.file.NoSuchFileException
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.cryptomator.isAllowedRawVaultPath
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isCryptomatorPath
import me.zhanghai.android.files.cryptomator.cryptomatorVaultRoot
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

internal class FileListLiveData(
    private val path: Path,
    private val rawVaultScope: RawVaultBrowseScope?,
    private val executor: ExecutorService = AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService
) : CloseableLiveData<Stateful<List<FileItem>>>() {
    private var future: Future<Unit>? = null
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var closed = false
    private var refreshOnPaneSwitch = Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.valueCompat
    private var observer: PathObserver? = null
    private var pendingAppChangeRunnable: Runnable? = null
    private var pendingAppChangeReload = false
    private var needsReloadAfterLoading = false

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
        val previous = value?.value
        future?.cancel(true)
        value = Loading(previous)
        val requestRevision = if (isCacheEligible) FileListCache.revision(path) else 0L
        future = executor.submit<Unit> {
            val result = try {
                if (rawVaultScope != null && !isAllowedRawVaultPath(path, rawVaultScope)) {
                    Success(emptyList())
                } else {
                    val vaultRoot = if (isAllowedRawVaultPath(path, rawVaultScope)) {
                        null
                    } else {
                        CryptomatorVault.findContainingVault(path)
                    }
                    if (vaultRoot != null) {
                        // A dedicated launcher replaces the raw ciphertext directory contents.
                        Success(listOf(vaultRoot.loadFileItem().copy(isVaultLauncher = true)))
                    } else path.newDirectoryStream().use { directoryStream ->
                        val fileList = mutableListOf<FileItem>()
                        for (path in directoryStream) {
                            try {
                                fileList.add(path.loadFileItem())
                            } catch (e: DirectoryIteratorException) {
                                // TODO: Ignoring such a file can be misleading and we need to support
                                //  files without information.
                                e.printStackTrace()
                            } catch (e: IOException) {
                                e.printStackTrace()
                            }
                        }
                        Success(fileList as List<FileItem>)
                    }
                }
            } catch (e: Exception) {
                Failure(previous, e)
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
                value = result
            }
        }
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
            ++generation
            future?.cancel(true)
            future = null
            value = Failure(emptyList(), NoSuchFileException(path.toString()))
            return
        }

        if (removed && path == changedPath.parent) {
            cancelPendingAppChange()
            needsReloadAfterLoading = false
            // FileListCache keeps the parent snapshot with the removed child filtered out.
            val cachedFiles = FileListCache.get(path)
            if (cachedFiles != null) {
                ++generation
                future?.cancel(true)
                future = null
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
            if (reload && !isCacheEligible) needsReloadAfterLoading = true
            return
        }
        pendingAppChangeReload = pendingAppChangeReload || reload
        if (pendingAppChangeRunnable != null) return
        val runnable = Runnable {
            pendingAppChangeRunnable = null
            val shouldReload = pendingAppChangeReload
            pendingAppChangeReload = false
            if (!closed && value !is Loading) {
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
    }

    private fun isAffectedByRemoval(removedPath: Path): Boolean {
        if (isSameOrDescendant(path, removedPath)) return true
        var source = path
        while (source.isArchivePath) {
            source = source.archiveFile
            if (isSameOrDescendant(source, removedPath)) return true
        }
        return source.isCryptomatorPath &&
            isSameOrDescendant(source.cryptomatorVaultRoot, removedPath)
    }

    private fun isAncestorOfChange(changedPath: Path): Boolean =
        isSameOrDescendant(changedPath, path) && changedPath != path

    private fun isSameOrDescendant(candidate: Path, root: Path): Boolean =
        candidate.fileSystem == root.fileSystem &&
            (candidate == root || candidate.startsWith(root))

    private val isCacheEligible: Boolean
        get() = rawVaultScope == null && FileListCache.isCacheablePath(path)

    override fun close() {
        if (closed) return
        closed = true
        ++generation
        cancelPendingAppChange()
        needsReloadAfterLoading = false
        observer?.close()
        observer = null
        FileListCache.removeListener(cacheListener)
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.removeObserver(settingsObserver)
        future?.cancel(true)
    }
}
