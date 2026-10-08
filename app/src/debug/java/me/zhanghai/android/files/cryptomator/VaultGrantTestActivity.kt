package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.content.Intent
import android.os.Bundle
import java8.nio.file.Path
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.util.extraPath

/** Debug-only fixture for tests of the document-provider adapter. */
class VaultGrantTestActivity : AppActivity() {
    companion object {
        private const val TREE_REQUEST = 701

        @JvmStatic
        fun createIntent(context: Context, parent: Path): Intent =
            Intent(context, VaultGrantTestActivity::class.java).apply { extraPath = parent }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if (isRecoveryRedirected) return
        val parent = intent.extraPath ?: return finish()
        try {
            startActivityForResult(LocalVaultAccess.pickerIntent(LocalVaultAccess.expectedTree(parent)), TREE_REQUEST)
        } catch (_: Exception) {
            finish()
        }
    }

    @Deprecated("Deprecated in Android")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != TREE_REQUEST) return
        try {
            if (resultCode == RESULT_OK && data != null) {
                val parent = intent.extraPath ?: return
                LocalVaultAccess.acceptGrant(this, LocalVaultAccess.expectedTree(parent), data)
            }
        } finally {
            finish()
        }
    }
}
