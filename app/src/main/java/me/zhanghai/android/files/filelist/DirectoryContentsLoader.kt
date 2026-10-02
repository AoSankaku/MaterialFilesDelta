/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import androidx.annotation.MainThread
import java8.nio.file.Path
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success

/** Loads and caches directory totals for the current list, without blocking row binding. */
@MainThread
class DirectoryContentsLoader(
    private val scope: CoroutineScope,
    private val onChanged: (Path) -> Unit
) {
    private val entries = mutableMapOf<Path, Entry>()
    private val semaphore = Semaphore(2)

    fun load(path: Path): Stateful<DirectoryContents> {
        entries[path]?.let { return it.state }
        val entry = Entry()
        entries[path] = entry
        entry.job = scope.launch {
            val state = try {
                semaphore.withPermit {
                    Success(runInterruptible(Dispatchers.IO) { path.readDirectoryContents() })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e.printStackTrace()
                Failure<DirectoryContents>(null, e)
            }
            // A refresh or navigation may have replaced this request while it was running.
            if (entries[path] !== entry) {
                return@launch
            }
            entry.state = state
            onChanged(path)
        }
        return entry.state
    }

    fun retain(paths: Set<Path>) {
        val iterator = entries.iterator()
        while (iterator.hasNext()) {
            val (path, entry) = iterator.next()
            if (path !in paths) {
                entry.job?.cancel()
                iterator.remove()
            }
        }
    }

    fun clear() {
        entries.values.forEach { it.job?.cancel() }
        entries.clear()
    }

    private class Entry {
        var state: Stateful<DirectoryContents> = Loading(null)
        var job: Job? = null
    }
}
