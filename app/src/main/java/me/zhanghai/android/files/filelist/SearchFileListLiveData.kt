/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.AsyncTask
import java8.nio.file.Path
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.cryptomator.isAllowedRawVaultPath
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.provider.common.WalkFileTreeSearchable
import me.zhanghai.android.files.provider.common.search
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

internal class SearchFileListLiveData(
    private val path: Path,
    private val query: String,
    private val rawVaultScope: RawVaultBrowseScope?
) : CloseableLiveData<Stateful<List<FileItem>>>() {
    private var future: Future<Unit>? = null

    init {
        loadValue()
    }

    fun loadValue() {
        future?.cancel(true)
        value = Loading(emptyList())
        future = (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit<Unit> {
            val fileList = mutableListOf<FileItem>()
            try {
                if (rawVaultScope != null && !isAllowedRawVaultPath(path, rawVaultScope)) {
                    postValue(Success(emptyList()))
                    return@submit
                }
                val vaultRoot = if (isAllowedRawVaultPath(path, rawVaultScope)) {
                    null
                } else {
                    CryptomatorVault.findContainingVault(path)
                }
                if (vaultRoot != null) {
                    postValue(Success(listOf(vaultRoot.loadFileItem().copy(isVaultLauncher = true))))
                    return@submit
                }
                val onPaths: (List<Path>) -> Unit = { paths: List<Path> ->
                    for (path in paths) {
                        val fileItem = try {
                            path.loadFileItem()
                        } catch (e: IOException) {
                            e.printStackTrace()
                            // TODO: Support file without information.
                            continue
                        }
                        fileList.add(fileItem)
                    }
                    postValue(Loading(fileList.toList()))
                }
                if (isAllowedRawVaultPath(path, rawVaultScope)) {
                    WalkFileTreeSearchable.search(path, query, INTERVAL_MILLIS, rawVaultScope, onPaths)
                } else {
                    path.search(query, INTERVAL_MILLIS, onPaths)
                }
                postValue(Success(fileList))
            } catch (e: Exception) {
                // TODO: Retrieval of previous value is racy.
                postValue(Failure(valueCompat.value, e))
            }
        }
    }

    override fun close() {
        future?.cancel(true)
    }

    companion object {
        private const val INTERVAL_MILLIS = 500L
    }
}
