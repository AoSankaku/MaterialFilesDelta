/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.WindowManager
import com.google.android.material.textfield.TextInputEditText
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.SecureViews
import me.zhanghai.android.files.util.asFileNameOrNull
import me.zhanghai.android.files.cryptomator.isCryptomatorPath

abstract class FileNameDialogFragment : NameDialogFragment() {
    protected open val isVaultDialog: Boolean
        get() = (parentFragment as? FileListFragment)?.currentPath?.isCryptomatorPath == true

    private val lockListener = Runnable {
        binding.nameEdit.text.clear()
        dismissAllowingStateLoss()
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        super.onCreateDialog(savedInstanceState).apply {
            if (isVaultDialog) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                SecureViews.secure(binding.nameEdit)
                (binding.nameEdit as? FileNameEditText)?.isVaultName = true
                binding.root.isSaveFromParentEnabled = false
            }
        }

    override fun onStart() {
        super.onStart()
        if (isVaultDialog) {
            me.zhanghai.android.files.cryptomator.CryptomatorSessions.forApplication(
                requireActivity().application).addLockListener(lockListener)
        }
    }

    override fun onDestroy() {
        me.zhanghai.android.files.cryptomator.CryptomatorSessions.forApplication(
            requireActivity().application).removeLockListener(lockListener)
        super.onDestroy()
    }
    override val listener: Listener
        get() = super.listener as Listener

    override fun isNameValid(name: String): Boolean {
        if (!super.isNameValid(name)) {
            return false
        }
        if (name.isEmpty()) {
            binding.nameLayout.error = getString(R.string.file_name_error_empty)
            return false
        }
        if (name.asFileNameOrNull() == null) {
            binding.nameLayout.error = getString(R.string.file_name_error_invalid)
            return false
        }
        if (hasConflictingName(name)) {
            binding.nameLayout.error = getString(R.string.file_name_error_already_exists)
            return false
        }
        return true
    }

    protected open fun hasConflictingName(name: String): Boolean = listener.hasFileWithName(name)

    interface Listener : NameDialogFragment.Listener {
        fun hasFileWithName(name: String): Boolean
    }
}

class FileNameEditText(context: Context, attrs: AttributeSet?) : TextInputEditText(context, attrs) {
    internal var isVaultName = false

    override fun onTextContextMenuItem(id: Int): Boolean {
        if (isVaultName && (id == android.R.id.copy || id == android.R.id.cut ||
                id == android.R.id.shareText)) {
            return false
        }
        return super.onTextContextMenuItem(id)
    }
}
