/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.os.AsyncTask
import android.os.Handler
import android.os.Looper
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.Path
import me.zhanghai.android.files.cryptomator.CryptomatorVault
import me.zhanghai.android.files.cryptomator.RawVaultBrowseScope
import me.zhanghai.android.files.cryptomator.isAllowedRawVaultPath
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success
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

    private val observer: PathObserver

    @Volatile
    private var isChangedWhileInactive = false

    init {
        loadValue()
        observer = PathObserver(path) { onChangeObserved() }
    }

    fun loadValue() {
        if (closed) return
        val request = ++generation
        val previous = value?.value
        future?.cancel(true)
        value = Loading(previous)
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
                if (!closed && request == generation) value = result
            }
        }
    }

    private fun onChangeObserved() {
        if (closed) return
        if (hasActiveObservers()) {
            loadValue()
        } else {
            isChangedWhileInactive = true
        }
    }

    override fun onActive() {
        if (!closed && isChangedWhileInactive) {
            loadValue()
            isChangedWhileInactive = false
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        ++generation
        observer.close()
        future?.cancel(true)
    }
}
