/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import java.net.URI
import java8.nio.file.Paths
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileJobProgressTest {
    private val ids = mutableListOf<Int>()

    @After
    fun removeRegisteredSnapshots() {
        ids.forEach { FileJobService.cancelJob(it) }
        ids.forEach { FileJobProgress.remove(it) }
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun deliversLatestOrderedStateForMultipleJobs() {
        val first = snapshot(1, "first")
        val second = snapshot(2, "second")
        ids += first.id
        ids += second.id

        FileJobProgress.register(first)
        FileJobProgress.register(second)
        FileJobProgress.update(first.copy(text = "updated", progress = 3))
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            listOf(first.copy(text = "updated", progress = 3), second),
            FileJobProgress.liveData.value
        )
    }

    @Test
    fun removedJobRejectsLateUpdatesAndNormalizesUnknownProgress() {
        val job = snapshot(3, "moving", max = 0, progress = 4)
        ids += job.id

        FileJobProgress.register(job)
        FileJobProgress.remove(job.id)
        FileJobProgress.update(job.copy(title = "late update", max = 5, progress = 2))
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(FileJobProgress.liveData.value!!.isEmpty())

        val indeterminate = snapshot(4, "preparing", max = -1, progress = 5)
        ids += indeterminate.id
        FileJobProgress.register(indeterminate)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(
            indeterminate.copy(max = 0, progress = 0, indeterminate = true),
            FileJobProgress.liveData.value!!.single()
        )
    }

    @Test
    fun moveInitialSnapshotUsesLocalizedTitleAndSourceCount() {
        TestFileSystemProvider.install()
        val context = RuntimeEnvironment.getApplication()
        val source = Paths.get(URI.create("file:///tmp/source.txt"))
        val target = Paths.get(URI.create("file:///tmp/target"))
        val job = MoveFileJob(listOf(source), target)

        val snapshot = job.createInitialProgressSnapshot(context)

        assertEquals(
            context.getString(
                R.string.file_job_move_notification_title_one_format, "source.txt", "target"
            ),
            snapshot.title
        )
        assertEquals(1, snapshot.max)
        assertEquals(0, snapshot.progress)
        assertTrue(snapshot.indeterminate)
        assertEquals(job.id, snapshot.id)
    }

    @Test
    fun cancelingPendingMoveRemovesItsProgress() {
        TestFileSystemProvider.install()
        var startServiceCalled = false
        val context = context { startServiceCalled = true; null }

        FileJobService.move(
            listOf(Paths.get(URI.create("file:///tmp/source.txt"))),
            Paths.get(URI.create("file:///tmp/target")), context
        )
        shadowOf(Looper.getMainLooper()).idle()
        val jobId = FileJobProgress.liveData.value!!.single().id
        ids += jobId

        FileJobService.cancelJob(jobId)
        shadowOf(Looper.getMainLooper()).idle()

        assertTrue(startServiceCalled)
        assertFalse(jobId in pendingJobIds())
        assertTrue(FileJobProgress.liveData.value!!.isEmpty())
    }

    @Test
    fun failedServiceStartRemovesPendingMoveAndItsProgress() {
        TestFileSystemProvider.install()
        var failedJobId: Int? = null
        val context = context {
            failedJobId = pendingJobIds().single()
            ids += checkNotNull(failedJobId)
            throw IllegalStateException("service start failed")
        }

        org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            FileJobService.move(
                listOf(Paths.get(URI.create("file:///tmp/source.txt"))),
                Paths.get(URI.create("file:///tmp/target")), context
            )
        }
        shadowOf(Looper.getMainLooper()).idle()

        assertFalse(checkNotNull(failedJobId) in pendingJobIds())
        assertTrue(FileJobProgress.liveData.value!!.isEmpty())
    }

    private fun context(onStartService: (Intent) -> ComponentName?) =
        object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startService(service: Intent): ComponentName? = onStartService(service)
        }

    private fun pendingJobIds(): List<Int> {
        val pendingJobsField = FileJobService::class.java.getDeclaredField("pendingJobs").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        return (pendingJobsField.get(null) as List<*>).map {
            val jobField = it!!.javaClass.getDeclaredField("job").apply { isAccessible = true }
            (jobField.get(it) as FileJob).id
        }
    }

    private fun snapshot(
        id: Int,
        title: String,
        max: Int = 5,
        progress: Int = 1
    ) = FileJobProgressSnapshot(id, title, null, max, progress, false)
}
