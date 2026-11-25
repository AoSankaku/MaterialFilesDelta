package me.zhanghai.android.files.settings

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import me.zhanghai.android.files.R
import me.zhanghai.android.files.cryptomator.VaultExitSettings
import me.zhanghai.android.files.util.showToast

class VaultExitResetPreference(context: Context, attrs: AttributeSet?) : Preference(context, attrs) {
    init {
        isVisible = Build.VERSION.SDK_INT >= 26
    }

    override fun onClick() {
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.vault_exit_reset_title)
            .setMessage(R.string.vault_exit_reset_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.vault_exit_reset_action) { _, _ ->
                val result = runCatching { VaultExitSettings(context).reset() }
                context.showToast(if (result.isSuccess) R.string.vault_exit_reset_done
                    else R.string.vault_exit_save_failed)
            }
            .show()
    }
}
