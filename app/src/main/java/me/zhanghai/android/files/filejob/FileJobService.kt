/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import android.app.Service
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.IBinder
import androidx.annotation.MainThread
import java8.nio.file.Path
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.archive.archiver.ArchiveWriter
import me.zhanghai.android.files.provider.common.PosixFileModeBit
import me.zhanghai.android.files.provider.common.PosixGroup
import me.zhanghai.android.files.provider.common.PosixUser
import me.zhanghai.android.files.util.ForegroundNotificationManager
import me.zhanghai.android.files.util.WakeWifiLock
import me.zhanghai.android.files.util.removeFirst
import java.util.concurrent.Executors
import java.util.concurrent.Future
import me.zhanghai.android.files.compat.removeFirstCompat
import me.zhanghai.android.files.cryptomator.CryptomatorSessions
import me.zhanghai.android.files.cryptomator.SolidExplorerExportFileJob

class FileJobService : Service() {
    private lateinit var wakeWifiLock: WakeWifiLock

    internal lateinit var notificationManager: ForegroundNotificationManager
        private set

    private val executorService = Executors.newCachedThreadPool()

    private val runningJobs = mutableMapOf<FileJob, Future<*>>()

    override fun onCreate() {
        super.onCreate()

        wakeWifiLock = WakeWifiLock(FileJobService::class.java.simpleName)
        notificationManager = ForegroundNotificationManager(this)
        instance = this

        while (pendingJobs.isNotEmpty()) {
            startJob(pendingJobs.removeFirstCompat())
        }
    }

    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) {
        CryptomatorSessions.forApplication(application).lockAll()
        super.onTaskRemoved(rootIntent)
    }

    private val jobCount: Int
        get() = synchronized(runningJobs) { runningJobs.size }

    private fun startJob(request: JobRequest) {
        val job = request.job
        // Synchronize on runningJobs to prevent a job from removing itself before being added.
        synchronized(runningJobs) {
            val future = FileJobTask(
                { job.runOn(this) },
                {
                    try {
                        synchronized(runningJobs) {
                            runningJobs.remove(job)
                            updateWakeWifiLockLocked()
                        }
                    } finally {
                        request.operation.close()
                        // A canceled task may return without ever running the write job.
                        (job as? WriteFileJob)?.notifyResult(false)
                    }
                }
            )
            runningJobs[job] = future
            try {
                // Do not submit I/O until acquiring its wake locks has succeeded. The caller's
                // failure cleanup must never release a guard already owned by a running worker.
                updateWakeWifiLockLocked()
                executorService.execute(future)
            } catch (e: RuntimeException) {
                runningJobs.remove(job)
                try {
                    updateWakeWifiLockLocked()
                } finally {
                    request.operation.close()
                    job.removeMoveProgress()
                }
                throw e
            }
        }
    }

    private fun cancelJob(id: Int) {
        synchronized(runningJobs) {
            runningJobs.entries.firstOrNull { it.key.id == id }?.let { (job, future) ->
                job.removeMoveProgress()
                future.cancel(true)
            }
            updateWakeWifiLockLocked()
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        instance = null

        synchronized(runningJobs) {
            for ((job, future) in runningJobs) {
                job.removeMoveProgress()
                future.cancel(true)
            }
            updateWakeWifiLockLocked()
        }
        // Allow canceled queued tasks to run their finally blocks and release their guards.
        executorService.shutdown()
    }

    // Synchronize on runningJobs to avoid the potential race condition that the lock is
    // acquired after all jobs are finished in a very short time.
    private fun updateWakeWifiLockLocked() {
        wakeWifiLock.isAcquired = jobCount > 0
    }

    companion object {
        private var instance: FileJobService? = null

        private class JobRequest(
            val job: FileJob,
            val operation: CryptomatorSessions.FileOperation
        )

        private val pendingJobs = mutableListOf<JobRequest>()

        val runningJobCount: Int
            @MainThread
            get() = instance?.jobCount ?: 0

        /** Encoding changes must not invalidate a background operation's already-scanned names. */
        @MainThread
        internal fun hasArchiveReadJob(root: Path): Boolean {
            if (pendingJobs.any { it.job.readsArchive(root) }) return true
            val service = instance ?: return false
            return synchronized(service.runningJobs) {
                service.runningJobs.keys.any { it.readsArchive(root) }
            }
        }

        @MainThread
        private fun startJob(job: FileJob, context: Context) {
            val owner = CryptomatorSessions.forApplication(context.applicationContext as Application)
            val request = JobRequest(job, owner.beginFileOperation())
            try {
                if (job is MoveFileJob) {
                    FileJobProgress.register(job.createInitialProgressSnapshot(context))
                }
                val instance = instance
                if (instance != null) {
                    instance.startJob(request)
                } else {
                    pendingJobs.add(request)
                    context.startService(Intent(context, FileJobService::class.java))
                }
            } catch (e: RuntimeException) {
                pendingJobs.remove(request)
                request.operation.close()
                job.removeMoveProgress()
                throw e
            }
        }

        fun archive(
            sources: List<Path>,
            archiveFile: Path,
            format: Int,
            filter: Int,
            password: String?,
            context: Context,
            compressionLevel: Int = ArchiveWriter.DEFAULT_COMPRESSION_LEVEL
        ) {
            startJob(
                ArchiveFileJob(sources, archiveFile, format, filter, password, compressionLevel),
                context
            )
        }

        fun copy(sources: List<Path>, targetDirectory: Path, context: Context) {
            startJob(CopyFileJob(sources, targetDirectory), context)
        }

        fun exportSolidExplorer(sources: List<Path>, targetDirectory: Path, context: Context) {
            startJob(SolidExplorerExportFileJob(sources.toList(), targetDirectory), context)
        }

        fun create(path: Path, createDirectory: Boolean, context: Context) {
            startJob(CreateFileJob(path, createDirectory), context)
        }

        fun delete(paths: List<Path>, context: Context) {
            startJob(DeleteFileJob(paths), context)
        }

        fun trash(paths: List<Path>, context: Context, listener: ((List<Path>) -> Unit)? = null) {
            startJob(TrashFileJob(paths, listener), context)
        }

        fun restoreTrash(ids: List<String>, context: Context, listener: (() -> Unit)? = null) {
            startJob(RestoreTrashFileJob(ids, listener), context)
        }

        fun deleteTrash(ids: List<String>, context: Context, listener: (() -> Unit)? = null) {
            startJob(DeleteTrashFileJob(ids, listener), context)
        }

        fun move(sources: List<Path>, targetDirectory: Path, context: Context) {
            startJob(MoveFileJob(sources, targetDirectory), context)
        }

        fun installApk(file: Path, context: Context) {
            startJob(InstallApkJob(file), context)
        }

        fun open(
            file: Path,
            mimeType: MimeType,
            withChooser: Boolean,
            context: Context,
            extras: Bundle? = null
        ) {
            startJob(OpenFileJob(file, mimeType, withChooser, extras), context)
        }

        fun rename(path: Path, newName: String, context: Context) {
            startJob(RenameFileJob(path, newName), context)
        }

        fun renameBatch(paths: List<Path>, newNames: List<String>, context: Context) {
            startJob(BatchRenameFileJob(paths.toList(), newNames.toList()), context)
        }

        fun restoreSeLinuxContext(path: Path, recursive: Boolean, context: Context) {
            startJob(RestoreFileSeLinuxContextJob(path, recursive), context)
        }

        fun save(source: Path, target: Path, context: Context) {
            startJob(SaveFileJob(source, target), context)
        }

        fun setGroup(path: Path, group: PosixGroup, recursive: Boolean, context: Context) {
            startJob(SetFileGroupJob(path, group, recursive), context)
        }

        fun setMode(
            path: Path,
            mode: Set<PosixFileModeBit>,
            recursive: Boolean,
            uppercaseX: Boolean,
            context: Context
        ) {
            startJob(SetFileModeJob(path, mode, recursive, uppercaseX), context)
        }

        fun setOwner(path: Path, owner: PosixUser, recursive: Boolean, context: Context) {
            startJob(SetFileOwnerJob(path, owner, recursive), context)
        }

        fun setSeLinuxContext(
            path: Path,
            seLinuxContext: String,
            recursive: Boolean,
            context: Context
        ) {
            startJob(SetFileSeLinuxContextJob(path, seLinuxContext, recursive), context)
        }

        fun write(
            file: Path,
            content: ByteArray,
            context: Context,
            listener: ((Boolean) -> Unit)?
        ) {
            startJob(WriteFileJob(file, content, listener), context)
        }

        @MainThread
        fun cancelJob(id: Int) {
            pendingJobs.removeFirst { it.job.id == id }?.let {
                it.job.removeMoveProgress()
                it.operation.close()
                (it.job as? WriteFileJob)?.notifyResult(false)
            }
            instance?.cancelJob(id)
        }
    }
}
