/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Activity
import android.app.Application
import android.app.NotificationManager
import android.app.PendingIntent
import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.os.Bundle
import android.text.Editable
import android.text.Selection
import android.text.Spannable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.DatePicker
import android.widget.TimePicker
import android.widget.TextView
import android.widget.Spinner
import androidx.core.widget.NestedScrollView
import androidx.core.view.ViewCompat
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputLayout
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.StartupRecovery
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.theme.custom.CustomThemeHelper
import me.zhanghai.android.files.theme.night.NightModeHelper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import java.util.UUID
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class SyncConflictUiTest {
    @Before fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        TestFileSystemProvider.install()
        if (FileSystemProvider.installedProviders().none { it.scheme.equals("dav", ignoreCase = true) }) {
            FileSystemProvider.installProvider(WebDavFileSystemProvider)
        }
        Class.forName("me.zhanghai.android.files.app.AppProviderKt").getDeclaredField("application")
            .apply { isAccessible = true }.set(null, application)
        StartupRecovery.initializeGate(application)
        CustomThemeHelper.initialize(application)
        NightModeHelper.initialize(application)
        shadowOf(application).grantPermissions("me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        resetSyncManager(reopen = true)
        SyncManager.initialize()
    }

    @After fun tearDown() { resetSyncManager(reopen = false) }

    @Test fun syncNavigationFactoriesAndProgressNotificationUseReusableSingleTopRoutes() {
        val application = RuntimeEnvironment.getApplication()
        val routedIntents = listOf(
            SyncActivity.createIntent(application),
            SyncTaskActivity.createIntent(application),
            SyncTaskActivity.createIntent(application, "task"),
            SyncConflictActivity.createIntent(application, "task"),
            SyncRecoveryActivity.createIntent(application, "task")
        )

        // Progress PendingIntents used to share this exact legacy key. Verify the new route is
        // distinct so FLAG_UPDATE_CURRENT cannot preserve an old launch's missing task flags.
        val legacy = PendingIntent.getActivity(application, 0,
            Intent(application, SyncActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = SyncNotifications.progress(application)
        val progressIntent = shadowOf(notification.contentIntent).savedIntent
        val allIntents = routedIntents + progressIntent
        val missingFlags = allIntents.mapIndexedNotNull { index, intent ->
            val required = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (intent.flags and required == required) null else "route[$index]=0x${intent.flags.toString(16)}"
        }
        val missingSingleTopActivities = listOf(
            SyncActivity::class.java,
            SyncTaskActivity::class.java,
            SyncConflictActivity::class.java,
            SyncRecoveryActivity::class.java
        ).mapNotNull { activityClass ->
            val info = application.packageManager.getActivityInfo(ComponentName(application, activityClass), 0)
            if (info.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP) null else activityClass.simpleName
        }

        assertTrue(
            "Robolectric checks route flags and direct intent delivery, not Android's real task stack; " +
                "missing flags=$missingFlags, missing singleTop=$missingSingleTopActivities, " +
                "legacyPendingIntentReused=${legacy == notification.contentIntent}",
            missingFlags.isEmpty() && missingSingleTopActivities.isEmpty() &&
                legacy != notification.contentIntent
        )
    }

    @Test fun sameTaskIntentKeepsTaskDetailFragmentAndUpdatesActivityIntent() {
        val id = saveTask("First task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val activity = controller.get()
            val originalFragment = taskFragment(activity)
            val incoming = SyncTaskActivity.createIntent(activity, id)

            deliverNewIntent(activity, incoming)
            activity.supportFragmentManager.executePendingTransactions()

            assertSame(originalFragment, taskFragment(activity))
            assertSame(incoming, activity.intent)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun differentTaskAndCreateIntentsReplaceTaskScreenContent() {
        val firstId = saveTask("First task")
        val secondId = saveTask("Second task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(
            RuntimeEnvironment.getApplication(), firstId))
        try {
            val activity = controller.get()
            val firstFragment = taskFragment(activity)

            val secondIntent = SyncTaskActivity.createIntent(activity, secondId)
            deliverNewIntent(activity, secondIntent)
            activity.supportFragmentManager.executePendingTransactions()
            val secondFragment = taskFragment(activity)
            assertNotSame(firstFragment, secondFragment)
            assertEquals(secondId, secondFragment.arguments?.getString("sync.taskId"))
            assertSame(secondIntent, activity.intent)

            val createIntent = Intent(activity, SyncTaskActivity::class.java)
            deliverNewIntent(activity, createIntent)
            activity.supportFragmentManager.executePendingTransactions()
            val createFragment = activity.supportFragmentManager.fragments
                .filterIsInstance<SyncTaskCreateFragment>().single()
            assertNotSame(secondFragment, createFragment)
            assertSame(createIntent, activity.intent)
            assertEquals(activity.getString(R.string.sync_create_task_title), activity.title)

            val returnIntent = SyncTaskActivity.createIntent(activity, firstId)
            deliverNewIntent(activity, returnIntent)
            activity.supportFragmentManager.executePendingTransactions()
            val returnedFragment = taskFragment(activity)
            assertNotSame(createFragment, returnedFragment)
            assertEquals(firstId, returnedFragment.arguments?.getString("sync.taskId"))
            assertSame(returnIntent, activity.intent)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun repeatedCreateIntentPreservesTheTaskNameDraft() {
        val controller = launchTaskActivity(Intent(RuntimeEnvironment.getApplication(), SyncTaskActivity::class.java))
        try {
            val activity = controller.get()
            val originalFragment = activity.supportFragmentManager.fragments
                .filterIsInstance<SyncTaskCreateFragment>().single()
            val draft = activity.findViewById<EditText>(R.id.taskNameEdit)
            draft.setText("Unsaved task name")
            val incoming = Intent(activity, SyncTaskActivity::class.java)

            deliverNewIntent(activity, incoming)
            activity.supportFragmentManager.executePendingTransactions()

            assertSame(originalFragment, activity.supportFragmentManager.fragments
                .filterIsInstance<SyncTaskCreateFragment>().single())
            assertEquals("Unsaved task name", draft.text.toString())
            assertSame(incoming, activity.intent)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "w360dp-h480dp-mdpi")
    fun taskDetailProgressUpdatePreservesScrolledSelectablePaths() {
        val id = saveTask("Task with long paths")
        val repository = taskRepository()
        val repeatedSegments = List(24) { "long-folder-name" }.joinToString("/")
        val leftUri = "file:///left/$repeatedSegments"
        val rightUri = "file:///right/$repeatedSegments"
        val initial = SyncScanProgress(
            stage = SyncScanStage.CHECKING,
            side = SyncSide.LEFT,
            completedEntries = 2,
            totalEntries = 24,
            checkedBytes = 200,
            totalBytes = 2400
        )
        repository.update(repository.get(id)!!.copy(
            task = repository.get(id)!!.task.copy(leftUri = leftUri, rightUri = rightUri),
            status = SyncStatus.SCANNING,
            scanProgress = initial,
            estimatedRemainingMillis = 60_000
        ))
        SyncManager.refresh()

        val controller = launchTaskActivity(SyncTaskActivity.createIntent(
            RuntimeEnvironment.getApplication(), id))
        try {
            controller.visible()
            val activity = controller.get()
            val decor = activity.window.decorView
            val density = activity.resources.displayMetrics.density
            val width = (360 * density).toInt()
            val height = (480 * density).toInt()
            val fragmentView = taskFragment(activity).requireView()
            val scroll = fragmentView as NestedScrollView
            scroll.isSmoothScrollingEnabled = false
            fun settleFrames() {
                repeat(40) {
                    shadowOf(Looper.getMainLooper()).idle()
                    decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                    decor.layout(0, 0, width, height)
                    decor.viewTreeObserver.dispatchOnPreDraw()
                    ShadowSystemClock.advanceBy(Duration.ofMillis(16))
                    scroll.computeScroll()
                }
            }
            settleFrames()
            val paths = activity.findViewById<TextView>(R.id.pathsText)
            val progress = activity.findViewById<TextView>(R.id.progressText)
            assertTrue("Selectable folder paths should receive focus", paths.requestFocus())
            val pathText = paths.text as Spannable
            Selection.setSelection(pathText, pathText.length - 1, pathText.length)

            // Settle selection's own pre-draw scroll request before applying the user's scroll.
            settleFrames()
            val child = scroll.getChildAt(0)
            scroll.scrollTo(0, (child.measuredHeight - scroll.height).coerceAtLeast(0))
            settleFrames()
            val scrollBefore = scroll.scrollY
            val selectionBefore = paths.selectionStart to paths.selectionEnd
            val progressBefore = progress.text.toString()
            assertTrue("Task detail must have enough content to scroll", scrollBefore > 0)
            assertTrue("The selected paths should be focused", paths.isFocused)

            var pathTextChanges = 0
            paths.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    pathTextChanges++
                }
                override fun afterTextChanged(s: Editable?) = Unit
            })

            val current = repository.get(id)!!
            repository.update(current.copy(
                completed = 3,
                total = 24,
                bytes = 300,
                totalBytes = 2400,
                scanProgress = initial.copy(completedEntries = 3, checkedBytes = 300),
                estimatedRemainingMillis = 120_000
            ))
            SyncManager.refresh()
            await { progress.text.toString() != progressBefore }
            settleFrames()

            val selectionAfter = paths.selectionStart to paths.selectionEnd
            val issues = buildList {
                if (pathTextChanges != 0) add("static paths text changed $pathTextChanges time(s)")
                if (selectionAfter != selectionBefore) add("selection $selectionBefore became $selectionAfter")
                if (!paths.isFocused) add("paths lost focus")
                if (scroll.scrollY != scrollBefore) add("scrollY $scrollBefore became ${scroll.scrollY}")
            }
            assertTrue(
                "A progress-only redraw must preserve the selected, scrolled folder paths: $issues",
                issues.isEmpty()
            )
            assertNotEquals("The visible progress should still update", progressBefore, progress.text.toString())
        } finally {
            controller.pause().stop().destroy()
            repository.remove(id)
            SyncManager.refresh()
        }
    }

    @Test fun filenameCollisionExplainsReasonAndRemedyOnTaskScreensInEnglish() {
        exerciseFilenameCollisionExplanation("Unicode", "_copy")
    }

    @Test @Config(qualifiers = "ja")
    fun filenameCollisionExplainsReasonAndRemedyOnTaskScreensInJapanese() {
        exerciseFilenameCollisionExplanation("濁点", "_別版")
    }

    private fun exerciseFilenameCollisionExplanation(reasonWord: String, renameExample: String) {
        val id = saveTask("Task with filename collision")
        val repository = taskRepository()
        val current = repository.get(id)!!
        repository.update(current.copy(status = SyncStatus.ERROR, detail = "ambiguous_unicode_name"))
        SyncManager.refresh()
        val detailController = launchTaskActivity(SyncTaskActivity.createIntent(
            RuntimeEnvironment.getApplication(), id))
        val status: String
        try {
            val activity = detailController.get()
            val help = activity.findViewById<TextView>(R.id.statusHelpText)
            assertEquals("Show the cause on the task screen without opening logs", View.VISIBLE,
                help.visibility)
            val text = help.text.toString()
            assertTrue(text, text.contains("Nextcloud") && text.contains(reasonWord) &&
                text.contains(renameExample))
            assertNotEquals(activity.getString(R.string.sync_error_help), text)
            status = activity.findViewById<TextView>(R.id.statusText).text.toString()
            assertNotEquals(activity.getString(R.string.sync_status_error), status)
        } finally {
            detailController.pause().stop().destroy()
        }

        val listController = Robolectric.buildActivity(SyncActivity::class.java,
            SyncActivity.createIntent(RuntimeEnvironment.getApplication())).create().start()
        try {
            val activity = listController.get()
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<MaterialSwitch>(R.id.backgroundSwitch).showText = false
            activity.findViewById<MaterialSwitch>(R.id.blockMobileTwoWaySwitch).showText = false
            listController.resume()
            activity.supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            val tasks = activity.findViewById<View>(R.id.tasksContainer)
            assertTrue("The task list must also name the specific failure", descendants(tasks)
                .filterIsInstance<TextView>().any { it.id == R.id.statusText && it.text.toString() == status })
        } finally {
            listController.pause().stop().destroy()
        }
    }

    @Test fun taskDetailIntervalCanChangeWhileScanningAndSyncing() {
        val id = saveTask("Editable task")
        val otherId = saveTask("Other task")
        val repository = taskRepository()
        val other = repository.get(otherId)!!
        for (status in listOf(SyncStatus.SCANNING, SyncStatus.SYNCING)) {
            val initial = repository.get(id)!!.copy(
                task = repository.get(id)!!.task.copy(intervalMinutes = 30),
                status = status, completed = 2, total = 10, bytes = 20, totalBytes = 100,
                lastRunMillis = 1234,
                scanProgress = if (status == SyncStatus.SCANNING)
                    SyncScanProgress(SyncScanStage.CHECKING, SyncSide.LEFT,
                        completedEntries = 2, totalEntries = 10) else null
            )
            repository.update(initial)
            SyncManager.refresh()
            val controller = launchTaskActivity(SyncTaskActivity.createIntent(
                RuntimeEnvironment.getApplication(), id))
            var dialog: AlertDialog? = null
            try {
                val activity = controller.get()
                val button = intervalButton(activity)
                assertTrue("Interval editing should remain available during $status", button.isEnabled)
                button.performClick()
                dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
                assertEquals(10, dialog.listView.count)
                assertEquals("The current interval should be selected", 1,
                    dialog.listView.checkedItemPosition)

                val progressed = initial.copy(completed = 3, bytes = 30,
                    scanProgress = initial.scanProgress?.copy(completedEntries = 3))
                repository.update(progressed)
                SyncManager.refresh()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Progress updates must leave the interval dialog open", dialog.isShowing)
                val choices = dialog.listView
                choices.performItemClick(choices.adapter.getView(3, null, choices), 3,
                    choices.adapter.getItemId(3))
                await { button.text.contains(activity.getString(R.string.sync_interval_2_hours)) }

                assertEquals(progressed.copy(task = progressed.task.copy(intervalMinutes = 120)),
                    repository.get(id))
                assertEquals("Changing one task must not change another", other, repository.get(otherId))
                assertFalse(dialog.isShowing)
                // Interval values now live in the editable schedule row, apart from folder mode.
                assertTrue(button.text.contains(activity.getString(R.string.sync_interval_2_hours)))
                button.performClick()
                dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
                assertEquals(3, dialog.listView.checkedItemPosition)
            } finally {
                dialog?.dismiss()
                controller.pause().stop().destroy()
            }
        }
    }

    @Test fun taskDetailIntervalCancelKeepsCurrentSetting() {
        val id = saveTask("Disabled scheduled task")
        val repository = taskRepository()
        val original = repository.get(id)!!.let {
            it.copy(task = it.task.copy(enabled = false, intervalMinutes = 360))
        }
        repository.update(original)
        SyncManager.refresh()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(
            RuntimeEnvironment.getApplication(), id))
        var dialog: AlertDialog? = null
        try {
            val activity = controller.get()
            val button = intervalButton(activity)
            assertTrue("A task need not be enabled to edit its interval", button.isEnabled)
            button.performClick()
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(4, dialog.listView.checkedItemPosition)
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(dialog.isShowing)
            assertEquals(original, repository.get(id))
            assertEquals(original, SyncManager.records.value.single { it.task.id == id })
        } finally {
            dialog?.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun manualOnlyIntervalIsSelectableDuringScanningInEnglish() {
        assertManualOnlyInterval("None (manual sync only)")
    }

    @Test @Config(qualifiers = "ja")
    fun manualOnlyIntervalIsSelectableDuringScanningInJapanese() {
        assertManualOnlyInterval("なし（手動同期のみ）")
    }

    private fun assertManualOnlyInterval(label: String) {
        val id = saveTask("Manual-only task")
        val repository = taskRepository()
        val initial = repository.get(id)!!.copy(status = SyncStatus.SCANNING,
            scanProgress = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.LEFT,
                completedEntries = 2, totalEntries = 10))
        repository.update(initial)
        SyncManager.refresh()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        var dialog: AlertDialog? = null
        try {
            val activity = controller.get()
            intervalButton(activity).performClick()
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            val choices = dialog.listView
            val position = (0 until choices.count).firstOrNull { choices.adapter.getItem(it).toString() == label }
            assertNotNull("The interval editor must offer $label", position)
            val index = position!!
            choices.performItemClick(choices.adapter.getView(index, null, choices), index,
                choices.adapter.getItemId(index))
            await { intervalButton(activity).text.contains(label) }
            assertEquals(initial.copy(task = initial.task.copy(intervalMinutes = 0)), repository.get(id))
            assertTrue(intervalButton(activity).text.contains(label))
            intervalButton(activity).performClick()
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(index, dialog.listView.checkedItemPosition)
        } finally {
            dialog?.dismiss()
            controller.pause().stop().destroy()
        }
        assertTaskListIntervalLabel(label)
    }

    private fun assertTaskListIntervalLabel(label: String) {
        val listController = Robolectric.buildActivity(SyncActivity::class.java).create().start()
        try {
            val activity = listController.get()
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<MaterialSwitch>(R.id.backgroundSwitch).showText = false
            activity.findViewById<MaterialSwitch>(R.id.blockMobileTwoWaySwitch).showText = false
            listController.resume()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(descendants(activity.findViewById(R.id.tasksContainer)).filterIsInstance<TextView>()
                .any { it.id == R.id.modeText && it.text.contains(label) })
        } finally {
            listController.pause().stop().destroy()
        }
    }

    @Test fun creatingManualOnlyTaskKeepsTheDefaultIntervalAndSavesManualSelection() {
        SyncDavTestServer().use { dav ->
            val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication()))
            try {
                val activity = controller.get()
                val fragment = activity.supportFragmentManager.fragments.filterIsInstance<SyncTaskCreateFragment>().single()
                for ((name, path) in listOf("leftPath" to dav.leftPath, "rightPath" to dav.rightPath)) {
                    SyncTaskCreateFragment::class.java.getDeclaredField(name).apply { isAccessible = true }
                        .set(fragment, path)
                }
                val spinner = activity.findViewById<Spinner>(R.id.intervalSpinner)
                assertEquals("Every 15 minutes", spinner.selectedItem.toString())
                val position = (0 until spinner.count)
                    .firstOrNull { spinner.getItemAtPosition(it).toString() == "None (manual sync only)" }
                assertNotNull(position)
                spinner.setSelection(position!!)
                activity.findViewById<EditText>(R.id.taskNameEdit).setText("New manual-only task")
                activity.findViewById<View>(R.id.saveTaskButton).performClick()
                await { SyncManager.records.value.any { it.task.name == "New manual-only task" } }
                assertEquals(0, SyncManager.records.value.single { it.task.name == "New manual-only task" }
                    .task.intervalMinutes)
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    private fun intervalButton(activity: SyncTaskActivity): MaterialButton {
        val title = activity.getString(R.string.sync_interval_title)
        val button = descendants(taskFragment(activity).requireView())
            .filterIsInstance<MaterialButton>().firstOrNull { it.text.startsWith(title) }
        assertNotNull("An existing task must expose its interval editor", button)
        return button!!
    }

    @Test fun syncLogOpensTheLatestRunWithoutOldFailuresOrRoutineFileNoise() {
        assertLatestSyncLogSummary()
    }

    @Test @Config(qualifiers = "ja")
    fun syncLogOpensTheLatestRunWithoutOldFailuresOrRoutineFileNoiseInJapanese() {
        assertLatestSyncLogSummary()
    }

    private fun assertLatestSyncLogSummary() {
        val id = saveLogHistory()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            controller.get().findViewById<View>(R.id.logsButton).performClick()
            await { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()!!
            layout(dialog.window!!.decorView)
            val visibleText = descendants(dialog.window!!.decorView).filterIsInstance<TextView>()
                .filter { it.isShown }.joinToString("\n") { it.text }
            assertTrue("Show the current problem immediately: $visibleText", visibleText.contains("current-problem.txt"))
            assertFalse("Do not mix an old failure into the latest run: $visibleText", visibleText.contains("old-problem.txt"))
            assertFalse("Keep routine file operations behind a details disclosure: $visibleText", visibleText.contains("routine-file-"))
        } finally {
            org.robolectric.shadows.ShadowDialog.getLatestDialog()?.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun syncLogHistorySelectionAndDetailsSurviveRecreationAndCopyOnlyTheChosenRun() {
        val application = RuntimeEnvironment.getApplication()
        val id = saveLogHistory()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(application, id))
        try {
            val root = openSyncLog(controller.get())
            root.findViewById<View>(R.id.logsRunButton).performClick()
            val choices = latestSyncDialog()
            choices.listView.performItemClick(choices.listView.getChildAt(1), 1, 1)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(visibleLogText(root).contains("old-problem.txt"))
            assertFalse(visibleLogText(root).contains("current-problem.txt"))
            val disclosure = root.findViewById<View>(R.id.logsDetailsButton)
            val collapsedDescription = ViewCompat.getStateDescription(disclosure)
            disclosure.performClick()
            val expandedDescription = ViewCompat.getStateDescription(disclosure)
            assertNotEquals(collapsedDescription, expandedDescription)
            val expandedCount = root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.logsList)
                .adapter!!.itemCount
            controller.recreate()
            val dialogFragment = taskFragment(controller.get()).childFragmentManager.fragments
                .filterIsInstance<SyncLogsDialogFragment>().single()
            val recreatedRoot = dialogFragment.requireView()
            await { recreatedRoot.findViewById<View>(R.id.logsRunButton).isEnabled }
            layout(dialogFragment.requireDialog().window!!.decorView)
            assertTrue(recreatedRoot.findViewById<TextView>(R.id.logsRunButton).text.contains("old-run"))
            assertEquals(expandedDescription, ViewCompat.getStateDescription(
                recreatedRoot.findViewById(R.id.logsDetailsButton)))
            assertEquals(expandedCount, recreatedRoot.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.logsList)
                .adapter!!.itemCount)
            val toolbar = descendants(recreatedRoot).filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
            toolbar.menu.performIdentifierAction(R.id.sync_logs_copy_run, 0)
            val clipboard = application.getSystemService(android.content.ClipboardManager::class.java)
            val runText = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertTrue(runText.contains("old-problem.txt"))
            assertFalse(runText.contains("current-problem.txt"))
            toolbar.menu.performIdentifierAction(R.id.sync_logs_copy_all, 0)
            val allText = clipboard.primaryClip!!.getItemAt(0).text.toString()
            assertTrue(allText.contains("old-problem.txt") && allText.contains("current-problem.txt"))
            taskRepository().appendLogs(id, listOf(
                SyncLog(System.currentTimeMillis() + 100, "STARTED", "", SyncLogData.encode("run" to "third-run")),
                SyncLog(System.currentTimeMillis() + 101, "COMPLETE", "", SyncLogData.encode("run" to "third-run"))))
            toolbar.menu.performIdentifierAction(R.id.sync_logs_refresh, 0)
            await { recreatedRoot.findViewById<View>(R.id.logsRunButton).isEnabled }
            recreatedRoot.findViewById<View>(R.id.logsRunButton).performClick()
            val refreshedChoices = latestSyncDialog()
            assertEquals(3, refreshedChoices.listView.count)
            assertEquals("Refresh must preserve the selected older execution", 2,
                refreshedChoices.listView.checkedItemPosition)
            refreshedChoices.dismiss()
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun syncLogShowsExplicitErrorLabelAndExpandsRoutineEventsOnDemand() {
        val id = saveLogHistory()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val root = openSyncLog(controller.get())
            assertEquals(controller.get().getString(R.string.sync_logs_title), descendants(root)
                .filterIsInstance<androidx.appcompat.widget.Toolbar>().single().title.toString())
            val list = root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.logsList)
            val issueCount = list.adapter!!.itemCount
            val badge = descendants(list).filterIsInstance<TextView>().first { it.id == R.id.logSeverityText }
            val body = descendants(list).filterIsInstance<TextView>().first { it.id == R.id.logBodyText }
            assertTrue("Errors need an explicit label as well as color", badge.text.isNotBlank())
            assertNotEquals("Error labels must differ from ordinary text", body.currentTextColor, badge.currentTextColor)
            root.findViewById<View>(R.id.logsDetailsButton).performClick()
            layout(root)
            assertTrue("Detailed mode must retain every event in the selected run", list.adapter!!.itemCount > issueCount + 30)
            list.scrollToPosition(4)
            layout(root)
            assertTrue(visibleLogText(root).contains("routine-file-"))
            root.findViewById<View>(R.id.logsDetailsButton).performClick()
            layout(root)
            assertEquals(issueCount, list.adapter!!.itemCount)
            assertFalse(visibleLogText(root).contains("routine-file-"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun syncLogClearRequiresConfirmationAndEmptyStateKeepsControlsUsable() {
        val id = saveLogHistory()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val root = openSyncLog(controller.get())
            val toolbar = descendants(root).filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
            toolbar.menu.performIdentifierAction(R.id.sync_logs_clear, 0)
            latestSyncDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertTrue(taskRepository().logs(id).isNotEmpty())
            toolbar.menu.performIdentifierAction(R.id.sync_logs_clear, 0)
            latestSyncDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { taskRepository().logs(id).isEmpty() }
            await { visibleLogText(root).contains(controller.get().getString(R.string.sync_logs_empty)) }
            assertEquals(0, root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.logsList).adapter!!.itemCount)
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(qualifiers = "night")
    fun syncLogSupportsLegacyMaterialThemeAtNight() {
        syncLogSupportsLegacyMaterialThemeForWarningAndInformationRows()
    }

    @Test fun syncLogSupportsLegacyMaterialThemeForWarningAndInformationRows() {
        val material3 = me.zhanghai.android.files.settings.Settings.MATERIAL_DESIGN_3
        val previous = material3.value ?: true
        material3.putValue(false)
        shadowOf(Looper.getMainLooper()).idle()
        val id = saveLogHistory()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val root = openSyncLog(controller.get())
            val unresolved = android.util.TypedValue()
            assertFalse("Exercise a theme without Material 3 tertiary attributes", root.context.theme.resolveAttribute(
                com.google.android.material.R.attr.colorTertiary, unresolved, true))
            assertTrue(root.findViewById<TextView>(R.id.logsSeverityText).text.isNotBlank())
            root.findViewById<View>(R.id.logsDetailsButton).performClick()
            layout(root)
            val firstRow = root.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.logsList).getChildAt(0)
            assertNotNull(firstRow)
            assertTrue(firstRow.findViewById<TextView>(R.id.logSeverityText).text.isNotBlank())
        } finally {
            controller.pause().stop().destroy()
            material3.putValue(previous)
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun syncLogStaysOpenForTheSameTaskAndClosesWhenAnotherTaskReplacesIt() {
        val application = RuntimeEnvironment.getApplication()
        val id = saveLogHistory()
        val otherId = saveTask("Another task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(application, id))
        try {
            val logsButton = controller.get().findViewById<View>(R.id.logsButton)
            logsButton.performClick()
            logsButton.performClick()
            openSyncLog(controller.get())
            assertEquals("Repeated taps must reuse a single log viewer", 1,
                taskFragment(controller.get()).childFragmentManager.fragments
                    .filterIsInstance<SyncLogsDialogFragment>().size)
            val fragment = taskFragment(controller.get()).childFragmentManager.fragments
                .filterIsInstance<SyncLogsDialogFragment>().single()
            val dialog = fragment.requireDialog()
            deliverNewIntent(controller.get(), SyncTaskActivity.createIntent(application, id))
            controller.get().supportFragmentManager.executePendingTransactions()
            assertTrue(dialog.isShowing)
            deliverNewIntent(controller.get(), SyncTaskActivity.createIntent(application, otherId))
            controller.get().supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse("A log must not outlive the task that owns it", dialog.isShowing)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun syncLogCopyBoundsLongRunsAndRetainsTheNewestFailure() {
        val application = RuntimeEnvironment.getApplication()
        val id = saveTask("Long log")
        val now = System.currentTimeMillis()
        val runDetails = SyncLogData.encode("run" to "long-run")
        taskRepository().appendLogs(id, buildList {
            add(SyncLog(now, "STARTED", "", runDetails))
            repeat(180) { add(SyncLog(now + it + 1, "OPERATION", "x".repeat(900) + "/file-$it.txt", runDetails)) }
            add(SyncLog(now + 182, "FAILURE", "newest-problem.txt", runDetails))
            add(SyncLog(now + 183, "ERROR", "", runDetails))
        })
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(application, id))
        try {
            val root = openSyncLog(controller.get())
            val toolbar = descendants(root).filterIsInstance<androidx.appcompat.widget.Toolbar>().single()
            toolbar.menu.performIdentifierAction(R.id.sync_logs_copy_run, 0)
            val text = application.getSystemService(android.content.ClipboardManager::class.java)
                .primaryClip!!.getItemAt(0).text.toString()
            assertTrue(text.length <= 100_000)
            assertTrue(text.contains(application.getString(R.string.sync_logs_copy_truncated)))
            assertTrue(text.contains("newest-problem.txt"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(qualifiers = "ja-w320dp-h640dp-mdpi", fontScale = 2f)
    fun syncLogKeepsItsEventListAndControlsReachableAtLargeFontScale() {
        val id = saveLogHistory()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val root = openSyncLog(controller.get())
            root.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 320, 640)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("The event list must remain scrollable with large text",
                root.findViewById<View>(R.id.logsList).height >= 48)
            for (viewId in listOf(R.id.logsRunButton, R.id.logsDetailsButton)) {
                val button = root.findViewById<TextView>(viewId)
                assertTrue(button.isShown && button.isEnabled)
                assertTrue(button.height >= 48)
                val textLayout = button.layout
                assertNotNull(textLayout)
                assertTrue((0 until textLayout.lineCount).all { textLayout.getEllipsisCount(it) == 0 })
                assertTrue("All lines must fit the control", textLayout.height <=
                    button.height - button.compoundPaddingTop - button.compoundPaddingBottom)
            }
        } finally { controller.pause().stop().destroy() }
    }

    private fun saveLogHistory(): String {
        val id = saveTask("Log overview")
        val now = System.currentTimeMillis()
        fun entry(offset: Long, event: String, run: String, path: String = "", reason: String = "") =
            SyncLog(now + offset, event, path, SyncLogData.encode("run" to run,
                "trigger" to "manual", "mode" to "TWO_WAY", "reason" to reason))
        taskRepository().appendLogs(id, buildList {
            add(entry(0, "STARTED", "old-run"))
            add(entry(1, "FAILURE", "old-run", "old-problem.txt", "timeout"))
            add(entry(2, "ERROR", "old-run", reason = "io_error"))
            add(entry(3, "STARTED", "new-run"))
            repeat(40) { add(entry(4L + it, "OPERATION", "new-run", "routine-file-$it.txt")) }
            add(entry(44, "FAILURE", "new-run", "current-problem.txt", "connection"))
            add(entry(45, "PAUSED", "new-run", reason = "recovery_required"))
        })
        return id
    }

    private fun openSyncLog(activity: SyncTaskActivity): View {
        activity.findViewById<View>(R.id.logsButton).performClick()
        activity.supportFragmentManager.executePendingTransactions()
        val children = taskFragment(activity).childFragmentManager
        await { children.executePendingTransactions()
            children.fragments.filterIsInstance<SyncLogsDialogFragment>().singleOrNull()?.view
                ?.findViewById<View>(R.id.logsRunButton)?.isEnabled == true }
        val fragment = children.fragments.filterIsInstance<SyncLogsDialogFragment>().single()
        layout(fragment.requireDialog().window!!.decorView)
        return fragment.requireView()
    }

    private fun visibleLogText(root: View): String = descendants(root).filterIsInstance<TextView>()
        .filter { it.isShown }.joinToString("\n") { it.text }

    @Test fun disabledSchedulingDoesNotReplaceTheLastSyncStatusInEnglish() {
        assertDisabledSchedulingResult()
    }

    @Test @Config(qualifiers = "ja")
    fun disabledSchedulingDoesNotReplaceTheLastSyncStatusInJapanese() {
        assertDisabledSchedulingResult()
    }

    private fun assertDisabledSchedulingResult() {
        val context = RuntimeEnvironment.getApplication()
        val completedLabel = context.getString(R.string.sync_status_complete)
        val pausedLabel = context.getString(R.string.sync_status_paused)
        val errorLabel = context.getString(R.string.sync_status_error)
        val id = saveTask("Result stays visible")
        val repository = taskRepository()
        for ((status, detail, expected) in listOf(
                Triple(SyncStatus.COMPLETE, "", completedLabel),
                Triple(SyncStatus.ERROR, "io_error", errorLabel),
                Triple(SyncStatus.PAUSED, "user_pause", pausedLabel))) {
            repository.update(repository.get(id)!!.copy(task = repository.get(id)!!.task.copy(enabled = true),
                status = status, detail = detail, lastRunMillis = 1_792_118_400_000L))
            SyncManager.refresh()
            SyncManager.setTaskEnabled(id, false)
            val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
            try {
                val text = controller.get().findViewById<TextView>(R.id.statusText).text.toString()
                assertTrue("Expected $expected while scheduling is disabled, got $text", text.contains(expected))
                assertTrue(controller.get().findViewById<TextView>(R.id.scheduleStateText).text
                    .contains(context.getString(R.string.sync_status_schedule_off)))
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun taskDetailShowsOnePrimaryActionForEveryRunState() {
        val id = saveTask("One clear action")
        val repository = taskRepository()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val activity = controller.get()
            val cases = listOf(
                Triple(SyncStatus.IDLE, "", R.string.sync_now),
                Triple(SyncStatus.COMPLETE, "", R.string.sync_now),
                Triple(SyncStatus.ERROR, "io_error", R.string.sync_now),
                Triple(SyncStatus.SCANNING, "", R.string.sync_pause),
                Triple(SyncStatus.SYNCING, "", R.string.sync_pause),
                Triple(SyncStatus.PAUSED, "user_pause", R.string.sync_resume),
                Triple(SyncStatus.PAUSED, "recovery_required", R.string.sync_recovery_open),
                Triple(SyncStatus.CONFLICT, "", R.string.sync_review_conflicts),
                Triple(SyncStatus.DELETION_REVIEW, "", R.string.sync_review_deletions)
            )
            for ((status, detail, label) in cases) {
                repository.update(repository.get(id)!!.copy(status = status, detail = detail))
                SyncManager.refresh()
                shadowOf(Looper.getMainLooper()).idle()
                val buttons = listOf(R.id.syncNowButton, R.id.pauseButton)
                    .map { activity.findViewById<MaterialButton>(it) }
                val visible = buttons.filter { it.visibility == View.VISIBLE }
                assertEquals("$status/$detail should have one primary action", 1, visible.size)
                assertEquals(activity.getString(label), visible.single().text.toString())
                assertTrue(activity.findViewById<MaterialButton>(R.id.logsButton).visibility == View.VISIBLE)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun advancedTaskSettingsStayExpandedAcrossProgressAndRecreation() {
        val id = saveTask("Advanced settings")
        val repository = taskRepository()
        repository.update(repository.get(id)!!.copy(status = SyncStatus.SCANNING, completed = 2, total = 10))
        SyncManager.refresh()
        val intent = SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id)
        var controller = launchTaskActivity(intent)
        try {
            controller.visible()
            var activity = controller.get()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.advancedSettingsContent).visibility)
            activity.findViewById<View>(R.id.advancedSettingsButton).performClick()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.advancedSettingsContent).visibility)
            assertFalse(androidx.core.view.ViewCompat.getStateDescription(
                activity.findViewById(R.id.advancedSettingsButton)).isNullOrBlank())
            repository.update(repository.get(id)!!.copy(completed = 3))
            SyncManager.refresh()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.advancedSettingsContent).visibility)
            assertTrue(activity.findViewById<View>(R.id.intervalButton).isEnabled)
            assertTrue(activity.findViewById<View>(R.id.scheduleAnchorButton).isEnabled)
            assertFalse(activity.findViewById<View>(R.id.clearComparisonCacheButton).isEnabled)
            val state = Bundle()
            controller.saveInstanceState(state).pause().stop().destroy()
            controller = launchTaskActivity(intent, state)
            controller.visible()
            activity = controller.get()
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.advancedSettingsContent).visibility)
            for (control in listOf(R.id.backgroundOverrideButton, R.id.mobileOverrideButton,
                    R.id.loggingSwitch, R.id.clearComparisonCacheButton, R.id.removeButton)) {
                assertTrue("Advanced control $control remains reachable",
                    activity.findViewById<View>(control).isShown)
            }
            for (control in listOf(R.id.backgroundOverrideButton, R.id.mobileOverrideButton)) {
                activity.findViewById<View>(control).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(latestSyncDialog().isShowing)
                latestSyncDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
            }
            val logging = activity.findViewById<MaterialSwitch>(R.id.loggingSwitch)
            logging.performClick()
            assertFalse(repository.get(id)!!.task.logEnabled)
            logging.performClick()
            assertTrue(repository.get(id)!!.task.logEnabled)
            repository.update(repository.get(id)!!.copy(status = SyncStatus.COMPLETE))
            SyncManager.refresh()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<View>(R.id.clearComparisonCacheButton).isEnabled)
            activity.findViewById<View>(R.id.removeButton).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(latestSyncDialog().isShowing)
            latestSyncDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(repository.get(id))
            activity.findViewById<View>(R.id.advancedSettingsButton).performClick()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.advancedSettingsContent).visibility)
        } finally { controller.pause().stop().destroy() }
    }

    @Test @Config(qualifiers = "en-w320dp-h640dp-mdpi", fontScale = 2f)
    fun taskDetailControlsWrapAtLargeFontScale() {
        val id = saveTask("Readable controls")
        val repository = taskRepository()
        val initial = repository.get(id)!!
        repository.update(initial.copy(task = initial.task.copy(intervalMinutes = Int.MAX_VALUE,
            scheduleAnchorOverride = true, scheduleAnchorMillis = 1_792_118_400_000L),
            status = SyncStatus.ERROR, detail = "io_error"))
        SyncManager.refresh()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            controller.visible()
            val activity = controller.get()
            activity.findViewById<View>(R.id.advancedSettingsButton).performClick()
            val decor = activity.window.decorView
            repeat(3) {
                shadowOf(Looper.getMainLooper()).idle()
                decor.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
                decor.layout(0, 0, 320, 640)
                decor.viewTreeObserver.dispatchOnPreDraw()
            }
            for (control in listOf(R.id.syncNowButton, R.id.logsButton, R.id.intervalButton,
                    R.id.scheduleAnchorButton, R.id.backgroundOverrideButton, R.id.mobileOverrideButton,
                    R.id.clearComparisonCacheButton, R.id.removeButton, R.id.advancedSettingsButton)) {
                val button = activity.findViewById<MaterialButton>(control)
                assertTrue("$control must have an accessible touch target", button.height >= 48)
                assertTrue("$control must fit the narrow viewport", button.width in 1..320)
                val textLayout = requireNotNull(button.layout) { "$control must lay out its label" }
                for (line in 0 until textLayout.lineCount) {
                    assertEquals("$control must not truncate its label", 0, textLayout.getEllipsisCount(line))
                }
                assertTrue("$control must have enough height for all label lines",
                    textLayout.height <= button.height - button.compoundPaddingTop - button.compoundPaddingBottom)
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun taskListSeparatesResultsAndSchedulingInEnglish() {
        assertTaskListSeparatesResultsAndScheduling("Previous result unavailable")
    }

    @Test @Config(qualifiers = "ja")
    fun taskListSeparatesResultsAndSchedulingInJapanese() {
        assertTaskListSeparatesResultsAndScheduling("前回の結果は記録されていません")
    }

    private fun assertTaskListSeparatesResultsAndScheduling(unknown: String) {
        val repository = taskRepository()
        val cases = listOf(
            Triple(SyncStatus.COMPLETE, "", R.string.sync_status_complete),
            Triple(SyncStatus.ERROR, "io_error", R.string.sync_status_error),
            Triple(SyncStatus.PAUSED, "user_pause", R.string.sync_status_paused)
        ).map { (status, detail, label) ->
            val id = saveTask("Result-$status")
            repository.update(repository.get(id)!!.copy(task = repository.get(id)!!.task.copy(enabled = false),
                status = status, detail = detail, lastRunMillis = 1_792_118_400_000L))
            "Result-$status" to label
        }
        val legacy = saveTask("Legacy unknown result")
        repository.update(repository.get(legacy)!!.copy(task = repository.get(legacy)!!.task.copy(enabled = false),
            status = SyncStatus.PAUSED, lastRunMillis = 1_792_118_400_000L))
        SyncManager.refresh()
        val controller = Robolectric.buildActivity(SyncActivity::class.java).create().start()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<MaterialSwitch>(R.id.backgroundSwitch).showText = false
            activity.findViewById<MaterialSwitch>(R.id.blockMobileTwoWaySwitch).showText = false
            controller.resume()
            shadowOf(Looper.getMainLooper()).idle()
            val cards = descendants(activity.findViewById(R.id.tasksContainer))
                .filter { it.id == R.id.taskItemCard }.toList()
            for ((name, label) in cases) {
                val card = cards.single { it.findViewById<TextView>(R.id.taskNameText).text == name }
                val result = activity.getString(label)
                val schedule = activity.getString(R.string.sync_status_schedule_off)
                assertTrue(card.findViewById<TextView>(R.id.statusText).text.contains(result))
                assertTrue(card.findViewById<TextView>(R.id.scheduleStateText).text.contains(schedule))
                assertTrue(card.contentDescription.contains(result))
                assertTrue(card.contentDescription.contains(schedule))
            }
            val legacyCard = cards.single {
                it.findViewById<TextView>(R.id.taskNameText).text == "Legacy unknown result"
            }
            assertTrue(legacyCard.findViewById<TextView>(R.id.statusText).text.contains(unknown))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun extendedIntervalPresetSaves72HoursInEnglish() {
        assert72HourInterval("Every 72 hours", "72 hours")
    }

    @Test @Config(qualifiers = "ja")
    fun extendedIntervalPresetSaves72HoursInJapanese() {
        assert72HourInterval("72時間ごと", "72時間")
    }

    private fun assert72HourInterval(choice: String, summary: String) {
        val id = saveTask("72-hour task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val activity = controller.get()
            intervalButton(activity).performClick()
            val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            chooseInterval(dialog, choice)
            await { intervalButton(activity).text.contains(summary) }
            assertEquals(4320, taskRepository().get(id)!!.task.intervalMinutes)
            assertTrue(intervalButton(activity).text.contains(summary))
        } finally {
            controller.pause().stop().destroy()
        }
        assertTaskListIntervalLabel(summary)
    }

    @Test fun customIntervalEditorValidatesAndPreservesLiveProgressInEnglish() {
        assertCustomIntervalEditor("Custom…", "Hours", "Minutes", "1 hour 7 minutes")
    }

    @Test @Config(qualifiers = "ja")
    fun customIntervalEditorValidatesAndPreservesLiveProgressInJapanese() {
        assertCustomIntervalEditor("カスタム…", "時間", "分", "1時間7分")
    }

    private fun assertCustomIntervalEditor(choice: String, hoursLabel: String, minutesLabel: String, summary: String) {
        val id = saveTask("Custom-interval task")
        val repository = taskRepository()
        val initial = repository.get(id)!!.copy(status = SyncStatus.SCANNING, completed = 2, total = 10)
        repository.update(initial)
        SyncManager.refresh()
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        var editor: AlertDialog? = null
        try {
            val activity = controller.get()
            intervalButton(activity).performClick()
            chooseInterval(org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog, choice)
            editor = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            // Dialog's onShow callback installs the validation listener on the main queue.
            shadowOf(Looper.getMainLooper()).idle()
            val root = editor.window!!.decorView
            val hours = intervalInput(root, hoursLabel)
            val minutes = intervalInput(root, minutesLabel)
            hours.editText!!.setText("0")
            minutes.editText!!.setText("14")
            editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue("Invalid input must keep the editor open", editor.isShowing)
            assertEquals(initial, repository.get(id))
            assertTrue(listOfNotNull(hours.error, minutes.error).any { it.contains("15") })
            hours.editText!!.setText("1")
            minutes.editText!!.setText("90")
            editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            assertTrue(editor.isShowing)
            assertFalse(minutes.error.isNullOrBlank())
            assertEquals(initial, repository.get(id))

            val progressed = initial.copy(completed = 3)
            repository.update(progressed)
            SyncManager.refresh()
            hours.editText!!.setText("1")
            minutes.editText!!.setText("7")
            editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { intervalButton(activity).text.contains(summary) }
            assertEquals(progressed.copy(task = progressed.task.copy(intervalMinutes = 67)), repository.get(id))
            assertFalse(editor.isShowing)

            intervalButton(activity).performClick()
            val choices = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(choice, choices.listView.adapter.getItem(choices.listView.checkedItemPosition).toString())
            chooseInterval(choices, choice)
            editor = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("1", intervalInput(editor.window!!.decorView, hoursLabel).editText!!.text.toString())
            assertEquals("7", intervalInput(editor.window!!.decorView, minutesLabel).editText!!.text.toString())
            editor.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertEquals(67, repository.get(id)!!.task.intervalMinutes)
        } finally {
            editor?.dismiss()
            controller.pause().stop().destroy()
        }
        assertTaskListIntervalLabel(summary)
    }

    @Test fun customIntervalCreationRestoresInputsAndSavesTheExactDuration() {
        SyncDavTestServer().use { dav ->
            val intent = SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication())
            var controller = launchTaskActivity(intent)
            try {
                var activity = controller.get()
                val fragment = activity.supportFragmentManager.fragments.filterIsInstance<SyncTaskCreateFragment>().single()
                for ((name, path) in listOf("leftPath" to dav.leftPath, "rightPath" to dav.rightPath)) {
                    SyncTaskCreateFragment::class.java.getDeclaredField(name).apply { isAccessible = true }.set(fragment, path)
                }
                val spinner = activity.findViewById<Spinner>(R.id.intervalSpinner)
                val custom = (0 until spinner.count).firstOrNull { spinner.getItemAtPosition(it).toString() == "Custom…" }
                assertNotNull("Creation must offer a custom interval", custom)
                spinner.setSelection(custom!!)
                shadowOf(Looper.getMainLooper()).idle()
                activity.findViewById<EditText>(R.id.taskNameEdit).setText("Custom creation")
                intervalInput(activity.window.decorView, "Hours").editText!!.setText("0")
                intervalInput(activity.window.decorView, "Minutes").editText!!.setText("14")
                activity.findViewById<View>(R.id.saveTaskButton).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue("Creation must show the minimum interval error",
                    listOf("Hours", "Minutes").any {
                        intervalInput(activity.window.decorView, it).error?.contains("15") == true
                    })
                assertTrue("An invalid custom interval must not create a task",
                    SyncManager.records.value.none { it.task.name == "Custom creation" })
                intervalInput(activity.window.decorView, "Hours").editText!!.setText("1")
                intervalInput(activity.window.decorView, "Minutes").editText!!.setText("30")
                val state = Bundle()
                controller.saveInstanceState(state).pause().stop().destroy()
                controller = launchTaskActivity(intent, state)
                activity = controller.get()
                assertEquals("1", intervalInput(activity.window.decorView, "Hours").editText!!.text.toString())
                assertEquals("30", intervalInput(activity.window.decorView, "Minutes").editText!!.text.toString())
                activity.findViewById<View>(R.id.saveTaskButton).performClick()
                await { SyncManager.records.value.any { it.task.name == "Custom creation" } }
                assertEquals(90, SyncManager.records.value.single { it.task.name == "Custom creation" }.task.intervalMinutes)
            } finally {
                controller.pause().stop().destroy()
            }
        }
    }

    private fun chooseInterval(dialog: AlertDialog, label: String) {
        val list = dialog.listView
        val position = (0 until list.count).firstOrNull { list.adapter.getItem(it).toString() == label }
        assertNotNull("Missing interval choice: $label", position)
        val index = position!!
        list.performItemClick(list.adapter.getView(index, null, list), index, list.adapter.getItemId(index))
    }

    @Test fun scheduleAnchorGlobalAndTaskChoicesWorkInEnglish() {
        assertScheduleAnchorChoices("Set date and time…", "Since last sync", "Use global (")
    }

    @Test @Config(qualifiers = "ja")
    fun scheduleAnchorGlobalAndTaskChoicesWorkInJapanese() {
        assertScheduleAnchorChoices("日時を指定…", "前回の同期から", "全体設定を使用（")
    }

    private fun assertScheduleAnchorChoices(setDate: String, relative: String, inheritPrefix: String) {
        val id = saveTask("Anchored task")
        val repository = taskRepository()
        val initial = repository.get(id)!!.copy(status = SyncStatus.SCANNING, completed = 2, total = 10)
        repository.update(initial)
        SyncManager.refresh()
        val main = Robolectric.buildActivity(SyncActivity::class.java).create().start()
        val globalAnchor: Long
        try {
            val activity = main.get()
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<MaterialSwitch>(R.id.backgroundSwitch).showText = false
            activity.findViewById<MaterialSwitch>(R.id.blockMobileTwoWaySwitch).showText = false
            main.resume()
            shadowOf(Looper.getMainLooper()).idle()
            val button = activity.findViewById<MaterialButton>(R.id.scheduleAnchorButton)
            assertTrue(button.text.contains(relative))
            button.performClick()
            chooseInterval(latestSyncDialog(), setDate)
            globalAnchor = setScheduleAnchorPicker(2026, 9, 19, 3, 20)
            latestSyncDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { SyncManager.settings.value.scheduleAnchorMillis == globalAnchor }
            val summary = scheduleAnchorDateLabel(activity, globalAnchor)
            assertTrue(button.text.contains(summary))
            assertTrue(descendants(activity.findViewById(R.id.tasksContainer)).filterIsInstance<TextView>()
                .any { it.id == R.id.modeText && it.text.contains(summary) })
        } finally { main.pause().stop().destroy() }

        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val activity = controller.get()
            val button = activity.findViewById<MaterialButton>(R.id.scheduleAnchorButton)
            assertTrue(button.isEnabled)
            assertTrue(button.text.contains(inheritPrefix))
            assertTrue(button.text.contains(scheduleAnchorDateLabel(activity, globalAnchor)))
            button.performClick()
            chooseInterval(latestSyncDialog(), setDate)
            val ownAnchor = setScheduleAnchorPicker(2026, 9, 20, 4, 35)
            latestSyncDialog().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(initial, repository.get(id))

            button.performClick()
            chooseInterval(latestSyncDialog(), setDate)
            setScheduleAnchorPicker(2026, 9, 20, 4, 35)
            repository.update(initial.copy(completed = 3))
            SyncManager.refresh()
            shadowOf(Looper.getMainLooper()).idle()
            latestSyncDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            await { repository.get(id)!!.task.scheduleAnchorMillis == ownAnchor }
            assertEquals(initial.copy(completed = 3, task = initial.task.copy(
                scheduleAnchorOverride = true, scheduleAnchorMillis = ownAnchor)), repository.get(id))
            assertTrue(button.text.contains(scheduleAnchorDateLabel(activity, ownAnchor)))
            assertFalse(button.text.contains(inheritPrefix))
            assertEquals(globalAnchor, SyncManager.settings.value.scheduleAnchorMillis)

            button.performClick()
            chooseInterval(latestSyncDialog(), relative)
            await { repository.get(id)!!.task.scheduleAnchorMillis == null }
            assertTrue(repository.get(id)!!.task.scheduleAnchorOverride)
            assertTrue(button.text.contains(relative))
            assertFalse(button.text.contains(inheritPrefix))
            button.performClick()
            val choices = latestSyncDialog()
            chooseInterval(choices, choices.listView.adapter.getItem(0).toString())
            await { !repository.get(id)!!.task.scheduleAnchorOverride }
            assertTrue(button.text.contains(inheritPrefix))
            assertTrue(SyncManager.setScheduleAnchorMillis(null))
            await { button.text.contains(relative) }
            assertEquals(3, repository.get(id)!!.completed)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun scheduleAnchorCreationDraftSurvivesRecreationAndSavesWithTheTask() {
        SyncDavTestServer().use { dav ->
            val intent = SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication())
            var controller = launchTaskActivity(intent)
            try {
                var activity = controller.get()
                val fragment = activity.supportFragmentManager.fragments.filterIsInstance<SyncTaskCreateFragment>().single()
                for ((name, path) in listOf("leftPath" to dav.leftPath, "rightPath" to dav.rightPath)) {
                    SyncTaskCreateFragment::class.java.getDeclaredField(name).apply { isAccessible = true }.set(fragment, path)
                }
                val button = activity.findViewById<MaterialButton>(R.id.scheduleAnchorButton)
                assertTrue(button.text.contains("Use global ("))
                val globalAnchor = java.util.Calendar.getInstance().apply {
                    clear(); set(2026, 9, 18, 2, 0, 0)
                }.timeInMillis
                assertTrue(SyncManager.setScheduleAnchorMillis(globalAnchor))
                await { button.text.contains(scheduleAnchorDateLabel(activity, globalAnchor)) }
                button.performClick()
                chooseInterval(latestSyncDialog(), "Set date and time…")
                val ownAnchor = setScheduleAnchorPicker(2026, 9, 20, 4, 35)
                latestSyncDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(SyncManager.records.value.isEmpty())
                activity.findViewById<EditText>(R.id.taskNameEdit).setText("Created with anchor")
                val state = Bundle()
                controller.saveInstanceState(state).pause().stop().destroy()
                controller = launchTaskActivity(intent, state)
                activity = controller.get()
                assertTrue(activity.findViewById<MaterialButton>(R.id.scheduleAnchorButton).text
                    .contains(scheduleAnchorDateLabel(activity, ownAnchor)))
                activity.findViewById<View>(R.id.saveTaskButton).performClick()
                await { SyncManager.records.value.any { it.task.name == "Created with anchor" } }
                val task = SyncManager.records.value.single().task
                assertTrue(task.scheduleAnchorOverride)
                assertEquals(ownAnchor, task.scheduleAnchorMillis)
                assertEquals(globalAnchor, SyncManager.settings.value.scheduleAnchorMillis)
            } finally { controller.pause().stop().destroy() }
        }
    }

    @Test fun scheduleAnchorPickerClosesWhenTheTaskScreenIsReplaced() {
        val id = saveTask("First anchor task")
        val other = saveTask("Other anchor task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val activity = controller.get()
            activity.findViewById<MaterialButton>(R.id.scheduleAnchorButton).performClick()
            chooseInterval(latestSyncDialog(), "Set date and time…")
            setScheduleAnchorPicker(2026, 9, 20, 4, 35)
            val picker = latestSyncDialog()
            assertTrue(picker.isShowing)
            deliverNewIntent(activity, SyncTaskActivity.createIntent(activity, other))
            activity.supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(picker.isShowing)
            assertFalse(taskRepository().get(id)!!.task.scheduleAnchorOverride)
            assertFalse(taskRepository().get(other)!!.task.scheduleAnchorOverride)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun scheduleAnchorPickerRejectsANonexistentLocalTime() {
        val previousZone = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val id = saveTask("DST anchor task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        try {
            val activity = controller.get()
            activity.findViewById<MaterialButton>(R.id.scheduleAnchorButton).performClick()
            chooseInterval(latestSyncDialog(), "Set date and time…")
            setScheduleAnchorPicker(2027, 2, 14, 2, 30)
            val picker = latestSyncDialog()
            picker.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue("02:30 does not exist during this DST transition", picker.isShowing)
            assertFalse(taskRepository().get(id)!!.task.scheduleAnchorOverride)
        } finally {
            latestSyncDialog().dismiss()
            controller.pause().stop().destroy()
            java.util.TimeZone.setDefault(previousZone)
        }
    }

    private fun latestSyncDialog() = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog

    private fun setScheduleAnchorPicker(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
        shadowOf(Looper.getMainLooper()).idle()
        val picker = latestSyncDialog()
        picker.findViewById<DatePicker>(R.id.scheduleAnchorDatePicker)!!.updateDate(year, month, day)
        picker.findViewById<TimePicker>(R.id.scheduleAnchorTimePicker)!!.apply {
            this.hour = hour; this.minute = minute
        }
        return java.util.Calendar.getInstance().apply {
            clear(); set(year, month, day, hour, minute, 0)
        }.timeInMillis
    }

    private fun scheduleAnchorDateLabel(context: android.content.Context, millis: Long): String =
        android.text.format.DateFormat.getDateFormat(context).format(java.util.Date(millis)) + " " +
            android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(millis))

    private fun intervalInput(root: View, label: String): TextInputLayout = descendants(root)
        .filterIsInstance<TextInputLayout>().first { it.hint.toString() == label }

    @Test fun sameTaskIntentKeepsTheOpenRemoveConfirmation() {
        val id = saveTask("Task with open confirmation")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(RuntimeEnvironment.getApplication(), id))
        var dialog: AlertDialog? = null
        try {
            val activity = controller.get()
            val fragment = taskFragment(activity)
            SyncTaskDetailFragment::class.java.getDeclaredMethod("confirmRemoveTask")
                .apply { isAccessible = true }.invoke(fragment)
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)

            val incoming = SyncTaskActivity.createIntent(activity, id)
            deliverNewIntent(activity, incoming)
            activity.supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()

            assertSame(fragment, taskFragment(activity))
            assertTrue("A same-task navigation must leave its confirmation open", dialog.isShowing)
            assertSame(incoming, activity.intent)
            assertNotNull(taskRepository().get(id))
            assertFalse(activity.isFinishing)
        } finally {
            dialog?.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun changingTasksDismissesTheOldRemoveConfirmationWithoutDeletingEitherTask() {
        val firstId = saveTask("First task")
        val secondId = saveTask("Second task")
        val controller = launchTaskActivity(SyncTaskActivity.createIntent(
            RuntimeEnvironment.getApplication(), firstId))
        var dialog: AlertDialog? = null
        try {
            val activity = controller.get()
            SyncTaskDetailFragment::class.java.getDeclaredMethod("confirmRemoveTask")
                .apply { isAccessible = true }.invoke(taskFragment(activity))
            dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(dialog.isShowing)

            val incoming = SyncTaskActivity.createIntent(activity, secondId)
            deliverNewIntent(activity, incoming)
            activity.supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse("The previous task's confirmation must close on task replacement", dialog.isShowing)
            assertEquals(secondId, activity.intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID))
            assertEquals(secondId, taskFragment(activity).arguments?.getString("sync.taskId"))
            assertNotNull(taskRepository().get(firstId))
            assertNotNull(taskRepository().get(secondId))
            assertFalse(activity.isFinishing)
        } finally {
            dialog?.dismiss()
            controller.pause().stop().destroy()
        }
    }

    @Test fun sameConflictIntentKeepsFragmentViewModelAndSelectedChoice() {
        exerciseScreen { controller ->
            val activity = controller.get()
            val fragment = conflictFragment(activity)
            val viewModelStore = fragment.viewModelStore
            val list = activity.findViewById<View>(R.id.comparisonList)
            val chooseLeft = descendants(list).filterIsInstance<MaterialRadioButton>().first {
                it.text.toString() == activity.getString(R.string.sync_resolution_use_left)
            }
            chooseLeft.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val incoming = SyncConflictActivity.createIntent(activity,
                activity.intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID)!!)

            deliverNewIntent(activity, incoming)
            activity.supportFragmentManager.executePendingTransactions()
            shadowOf(Looper.getMainLooper()).idle()

            assertSame(fragment, conflictFragment(activity))
            assertSame(viewModelStore, conflictFragment(activity).viewModelStore)
            assertTrue(activity.findViewById<MaterialButton>(R.id.reviewButton).isEnabled)
            assertSame(incoming, activity.intent)
        }
    }

    @Test fun differentConflictIntentReplacesFragmentForTheNewTask() {
        exerciseScreen { controller ->
            val activity = controller.get()
            val original = conflictFragment(activity)
            val nextId = saveConflict("Second comparison")
            val incoming = SyncConflictActivity.createIntent(activity, nextId)

            deliverNewIntent(activity, incoming)
            activity.supportFragmentManager.executePendingTransactions()
            await { conflictFragment(activity).arguments?.getString(SyncTaskActivity.EXTRA_TASK_ID) == nextId }

            val replacement = conflictFragment(activity)
            assertNotSame(original, replacement)
            assertEquals(nextId, replacement.arguments?.getString(SyncTaskActivity.EXTRA_TASK_ID))
            assertSame(incoming, activity.intent)
        }
    }

    @Test fun conflictIntentWithoutTaskIdFinishesTheActivity() {
        exerciseScreen { controller ->
            val activity = controller.get()
            deliverNewIntent(activity, Intent(activity, SyncConflictActivity::class.java))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.isFinishing)
        }
    }

    @Test fun recoveryFailureDetailsHideCompleteAuthenticationHeaders() {
        val describe = SyncRecoveryFragment::class.java
            .getDeclaredMethod("safeFailureDescription", Throwable::class.java)
            .apply { isAccessible = true }
        val detail = describe.invoke(SyncRecoveryFragment(), java.io.IOException(
            "HTTP 401\nAuthorization: Bearer secret-access-value\n" +
                "Cookie: session=private-cookie; remember=another-private-cookie\n" +
                "password=private-password token=private-token"
        )) as String
        assertTrue(detail.contains("HTTP 401"))
        for (secret in listOf("secret-access-value", "private-cookie", "another-private-cookie",
            "private-password", "private-token")) assertFalse(detail.contains(secret))
    }

    @Test fun currentConflictShowsBothVersionsAndRequiresAChoiceBeforePreview() {
        exerciseScreen { controller ->
            val activity = controller.get()
            val list = activity.findViewById<View>(R.id.comparisonList)
            assertEquals(View.VISIBLE, list.visibility)
            val review = activity.findViewById<MaterialButton>(R.id.reviewButton)
            assertFalse(review.isEnabled)
            layout(activity.window.decorView)
            val labels = descendants(list).filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertTrue(labels.any { it.contains(activity.getString(R.string.sync_resolution_same_size_differs)) })
            assertTrue(labels.any { it.contains(activity.getString(R.string.sync_resolution_changed)) })
            assertTrue(labels.any { it.contains(digest("left")) })
            assertTrue(labels.any { it.contains(digest("rght")) })
            val chooseLeft = descendants(list).filterIsInstance<MaterialRadioButton>()
                .first { it.text.toString() == activity.getString(R.string.sync_resolution_use_left) }
            chooseLeft.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(review.isEnabled)
            // Preview is a read-only operation. It must not start a service or consume the conflict.
            review.performClick()
            await { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedService)
            assertEquals(SyncStatus.CONFLICT, SyncManager.records.value.single { it.task.id == activity.intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID) }.status)
        }
    }

    @Test fun folderResolutionApprovalReachesManualRunAndCopiesThenNextRunIsNoOp() {
        val application = RuntimeEnvironment.getApplication()
        shadowOf(application).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(SyncManager.notificationsAllowed(application))
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val names = listOf("03 Survey Ship.mp3", "07 Persona Robot.mp3")
        val relativePaths = names.map { "Music/$it" }.toSet()
        val mutatingMethods = setOf("PUT", "MOVE", "MKCOL", "DELETE", "PROPPATCH")
        SyncDavTestServer().use { fixture ->
            val leftContents = names.mapIndexed { index, name ->
                name to ByteArray(256) { (65 + index * 2).toByte() }
            }.toMap()
            val rightContents = names.mapIndexed { index, name ->
                name to ByteArray(256) { (66 + index * 2).toByte() }
            }.toMap()
            for (name in names) {
                val left = fixture.left.resolve("Music/$name").apply { parentFile!!.mkdirs() }
                val right = fixture.right.resolve("Music/$name").apply { parentFile!!.mkdirs() }
                left.writeBytes(leftContents.getValue(name))
                right.writeBytes(rightContents.getValue(name))
                assertEquals(left.length(), right.length())
                assertFalse(leftContents.getValue(name).contentEquals(rightContents.getValue(name)))
            }
            val task = SyncTask(id, "Music conflict", fixture.leftPath.toUri().toString(),
                fixture.rightPath.toUri().toString(), SyncMode.TWO_WAY, blockMobileTwoWayOverride = false)
            val captured = SyncRunner.run(
                fixture.leftPath, fixture.rightPath, SyncMode.TWO_WAY, emptyMap(), null, UiSyncCallbacks()
            )
            assertEquals("detail=${captured.detail}, failure=${captured.failure}",
                SyncStatus.CONFLICT, captured.status)
            val comparison = captured.comparison!!
            assertEquals(relativePaths, comparison.conflicts.toSet())
            for (name in names) {
                val path = "Music/$name"
                assertEquals(comparison.left.getValue(path).size, comparison.right.getValue(path).size)
                assertNotEquals(comparison.left.getValue(path).digest, comparison.right.getValue(path).digest)
            }
            repository.insert(SyncRecord(task, status = SyncStatus.CONFLICT,
                pendingPlanFingerprint = comparison.originalPlanFingerprint, conflicts = comparison.conflicts))
            repository.checkpoint(id, emptyMap(), comparison.baseline)
            repository.saveComparison(id, comparison)
            SyncManager.refresh()

            var controller: ActivityController<SyncConflictActivity>? = null
            try {
                while (shadowOf(application).nextStartedService != null) { }
                controller = Robolectric.buildActivity(SyncConflictActivity::class.java,
                    SyncConflictActivity.createIntent(application, id)).setup().visible()
                val activity = controller.get()
                activity.supportFragmentManager.executePendingTransactions()
                await {
                    layout(activity.window.decorView)
                    activity.findViewById<View>(R.id.comparisonList)?.visibility == View.VISIBLE &&
                        activity.findViewById<View>(R.id.individualRadio) != null
                }

                val useLeftForFolder = descendants(activity.findViewById<View>(R.id.comparisonList))
                    .filterIsInstance<MaterialButton>().first {
                        it.text.toString() == activity.getString(R.string.sync_resolution_group_left)
                    }
                useLeftForFolder.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                val review = activity.findViewById<MaterialButton>(R.id.reviewButton)
                assertTrue(review.isEnabled)
                review.performClick()
                await { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
                val previewDialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
                previewDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()

                var serviceIntent: Intent? = null
                await(failureDescription = { "Apply did not start the sync service" }) {
                    serviceIntent = shadowOf(application).nextStartedService
                    serviceIntent != null
                }
                val intent = serviceIntent!!
                assertEquals(SyncForegroundService::class.java.name, intent.component?.className)
                assertEquals(id, intent.getStringExtra(SyncForegroundService.EXTRA_ID))
                val approval = requireNotNull(intent.getStringExtra(SyncForegroundService.EXTRA_APPROVAL))
                val approvedRecord = repository.get(id)!!
                assertEquals(approval, approvedRecord.pendingPlanFingerprint)
                val pendingResolution = requireNotNull(approvedRecord.pendingResolution)
                assertEquals(comparison.originalPlanFingerprint, pendingResolution.comparisonFingerprint)
                assertEquals(relativePaths, pendingResolution.choices.keys)
                assertTrue(pendingResolution.choices.values.all { it == SyncSide.LEFT })

                val applied = CountDownLatch(1)
                assertTrue("Approved foreground intent was not accepted by the manual runner",
                    SyncManager.runManual(id, approval) { applied.countDown() })
                await(failureDescription = { "Approved manual run did not finish" }) { applied.count == 0L }
                val appliedRecord = repository.get(id)!!
                assertEquals(SyncStatus.COMPLETE, appliedRecord.status)
                assertNull(appliedRecord.pendingResolution)
                assertNull(SyncManager.comparison(id))
                for (name in names) {
                    assertEquals(leftContents.getValue(name).toList(),
                        fixture.left.resolve("Music/$name").readBytes().toList())
                    assertEquals(leftContents.getValue(name).toList(),
                        fixture.right.resolve("Music/$name").readBytes().toList())
                }
                assertTrue(fixture.requests.any { it.method == "PUT" })

                fixture.requests.clear()
                val nextFinished = CountDownLatch(1)
                assertTrue(SyncManager.runManual(id, null) { nextFinished.countDown() })
                await(failureDescription = { "The next synchronization run did not finish" }) {
                    nextFinished.count == 0L
                }
                val nextRecord = repository.get(id)!!
                assertEquals(SyncStatus.COMPLETE, nextRecord.status)
                assertEquals(appliedRecord.baseline, nextRecord.baseline)
                assertFalse("An unchanged resolved folder should be a no-op",
                    fixture.requests.any { it.method in mutatingMethods })
            } finally {
                controller?.pause()?.stop()?.destroy()
                SyncManager.cancelManual()
                repository.remove(id)
                SyncManager.refresh()
            }
        }
    }

    @Test fun viewingConflictClearsOnlyItsWarningWithoutApprovingChanges() {
        val application = RuntimeEnvironment.getApplication()
        val notifications = application.getSystemService(NotificationManager::class.java)
        shadowOf(application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        val other = SyncRecord(SyncTask("other", "Other task", "file:///other-left",
            "file:///other-right", SyncMode.TWO_WAY), status = SyncStatus.CONFLICT)
        exerciseScreen(beforeShow = { record ->
            SyncNotifications.attention(application, record)
            SyncNotifications.attention(application, other)
            assertEquals(2, notifications.activeNotifications.size)
        }) { controller ->
            val id = controller.get().intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID)!!
            assertEquals(listOf("sync:other"), notifications.activeNotifications.map { it.tag })
            val record = SyncManager.records.value.single { it.task.id == id }
            assertEquals(SyncStatus.CONFLICT, record.status)
            assertNotNull(record.pendingPlanFingerprint)
            assertNull(record.pendingResolution)
            assertNotNull(SyncManager.comparison(id))
            assertNull(shadowOf(application).nextStartedService)

            // An old review screen must not dismiss a newer error for this task.
            val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
            val failed = record.copy(status = SyncStatus.ERROR)
            repository.update(failed)
            SyncNotifications.attention(application, failed)
            SyncManager.refresh()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(setOf("sync:$id", "sync:other"),
                notifications.activeNotifications.map { it.tag }.toSet())
        }
    }

    @Test fun viewedConflictWarningStaysDismissedAfterTheScreenStopsAndItsRunRetires() {
        val application = RuntimeEnvironment.getApplication()
        val notifications = application.getSystemService(NotificationManager::class.java)
        shadowOf(application).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        @Suppress("UNCHECKED_CAST")
        val runs = managerField("runs").get(SyncManager) as MutableMap<String, Any>
        val publishBusy = SyncManager.javaClass.getDeclaredMethod("publishBusyTaskIdsLocked")
            .apply { isAccessible = true }
        var taskId: String? = null
        try {
            exerciseScreen(beforeShow = { record ->
                taskId = record.task.id
                val runClass = Class.forName("me.zhanghai.android.files.sync.SyncManager\$Run")
                runs[record.task.id] = runClass.getDeclaredConstructor(String::class.java,
                    Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
                    .newInstance(record.task.id, true)
                publishBusy.invoke(SyncManager)
                SyncNotifications.attention(application, record)
            }) { controller ->
                assertTrue("The visible comparison must dismiss its warning immediately",
                    notifications.activeNotifications.isEmpty())
                val id = taskId!!
                val run = runs.getValue(id)
                val notify = SyncManager.javaClass.getDeclaredMethod("notifyRunAttention", run.javaClass,
                    Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
                controller.pause().stop()
                try {
                    // Exercise both terminal notification calls without an active screen collector.
                    notify.invoke(SyncManager, run, false)
                    runs.remove(id)
                    publishBusy.invoke(SyncManager)
                    notify.invoke(SyncManager, run, true)
                    assertTrue("Final warning was reposted after the review screen stopped",
                        notifications.activeNotifications.isEmpty())

                    val nextRun = run.javaClass.getDeclaredConstructor(String::class.java,
                        Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }.newInstance(id, true)
                    notify.invoke(SyncManager, nextRun, true)
                    assertEquals("A new run must still notify for the same comparison", listOf("sync:$id"),
                        notifications.activeNotifications.map { it.tag })
                    notifications.cancelAll()

                    val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
                    val newer = repository.get(id)!!.copy(pendingPlanFingerprint = "new-comparison")
                    repository.update(newer)
                    notify.invoke(SyncManager, run, true)
                    assertEquals("A different comparison must still notify", listOf("sync:$id"),
                        notifications.activeNotifications.map { it.tag })
                } finally {
                    controller.start().resume()
                }
            }
        } finally {
            taskId?.let(runs::remove)
            publishBusy.invoke(SyncManager)
        }
    }

    @Test fun audioConflictPreviewOpensInsideTheAppAndShowsUninspectedMediaState() {
        exerciseScreen("same.mp3") { controller ->
            val activity = controller.get()
            val list = activity.findViewById<View>(R.id.comparisonList)
            val labels = descendants(list).filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertTrue(labels.any { it == activity.getString(R.string.sync_resolution_inspect_not_checked) })
            val preview = descendants(list).filterIsInstance<MaterialButton>().first {
                it.text.toString() == activity.getString(R.string.sync_resolution_view_content)
            }
            preview.performClick()
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(VideoPreviewActivity::class.java.name, intent.component!!.className)
            assertFalse(activity.findViewById<MaterialButton>(R.id.reviewButton).isEnabled)
        }
    }

    @Test fun recoveryRequiredTaskRoutesItsPrimaryActionToRecoveryScreen() {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val task = SyncTask(id, "Recover", "file:///left", "file:///right", SyncMode.TWO_WAY)
        repository.insert(SyncRecord(task, status = SyncStatus.PAUSED, detail = "recovery_required"))
        SyncManager.refresh()
        try {
            for (buttonId in listOf(R.id.syncNowButton)) {
                val controller = Robolectric.buildActivity(
                    SyncTaskActivity::class.java, SyncTaskActivity.createIntent(application, id)
                ).create().start()
                try {
                    val activity = controller.get()
                    // MaterialSwitch's ON/OFF text layout relies on Android widget resources
                    // that Robolectric does not provide for this non-switch-focused routing test.
                    activity.findViewById<MaterialSwitch>(R.id.enabledSwitch).showText = false
                    activity.findViewById<MaterialSwitch>(R.id.loggingSwitch).showText = false
                    controller.resume().visible()
                    activity.supportFragmentManager.executePendingTransactions()
                    await {
                        activity.findViewById<MaterialButton>(R.id.syncNowButton)?.visibility == View.VISIBLE
                    }
                    val detailButton = activity.findViewById<MaterialButton>(buttonId)
                    assertEquals("button $buttonId should be visible", View.VISIBLE, detailButton.visibility)
                    detailButton.performClick()
                    val intent = shadowOf(activity).nextStartedActivity
                    assertNotNull("button $buttonId should launch recovery", intent)
                    assertEquals(SyncRecoveryActivity::class.java.name, intent!!.component!!.className)
                    assertEquals(id, intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID))
                } finally {
                    controller.pause().stop().destroy()
                }
            }
        } finally {
            repository.remove(id)
            SyncManager.refresh()
        }
    }

    @Test fun legacyArtifactsShowHashesAndCanBePreviewedBeforeFilenameMapping() {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val fixture = SyncDavTestServer()
        val stage = java.io.File(fixture.right, ".materialfiles-sync-$id.stage")
            .apply { writeText("legacy staged text") }
        val task = SyncTask(id, "Legacy recovery", fixture.leftPath.toUri().toString(),
            fixture.rightPath.toUri().toString(), SyncMode.TWO_WAY)
        repository.insert(SyncRecord(task, status = SyncStatus.PAUSED, detail = "recovery_required"))
        SyncManager.refresh()
        val controller = Robolectric.buildActivity(
            SyncRecoveryActivity::class.java, SyncRecoveryActivity.createIntent(application, id)
        ).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val recoveryRows = activity.findViewById<ViewGroup>(R.id.recoveryScroll)
            await(condition = {
                layout(activity.window.decorView)
                recoveryRows.childCount == 1 &&
                    descendants(recoveryRows).filterIsInstance<TextView>().any {
                        it.text.contains(activity.getString(R.string.sync_recovery_compact_not_compared))
                    }
            }, failureDescription = {
                val status = activity.findViewById<TextView>(R.id.statusText)?.text
                val renderedRows = descendants(recoveryRows).filterIsInstance<TextView>()
                    .map { it.text.toString() }.toList().take(8)
                "Recovery inventory row did not render; status=$status, rows=${recoveryRows.childCount}, " +
                    "rendered=$renderedRows, records=${SyncManager.records.value}"
            })
            assertFalse("inventory loading must not hash the 40 GB sync tree",
                fixture.requests.any { it.method == "GET" })
            val compare = descendants(recoveryRows).filterIsInstance<MaterialButton>().first {
                it.id == R.id.compareButton
            }
            compare.performClick()
            descendants(recoveryRows).filterIsInstance<MaterialButton>().first {
                it.id == R.id.detailsButton
            }.performClick()
            await(condition = {
                descendants(recoveryRows).filterIsInstance<TextView>().any {
                    it.text.contains(digest("legacy staged text"))
                }
            }, failureDescription = {
                "Explicit comparison did not render the artifact hash; status=" +
                    activity.findViewById<TextView>(R.id.progressText)?.text
            })
            val versionLabel = descendants(recoveryRows).filterIsInstance<TextView>()
                .first { it.text.contains(digest("legacy staged text")) }
            assertTrue(versionLabel.text.contains(stage.name))
            assertTrue(descendants(recoveryRows).filterIsInstance<TextView>().any {
                it.text.contains(activity.getString(R.string.sync_recovery_no_record))
            })
            for (buttonId in listOf(
                R.id.restoreStageButton, R.id.restoreBackupButton,
                R.id.restoreCleanupCaptureButton, R.id.continueButton, R.id.cleanupButton
            )) assertFalse(activity.findViewById<MaterialButton>(buttonId).isEnabled)

            val preview = descendants(recoveryRows).filterIsInstance<MaterialButton>().first {
                it.text == activity.getString(
                    R.string.sync_recovery_preview,
                    activity.getString(R.string.sync_recovery_stage)
                )
            }
            preview.performClick()
            await { org.robolectric.shadows.ShadowDialog.getLatestDialog()?.isShowing == true }
            val chooser = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(activity.getString(R.string.sync_recovery_preview_as_title),
                org.robolectric.Shadows.shadowOf(chooser).title)
            assertEquals(4, chooser.listView.adapter.count)
            chooser.dismiss()
            assertTrue(descendants(recoveryRows).filterIsInstance<MaterialButton>().any {
                it.id == R.id.mapButton && it.visibility == View.VISIBLE
            })

            val fragment = activity.supportFragmentManager.fragments
                .filterIsInstance<SyncRecoveryFragment>().single()
            val leftRoot = fixture.leftPath.toUri().toString()
            val rightRoot = fixture.rightPath.toUri().toString()
            val stagedPath = ".materialfiles-sync-copy.stage"
            val stagedSha = digest("verified staged version")
            val targetSha = digest("old target version")
            val copyJournal = SyncRecoveryJournal(
                id = "synthetic-copy", kind = SyncRecoveryKind.COPY, side = SyncSide.RIGHT,
                relativePath = "document.txt", sourceSide = SyncSide.LEFT,
                sourceRelativePath = "document.txt", sourceRootUri = leftRoot, targetRootUri = rightRoot,
                stageRelativePath = stagedPath
            )
            val copyItem = SyncRecoveryItem(
                id = copyJournal.id, side = SyncSide.RIGHT, parentRelativePath = "",
                targetRelativePath = copyJournal.relativePath, stageRelativePath = stagedPath,
                backupRelativePath = null, journal = copyJournal, candidateTargetPaths = emptyList()
            )
            val copyComparison = SyncRecoveryComparison(
                item = copyItem, targetRelativePath = copyJournal.relativePath,
                versions = listOf(
                    SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT, "document.txt",
                        SyncEntry(false, 16, targetSha), targetSha),
                    SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT, stagedPath,
                        SyncEntry(false, 22, stagedSha), stagedSha)
                ), fingerprint = "synthetic-copy", availableActions = setOf(SyncRecoveryAction.CONTINUE),
                removedArtifactRoles = mapOf(SyncRecoveryAction.CONTINUE to setOf(SyncRecoveryRole.STAGE))
            )
            val copyMessage = invokeRecoveryConfirmation(
                fragment, copyItem, copyComparison, SyncRecoveryAction.CONTINUE
            )
            assertTrue(copyMessage.contains(activity.getString(R.string.sync_recovery_continue_copy, "")))
            assertTrue(copyMessage.contains(stagedPath) && copyMessage.contains(stagedSha))
            assertTrue(copyMessage.contains(targetSha))

            val deleteSha = digest("file awaiting deletion")
            val deleteJournal = SyncRecoveryJournal(
                id = "synthetic-delete", kind = SyncRecoveryKind.DELETE, side = SyncSide.RIGHT,
                relativePath = "remove.txt", sourceSide = SyncSide.LEFT,
                sourceRelativePath = "remove.txt", sourceRootUri = leftRoot, targetRootUri = rightRoot
            )
            val deleteItem = SyncRecoveryItem(
                id = deleteJournal.id, side = SyncSide.RIGHT, parentRelativePath = "",
                targetRelativePath = deleteJournal.relativePath, stageRelativePath = null,
                backupRelativePath = null, journal = deleteJournal, candidateTargetPaths = emptyList()
            )
            val deleteComparison = SyncRecoveryComparison(
                item = deleteItem, targetRelativePath = deleteJournal.relativePath,
                versions = listOf(SyncRecoveryVersion(
                    SyncRecoveryRole.TARGET, SyncSide.RIGHT, "remove.txt",
                    SyncEntry(false, 23, deleteSha), deleteSha
                )), fingerprint = "synthetic-delete",
                availableActions = setOf(SyncRecoveryAction.CONTINUE)
            )
            val deleteMessage = invokeRecoveryConfirmation(
                fragment, deleteItem, deleteComparison, SyncRecoveryAction.CONTINUE
            )
            assertTrue(deleteMessage.contains(activity.getString(R.string.sync_recovery_continue_delete)))
            assertTrue(deleteMessage.contains(deleteSha) && deleteMessage.contains("remove.txt"))

            val cleanupPath = ".materialfiles-sync-cleaning.backup"
            val pendingCleanupJournal = copyJournal.copy(
                id = "synthetic-pending-cleanup", cleanupRelativePath = cleanupPath
            )
            val pendingCleanupItem = copyItem.copy(
                id = pendingCleanupJournal.id, journal = pendingCleanupJournal,
                backupRelativePath = cleanupPath
            )
            val pendingCleanupComparison = copyComparison.copy(
                item = pendingCleanupItem, fingerprint = "synthetic-pending-cleanup",
                versions = copyComparison.versions + SyncRecoveryVersion(
                    SyncRecoveryRole.CLEANUP_SOURCE, SyncSide.RIGHT, cleanupPath,
                    SyncEntry(false, 15, digest("backup being cleaned")), digest("backup being cleaned")
                ),
                removedArtifactRoles = mapOf(
                    SyncRecoveryAction.CONTINUE to setOf(SyncRecoveryRole.CLEANUP_SOURCE)
                )
            )
            val pendingCleanupMessage = invokeRecoveryConfirmation(
                fragment, pendingCleanupItem, pendingCleanupComparison, SyncRecoveryAction.CONTINUE
            )
            assertTrue(pendingCleanupMessage.contains(
                activity.getString(R.string.sync_recovery_continue_cleanup)
            ))
            assertTrue(pendingCleanupMessage.contains(cleanupPath))
            assertFalse(pendingCleanupMessage.contains(
                activity.getString(R.string.sync_recovery_continue_copy, "")
            ))

            val recordOnlyMessage = invokeRecoveryConfirmation(
                fragment, copyItem,
                copyComparison.copy(
                    fingerprint = "synthetic-record-only",
                    availableActions = setOf(SyncRecoveryAction.CLEANUP),
                    versions = copyComparison.versions.map {
                        if (it.role == SyncRecoveryRole.STAGE) it.copy(
                            entry = null, sha256 = null, state = SyncRecoveryVersionState.MISSING
                        ) else it
                    },
                    removedArtifactRoles = mapOf(SyncRecoveryAction.CLEANUP to emptySet())
                ),
                SyncRecoveryAction.CLEANUP
            )
            assertTrue(recordOnlyMessage.contains(
                activity.getString(R.string.sync_recovery_no_temporary_removal)
            ))
            assertEquals("legacy staged text", stage.readText())
        } finally {
            controller.pause().stop().destroy()
            repository.remove(id)
            SyncManager.refresh()
            fixture.close()
        }
    }

    @Test fun partialRecoveryRowsAndRemoteFolderFailureRemainVisible() {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val fixture = SyncDavTestServer()
        java.io.File(fixture.right, "blocked").mkdirs()
        fixture.forbiddenPaths += "/right/blocked"
        val task = SyncTask(id, "Partial recovery", fixture.leftPath.toUri().toString(),
            fixture.rightPath.toUri().toString(), SyncMode.TWO_WAY)
        val journal = SyncRecoveryJournal(
            id = id, kind = SyncRecoveryKind.COPY, side = SyncSide.RIGHT,
            relativePath = "blocked/original.txt", sourceSide = SyncSide.LEFT,
            sourceRelativePath = "blocked/original.txt", sourceRootUri = task.leftUri,
            targetRootUri = task.rightUri,
            stageRelativePath = "blocked/.materialfiles-sync-$id.stage"
        )
        repository.insert(SyncRecord(task, status = SyncStatus.PAUSED, detail = "recovery_required"))
        repository.saveRecoveryJournal(id, journal)
        SyncManager.refresh()
        val controller = Robolectric.buildActivity(
            SyncRecoveryActivity::class.java, SyncRecoveryActivity.createIntent(application, id)
        ).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val rows = activity.findViewById<ViewGroup>(R.id.recoveryScroll)
            await(condition = {
                layout(activity.window.decorView)
                rows.childCount == 1 &&
                    activity.findViewById<TextView>(R.id.statusText)?.text ==
                    activity.getString(R.string.sync_recovery_load_failed) &&
                    activity.findViewById<TextView>(R.id.progressText)?.text?.contains("blocked") == true
            }, failureDescription = {
                "Partial recovery result was lost; rows=${rows.childCount}, status=" +
                    activity.findViewById<TextView>(R.id.statusText)?.text + ", error=" +
                    activity.findViewById<TextView>(R.id.progressText)?.text
            })
            assertTrue(descendants(rows).filterIsInstance<TextView>().any {
                it.text.contains("original.txt")
            })
            assertEquals(View.VISIBLE, activity.findViewById<MaterialButton>(R.id.reloadButton).visibility)
            assertEquals(View.GONE, activity.findViewById<MaterialButton>(R.id.syncNowButton).visibility)
            assertEquals(0, fixture.requests.count { it.method == "GET" })
        } finally {
            controller.pause().stop().destroy()
            repository.removeRecoveryJournal(id, journal.id)
            repository.remove(id)
            SyncManager.refresh()
            fixture.close()
        }
    }

    @Test fun mappedRecoveryComparisonFailureKeepsItsCompareDiagnostic() {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val fixture = SyncDavTestServer()
        java.io.File(fixture.right, ".materialfiles-sync-$id.stage").writeText("staged")
        val task = SyncTask(id, "Compare failure", fixture.leftPath.toUri().toString(),
            fixture.rightPath.toUri().toString(), SyncMode.TWO_WAY)
        val journal = SyncRecoveryJournal(
            id = id, kind = SyncRecoveryKind.COPY, side = SyncSide.RIGHT,
            relativePath = "document.txt", sourceSide = SyncSide.LEFT,
            sourceRelativePath = "document.txt", sourceRootUri = task.leftUri,
            targetRootUri = task.rightUri,
            stageRelativePath = ".materialfiles-sync-$id.stage"
        )
        repository.insert(SyncRecord(task, status = SyncStatus.PAUSED, detail = "recovery_required"))
        repository.saveRecoveryJournal(id, journal)
        SyncManager.refresh()
        val controller = Robolectric.buildActivity(
            SyncRecoveryActivity::class.java, SyncRecoveryActivity.createIntent(application, id)
        ).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val rows = activity.findViewById<ViewGroup>(R.id.recoveryScroll)
            await(condition = {
                layout(activity.window.decorView)
                rows.childCount == 1 &&
                    activity.findViewById<TextView>(R.id.statusText)?.text ==
                    activity.getString(R.string.sync_recovery_intro) &&
                    activity.findViewById<MaterialButton>(R.id.reloadButton)?.visibility == View.GONE
            }, failureDescription = {
                "Recovery inventory did not complete; rows=${rows.childCount}, status=" +
                    activity.findViewById<TextView>(R.id.statusText)?.text
            })
            val compare = descendants(rows).filterIsInstance<MaterialButton>().first {
                it.id == R.id.compareButton
            }
            fixture.forbiddenPaths += "/right"
            compare.performClick()
            await(condition = {
                activity.findViewById<TextView>(R.id.statusText)?.text ==
                    activity.getString(R.string.sync_recovery_compare_failed) &&
                    activity.findViewById<MaterialButton>(R.id.reloadButton)?.visibility == View.VISIBLE
            }, failureDescription = {
                "Comparison failure was misreported; status=" +
                    activity.findViewById<TextView>(R.id.statusText)?.text + ", detail=" +
                    activity.findViewById<TextView>(R.id.progressText)?.text
            })
            assertFalse(activity.findViewById<TextView>(R.id.statusText)!!.text ==
                activity.getString(R.string.sync_recovery_load_failed))
        } finally {
            controller.pause().stop().destroy()
            repository.removeRecoveryJournal(id, journal.id)
            repository.remove(id)
            SyncManager.refresh()
            fixture.close()
        }
    }

    @Test fun successfulLegacyCompareKeepsReloadAvailableForIncompleteInventory() {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val fixture = SyncDavTestServer()
        val stage = java.io.File(fixture.left, ".materialfiles-sync-$id.stage")
            .apply { writeText("legacy stage") }
        java.io.File(fixture.right, "blocked").mkdirs()
        fixture.forbiddenPaths += "/right/blocked"
        val task = SyncTask(id, "Partial legacy recovery", fixture.leftPath.toUri().toString(),
            fixture.rightPath.toUri().toString(), SyncMode.TWO_WAY)
        repository.insert(SyncRecord(task, status = SyncStatus.PAUSED, detail = "recovery_required"))
        SyncManager.refresh()
        val controller = Robolectric.buildActivity(
            SyncRecoveryActivity::class.java, SyncRecoveryActivity.createIntent(application, id)
        ).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val rows = activity.findViewById<ViewGroup>(R.id.recoveryScroll)
            await(condition = {
                layout(activity.window.decorView)
                rows.childCount == 1 &&
                    activity.findViewById<TextView>(R.id.statusText)?.text ==
                    activity.getString(R.string.sync_recovery_load_failed)
            }, failureDescription = {
                "Expected partial legacy inventory; rows=${rows.childCount}, status=" +
                    activity.findViewById<TextView>(R.id.statusText)?.text
            })
            descendants(rows).filterIsInstance<MaterialButton>().first {
                it.id == R.id.compareButton
            }.performClick()
            descendants(rows).filterIsInstance<MaterialButton>().first {
                it.id == R.id.detailsButton
            }.performClick()
            await(condition = {
                descendants(rows).filterIsInstance<TextView>().any { it.text.contains(digest("legacy stage")) } &&
                    activity.findViewById<TextView>(R.id.statusText)?.text ==
                    activity.getString(R.string.sync_recovery_inventory_incomplete)
            }, failureDescription = {
                "Legacy comparison did not retain incomplete-inventory state; status=" +
                    activity.findViewById<TextView>(R.id.statusText)?.text + ", detail=" +
                    activity.findViewById<TextView>(R.id.progressText)?.text
            })
            assertEquals(View.VISIBLE, activity.findViewById<MaterialButton>(R.id.reloadButton).visibility)
            assertEquals(View.GONE, activity.findViewById<MaterialButton>(R.id.syncNowButton).visibility)
            assertTrue(stage.exists())
        } finally {
            controller.pause().stop().destroy()
            repository.remove(id)
            SyncManager.refresh()
            fixture.close()
        }
    }

    @Test @Config(qualifiers = "ja") fun japaneseScreenSupportsMirrorAndRetainsChoicesAcrossRotation() {
        exerciseScreen { controller ->
            var activity = controller.get()
            activity.findViewById<MaterialButton>(R.id.useAllRightButton).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<MaterialButton>(R.id.reviewButton).isEnabled)
            activity.findViewById<MaterialRadioButton>(R.id.mirrorLeftRadio).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("ファイル・フォルダーごとに選ぶ", activity.getString(R.string.sync_resolution_individual))
            assertTrue(activity.findViewById<TextView>(R.id.selectionSummary).text.contains("左側 → 右側"))
            controller.configurationChange()
            activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            layout(activity.window.decorView)
            await { activity.findViewById<MaterialRadioButton>(R.id.mirrorLeftRadio)?.isChecked == true }
            activity.findViewById<MaterialRadioButton>(R.id.individualRadio).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(activity.findViewById<MaterialButton>(R.id.reviewButton).isEnabled)
        }
    }

    private fun exerciseScreen(fileName: String = "same.txt", beforeShow: (SyncRecord) -> Unit = {},
        test: (ActivityController<SyncConflictActivity>) -> Unit) {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val previous = SyncEntry(false, 4, digest("prev"))
        val left = mapOf(fileName to SyncEntry(false, 4, digest("left")))
        val right = mapOf(fileName to SyncEntry(false, 4, digest("rght")))
        val baseline = mapOf(fileName to previous)
        val plan = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, baseline, "roots")
        val task = SyncTask(id, "Review", "file:///left", "file:///right", SyncMode.TWO_WAY)
        repository.insert(SyncRecord(task, status = SyncStatus.CONFLICT,
            pendingPlanFingerprint = plan.fingerprint, conflicts = plan.conflicts))
        repository.checkpoint(id, emptyMap(), baseline)
        repository.saveComparison(id, SyncComparison(left, right, baseline, plan.fingerprint, "roots", plan.conflicts))
        SyncManager.refresh()
        beforeShow(SyncManager.records.value.single { it.task.id == id })
        val controller = Robolectric.buildActivity(SyncConflictActivity::class.java,
            SyncConflictActivity.createIntent(application, id)).setup().visible()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            await { layout(activity.window.decorView)
                activity.findViewById<View>(R.id.comparisonList)?.visibility == View.VISIBLE &&
                activity.findViewById<View>(R.id.individualRadio) != null }
            test(controller)
        } finally {
            controller.pause().stop().destroy()
            repository.remove(id)
            SyncManager.refresh()
        }
    }

    private fun saveTask(name: String): String {
        val id = UUID.randomUUID().toString()
        val repository = taskRepository()
        repository.insert(SyncRecord(SyncTask(id, name, "file:///left", "file:///right", SyncMode.TWO_WAY)))
        SyncManager.refresh()
        return id
    }

    private fun saveConflict(name: String): String {
        val id = UUID.randomUUID().toString()
        val fileName = "$name.txt"
        val baseline = mapOf(fileName to SyncEntry(false, 4, digest("baseline-$name")))
        val left = mapOf(fileName to SyncEntry(false, 4, digest("left-$name")))
        val right = mapOf(fileName to SyncEntry(false, 4, digest("right-$name")))
        val plan = SyncPlanner.plan(SyncMode.TWO_WAY, left, right, baseline, "roots-$id")
        val task = SyncTask(id, name, "file:///left", "file:///right", SyncMode.TWO_WAY)
        val repository = taskRepository()
        repository.insert(SyncRecord(task, status = SyncStatus.CONFLICT,
            pendingPlanFingerprint = plan.fingerprint, conflicts = plan.conflicts))
        repository.checkpoint(id, emptyMap(), baseline)
        repository.saveComparison(id,
            SyncComparison(left, right, baseline, plan.fingerprint, "roots-$id", plan.conflicts))
        SyncManager.refresh()
        return id
    }

    private fun taskRepository(): SyncRepository =
        (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository

    private fun launchTaskActivity(intent: Intent, state: Bundle? = null): ActivityController<SyncTaskActivity> {
        val controller = Robolectric.buildActivity(SyncTaskActivity::class.java, intent).create(state).start()
        val activity = controller.get()
        activity.supportFragmentManager.executePendingTransactions()
        activity.findViewById<MaterialSwitch>(R.id.logSwitch)?.showText = false
        activity.findViewById<MaterialSwitch>(R.id.enabledSwitch)?.showText = false
        activity.findViewById<MaterialSwitch>(R.id.loggingSwitch)?.showText = false
        controller.resume()
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        return controller
    }

    private fun taskFragment(activity: SyncTaskActivity): SyncTaskDetailFragment =
        activity.supportFragmentManager.fragments.filterIsInstance<SyncTaskDetailFragment>().single()

    private fun conflictFragment(activity: SyncConflictActivity): SyncConflictFragment =
        activity.supportFragmentManager.fragments.filterIsInstance<SyncConflictFragment>().single()

    // Robolectric cannot recreate Android's real task stack; call the activity delivery hook
    // directly to verify that an already-running screen handles the incoming route correctly.
    private fun deliverNewIntent(activity: Activity, intent: Intent) {
        val method = generateSequence(activity.javaClass as Class<*>?) { it.superclass }
            .mapNotNull { type -> runCatching { type.getDeclaredMethod("onNewIntent", Intent::class.java) }
                .getOrNull() }
            .first()
        method.isAccessible = true
        method.invoke(activity, intent)
    }

    private fun layout(view: View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1920)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun await(failureDescription: () -> String = { "condition not met" }, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("Comparison screen did not become ready: ${failureDescription()}", condition())
    }
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    // Robolectric resets SQLite's connection registry between methods, while Kotlin objects survive.
    private fun resetSyncManager(reopen: Boolean) {
        val repositoryLazy = managerField("repository\$delegate").get(SyncManager) as Lazy<*>
        val repository = if (repositoryLazy.isInitialized()) repositoryLazy.value as SyncRepository else null
        val databaseField = SyncRepository::class.java.getDeclaredField("database").apply { isAccessible = true }
        repository?.let { (databaseField.get(it) as SQLiteDatabase).close() }
        @Suppress("UNCHECKED_CAST")
        (managerField("mutableRecords").get(SyncManager) as MutableStateFlow<List<SyncRecord>>).value = emptyList()
        managerField("initialized").setBoolean(SyncManager, false)
        val application = RuntimeEnvironment.getApplication()
        java.io.File(application.noBackupFilesDir, "folder-sync.db").delete()
        if (reopen && repository != null) {
            databaseField.set(repository, databaseField.get(SyncRepository(application)))
        }
    }

    private fun managerField(name: String) = SyncManager.javaClass.getDeclaredField(name).apply { isAccessible = true }

    private class UiSyncCallbacks : SyncCallbacks {
        override val loggingEnabled = false
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }

    private fun invokeRecoveryConfirmation(
        fragment: SyncRecoveryFragment,
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison,
        action: SyncRecoveryAction
    ): String {
        val method = SyncRecoveryFragment::class.java.getDeclaredMethod(
            "confirmAction", SyncRecoveryItem::class.java,
            SyncRecoveryComparison::class.java, SyncRecoveryAction::class.java
        ).apply { isAccessible = true }
        method.invoke(fragment, item, comparison, action)
        val confirmation = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        confirmation.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val details = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        assertNotSame(confirmation, details)
        val message = details.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
        details.dismiss()
        confirmation.dismiss()
        return message
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }

}
