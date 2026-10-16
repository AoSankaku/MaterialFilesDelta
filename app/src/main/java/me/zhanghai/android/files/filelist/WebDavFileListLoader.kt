/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.FileItemMetadata
import java.io.IOException

/** Performs the bounded WebDAV reads that file-list loading would otherwise do serially. */
internal class WebDavFileListLoader {
    fun findContainingVault(path: Path, checkActive: () -> Unit): Path? = runBlocking {
        val ancestors = generateSequence(path) { it.parent }.toList()
        for (batch in ancestors.chunked(MAX_PENDING_READS)) {
            checkActive()
            val results = coroutineScope {
                batch.map { candidate ->
                    async {
                        runInterruptible(Dispatchers.IO) {
                            checkActive()
                            CryptomatorVault.isVaultRoot(candidate)
                        }
                    }
                }.awaitAll()
            }
            checkActive()
            for (index in results.indices) {
                checkActive()
                if (results[index]) return@runBlocking batch[index]
            }
        }
        null
    }

    /** Calls [onLoaded] on the calling thread in input order as each bounded batch completes. */
    fun loadFileItems(
        metadata: List<FileItemMetadata>,
        checkActive: () -> Unit,
        onLoaded: (FileItem) -> Unit,
        onIOException: (IOException) -> Unit
    ) = runBlocking {
        for (batch in metadata.chunked(MAX_PENDING_READS)) {
            checkActive()
            val results = coroutineScope {
                batch.map { entry ->
                    async {
                        runInterruptible(Dispatchers.IO) {
                            checkActive()
                            try {
                                FileItemLoadResult.Loaded(entry.loadFileItem())
                            } catch (exception: IOException) {
                                FileItemLoadResult.Failed(exception)
                            }
                        }
                    }
                }.awaitAll()
            }
            checkActive()
            results.forEach { result ->
                checkActive()
                when (result) {
                    is FileItemLoadResult.Loaded -> onLoaded(result.fileItem)
                    is FileItemLoadResult.Failed -> onIOException(result.exception)
                }
            }
        }
    }

    private sealed interface FileItemLoadResult {
        data class Loaded(val fileItem: FileItem) : FileItemLoadResult
        data class Failed(val exception: IOException) : FileItemLoadResult
    }

    private companion object {
        const val MAX_PENDING_READS = 4
    }
}
