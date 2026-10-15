/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.fragment.app.commit
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.databinding.SyncTaskActivityBinding

class SyncConflictActivity : AppActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (isRecoveryRedirected) return
        val binding = SyncTaskActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.sync_conflict_title)
        val id = intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID) ?: run { finish(); return }
        if (savedInstanceState == null) {
            supportFragmentManager.commit {
                add(R.id.syncTaskContent, SyncConflictFragment.newInstance(id))
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isRecoveryRedirected) return
        val oldTaskId = getIntent().getStringExtra(SyncTaskActivity.EXTRA_TASK_ID)
        setIntent(intent)
        val taskId = intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID) ?: run {
            finish()
            return
        }
        if (taskId == oldTaskId) return
        supportFragmentManager.commit {
            replace(R.id.syncTaskContent, SyncConflictFragment.newInstance(taskId))
        }
    }

    companion object {
        fun createIntent(context: Context, taskId: String): Intent =
            Intent(context, SyncConflictActivity::class.java)
                .putExtra(SyncTaskActivity.EXTRA_TASK_ID, taskId)
                .reuseSyncActivity()
    }
}
