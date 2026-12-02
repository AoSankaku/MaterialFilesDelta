/*
 * Copyright (c) 2019 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.text

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.fragment.app.commit
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.cryptomator.isCryptomatorContentPath
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.putArgs
import java8.nio.file.Path

class TextEditorActivity : AppActivity() {
    private lateinit var fragment: TextEditorFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return
        if (intent.extraPath?.isCryptomatorContentPath == true) {
            finish()
            return
        }

        // Calls ensureSubDecor().
        findViewById<View>(android.R.id.content)
        if (savedInstanceState == null) {
            fragment = TextEditorFragment().putArgs(TextEditorFragment.Args(intent))
            supportFragmentManager.commit { add(android.R.id.content, fragment) }
        } else {
            fragment = supportFragmentManager.findFragmentById(android.R.id.content)
                as TextEditorFragment
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        if (isRecoveryRedirected) return super.onSupportNavigateUp()
        if (fragment.onSupportNavigateUp()) {
            return true
        }
        return super.onSupportNavigateUp()
    }

    companion object {
        fun createIntent(context: Context, path: Path, mimeType: MimeType): Intent =
            Intent(context, TextEditorActivity::class.java)
                .setAction(Intent.ACTION_VIEW)
                .setType(mimeType.value)
                .apply { extraPath = path }
    }
}
