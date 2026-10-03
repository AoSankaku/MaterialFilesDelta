/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.AsyncTask
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.OperationCanceledException
import android.provider.MediaStore
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.cryptomator.isRawVaultCiphertextPath
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.util.CloseableLiveData
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Stateful
import me.zhanghai.android.files.util.Success

internal data class RecentFileCandidate(val path: Path, val timestampMillis: Long)

internal object RecentFiles {
    const val MAX_ENTRIES = 100

    @Suppress("DEPRECATION")
    fun visitCandidates(
        resolver: ContentResolver, cancellation: CancellationSignal,
        onCandidate: (RecentFileCandidate) -> Boolean
    ) {
        val uri = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.Files.FileColumns.DATA,
            MediaStore.Files.FileColumns.DATE_MODIFIED, MediaStore.Files.FileColumns.DATE_ADDED)
        val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            "${MediaStore.MediaColumns.IS_PENDING} = 0 AND ${MediaStore.MediaColumns.IS_TRASHED} = 0"
        } else null
        fun query(sortColumn: String): android.database.Cursor? {
            cancellation.throwIfCanceled()
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                resolver.query(uri, projection, Bundle().apply {
                    putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(sortColumn))
                    putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
                }, cancellation)
            } else {
                resolver.query(uri, projection, selection, null, "$sortColumn DESC", cancellation)
            }
        }
        // Merge two ordered cursors lazily. A file is first encountered at the larger of its
        // added/modified dates. Rejected rows do not consume the visible-result limit.
        query(MediaStore.Files.FileColumns.DATE_MODIFIED).use { modified ->
            query(MediaStore.Files.FileColumns.DATE_ADDED).use { added ->
                var hasModified = modified?.moveToNext() == true
                var hasAdded = added?.moveToNext() == true
                val seen = mutableSetOf<Path>()
                while (hasModified || hasAdded) {
                    cancellation.throwIfCanceled()
                    val useModified = !hasAdded || hasModified && modified!!.getLong(1) >= added!!.getLong(2)
                    val cursor = checkNotNull(if (useModified) modified else added)
                    val data = cursor.getString(0)?.takeIf { it.startsWith('/') }
                    if (data != null) {
                        val path = Paths.get(data)
                        val timestamp = maxOf(cursor.getLong(1), cursor.getLong(2)) * 1000
                        if (seen.add(path) && !onCandidate(RecentFileCandidate(path, timestamp))) return
                    }
                    if (useModified) hasModified = cursor.moveToNext() else hasAdded = cursor.moveToNext()
                }
            }
        }
    }

    fun load(query: String, cancellation: CancellationSignal): List<FileItem> {
        val files = mutableListOf<FileItem>()
        visitCandidates(application.contentResolver, cancellation) { candidate ->
            cancellation.throwIfCanceled()
            val path = candidate.path
            try {
                // Revalidate: indexing can predate vault creation, deletion, or revoked access.
                if (path.isCryptomatorContentPath || path.isRawVaultCiphertextPath) return@visitCandidates true
                val file = path.loadFileItem()
                if (file.attributes.isDirectory || file.isCryptomatorVault ||
                    query.isNotEmpty() && !file.name.contains(query, ignoreCase = true)) return@visitCandidates true
                files += file
            } catch (_: IOException) {
                // Omit stale index rows and unavailable files.
            } catch (_: SecurityException) {
                // A revoked grant must not hide the remaining accessible files.
            }
            files.size < MAX_ENTRIES
        }
        return files
    }
}

/** Recent is a per-pane view of Android's file index, without persisted file history. */
internal class RecentFileListLiveData(private val query: String) :
    CloseableLiveData<Stateful<List<FileItem>>>() {
    private val main = Handler(Looper.getMainLooper())
    private var future: Future<*>? = null
    private var cancellation: CancellationSignal? = null
    private var generation = 0
    private var closed = false
    private val parentObservers = mutableMapOf<Path, PathObserver>()
    private val reload = Runnable { if (!closed && hasActiveObservers()) loadValue() }
    private val indexObserver = object : ContentObserver(main) {
        override fun onChange(selfChange: Boolean) {
            main.removeCallbacks(reload)
            main.postDelayed(reload, 300)
        }
    }

    init { value = Loading(emptyList()) }

    fun loadValue() {
        cancellation?.cancel()
        future?.cancel(true)
        val request = ++generation
        val signal = CancellationSignal().also { cancellation = it }
        val previous = value?.value.orEmpty()
        value = Loading(previous)
        future = (AsyncTask.THREAD_POOL_EXECUTOR as ExecutorService).submit {
            val result = try {
                Success(RecentFiles.load(query, signal))
            } catch (_: OperationCanceledException) {
                return@submit
            } catch (exception: Exception) {
                Failure(previous, exception)
            }
            main.post {
                if (!closed && request == generation) {
                    if (hasActiveObservers() && result is Success) watchParents(result.value)
                    value = result
                }
            }
        }
    }

    override fun onActive() {
        application.contentResolver.registerContentObserver(Uri.parse("content://media"), true, indexObserver)
        loadValue()
    }

    override fun onInactive() {
        application.contentResolver.unregisterContentObserver(indexObserver)
        main.removeCallbacks(reload)
        clearParentObservers()
    }

    private fun watchParents(files: List<FileItem>) {
        val parents = files.mapNotNull { it.path.parent }.toSet()
        parentObservers.keys.toList().filterNot { it in parents }.forEach {
            parentObservers.remove(it)?.close()
        }
        for (parent in parents) {
            if (parent !in parentObservers) parentObservers[parent] = PathObserver(parent) {
                main.removeCallbacks(reload)
                main.postDelayed(reload, 300)
            }
        }
    }

    private fun clearParentObservers() {
        parentObservers.values.forEach { it.close() }
        parentObservers.clear()
    }

    override fun close() {
        closed = true
        ++generation
        cancellation?.cancel()
        future?.cancel(true)
        application.contentResolver.unregisterContentObserver(indexObserver)
        main.removeCallbacks(reload)
        clearParentObservers()
    }
}
