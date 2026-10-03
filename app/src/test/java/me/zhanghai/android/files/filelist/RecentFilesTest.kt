package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.ContentResolver
import android.database.MatrixCursor
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.MediaStore
import java.net.URI
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.Loading
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.ArgumentMatchers.same
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class RecentFilesTest {
    @Before
    fun installDefaultPathProvider() {
        TestFileSystemProvider.install()
    }

    @Test fun mergesNewCopiesAndEditedFilesWithoutDuplicatesAndClosesBothCursors() {
        val resolver = mock(ContentResolver::class.java)
        val cancellation = CancellationSignal()
        val sortColumns = mutableListOf<String>()
        val cursors = mutableListOf<MatrixCursor>()
        doAnswer { invocation ->
            val arguments = invocation.getArgument<Bundle>(2)
            val sortColumn = arguments.getStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS)!!.single()
            sortColumns += sortColumn
            assertEquals(ContentResolver.QUERY_SORT_DIRECTION_DESCENDING,
                arguments.getInt(ContentResolver.QUERY_ARG_SORT_DIRECTION))
            MatrixCursor(arrayOf("_data", "date_modified", "date_added")).apply {
                if (sortColumn == MediaStore.Files.FileColumns.DATE_MODIFIED) {
                    addRow(arrayOf<Any?>("/edited.txt", 200L, 50L))
                    addRow(arrayOf<Any?>("/copied.txt", 10L, 300L))
                } else {
                    addRow(arrayOf<Any?>(null, 400L, 400L))
                    addRow(arrayOf<Any?>("/copied.txt", 10L, 300L))
                    addRow(arrayOf<Any?>("/edited.txt", 200L, 50L))
                }
                cursors += this
            }
        }.`when`(resolver).query(eq(MediaStore.Files.getContentUri("external")), any(),
            any(Bundle::class.java), same(cancellation))
        val candidates = mutableListOf<RecentFileCandidate>()
        RecentFiles.visitCandidates(resolver, cancellation) { candidates += it; true }
        assertEquals(listOf(candidate("copied.txt", 300_000), candidate("edited.txt", 200_000)), candidates)
        assertEquals(listOf(MediaStore.Files.FileColumns.DATE_MODIFIED,
            MediaStore.Files.FileColumns.DATE_ADDED), sortColumns)
        assertTrue(cursors.all { it.isClosed })
    }

    @Test fun excludedRecentRowsDoNotPreventFindingOlderEligibleFiles() {
        val resolver = mock(ContentResolver::class.java)
        val cursors = mutableListOf<MatrixCursor>()
        doAnswer {
            MatrixCursor(arrayOf("_data", "date_modified", "date_added")).apply {
                for (index in 400 downTo 1) addRow(arrayOf<Any?>("/file-$index.txt", index.toLong(), index.toLong()))
                cursors += this
            }
        }.`when`(resolver).query(any(), any(), any(Bundle::class.java), any(CancellationSignal::class.java))
        val accepted = mutableListOf<RecentFileCandidate>()
        RecentFiles.visitCandidates(resolver, CancellationSignal()) {
            if (it.path.fileName.toString() == "file-1.txt") accepted += it
            accepted.isEmpty()
        }
        assertEquals(listOf(candidate("file-1.txt", 1000)), accepted)
        assertTrue(cursors.all { it.isClosed })
    }

    @Test(expected = OperationCanceledException::class)
    fun canceledRequestDoesNotQueryTheFileIndex() {
        RecentFiles.visitCandidates(mock(ContentResolver::class.java),
            CancellationSignal().apply { cancel() }) { true }
    }

    @Test fun searchingStartsWithAnEmptyLoadingList() {
        val state = RecentFileListLiveData("query").value!!
        assertTrue(state is Loading)
        assertEquals(emptyList<Any>(), state.value)
    }

    private fun candidate(name: String, timestamp: Long) = RecentFileCandidate(
        LinuxFileSystemProvider.getPath(URI.create("file:///$name")), timestamp
    )
}
