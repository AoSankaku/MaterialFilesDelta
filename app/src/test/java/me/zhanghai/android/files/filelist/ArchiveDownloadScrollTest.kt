package me.zhanghai.android.files.filelist

import android.app.Application
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.Collator
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchiveDownloadScrollTest {
    @Test
    fun newlyCompletedEntriesBeforeTheVisibleFileDoNotMoveItsScreenPosition() {
        TestFileSystemProvider.install()
        val context = RuntimeEnvironment.getApplication()
        val recycler = RecyclerView(context)
        val layout = GridLayoutManager(context, 1)
        val directory = Paths.get("/downloads/book.zip").createArchiveRootPath().resolve("pictures")
        val originalFiles = (0 until 100).map { fileItem(directory.resolve("$it.jpg")) }
        var count = originalFiles.size
        recycler.layoutManager = layout
        recycler.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, type: Int) =
                object : RecyclerView.ViewHolder(View(context).apply {
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 40)
                }) { }
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) { }
            override fun getItemCount() = count
        }
        fun layoutRows() {
            recycler.measure(View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY))
            recycler.layout(0, 0, 300, 200)
        }
        layoutRows()
        layout.scrollToPositionWithOffset(20, -11)
        layoutRows()
        val anchor = ArchiveDownloadScrollAnchor(directory, originalFiles[20].path,
            layout.getDecoratedTop(layout.findViewByPosition(20)!!))
        assertEquals(-11, anchor.offset)
        val completedFiles = (0 until 5).map { fileItem(directory.resolve("new-$it.jpg")) } + originalFiles
        count = completedFiles.size
        recycler.adapter!!.notifyDataSetChanged()

        layout.restoreArchiveDownloadAnchor(anchor, completedFiles)
        layoutRows()

        assertEquals(25, layout.findFirstVisibleItemPosition())
        assertEquals(-11, layout.getDecoratedTop(layout.findViewByPosition(25)!!))
        recycler.adapter = null
    }

    private fun fileItem(path: java8.nio.file.Path) = FileItem(path,
        Collator.getInstance().getCollationKey(path.fileName.toString()),
        mock(BasicFileAttributes::class.java), null, null, false, MimeType.GENERIC)
}
