/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.viewer.image

import android.app.Dialog
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.widget.doAfterTextChanged
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import com.google.android.material.textfield.TextInputLayout
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.ParcelableArgs
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs
import me.zhanghai.android.files.util.setOnEditorConfirmActionListener
import kotlinx.parcelize.Parcelize

/** Chooses the delay before moving to each next image. */
class ImageAutoScrollDialogFragment : AppCompatDialogFragment() {
    private val args by args<Args>()

    private var secondsLayout: TextInputLayout? = null
    private var secondsEdit: EditText? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val content = LayoutInflater.from(requireContext())
            .inflate(R.layout.image_auto_scroll_dialog, null) as NestedScrollView
        secondsLayout = content.findViewById(R.id.imageAutoScrollSecondsLayout)
        secondsEdit = content.findViewById<EditText>(R.id.imageAutoScrollSecondsEdit).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE
            setText(savedInstanceState?.getString(STATE_SECONDS) ?: args.intervalSeconds.toString())
            setSelection(text.length)
            setOnEditorConfirmActionListener { startAutoScroll() }
            doAfterTextChanged { secondsLayout?.error = null }
        }
        return com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext(), theme)
            .setTitle(R.string.image_auto_scroll_title)
            .setView(content)
            .setPositiveButton(R.string.image_auto_scroll_start, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
            .apply {
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { startAutoScroll() }
                }
            }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        secondsEdit?.let { outState.putString(STATE_SECONDS, it.text.toString()) }
        super.onSaveInstanceState(outState)
    }

    private fun startAutoScroll() {
        val seconds = ImageAutoScrollController.parseIntervalSeconds(
            secondsEdit?.text?.toString().orEmpty()
        )
        if (seconds == null) {
            secondsLayout?.error = getString(R.string.image_auto_scroll_invalid_interval)
            return
        }
        (parentFragment as? Listener)?.startImageAutoScroll(seconds) ?: return
        dismissAllowingStateLoss()
    }

    interface Listener {
        fun startImageAutoScroll(intervalSeconds: Int)
    }

    @Parcelize
    class Args(val intervalSeconds: Int) : ParcelableArgs

    companion object {
        private const val TAG = "image-auto-scroll"
        private const val STATE_SECONDS = "image-auto-scroll-seconds"

        internal fun show(parent: Fragment, intervalSeconds: Int) {
            val manager = parent.childFragmentManager
            if (manager.isStateSaved || manager.findFragmentByTag(TAG) != null) return
            ImageAutoScrollDialogFragment().putArgs(Args(intervalSeconds))
                .showNow(manager, TAG)
        }
    }
}
