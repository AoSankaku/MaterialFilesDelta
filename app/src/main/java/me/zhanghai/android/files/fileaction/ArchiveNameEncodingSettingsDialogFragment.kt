/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.app.Dialog
import android.os.Bundle
import android.os.Parcel
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import java8.nio.file.Path
import kotlinx.parcelize.Parceler
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListCache
import me.zhanghai.android.files.filelist.FileListFragment
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingPolicy
import me.zhanghai.android.files.provider.archive.archiveNameEncodingState
import me.zhanghai.android.files.provider.archive.archiveTryApplyNameEncoding
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import java.net.URI
import java8.nio.file.Paths

/** Lets the user change how one open ZIP decodes its entry names. */
class ArchiveNameEncodingSettingsDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private var selectedOption = OPTION_APP_DEFAULT

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        selectedOption = savedInstanceState?.getInt(STATE_SELECTED_OPTION)
            ?: optionFor(args.path.archiveNameEncodingState.policy)
        return MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.archive_name_encoding_settings_title)
            .setSingleChoiceItems(
                resources.getStringArray(R.array.archive_name_encoding_options), selectedOption
            ) { _, which -> selectedOption = which }
            .setPositiveButton(R.string.archive_name_encoding_apply, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .apply {
                setCanceledOnTouchOutside(false)
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { applySelection() }
                }
            }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_SELECTED_OPTION, selectedOption)
        super.onSaveInstanceState(outState)
    }

    private fun applySelection() {
        val parent = parentFragment as? FileListFragment
        if (parent?.canChangeArchiveNameEncoding(args.path) == false) {
            dismissAllowingStateLoss()
            return
        }
        val policy = when (selectedOption) {
            OPTION_AUTOMATIC -> ArchiveNameEncodingPolicy.AUTOMATIC
            OPTION_UTF8 -> ArchiveNameEncodingPolicy.explicit("UTF-8")
            OPTION_SHIFT_JIS -> ArchiveNameEncodingPolicy.explicit("windows-31j")
            OPTION_APP_DEFAULT -> ArchiveNameEncodingPolicy.APP_DEFAULT
            else -> return
        }
        val change = args.path.archiveTryApplyNameEncoding(policy, args.expectedRevision)
        if (change == null) {
            val busy = args.path.fileSystem.isOpen &&
                args.path.archiveNameEncodingState.revision == args.expectedRevision
            requireDialog().window?.decorView?.let { content ->
                Snackbar.make(
                    content, if (busy) R.string.archive_name_encoding_read_busy
                    else R.string.archive_name_encoding_choice_stale, Snackbar.LENGTH_LONG
                ).show()
            }
            if (!busy) dismissAllowingStateLoss()
            return
        }
        FileListCache.refresh(change.root)
        parent?.onArchiveNameEncodingApplied(change, restoreAutomaticDetectionOnUndo = true)
        dismissAllowingStateLoss()
    }

    private fun optionFor(policy: ArchiveNameEncodingPolicy): Int = when {
        !policy.hasDecision -> OPTION_AUTOMATIC
        policy.charsetName == null -> OPTION_APP_DEFAULT
        policy.charsetName.equals("UTF-8", ignoreCase = true) -> OPTION_UTF8
        policy.charsetName.equals("windows-31j", ignoreCase = true) -> OPTION_SHIFT_JIS
        else -> OPTION_UNSELECTED
    }

    companion object {
        private const val TAG = "archive-name-encoding-settings"
        private const val STATE_SELECTED_OPTION = "archive-name-encoding-settings-option"
        private const val OPTION_AUTOMATIC = 0
        private const val OPTION_UTF8 = 1
        private const val OPTION_SHIFT_JIS = 2
        private const val OPTION_APP_DEFAULT = 3
        private const val OPTION_UNSELECTED = -1

        internal fun show(fragment: Fragment, path: Path) {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved) return
            val tag = "$TAG:${path.toUri()}"
            if (manager.findFragmentByTag(tag) != null) return
            ArchiveNameEncodingSettingsDialogFragment().putArgs(
                Args(path, path.archiveNameEncodingState.revision)
            ).show(manager, tag)
        }
    }

    @Parcelize
    class Args(
        val path: @WriteWith<PathUriParceler> Path,
        val expectedRevision: Long
    ) : ParcelableArgs {
        object PathUriParceler : Parceler<Path> {
            override fun create(parcel: Parcel): Path = Paths.get(URI.create(parcel.readString()!!))

            override fun Path.write(parcel: Parcel, flags: Int) {
                parcel.writeString(toUri().toString())
            }
        }
    }
}
