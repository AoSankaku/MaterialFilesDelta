/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import java.io.IOException
import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.provider.archive.DownloadZipNames
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath

internal fun Path.downloadedZipSourceOrNull(): Path? {
    if (!isArchivePath) return null
    var source = this
    while (source.isArchivePath) source = source.archiveFile
    if (source.isCryptomatorContentPath ||
        DownloadZipNames.completedNames(source.fileName?.toString().orEmpty()).isEmpty()) return null
    return source
}

internal fun GridLayoutManager.restoreArchiveDownloadAnchor(
    anchor: ArchiveDownloadScrollAnchor, files: List<FileItem>
) {
    val position = files.indexOfFirst { it.path == anchor.file }
    if (position >= 0) scrollToPositionWithOffset(position, anchor.offset)
}

/** Poll only the displayed download archive, never doing provider IO on the main thread. */
internal fun LifecycleOwner.monitorArchiveDownloads(
    paths: LiveData<Path>,
    checkCompleted: (Path) -> Path?,
    onCompleted: suspend (Path, Path) -> Unit,
    shouldMonitor: () -> Boolean = { true }
): Job = lifecycleScope.launch {
    repeatOnLifecycle(Lifecycle.State.RESUMED) {
        paths.asFlow().map { it.downloadedZipSourceOrNull() }.distinctUntilChanged()
            .collectLatest { source ->
                if (source == null) return@collectLatest
                while (isActive) {
                    if (!shouldMonitor()) {
                        delay(1_000)
                        continue
                    }
                    val requestedPath = paths.value
                    val completed = try {
                        runInterruptible(Dispatchers.IO) { checkCompleted(source) }
                    } catch (_: IOException) {
                        null
                    } catch (_: UnsupportedOperationException) {
                        null
                    }
                    if (completed != null && paths.value == requestedPath) {
                        onCompleted(source, completed)
                    }
                    delay(1_000)
                }
            }
    }
}
