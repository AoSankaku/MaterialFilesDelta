/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import me.zhanghai.android.files.filelist.FileListActivity

/** Minimal launcher gate kept independent from app settings and custom theming. */
class StartupActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val failure = StartupRecovery.failure(this)
        if (StartupRecovery.shouldRecover || failure != null) {
            startActivity(Intent(this, RecoveryActivity::class.java))
        } else {
            startActivity(createFileListIntent(intent, packageName))
        }
        finish()
    }

    companion object {
        internal fun createFileListIntent(source: Intent, packageName: String): Intent =
            Intent(source).setClassName(packageName, FileListActivity::class.java.name)
    }
}
