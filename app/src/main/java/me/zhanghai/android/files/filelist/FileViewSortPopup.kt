/*
 * Copyright (c) 2026 Material Files contributors.
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.annotation.SuppressLint
import android.content.Context
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import androidx.appcompat.view.menu.MenuAdapter
import androidx.appcompat.view.menu.MenuBuilder
import androidx.appcompat.widget.ListPopupWindow
import kotlin.math.roundToInt

/** A sort menu that keeps its checked items visible while settings are changed. */
@SuppressLint("RestrictedApi")
internal class FileViewSortPopup(
    context: Context,
    anchor: View,
    menu: MenuBuilder,
    onItemSelected: (MenuItem) -> Boolean
) : ListPopupWindow(context) {
    private val menuAdapter = MenuAdapter(
        menu, LayoutInflater.from(context), false, androidx.appcompat.R.layout.abc_popup_menu_item_layout
    ).apply { setForceShowIcon(true) }

    init {
        anchorView = anchor
        isModal = true
        inputMethodMode = INPUT_METHOD_NOT_NEEDED
        setDropDownGravity(Gravity.END)
        val density = context.resources.displayMetrics.density
        width = (320 * density).roundToInt().coerceAtMost(
            (context.resources.displayMetrics.widthPixels - 32 * density).roundToInt().coerceAtLeast(1)
        )
        setAdapter(menuAdapter)
        setOnItemClickListener { _, _, position, _ ->
            val item = menuAdapter.getItem(position)
            if (item.isEnabled) {
                onItemSelected(item)
                refresh()
            }
        }
    }

    fun refresh() {
        menuAdapter.notifyDataSetChanged()
    }
}
