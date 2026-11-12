/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.fileaction

import android.os.Bundle
import android.view.View
import androidx.fragment.app.commit
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.util.args
import me.zhanghai.android.files.util.putArgs

class ArchiveNameEncodingDialogActivity : AppActivity() {
    private val args by args<ArchiveNameEncodingDialogFragment.Args>()
    private lateinit var fragment: ArchiveNameEncodingDialogFragment

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return
        findViewById<View>(android.R.id.content)
        val tag = ArchiveNameEncodingDialogFragment::class.java.name
        if (savedInstanceState == null) {
            fragment = ArchiveNameEncodingDialogFragment().putArgs(args)
            supportFragmentManager.commit { add(fragment, tag) }
        } else {
            fragment = supportFragmentManager.findFragmentByTag(tag)
                as ArchiveNameEncodingDialogFragment
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!isRecoveryRedirected && isFinishing) fragment.onFinish()
    }
}
