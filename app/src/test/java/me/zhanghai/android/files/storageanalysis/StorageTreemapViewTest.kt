package me.zhanghai.android.files.storageanalysis

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class StorageTreemapViewTest {
    @Test
    fun folderAfterTheFirst250RemainsVisibleAndCanBeOpened() {
        val folders = (0 until 300).map { index ->
            StorageDirectory("/storage/folder-$index", "Folder $index", 10, 10, 0, emptyList())
        }
        val view = StorageTreemapView(RuntimeEnvironment.getApplication()).apply {
            setRoot(StorageDirectory("/storage", "Storage", 3000, 0, 0, folders))
            measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            layout(0, 0, 400, 600)
        }
        val bitmap = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        try {
            view.draw(Canvas(bitmap))
            val target = TreemapLayout.layout(folders.map { TreemapItem(it, it.size) },
                400.0, 600.0).last().rect
            val x = ((target.left + target.right) / 2).toFloat()
            val y = ((target.top + target.bottom) / 2).toFloat()
            val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, y, 0)
            val up = MotionEvent.obtain(0, 10, MotionEvent.ACTION_UP, x, y, 0)
            try {
                view.onTouchEvent(down)
                view.onTouchEvent(up)
            } finally {
                down.recycle()
                up.recycle()
            }
            assertEquals(folders.last().path, view.currentDirectory?.path)
        } finally {
            bitmap.recycle()
        }
    }
}
