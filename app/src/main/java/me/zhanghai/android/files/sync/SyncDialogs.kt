/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.google.android.material.dialog.MaterialAlertDialogBuilder

internal fun MaterialAlertDialogBuilder.showWithLifecycle(owner: LifecycleOwner): AlertDialog =
    create().also { it.showWithLifecycle(owner) }

// These dialogs belong to a fragment's view, even though their window belongs to its activity.
// This helper owns the dismissal listener so dismissed dialogs release their lifecycle observer.
internal fun AlertDialog.showWithLifecycle(owner: LifecycleOwner) {
    val lifecycle = owner.lifecycle
    if (lifecycle.currentState == Lifecycle.State.DESTROYED) return
    val observer = object : DefaultLifecycleObserver {
        override fun onDestroy(owner: LifecycleOwner) {
            dismiss()
            lifecycle.removeObserver(this)
        }
    }
    setOnDismissListener { lifecycle.removeObserver(observer) }
    lifecycle.addObserver(observer)
    show()
}
