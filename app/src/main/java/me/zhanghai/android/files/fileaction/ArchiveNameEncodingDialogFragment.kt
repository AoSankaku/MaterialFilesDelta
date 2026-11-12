/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.os.Parcel
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.appcompat.app.AlertDialog
import com.google.android.material.snackbar.Snackbar
import androidx.fragment.app.Fragment
import me.zhanghai.android.files.filelist.FileListFragment
import java8.nio.file.Path
import java8.nio.file.Paths
import java.net.URI
import kotlinx.parcelize.Parceler
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListCache
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingPolicy
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.archiveNameEncodingState
import me.zhanghai.android.files.provider.archive.archiveTryApplyNameEncoding
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.databinding.ArchiveNameEncodingDialogBinding
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.RemoteCallback
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.getArgs
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.readParcelable
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class ArchiveNameEncodingDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private lateinit var binding: ArchiveNameEncodingDialogBinding
    private var notified = false
    private var requestListener: ((Boolean) -> Unit)? = null
    internal var requestToken: Long? = null
        private set

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val suggestion = ArchiveNameEncodingSuggestion(
            args.charsetName, args.originalName, args.repairedName
        )
        binding = ArchiveNameEncodingDialogBinding.inflate(LayoutInflater.from(context))
        binding.archiveNameEncodingBody.setText(R.string.archive_name_encoding_body)
        binding.archiveNameEncodingArchiveName.text = args.path.archiveFile.fileName.toString()
        binding.archiveNameEncodingCurrentName.text = suggestion.originalName
        binding.archiveNameEncodingRepairedName.text = suggestion.repairedName
        binding.archiveNameEncodingDetails.text = context.getString(
            R.string.archive_name_encoding_details_format, suggestion.charsetName
        )
        setDetailsExpanded(savedInstanceState?.getBoolean(STATE_DETAILS_EXPANDED) == true)

        return MaterialAlertDialogBuilder(context, theme)
            .setTitle(getTitle(context))
            .setView(binding.root)
            .setPositiveButton(R.string.archive_name_encoding_fix_open, null)
            .setNeutralButton(R.string.archive_name_encoding_keep, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish(false) }
            .create().apply {
                setCanceledOnTouchOutside(false)
                setOnShowListener {
                    retainStackedButtonActions(this)
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                        resolve(ArchiveNameEncodingPolicy.explicit(args.charsetName))
                    }
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        resolve(ArchiveNameEncodingPolicy.APP_DEFAULT)
                    }
                }
            }
    }

    private fun retainStackedButtonActions(dialog: AlertDialog) {
        val buttonPanel = dialog.findViewById<ViewGroup>(androidx.appcompat.R.id.buttonPanel) ?: return
        buttonPanel.post {
            val buttonBar = buttonPanel.getChildAt(0) as? LinearLayout ?: return@post
            if (buttonBar.orientation != LinearLayout.VERTICAL) return@post
            // AlertDialog may give its button ScrollView only the first button's minimum height,
            // clipping the remaining stacked actions behind a long but already scrollable body.
            // Keep the whole action area visible and let the custom body take the remaining space.
            buttonPanel.minimumHeight = buttonBar.measuredHeight
            buttonPanel.requestLayout()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (this::binding.isInitialized) {
            outState.putBoolean(
                STATE_DETAILS_EXPANDED,
                binding.archiveNameEncodingDetails.visibility == View.VISIBLE
            )
        }
        super.onSaveInstanceState(outState)
    }

    private fun setDetailsExpanded(expanded: Boolean) {
        binding.archiveNameEncodingDetails.visibility = if (expanded) View.VISIBLE else View.GONE
        binding.archiveNameEncodingDetailsToggle.setText(
            if (expanded) R.string.archive_name_encoding_details_hide
            else R.string.archive_name_encoding_details_show
        )
        binding.archiveNameEncodingDetailsToggle.setOnClickListener {
            setDetailsExpanded(binding.archiveNameEncodingDetails.visibility != View.VISIBLE)
        }
    }

    private fun resolve(policy: ArchiveNameEncodingPolicy) {
        val change = args.path.archiveTryApplyNameEncoding(policy, args.expectedRevision)
        if (change == null) {
            if (!args.path.fileSystem.isOpen) finish(false)
            else if (args.path.archiveNameEncodingState.revision != args.expectedRevision) {
                finish(args.path.archiveNameEncodingState.policy.hasDecision)
            } else {
                requireDialog().window?.decorView?.let {
                    Snackbar.make(it, R.string.archive_name_encoding_read_busy, Snackbar.LENGTH_LONG).show()
                }
            }
            return
        }
        FileListCache.refresh(change.root)
        (parentFragment as? FileListFragment)?.onArchiveNameEncodingApplied(
            change, restoreAutomaticDetectionOnUndo = false
        )
        finish(true)
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        finish(false)
    }

    fun onFinish() = notifyOnce(false)

    internal fun setRequestListener(token: Long, listener: (Boolean) -> Unit) {
        requestToken = token
        requestListener = listener
        notified = false
    }

    internal fun cancelRequest(token: Long) {
        if (requestToken != token || !isAdded) return
        finish(false)
    }

    private fun finish(accepted: Boolean) {
        if (isAdded) {
            if (args.finishActivity) activity?.finish() else dismissAllowingStateLoss()
        }
        notifyOnce(accepted)
    }

    private fun notifyOnce(accepted: Boolean) {
        if (notified) return
        notified = true
        (requestListener ?: args.listener)(accepted)
    }

    companion object {
        private const val TAG = "archive-name-encoding-dialog"
        private const val STATE_DETAILS_EXPANDED = "archive-name-encoding-details-expanded"

        internal fun showInline(
            fragment: Fragment,
            request: ArchiveNameEncodingRequiredException,
            requestToken: Long = 0,
            listener: (Boolean) -> Unit
        ): ArchiveNameEncodingDialogFragment? {
            val manager = fragment.childFragmentManager
            if (manager.isStateSaved) return null
            // A completion callback can immediately start a queued request for another archive,
            // while the old dialog's removal transaction is still pending.
            val tag = "$TAG:${request.path.toUri()}:${request.revision}"
            val existing = manager.findFragmentByTag(tag) as? ArchiveNameEncodingDialogFragment
            if (existing != null && !existing.notified && existing.args.path == request.path) {
                existing.setRequestListener(requestToken, listener)
                return existing
            }
            val suggestion = request.suggestion
            val dialog = ArchiveNameEncodingDialogFragment().putArgs(
                Args(request.path, suggestion.charsetName, suggestion.originalName,
                    suggestion.repairedName, listener, finishActivity = false,
                    expectedRevision = request.revision)
            )
            dialog.show(manager, tag)
            dialog.setRequestListener(requestToken, listener)
            return dialog
        }

        fun getTitle(context: Context): String = context.getString(R.string.archive_name_encoding_title)

        fun getMessage(
            path: Path, suggestion: ArchiveNameEncodingSuggestion, context: Context
        ): String = context.getString(
            R.string.archive_name_encoding_prompt_summary_format, path.archiveFile.fileName
        )
    }

    @Parcelize
    class Args(
        val path: @WriteWith<PathUriParceler> Path,
        val charsetName: String,
        val originalName: String,
        val repairedName: String,
        val listener: @WriteWith<ListenerParceler> (Boolean) -> Unit,
        val finishActivity: Boolean = true,
        val expectedRevision: Long = path.archiveNameEncodingState.revision
    ) : ParcelableArgs {
        // The canonical archive URI also preserves nested paths across activity boundaries.
        object PathUriParceler : Parceler<Path> {
            override fun create(parcel: Parcel): Path = Paths.get(URI.create(parcel.readString()!!))
            override fun Path.write(parcel: Parcel, flags: Int) {
                parcel.writeString(toUri().toString())
            }
        }

        object ListenerParceler : Parceler<(Boolean) -> Unit> {
            override fun create(parcel: Parcel): (Boolean) -> Unit =
                parcel.readParcelable<RemoteCallback>()!!.let { callback ->
                    { accepted -> callback.sendResult(Bundle().putArgs(Result(accepted))) }
                }

            override fun ((Boolean) -> Unit).write(parcel: Parcel, flags: Int) {
                parcel.writeParcelable(RemoteCallback { this(it.getArgs<Result>().accepted) }, flags)
            }

            @Parcelize
            private class Result(val accepted: Boolean) : ParcelableArgs
        }
    }
}
