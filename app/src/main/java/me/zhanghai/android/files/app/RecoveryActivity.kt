/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.app

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import me.zhanghai.android.files.R
import me.zhanghai.android.files.compat.PreferenceManagerCompat
import me.zhanghai.android.files.settings.PreferenceRecovery

/** Isolated, framework-only recovery UI; deliberately avoids AppProvider and application settings. */
class RecoveryActivity : Activity() {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "StartupRecovery").apply { isDaemon = true }
    }
    private lateinit var retryButton: Button
    private lateinit var resetButton: Button
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.recovery_title)
        setContentView(createContent())
    }

    private fun createContent(): ScrollView {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        content.addView(TextView(this).apply {
            text = getString(R.string.recovery_summary)
            textSize = 18f
        }, matchWidthWrapHeight())

        val failure = RecoveryStore(this).readFailure()
        if (failure != null) {
            content.addView(TextView(this).apply {
                text = getString(R.string.recovery_diagnostic_title)
                textSize = 16f
                setPadding(0, dp(20), 0, dp(4))
            }, matchWidthWrapHeight())
            content.addView(Button(this).apply {
                text = getString(R.string.recovery_copy_error)
                setOnClickListener { copyFailure(failure) }
            }, matchWidthWrapHeight())
            content.addView(TextView(this).apply {
                text = failure
                setTextIsSelectable(true)
                textSize = 12f
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setBackgroundColor(0x14000000)
            }, matchWidthWrapHeight())
        }

        statusView = TextView(this).apply {
            setPadding(0, dp(16), 0, dp(8))
        }
        content.addView(statusView, matchWidthWrapHeight())
        retryButton = Button(this).apply {
            text = getString(R.string.recovery_retry)
            setOnClickListener { restart(resetBrowsingState = false) }
        }
        content.addView(retryButton, matchWidthWrapHeight())
        resetButton = Button(this).apply {
            text = getString(R.string.recovery_reset_browsing_state)
            setOnClickListener { restart(resetBrowsingState = true) }
        }
        content.addView(resetButton, matchWidthWrapHeight())
        return ScrollView(this).apply { addView(content) }
    }

    private fun copyFailure(failure: String) {
        val message = try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText(getString(R.string.recovery_diagnostic_title), failure)
            )
            R.string.recovery_error_copied
        } catch (_: RuntimeException) {
            R.string.recovery_copy_error_failed
        }
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun restart(resetBrowsingState: Boolean) {
        retryButton.isEnabled = false
        resetButton.isEnabled = false
        statusView.text = getString(R.string.recovery_waiting)
        val store = RecoveryStore(this)
        val operations = AndroidRecoveryRestartOperations(this, store)
        executor.execute {
            try {
                performRecoveryAction(operations, resetBrowsingState)
                runOnUiThread { finish() }
            } catch (_: Exception) {
                runOnUiThread {
                    statusView.text = getString(R.string.recovery_action_failed)
                    retryButton.isEnabled = true
                    resetButton.isEnabled = true
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

        private fun matchWidthWrapHeight() =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}

internal interface RecoveryRestartOperations {
    fun terminateMainProcessAndAwait()
    fun resetBrowsingState()
    fun clearFailure()
    fun launchStartup()
}

internal fun performRecoveryAction(
    operations: RecoveryRestartOperations,
    resetBrowsingState: Boolean
) {
    operations.terminateMainProcessAndAwait()
    if (resetBrowsingState) operations.resetBrowsingState()
    operations.clearFailure()
    operations.launchStartup()
}

/** Moves only the app-owned pane snapshots into a private recovery backup. */
internal fun quarantinePaneStateDirectories(
    noBackupFilesDir: File,
    cacheDir: File,
    backupDirectory: File
) {
    val noBackupRoot = noBackupFilesDir.canonicalFile
    if (!backupDirectory.exists() && !backupDirectory.mkdirs()) {
        throw IOException("Could not prepare recovery backup")
    }
    val backupRoot = backupDirectory.canonicalFile
    if (!backupRoot.path.startsWith(noBackupRoot.path + File.separator)) {
        throw IOException("Invalid recovery backup location")
    }
    val sources = listOf(
        File(noBackupFilesDir, PANE_STATE_DIRECTORY_NAME),
        File(cacheDir, PANE_STATE_DIRECTORY_NAME)
    )
    for ((index, source) in sources.withIndex()) {
        if (!source.exists()) continue
        val canonicalSource = source.canonicalFile
        val expectedParent = if (index == 0) noBackupFilesDir.canonicalFile else cacheDir.canonicalFile
        if (canonicalSource.name != PANE_STATE_DIRECTORY_NAME ||
            canonicalSource.parentFile != expectedParent) {
            throw IOException("Invalid pane state location")
        }
        val destination = File(backupRoot, if (index == 0) "no-backup-pane-state" else "cache-pane-state")
        if (destination.exists() || !canonicalSource.renameTo(destination)) {
            throw IOException("Could not preserve pane state")
        }
    }
}

private class AndroidRecoveryRestartOperations(
    private val context: Context,
    private val store: RecoveryStore,
    private val activityManager: ActivityManager =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager,
    private val now: () -> Long = SystemClock::uptimeMillis,
    private val sleep: (Long) -> Unit = SystemClock::sleep
) : RecoveryRestartOperations {
    override fun terminateMainProcessAndAwait() {
        val uid = context.applicationInfo.uid
        val mainProcessName = context.packageName
        val pids = runningAppProcesses()
            .filter { it.processName == mainProcessName && it.uid == uid && it.pid != Process.myPid() }
            .map { it.pid }
        pids.forEach(Process::killProcess)

        val deadline = now() + PROCESS_EXIT_TIMEOUT_MILLIS
        while (now() < deadline) {
            val remains = runningAppProcesses().any {
                it.processName == mainProcessName && it.uid == uid && it.pid in pids
            }
            if (!remains) return
            sleep(PROCESS_POLL_INTERVAL_MILLIS)
        }
        if (runningAppProcesses().any {
                it.processName == mainProcessName && it.uid == uid && it.pid in pids
            }) {
            throw IOException("Main process did not exit")
        }
    }

    override fun resetBrowsingState() {
        val backupRoot = File(
            File(context.noBackupFilesDir, RECOVERY_BACKUP_DIRECTORY), UUID.randomUUID().toString()
        )
        quarantinePaneStateDirectories(context.noBackupFilesDir, context.cacheDir, backupRoot)

        val preferencesName = PreferenceManagerCompat.getDefaultSharedPreferencesName(context)
        val preferences: SharedPreferences =
            context.getSharedPreferences(preferencesName, PreferenceManagerCompat.defaultSharedPreferencesMode)
        val defaultDirectoryKey = context.getString(R.string.pref_key_file_list_default_directory)
        val repaired = PreferenceRecovery.repair(
            context,
            preferences,
            preferencesName,
            defaultDirectoryKey,
            IllegalStateException("User requested browsing state reset")
        )
        if (!repaired) throw IOException("Could not reset default directory")
        store.recordRepair("browsing-state-reset")
    }

    override fun clearFailure() {
        store.clearFailure()
        if (store.readFailure() != null) throw IOException("Could not clear startup failure")
    }

    override fun launchStartup() {
        context.startActivity(
            Intent(context, StartupActivity::class.java)
                .setAction(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LAUNCHER)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
    }

    private fun runningAppProcesses(): List<ActivityManager.RunningAppProcessInfo> =
        activityManager.runningAppProcesses.orEmpty()

    companion object {
        private const val PROCESS_EXIT_TIMEOUT_MILLIS = 5_000L
        private const val PROCESS_POLL_INTERVAL_MILLIS = 50L
        private const val RECOVERY_BACKUP_DIRECTORY = "recovery-backups"
    }
}

private const val PANE_STATE_DIRECTORY_NAME = "file-pane-state"
