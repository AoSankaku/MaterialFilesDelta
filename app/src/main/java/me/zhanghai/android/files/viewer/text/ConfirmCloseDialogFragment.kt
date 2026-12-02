/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.text

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.files.R

class ConfirmCloseDialogFragment : AppCompatDialogFragment() {
    private val listener: Listener
        get() = requireParentFragment() as Listener

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog = createConfirmCloseDialog(
        requireContext(), theme, onSaveAndClose = { listener.saveAndClose() },
        onDiscard = { listener.finish() }
    )

    companion object {
        private const val TAG = "confirmClose"

        fun show(fragment: Fragment) {
            val manager = fragment.childFragmentManager
            if (!manager.isStateSaved && manager.findFragmentByTag(TAG) == null) {
                ConfirmCloseDialogFragment().showNow(manager, TAG)
            }
        }
    }

    interface Listener {
        fun saveAndClose()
        fun finish()
    }
}

internal fun createConfirmCloseDialog(
    context: Context,
    theme: Int = 0,
    onSaveAndClose: () -> Unit,
    onDiscard: () -> Unit
): AlertDialog = MaterialAlertDialogBuilder(context, theme)
    .setMessage(R.string.text_editor_close_message)
    .setPositiveButton(R.string.text_editor_save_and_close) { _, _ -> onSaveAndClose() }
    .setNeutralButton(R.string.keep_editing, null)
    .setNegativeButton(R.string.discard) { _, _ -> onDiscard() }
    .create()
