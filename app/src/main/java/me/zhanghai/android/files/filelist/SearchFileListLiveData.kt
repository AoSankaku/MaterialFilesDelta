/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.AsyncTask
import android.os.Handler
import android.os.Looper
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
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

internal class SearchFileListLiveData(
    private val path: Path,
    private val query: String,
    private val rawVaultScope: RawVaultBrowseScope?,
    private val executor: ExecutorService = AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService
) : CloseableLiveData<Stateful<List<FileItem>>>() {
    private var future: Future<Unit>? = null
    private val main = Handler(Looper.getMainLooper())
    private var generation = 0
    private var closed = false

    init {
        loadValue()
    }

    fun loadValue() {
        if (closed) return
        val request = ++generation
        future?.cancel(true)
        value = Loading(emptyList())
        future = executor.submit<Unit> {
            val fileList = mutableListOf<FileItem>()
            fun post(stateful: Stateful<List<FileItem>>) {
                main.post {
                    if (!closed && request == generation) value = stateful
                }
            }
            try {
                if (rawVaultScope != null && !isAllowedRawVaultPath(path, rawVaultScope)) {
                    post(Success(emptyList()))
                    return@submit
                }
                val vaultRoot = if (isAllowedRawVaultPath(path, rawVaultScope)) {
                    null
                } else {
                    CryptomatorVault.findContainingVault(path)
                }
                if (vaultRoot != null) {
                    post(Success(listOf(vaultRoot.loadFileItem().copy(isVaultLauncher = true))))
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
                    post(Loading(fileList.toList()))
                }
                if (isAllowedRawVaultPath(path, rawVaultScope)) {
                    WalkFileTreeSearchable.search(path, query, INTERVAL_MILLIS, rawVaultScope, onPaths)
                } else {
                    path.search(query, INTERVAL_MILLIS, onPaths)
                }
                post(Success(fileList.toList()))
            } catch (e: Exception) {
                post(Failure(fileList.toList(), e))
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        ++generation
        future?.cancel(true)
    }

    companion object {
        private const val INTERVAL_MILLIS = 500L
    }
}
