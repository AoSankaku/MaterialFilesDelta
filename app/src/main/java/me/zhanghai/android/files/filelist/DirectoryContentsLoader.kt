/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import androidx.annotation.MainThread
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat

/** Loads and caches directory totals for the current list, without blocking row binding. */
@MainThread
class DirectoryContentsLoader(
    private val scope: CoroutineScope,
    useSharedCache: Boolean = false,
    private val onChanged: (Path) -> Unit
) {
    private var sharedCacheEnabled = useSharedCache
    private val entries = LinkedHashMap<Path, Entry>(16, 0.75f, true)
    private var visiblePaths: Set<Path>? = null
    private var paused = false
    private var runningPath: Path? = null
    private var worker: Job? = null
    private var directoryContentsReader: DirectoryContentsReader? = null

    fun load(path: Path): Stateful<DirectoryContents> {
        val entry = entries.getOrPut(path) { Entry() }
        if (isSharedCacheEnabled && FileListCache.isCacheablePath(path) &&
            entry.state is Loading
        ) {
            FileListCache.getDirectoryContents(path)?.let { entry.state = Success(it) }
        }
        trimCache()
        schedule()
        return entry.state
    }

    fun setVisiblePaths(paths: Set<Path>) {
        visiblePaths = paths
        if (runningPath != null && runningPath !in paths) stopWorker()
        trimCache()
        schedule()
    }

    fun setPaused(value: Boolean) {
        paused = value
        if (value) stopWorker() else schedule()
    }

    fun setSharedCacheEnabled(value: Boolean) {
        if (sharedCacheEnabled == value) return
        sharedCacheEnabled = value
        clear()
    }

    private fun schedule() {
        if (paused || worker != null) return
        if (!scope.isActive) {
            directoryContentsReader = null
            return
        }
        val (path, entry) = entries.entries.firstOrNull {
            it.value.state is Loading && (visiblePaths == null || it.key in visiblePaths!!)
        } ?: run {
            directoryContentsReader = null
            return
        }
        val reader = directoryContentsReader ?: DirectoryContentsReader().also {
            directoryContentsReader = it
        }
        val cacheablePath = isSharedCacheEnabled && FileListCache.isCacheablePath(path)
        val requestRevision = if (cacheablePath) {
            FileListCache.directoryContentsRevision(path)
        } else {
            0L
        }
        runningPath = path
        val nextWorker = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val state = try {
                    Success(runInterruptible(Dispatchers.IO) { reader.read(path) })
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Failure<DirectoryContents>(null, e)
                }
                if (entries[path] === entry) {
                    val revisionIsCurrent = !cacheablePath ||
                        FileListCache.directoryContentsRevision(path) == requestRevision
                    if (revisionIsCurrent) {
                        val canPublish = if (state is Success && cacheablePath) {
                            FileListCache.putDirectoryContents(
                                path, state.value, requestRevision
                            )
                        } else {
                            true
                        }
                        if (canPublish) {
                            entry.state = state
                            onChanged(path)
                        }
                    } else {
                        // Do not reuse this batch's vault checks after its result went stale.
                        directoryContentsReader = null
                    }
                }
            } finally {
                if (worker === currentCoroutineContext()[Job]) {
                    worker = null
                    runningPath = null
                    schedule()
                }
            }
        }
        worker = nextWorker
        nextWorker.start()
    }

    private fun stopWorker() {
        worker?.cancel()
        worker = null
        runningPath = null
        directoryContentsReader = null
    }

    private fun trimCache() {
        val iterator = entries.iterator()
        while (entries.size > MAX_CACHED_ENTRIES && iterator.hasNext()) {
            val (path, _) = iterator.next()
            if (path != runningPath && path !in visiblePaths.orEmpty()) iterator.remove()
        }
    }

    fun retain(paths: Set<Path>) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val (path, _) = iterator.next()
            if (path !in paths) {
                if (path == runningPath) stopWorker()
                iterator.remove()
            }
        }
        schedule()
    }

    fun clear() {
        stopWorker()
        entries.clear()
    }

    private val isSharedCacheEnabled: Boolean
        get() = sharedCacheEnabled && !Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.valueCompat

    private class Entry {
        var state: Stateful<DirectoryContents> = Loading(null)
    }

    companion object {
        private const val MAX_CACHED_ENTRIES = 256
    }
}
