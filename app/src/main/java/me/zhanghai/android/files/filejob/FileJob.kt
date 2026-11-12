/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filejob

import java.io.IOException
import java.io.InterruptedIOException
import java.util.Random
import java.util.concurrent.CancellationException
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.BackgroundActivityStarter
import me.zhanghai.android.files.ui.ErrorMessages
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.putArgs

abstract class FileJob {
    internal open fun readsArchive(root: java8.nio.file.Path): Boolean = false

    val id = Random().nextInt()

    internal lateinit var service: FileJobService
        private set

    fun runOn(service: FileJobService) {
        this.service = service
        try {
            run()
            // TODO: Toast
        } catch (e: InterruptedIOException) {
            // TODO
            e.printStackTrace()
        } catch (e: Exception) {
            e.printStackTrace()
            if (e !is InterruptedException && e !is CancellationException &&
                !Thread.currentThread().isInterrupted) {
                try {
                    showErrorDialog(e)
                } catch (presentationError: Exception) {
                    // Reporting can fail too (for example, when notifications are denied).
                    // Let the service remove the completed job and release its wake lock.
                    presentationError.printStackTrace()
                }
            }
        } finally {
            removeMoveProgress()
            service.notificationManager.cancel(id)
        }
    }

    internal fun removeMoveProgress() {
        if (this is MoveFileJob) {
            FileJobProgress.remove(id)
        }
    }

    private fun showErrorDialog(error: Throwable) {
        val context = service
        val title = context.getString(R.string.user_error_title_operation)
        val message = ErrorMessages.message(context, error)
        val args = FileJobErrorDialogFragment.Args(
            title, message, null, false, context.getString(android.R.string.ok), null, null,
            technicalDetails = ErrorMessages.details(error)
        ) { _, _ -> }
        val intent = FileJobErrorDialogActivity::class.createIntent().putArgs(args)
        BackgroundActivityStarter.startActivity(intent, title, message, context)
    }

    @Throws(IOException::class)
    protected abstract fun run()
}
