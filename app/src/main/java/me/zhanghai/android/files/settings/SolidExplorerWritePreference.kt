package me.zhanghai.android.files.settings

import android.content.Context
import android.os.Build
import android.os.Parcelable
import android.util.AttributeSet
import androidx.appcompat.app.AlertDialog
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.IOException
import me.zhanghai.android.files.R
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.util.showToast

class SolidExplorerWritePreference(context: Context, attrs: AttributeSet?) :
    SwitchPreferenceCompat(context, attrs) {
    private val settings = SolidExplorerWriteSettings.get(context)

    init {
        isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
        isPersistent = false
        refresh()
        setOnPreferenceChangeListener { _, value ->
            if (value == true) {
                showWarning()
                false
            } else {
                save(false)
            }
        }
    }

    internal fun refresh() {
        isChecked = settings.isAllowed
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        super.onRestoreInstanceState(state)
        refresh()
    }

    private fun showWarning() {
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle(R.string.solid_explorer_write_title)
            .setMessage(R.string.solid_explorer_write_warning)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.solid_explorer_write_allow) { _, _ -> save(true) }
            .create()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dialog.window?.setHideOverlayWindows(true)
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        }
        dialog.show()
    }

    private fun save(allowed: Boolean): Boolean {
        return try {
            settings.setAllowed(allowed)
            refresh()
            true
        } catch (_: IOException) {
            context.showToast(R.string.solid_explorer_write_save_failed)
            false
        }
    }
}
