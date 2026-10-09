/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.sync

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.fragment.app.commit
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.databinding.SyncTaskActivityBinding

class SyncTaskActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return

        val binding = SyncTaskActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        if (taskId == null) title = getString(R.string.sync_create_task_title)
        if (savedInstanceState == null) {
            if (taskId == null) {
                supportFragmentManager.commit {
                    add(R.id.syncTaskContent, SyncTaskCreateFragment())
                }
            } else {
                title = getString(R.string.sync_title)
                supportFragmentManager.commit {
                    add(R.id.syncTaskContent, SyncTaskDetailFragment.newInstance(taskId))
                }
            }
        }
    }

    companion object {
        const val EXTRA_TASK_ID = "sync.taskId"

        fun createIntent(context: Context, taskId: String): Intent =
            Intent(context, SyncTaskActivity::class.java).putExtra(EXTRA_TASK_ID, taskId)
    }
}
