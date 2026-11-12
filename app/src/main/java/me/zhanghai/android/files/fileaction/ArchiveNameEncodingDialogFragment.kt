/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.app.Dialog
import android.content.Context
import android.content.DialogInterface
import android.os.Bundle
import android.os.Parcel
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.fragment.app.Fragment
import java8.nio.file.Path
import java8.nio.file.Paths
import java.net.URI
import kotlinx.parcelize.Parceler
import kotlinx.parcelize.Parcelize
import kotlinx.parcelize.WriteWith
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListCache
import me.zhanghai.android.files.provider.archive.ArchiveNameEncodingRequiredException
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.archiveResolveNameEncoding
import me.zhanghai.android.files.provider.archive.archiver.ArchiveNameEncodingSuggestion
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.RemoteCallback
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.getArgs
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.readParcelable
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class ArchiveNameEncodingDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()
    private var notified = false
    private var requestListener: ((Boolean) -> Unit)? = null
    internal var requestToken: Long? = null
        private set

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(getTitle(requireContext()))
            .setMessage(getMessage(
                args.path,
                ArchiveNameEncodingSuggestion(args.charsetName, args.originalName, args.repairedName),
                requireContext()
            ))
            .setPositiveButton(R.string.archive_name_encoding_repair) { _, _ ->
                resolve(args.charsetName)
            }
            .setNeutralButton(R.string.archive_name_encoding_keep) { _, _ -> resolve(null) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish(false) }
            .create().apply { setCanceledOnTouchOutside(false) }

    private fun resolve(charsetName: String?) {
        args.path.archiveResolveNameEncoding(charsetName)
        FileListCache.refresh(args.path.root ?: args.path)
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
            val tag = "$TAG:${request.path.toUri()}"
            val existing = manager.findFragmentByTag(tag) as? ArchiveNameEncodingDialogFragment
            if (existing != null && !existing.notified && existing.args.path == request.path) {
                existing.setRequestListener(requestToken, listener)
                return existing
            }
            val suggestion = request.suggestion
            val dialog = ArchiveNameEncodingDialogFragment().putArgs(
                Args(request.path, suggestion.charsetName, suggestion.originalName,
                    suggestion.repairedName, listener, finishActivity = false)
            )
            dialog.show(manager, tag)
            dialog.setRequestListener(requestToken, listener)
            return dialog
        }

        fun getTitle(context: Context): String = context.getString(R.string.archive_name_encoding_title)

        fun getMessage(
            path: Path, suggestion: ArchiveNameEncodingSuggestion, context: Context
        ): String = context.getString(
            R.string.archive_name_encoding_message, path.archiveFile.fileName,
            suggestion.originalName, suggestion.repairedName
        )
    }

    @Parcelize
    class Args(
        val path: @WriteWith<PathUriParceler> Path,
        val charsetName: String,
        val originalName: String,
        val repairedName: String,
        val listener: @WriteWith<ListenerParceler> (Boolean) -> Unit,
        val finishActivity: Boolean = true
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
