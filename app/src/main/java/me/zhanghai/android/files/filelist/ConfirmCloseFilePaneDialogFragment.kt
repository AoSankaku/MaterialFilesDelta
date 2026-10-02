/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AppCompatDialogFragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs

class ConfirmCloseFilePaneDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.file_pane_close_confirm_title)
            .setMessage(getString(R.string.file_pane_close_confirm_message_format, args.title))
            .setPositiveButton(R.string.file_pane_close) { _, _ ->
                (requireActivity() as FileListActivity).closePane(args.id)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

    companion object {
        fun show(id: Long, title: String, activity: FileListActivity) {
            val manager = activity.supportFragmentManager
            val tag = ConfirmCloseFilePaneDialogFragment::class.java.name
            if (!manager.isStateSaved && manager.findFragmentByTag(tag) == null) {
                ConfirmCloseFilePaneDialogFragment().putArgs(Args(id, title)).show(manager, tag)
            }
        }
    }

    @Parcelize
    class Args(val id: Long, val title: String) : ParcelableArgs
}
