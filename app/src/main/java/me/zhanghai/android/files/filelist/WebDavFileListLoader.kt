/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import java8.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.FileItemMetadata
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.util.valueCompat
import java.io.IOException

/** Performs the bounded WebDAV reads that file-list loading would otherwise do serially. */
internal class WebDavFileListLoader {
    // Snapshot the setting once per listing; changing it must not resize an in-flight group.
    private val parallelism = Settings.WEBDAV_DIRECTORY_PARALLELISM.valueCompat.coerceIn(
        application.resources.getInteger(R.integer.pref_min_value_webdav_directory_parallelism),
        application.resources.getInteger(R.integer.pref_max_value_webdav_directory_parallelism)
    )

    fun findContainingVault(path: Path, checkActive: () -> Unit): Path? = runBlocking {
        checkActive()
        val isPathVaultRoot = runInterruptible(Dispatchers.IO) {
            checkActive()
            CryptomatorVault.isVaultRoot(path)
        }
        checkActive()
        if (isPathVaultRoot) return@runBlocking path

        for (batch in generateSequence(path.parent) { it.parent }
            .chunked(parallelism)
        ) {
            checkActive()
            val vaultRoot = coroutineScope {
                val checks = batch.map { candidate ->
                    async {
                        runInterruptible(Dispatchers.IO) {
                            checkActive()
                            CryptomatorVault.isVaultRoot(candidate)
                        }
                    }
                }
                try {
                    for (index in checks.indices) {
                        checkActive()
                        val isVaultRoot = checks[index].await()
                        checkActive()
                        if (isVaultRoot) {
                            for (unusedIndex in index + 1 until checks.size) {
                                checks[unusedIndex].cancel()
                            }
                            return@coroutineScope batch[index]
                        }
                    }
                    null
                } finally {
                    checks.filter { it.isActive }.forEach { it.cancel() }
                }
            }
            checkActive()
            if (vaultRoot != null) return@runBlocking vaultRoot
        }
        null
    }

    /** Calls [onLoaded] on the calling thread as each result becomes available in input order. */
    fun loadFileItems(
        metadata: List<FileItemMetadata>,
        checkActive: () -> Unit,
        onLoaded: (FileItem) -> Unit,
        onIOException: (IOException) -> Unit
    ) = runBlocking {
        for (batch in metadata.asSequence().chunked(parallelism)) {
            checkActive()
            coroutineScope {
                val loads = batch.map { entry ->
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
                }
                try {
                    for (load in loads) {
                        checkActive()
                        val result = load.await()
                        checkActive()
                        when (result) {
                            is FileItemLoadResult.Loaded -> onLoaded(result.fileItem)
                            is FileItemLoadResult.Failed -> onIOException(result.exception)
                        }
                    }
                } finally {
                    loads.filter { it.isActive }.forEach { it.cancel() }
                }
            }
        }
    }

    private sealed interface FileItemLoadResult {
        data class Loaded(val fileItem: FileItem) : FileItemLoadResult
        data class Failed(val exception: IOException) : FileItemLoadResult
    }
}
