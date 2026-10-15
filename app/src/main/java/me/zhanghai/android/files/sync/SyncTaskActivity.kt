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
        updateTitle(taskId)
        if (savedInstanceState == null) {
            showTask(taskId)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isRecoveryRedirected) return
        val oldTaskId = getIntent().getStringExtra(EXTRA_TASK_ID)
        setIntent(intent)
        val taskId = intent.getStringExtra(EXTRA_TASK_ID)
        if (taskId == oldTaskId) return
        updateTitle(taskId)
        showTask(taskId)
    }

    private fun updateTitle(taskId: String?) {
        title = getString(if (taskId == null) R.string.sync_create_task_title else R.string.sync_title)
    }

    private fun showTask(taskId: String?) {
        supportFragmentManager.commit {
            replace(R.id.syncTaskContent, if (taskId == null) SyncTaskCreateFragment()
                else SyncTaskDetailFragment.newInstance(taskId))
        }
    }

    companion object {
        const val EXTRA_TASK_ID = "sync.taskId"

        fun createIntent(context: Context, taskId: String? = null): Intent =
            Intent(context, SyncTaskActivity::class.java).putExtra(EXTRA_TASK_ID, taskId)
                .reuseSyncActivity()
    }
}
