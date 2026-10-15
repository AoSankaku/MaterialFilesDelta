/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.ui

import android.content.Context
import android.view.View
import android.widget.TextView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import me.zhanghai.android.files.R

fun Context.showUserErrorDialog(error: Throwable?, operation: ErrorContext = ErrorContext.FILE_OPERATION) {
    val builder = MaterialAlertDialogBuilder(this)
    val view = ErrorView(builder.context).apply { showError(error, operation) }
    builder.setView(view).setPositiveButton(android.R.string.ok, null).show()
}

/** Keeps existing contents usable while offering an inspectable, copyable explanation. */
fun View.showErrorSnackbar(error: Throwable, operation: ErrorContext = ErrorContext.FILE_OPERATION) {
    Snackbar.make(this, ErrorMessages.message(context, error, operation), Snackbar.LENGTH_LONG)
        .setAction(R.string.error_details_show) { context.showUserErrorDialog(error, operation) }
        .apply {
            view.findViewById<TextView>(com.google.android.material.R.id.snackbar_text).maxLines = 6
        }
        .show()
}
