/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.parcelize.Parcelize
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.ConfirmDeleteFilesDialogBinding
import me.zhanghai.android.files.trash.TrashManager
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.show

class ConfirmDeleteFilesDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private val listener: Listener
        get() = requireParentFragment() as Listener

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val files = args.files
        val trashFiles = args.trashFiles
        val message = when {
            trashFiles.isEmpty() -> if (files.size == 1)
                getString(R.string.trash_permanent_single_message_format, files.single().name)
                else getString(R.string.trash_permanent_message_format, files.size)
            trashFiles.size != files.size -> getString(R.string.trash_mixed_message_format,
                trashFiles.size, files.size - trashFiles.size)
            files.size == 1 -> getString(R.string.trash_move_message_format, files.single().name)
            else -> getString(R.string.trash_move_multiple_message_format, files.size)
        }
        val actionRes = when {
            trashFiles.isEmpty() -> R.string.trash_delete_permanently
            trashFiles.size == files.size -> R.string.trash_move
            else -> android.R.string.ok
        }
        val builder = MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(if (trashFiles.isEmpty()) R.string.trash_delete_permanently else R.string.trash_move)
        val binding = ConfirmDeleteFilesDialogBinding.inflate(LayoutInflater.from(builder.context))
        binding.deleteMessage.text = message
        binding.confirmButton.setText(actionRes)
        binding.confirmButton.setIconResource(if (trashFiles.isEmpty())
            R.drawable.delete_forever_icon_control_normal_24dp
            else R.drawable.delete_icon_control_normal_24dp)
        binding.confirmButton.setOnClickListener {
            listener.deleteFiles(files, trashFiles)
            dismiss()
        }
        binding.permanentButton.isVisible = trashFiles.isNotEmpty()
        binding.permanentButton.setOnClickListener {
            show(files, requireParentFragment(), permanently = true)
            dismiss()
        }
        binding.cancelButton.setOnClickListener { dismiss() }
        return builder.setView(binding.root).create()
    }

    companion object {
        fun show(files: FileItemSet, fragment: Fragment, permanently: Boolean = false) {
            val snapshot = fileItemSetOf().apply { addAll(files) }
            val trashFiles = if (permanently) fileItemSetOf() else
                snapshot.filterTo(fileItemSetOf()) { TrashManager.canTrash(it.path) }
            ConfirmDeleteFilesDialogFragment().putArgs(Args(snapshot, trashFiles)).show(fragment)
        }
    }

    @Parcelize
    class Args(val files: FileItemSet, val trashFiles: FileItemSet) : ParcelableArgs

    interface Listener {
        fun deleteFiles(files: FileItemSet, trashFiles: FileItemSet)
    }
}
