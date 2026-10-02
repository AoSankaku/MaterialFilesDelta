/*
 * Copyright (c) 2018 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.asFileNameOrNull
import me.zhanghai.android.files.cryptomator.isCryptomatorPath

abstract class FileNameDialogFragment : NameDialogFragment() {
    private val lockListener = Runnable {
        binding.nameEdit.text.clear()
        dismissAllowingStateLoss()
    }

    override fun onStart() {
        super.onStart()
        if ((parentFragment as? FileListFragment)?.currentPath?.isCryptomatorPath == true) {
            dialog?.window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
            binding.nameEdit.isSaveEnabled = false
            binding.root.isSaveFromParentEnabled = false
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
        val listener = listener
        if (listener.hasFileWithName(name)) {
            binding.nameLayout.error = getString(R.string.file_name_error_already_exists)
            return false
        }
        return true
    }

    interface Listener : NameDialogFragment.Listener {
        fun hasFileWithName(name: String): Boolean
    }
}
