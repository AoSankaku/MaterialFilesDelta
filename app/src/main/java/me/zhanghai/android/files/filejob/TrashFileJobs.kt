/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.app.PendingIntent
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import java.io.IOException
import java.io.InterruptedIOException
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.compat.mainExecutorCompat
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.trash.TrashSafeMoveUnavailableException
import me.zhanghai.android.files.trash.TrashManager
import me.zhanghai.android.files.util.showToast

class TrashFileJob(
    private val paths: List<Path>,
    private val listener: ((List<Path>) -> Unit)? = null
) : FileJob() {
    override fun run() {
        val trashedPaths = mutableListOf<Path>()
        try {
            if (paths.isEmpty() || !confirmRawVaultMutation(paths)) return
            postTrashJobNotification(R.string.trash_move, paths.size, 0)

            val completedDirectories = mutableListOf<Path>()
            val uniquePaths = paths.distinct().sortedBy { it.nameCount }
            var processed = 0
            for (path in uniquePaths) {
                throwIfTrashJobInterrupted()
                if (completedDirectories.any { path.startsWith(it) }) {
                    processed++
                    postTrashJobNotification(R.string.trash_move, uniquePaths.size, processed)
                    continue
                }
                try {
                    val isDirectory = path.readAttributes(
                        BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                    ).let { it.isDirectory && !it.isSymbolicLink }
                    if (!TrashManager.canTrash(path)) {
                        throw IOException("This file is outside mounted shared storage")
                    }
                    TrashManager.trash(path)
                    trashedPaths.add(path)
                    if (isDirectory) completedDirectories.add(path)
                } catch (exception: InterruptedIOException) {
                    throw exception
                } catch (exception: Exception) {
                    reportTrashFailure(path.toString(), exception)
                }
                processed++
                postTrashJobNotification(R.string.trash_move, uniquePaths.size, processed)
            }
        } finally {
            service.mainExecutorCompat.execute { listener?.invoke(trashedPaths) }
        }
    }
}

class RestoreTrashFileJob(
    private val ids: List<String>,
    private val listener: (() -> Unit)? = null
) : FileJob() {
    override fun run() {
        try {
            if (ids.isEmpty()) return
            val entries = try {
                TrashManager.list().associateBy { it.id }
            } catch (exception: Exception) {
                ids.distinct().forEach { reportTrashFailure(it, exception) }
                return
            }
            val records = ids.distinct().mapNotNull(entries::get)
            if (!confirmRawVaultMutation(
                    records.flatMap { listOf(it.originalPath, it.trashedPath) },
                    forceWarning = records.any { it.rawVault }
                )
            ) {
                return
            }
            val orderedIds = ids.distinct().sortedBy { entries[it]?.originalPath?.nameCount ?: Int.MAX_VALUE }
            postTrashJobNotification(R.string.trash_restore, orderedIds.size, 0)
            var processed = 0
            for (id in orderedIds) {
                throwIfTrashJobInterrupted()
                try {
                    if (id !in entries) throw IOException("Trash item is unavailable")
                    TrashManager.restore(id)
                } catch (exception: InterruptedIOException) {
                    throw exception
                } catch (exception: Exception) {
                    reportTrashFailure(entries[id]?.originalPath?.toString() ?: id, exception)
                }
                processed++
                postTrashJobNotification(R.string.trash_restore, orderedIds.size, processed)
            }
        } finally {
            service.mainExecutorCompat.execute { listener?.invoke() }
        }
    }
}

class DeleteTrashFileJob(
    private val ids: List<String>,
    private val listener: (() -> Unit)? = null
) : FileJob() {
    override fun run() {
        try {
            if (ids.isEmpty()) return
            val entries = try {
                TrashManager.list().associateBy { it.id }
            } catch (exception: Exception) {
                ids.distinct().forEach { reportTrashFailure(it, exception) }
                return
            }
            val records = ids.distinct().mapNotNull(entries::get)
            if (!confirmRawVaultMutation(
                    records.flatMap { listOf(it.originalPath, it.trashedPath) },
                    forceWarning = records.any { it.rawVault }
                )
            ) {
                return
            }
            val uniqueIds = ids.distinct()
            postTrashJobNotification(R.string.trash_delete_permanently, uniqueIds.size, 0)
            var processed = 0
            for (id in uniqueIds) {
                throwIfTrashJobInterrupted()
                try {
                    if (id !in entries) throw IOException("Trash item is unavailable")
                    TrashManager.deletePermanently(id)
                } catch (exception: InterruptedIOException) {
                    throw exception
                } catch (exception: Exception) {
                    reportTrashFailure(entries[id]?.originalPath?.toString() ?: id, exception)
                }
                processed++
                postTrashJobNotification(R.string.trash_delete_permanently, uniqueIds.size, processed)
            }
        } finally {
            service.mainExecutorCompat.execute { listener?.invoke() }
        }
    }
}

private fun FileJob.postTrashJobNotification(titleRes: Int, total: Int, completed: Int) {
    if (total == 0) return
    val notification = fileJobNotificationTemplate.createBuilder(service).apply {
        setContentTitle(getString(titleRes))
        setContentText(getString(R.string.trash_working))
        setProgress(total, completed.coerceAtMost(total), false)
        setCategory(NotificationCompat.CATEGORY_PROGRESS)
        val intent = FileJobReceiver.createIntent(id)
        val pendingIntent = PendingIntent.getBroadcast(
            service, id + 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        addAction(
            R.drawable.close_icon_white_24dp,
            getString(android.R.string.cancel),
            pendingIntent
        )
    }.build()
    service.notificationManager.notify(id, notification)
}

private fun FileJob.reportTrashFailure(item: String, exception: Exception) {
    Log.e(TAG, "Trash operation failed for $item", exception)
    val reason = if (exception is TrashSafeMoveUnavailableException) {
        getString(R.string.trash_safe_move_unavailable)
    } else {
        exception.toString()
    }
    val message = getString(R.string.trash_operation_failed_format, item, reason)
    service.mainExecutorCompat.execute { service.showToast(message, Toast.LENGTH_LONG) }
}

private fun FileJob.throwIfTrashJobInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

private const val TAG = "TrashFileJob"
