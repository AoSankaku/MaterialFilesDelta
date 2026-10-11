/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.annotation.SuppressLint
import android.app.Application
import android.os.Bundle
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.RadioButton
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.view.SupportMenuInflater
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.view.menu.MenuItemImpl
import me.zhanghai.android.files.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@SuppressLint("RestrictedApi")
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileViewSortPopupTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun sortIsInOverflowWithoutReservingHeaderWidth() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val menu = MenuBuilder(host)
            SupportMenuInflater(host).inflate(R.menu.file_list, menu)
            val item = menu.findItem(R.id.action_view_sort) as MenuItemImpl
            assertFalse(item.requiresActionButton())
            assertFalse(item.requestsActionButton())
            assertFalse(item.hasSubMenu())
        }
    }

    @Test
    fun selectingSortAndTogglingOrderKeepsMenuOpenUntilOutsideTouch() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val anchor = View(host)
            host.setContentView(anchor)
            anchor.layout(0, 0, 400, 56)
            val menu = MenuBuilder(host)
            SupportMenuInflater(host).inflate(R.menu.file_list_view_sort, menu)
            menu.findItem(R.id.action_sort_by_name).isChecked = true
            menu.findItem(R.id.action_sort_order_ascending).isChecked = true
            val selected = mutableListOf<Int>()
            val popup = FileViewSortPopup(host, anchor, menu) { item ->
                selected += item.itemId
                item.isChecked = if (item.itemId == R.id.action_sort_order_ascending) {
                    !item.isChecked
                } else {
                    true
                }
                true
            }
            var dismissCount = 0
            popup.setOnDismissListener { ++dismissCount }
            popup.show()
            assertTrue(popup.isModal)

            click(popup, R.id.action_sort_by_size)
            assertTrue(popup.isShowing)
            assertFalse(menu.findItem(R.id.action_sort_by_name).isChecked)
            assertTrue(menu.findItem(R.id.action_sort_by_size).isChecked)
            assertTrue(row(popup, R.id.action_sort_by_size)
                .findViewById<RadioButton>(androidx.appcompat.R.id.radio).isChecked)
            assertTrue(menu.findItem(R.id.action_sort_order_ascending).isChecked)
            click(popup, R.id.action_sort_order_ascending)
            assertTrue(popup.isShowing)
            assertFalse(menu.findItem(R.id.action_sort_order_ascending).isChecked)
            assertTrue(menu.findItem(R.id.action_sort_by_size).isChecked)
            click(popup, R.id.action_sort_order_ascending)
            assertTrue(popup.isShowing)
            assertTrue(menu.findItem(R.id.action_sort_order_ascending).isChecked)
            assertEquals(listOf(R.id.action_sort_by_size, R.id.action_sort_order_ascending,
                R.id.action_sort_order_ascending), selected)
            assertEquals(0, dismissCount)

            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -1f, -1f, 0)
            try {
                popup.listView!!.rootView.dispatchTouchEvent(event)
            } finally {
                event.recycle()
            }
            assertFalse(popup.isShowing)
            assertEquals(1, dismissCount)
        }
    }

    @Test
    fun recentFilesKeepsOnlyViewChoicesAndDisabledItemsDoNotRun() {
        Robolectric.buildActivity(Host::class.java).setup().use { controller ->
            val host = controller.get()
            val anchor = View(host)
            host.setContentView(anchor)
            anchor.layout(0, 0, 400, 56)
            val menu = MenuBuilder(host)
            SupportMenuInflater(host).inflate(R.menu.file_list_view_sort, menu)
            menu.setGroupVisible(R.id.group_sort, false)
            menu.findItem(R.id.action_view_sort_path_specific).isVisible = false
            menu.findItem(R.id.action_view_list).isChecked = true
            var callbacks = 0
            val popup = FileViewSortPopup(host, anchor, menu) { item ->
                ++callbacks
                item.isChecked = true
                true
            }
            try {
                popup.show()
                assertEquals(2, popup.listView!!.adapter.count)
                click(popup, R.id.action_view_grid)
                assertTrue(popup.isShowing)
                assertTrue(menu.findItem(R.id.action_view_grid).isChecked)
                assertFalse(menu.findItem(R.id.action_view_list).isChecked)
                menu.findItem(R.id.action_view_list).isEnabled = false
                popup.refresh()
                click(popup, R.id.action_view_list)
                assertEquals(1, callbacks)
                assertTrue(menu.findItem(R.id.action_view_grid).isChecked)
            } finally {
                popup.dismiss()
            }
        }
    }

    private fun position(popup: FileViewSortPopup, itemId: Int): Int {
        val adapter = popup.listView!!.adapter
        return (0 until adapter.count).first { (adapter.getItem(it) as MenuItem).itemId == itemId }
    }

    private fun row(popup: FileViewSortPopup, itemId: Int): View {
        val list = popup.listView!!
        return list.adapter.getView(position(popup, itemId), null, list)
    }

    private fun click(popup: FileViewSortPopup, itemId: Int) {
        val list = popup.listView!!
        val position = position(popup, itemId)
        list.performItemClick(row(popup, itemId), position, list.adapter.getItemId(position))
    }
}
