/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image

import android.app.Dialog
import android.os.Bundle
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.trash.TrashManager
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.ParcelableParceler
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.show

class ConfirmDeleteDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private val listener: Listener
        get() = requireParentFragment() as Listener

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        return MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(if (args.trash) R.string.trash_move else R.string.trash_delete_permanently)
            .setMessage(if (args.trash) getString(R.string.trash_move_message_format, args.path.fileName)
                else getString(R.string.trash_permanent_single_message_format, args.path.fileName))
            .setPositiveButton(if (args.trash) R.string.trash_move else R.string.trash_delete_permanently) {
                _, _ -> listener.delete(args.path, args.trash)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .apply {
                if (args.trash) setNeutralButton(R.string.trash_delete_permanently) { _, _ ->
                    show(args.path, requireParentFragment(), permanently = true)
                }
            }
            .create()
    }

    companion object {
        fun show(path: Path, fragment: Fragment, permanently: Boolean = false) {
            ConfirmDeleteDialogFragment().putArgs(Args(path, !permanently && TrashManager.canTrash(path)))
                .show(fragment)
        }
    }

    @Parcelize
    class Args(val path: @WriteWith<ParcelableParceler> Path, val trash: Boolean) : ParcelableArgs

    interface Listener {
        fun delete(path: Path, trash: Boolean)
    }
}
