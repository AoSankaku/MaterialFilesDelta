/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import android.test.InstrumentationTestCase
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import java.io.File
import java.util.UUID
import me.zhanghai.android.files.R

/** Exercises the actual screens with disposable records; never executes a sync plan. */
class SyncScreenDeviceTest : InstrumentationTestCase() {
    private val activities = mutableListOf<Activity>()
    private val ids = mutableListOf<String>()
    private lateinit var repository: SyncRepository
    private var previousBackground = false
    private var previousMobileBlock = true

    override fun setUp() {
        super.setUp()
        repository = SyncRepository(instrumentation.targetContext)
        previousBackground = SyncManager.backgroundEnabled
        previousMobileBlock = SyncManager.blockMobileTwoWay
        assertTrue(SyncManager.setBackgroundEnabled(instrumentation.targetContext, false))
        SyncManager.setBlockMobileTwoWay(true)
    }

    override fun tearDown() {
        try {
            onMain { activities.asReversed().forEach { it.finish() } }
            ids.forEach { SyncManager.deleteTask(it) }
            SyncManager.setBlockMobileTwoWay(previousMobileBlock)
            SyncManager.setBackgroundEnabled(instrumentation.targetContext, previousBackground)
            repository.close()
        } finally {
            super.tearDown()
        }
    }

    fun testKnownScanProgressMatchesOverviewDetailsAndReopenedScreen() {
        val fixture = insert("Scan progress", SyncStatus.SCANNING)
        val id = fixture.task.id
        val scan = SyncScanProgress(SyncScanStage.CHECKING, SyncSide.RIGHT, 1, 2,
            512L * 1024 * 1024, 1024L * 1024 * 1024)
        val record = fixture.copy(scanProgress = scan, estimatedRemainingMillis = 120_000)
        repository.update(record)
        onMain { SyncManager.refresh() }
        val expected = SyncProgressPresentation.from(instrumentation.targetContext, record).text
        val overview = launch(Intent(instrumentation.targetContext, SyncActivity::class.java))
        await("Overview should show the percentage and checked totals") {
            var value = ""
            onMain {
                value = overview.findViewById<LinearLayout>(R.id.tasksContainer)
                    .getChildAt(0).findViewById<TextView>(R.id.progressText).text.toString()
            }
            value == expected
        }
        onMain {
            val row = overview.findViewById<LinearLayout>(R.id.tasksContainer).getChildAt(0)
            assertTrue(row.findViewById<ProgressBar>(R.id.progress).isShown)
            assertEquals(500, row.findViewById<ProgressBar>(R.id.progress).progress)
        }
        capture("in-app-scan-overview")
        val firstDetail = launch(SyncTaskActivity.createIntent(instrumentation.targetContext, id))
        await("Detail should show the same scan progress") { text(firstDetail, R.id.progressText) == expected }
        onMain {
            val progress = firstDetail.findViewById<ProgressBar>(R.id.progress)
            assertFalse(progress.isIndeterminate)
            assertEquals(1000, progress.max)
            assertEquals(500, progress.progress)
        }
        capture("in-app-scan-detail")
        onMain { firstDetail.finish() }
        instrumentation.waitForIdleSync()
        val reopened = launch(SyncTaskActivity.createIntent(instrumentation.targetContext, id))
        await("Reopening detail should retain the percentage") { text(reopened, R.id.progressText) == expected }
        repository.update(record.copy(scanProgress = SyncScanProgress(SyncScanStage.DISCOVERING,
            SyncSide.LEFT, 123, finalCheck = true)))
        onMain { SyncManager.refresh() }
        await("Final inventory should use the counting stage") {
            text(reopened, R.id.progressText).contains(reopened.getString(R.string.sync_scan_final_check)) &&
                text(reopened, R.id.progressText).contains("123") &&
                text(reopened, R.id.progressText).contains(reopened.getString(
                    R.string.sync_eta_collecting, reopened.getString(R.string.sync_eta_final_phase)))
        }
        onMain { assertTrue(reopened.findViewById<ProgressBar>(R.id.progress).isIndeterminate) }
        val finalChecking = record.copy(scanProgress = scan.copy(finalCheck = true),
            estimatedRemainingMillis = 60_000)
        repository.update(finalChecking)
        onMain { SyncManager.refresh() }
        val finalDisplay = SyncProgressPresentation.from(instrumentation.targetContext, finalChecking)
        await("Final verification should show its own remaining time") {
            text(reopened, R.id.progressText) == finalDisplay.text
        }

        // Transfer bytes must advance both app screens before the first operation completes.
        var currentDetail = reopened
        for (percent in listOf(25, 50, 75)) {
            val transferring = record.copy(status = SyncStatus.SYNCING, scanProgress = null,
                completed = 0, total = 4, bytes = 1024L * 1024 * 1024 * percent / 100,
                totalBytes = 1024L * 1024 * 1024,
                estimatedRemainingMillis = (100 - percent) * 6_000L)
            repository.update(transferring)
            onMain { SyncManager.refresh() }
            val display = SyncProgressPresentation.from(instrumentation.targetContext, transferring)
            await("Transfer percentage and capacity should update detail") {
                text(currentDetail, R.id.progressText) == display.text
            }
            onMain { currentDetail.finish() }
            instrumentation.waitForIdleSync()
            await("Returning to overview should show the latest percentage and capacity") {
                var overviewText = ""
                onMain {
                    overviewText = overview.findViewById<LinearLayout>(R.id.tasksContainer)
                        .getChildAt(0).findViewById<TextView>(R.id.progressText).text.toString()
                }
                overviewText == display.text
            }
            if (percent == 50) capture("in-app-transfer-overview")
            currentDetail = launch(SyncTaskActivity.createIntent(instrumentation.targetContext, id))
            await("Reopened detail should retain transfer figures") { text(currentDetail, R.id.progressText) == display.text }
            if (percent == 50) capture("in-app-transfer-detail")
            onMain {
                val row = overview.findViewById<LinearLayout>(R.id.tasksContainer).getChildAt(0)
                assertEquals(percent * 10, row.findViewById<ProgressBar>(R.id.progress).progress)
                assertEquals(percent * 10, currentDetail.findViewById<ProgressBar>(R.id.progress).progress)
                val notification = SyncNotifications.progress(instrumentation.targetContext, transferring)
                assertEquals(display.text, notification.extras.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT))
                assertEquals(display.remainingText,
                    notification.extras.getCharSequence(android.app.Notification.EXTRA_SUB_TEXT))
            }
        }
        repository.update(record.copy(status = SyncStatus.COMPLETE, scanProgress = null))
        onMain { SyncManager.refresh() }
        await("Finished task should hide detail progress") {
            var hidden = false
            onMain {
                hidden = currentDetail.findViewById<TextView>(R.id.progressText).visibility == View.GONE
            }
            hidden
        }
        onMain { currentDetail.finish() }
        instrumentation.waitForIdleSync()
        await("Finished task should hide overview progress") {
            var hidden = false
            onMain {
                hidden = overview.findViewById<LinearLayout>(R.id.tasksContainer).getChildAt(0)
                    .findViewById<TextView>(R.id.progressText).visibility == View.GONE
            }
            hidden
        }
    }

    fun testOverviewSummarizesRecoveryAndOpensSeparateDetailAndCreateScreens() {
        val complete = insert("Camera backup", SyncStatus.COMPLETE)
        insert("Documents", SyncStatus.ERROR)
        insert("Photos", SyncStatus.CONFLICT)
        insert("Archive", SyncStatus.PAUSED, "recovery_required")
        onMain { SyncManager.refresh() }
        val overview = launch(Intent(instrumentation.targetContext, SyncActivity::class.java))
        await("Overview should include every fixture state") {
            text(overview, R.id.summaryCounts) == overview.getString(
                R.string.sync_summary_counts, 1, 2, 0, 1, 0
            )
        }
        assertEquals(overview.getString(R.string.sync_summary_error), text(overview, R.id.summaryTitle))
        var recoveryLabel = ""
        onMain {
            assertFalse("Existing tasks should take priority over introductory copy",
                overview.findViewById<View>(R.id.introText).isShown)
            val rows = overview.findViewById<LinearLayout>(R.id.tasksContainer)
            assertEquals(4, rows.childCount)
            recoveryLabel = rows.getChildAt(3).findViewById<TextView>(R.id.statusText).text.toString()
        }
        assertEquals(overview.getString(R.string.sync_status_recovery_required), recoveryLabel)
        capture("overview")
        onMain { overview.findViewById<NestedScrollView>(R.id.scrollView).fullScroll(View.FOCUS_DOWN) }
        instrumentation.waitForIdleSync()
        onMain {
            for (id in listOf(R.id.notificationSettingsButton, R.id.batterySettingsButton)) {
                val button = overview.findViewById<TextView>(id)
                assertTrue("System settings button must fit its translated label", button.layout != null)
                for (line in 0 until button.layout.lineCount) {
                    assertEquals("System settings label must not be truncated", 0,
                        button.layout.getEllipsisCount(line))
                }
                assertTrue("System settings button must wrap vertically", button.height >=
                    button.layout.height + button.compoundPaddingTop + button.compoundPaddingBottom)
            }
        }
        capture("global-settings")
        onMain { overview.findViewById<NestedScrollView>(R.id.scrollView).fullScroll(View.FOCUS_UP) }
        val detail = openTaskScreen {
            overview.findViewById<LinearLayout>(R.id.tasksContainer).getChildAt(0).performClick()
        }
        await("Tapped row should open its own task") {
            detail.intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID) == complete.task.id &&
                text(detail, R.id.pathsText).isNotBlank()
        }
        assertEquals("Camera backup", detail.title.toString())
        capture("detail")
        onMain { detail.finish() }
        instrumentation.waitForIdleSync()
        val create = openTaskScreen {
            overview.findViewById<View>(R.id.addTaskButton).performClick()
        }
        assertNull(create.intent.getStringExtra(SyncTaskActivity.EXTRA_TASK_ID))
        await("Creation screen should have folder selectors") {
            var visible = false
            onMain { visible = create.findViewById<View>(R.id.leftPathButton)?.isShown == true }
            visible
        }
        capture("create")
        onMain {
            create.findViewById<TextView>(R.id.taskNameEdit).text = "Rotation draft"
            create.findViewById<View>(R.id.twoWayRadio).performClick()
        }
        val recreated = openTaskScreen { create.recreate() }
        await("Creation draft should survive screen recreation") {
            text(recreated, R.id.taskNameEdit) == "Rotation draft"
        }
        onMain {
            assertTrue(recreated.findViewById<android.widget.RadioButton>(R.id.twoWayRadio).isChecked)
        }
    }

    fun testTaskOverridesCanBeEnabledDisabledAndResetWithoutResolvingConflict() {
        assertTrue("Disposable emulator must grant sync notifications",
            SyncManager.notificationsAllowed(instrumentation.targetContext))
        val fixture = insert("Two-way documents", SyncStatus.CONFLICT)
        val baseline = mapOf("same.txt" to SyncEntry(false, 3, "old-content-digest"))
        repository.checkpoint(fixture.task.id, emptyMap(), baseline)
        onMain { SyncManager.refresh() }
        val detail = launch(SyncTaskActivity.createIntent(instrumentation.targetContext, fixture.task.id))
        await("Details should show inherited policy") {
            text(detail, R.id.backgroundOverrideButton).contains(globalChoice(detail, false))
        }
        choose(detail, R.id.backgroundOverrideButton, detail.getString(R.string.sync_override_value_on))
        await("Explicit background on should persist") {
            repository.get(fixture.task.id)?.task?.backgroundEnabledOverride == true
        }
        assertFalse("A task override must not change the global default", SyncManager.backgroundEnabled)
        choose(detail, R.id.backgroundOverrideButton, detail.getString(R.string.sync_override_value_off))
        await("Explicit background off should persist") {
            repository.get(fixture.task.id)?.task?.backgroundEnabledOverride == false
        }
        choose(detail, R.id.backgroundOverrideButton, globalChoice(detail, false))
        await("Selecting the global choice should clear the override") {
            repository.get(fixture.task.id)?.task?.backgroundEnabledOverride == null
        }
        assertTrue(SyncManager.setBackgroundEnabled(instrumentation.targetContext, true))
        await("An inherited policy label should update live") {
            text(detail, R.id.backgroundOverrideButton).contains(globalChoice(detail, true))
        }
        choose(detail, R.id.mobileOverrideButton, detail.getString(R.string.sync_override_value_on))
        await("Mobile on should allow remote two-way sync") {
            repository.get(fixture.task.id)?.task?.blockMobileTwoWayOverride == false
        }
        assertTrue(SyncManager.blockMobileTwoWay)
        choose(detail, R.id.mobileOverrideButton, detail.getString(R.string.sync_override_value_off))
        await("Mobile off should block remote two-way sync") {
            repository.get(fixture.task.id)?.task?.blockMobileTwoWayOverride == true
        }
        choose(detail, R.id.mobileOverrideButton, globalChoice(detail, false))
        await("Mobile inheritance should clear the override") {
            repository.get(fixture.task.id)?.task?.blockMobileTwoWayOverride == null
        }
        SyncManager.setBlockMobileTwoWay(false)
        await("Inherited mobile label should update live") {
            text(detail, R.id.mobileOverrideButton).contains(globalChoice(detail, true))
        }
        val saved = repository.get(fixture.task.id)!!
        assertEquals(SyncStatus.CONFLICT, saved.status)
        assertEquals(listOf("same.txt"), saved.conflicts)
        assertEquals(baseline, saved.baseline)
        assertFalse(saved.task.enabled)
        assertNull(saved.pendingPlanFingerprint)
        onMain { detail.findViewById<View>(R.id.syncNowButton).performClick() }
        await("Conflict review should remain available") {
            instrumentation.uiAutomation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByText(detail.getString(R.string.sync_conflict_title))
                ?.isNotEmpty() == true
        }
        capture("conflict-review")
        instrumentation.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
    }

    private fun insert(name: String, status: SyncStatus, detail: String = ""): SyncRecord {
        val id = UUID.randomUUID().toString()
        ids += id
        val task = SyncTask(id, name, "file:///storage/emulated/0/Documents/Left",
            "file:///storage/emulated/0/Documents/Right", SyncMode.TWO_WAY, enabled = false)
        val record = SyncRecord(task, status, lastRunMillis = System.currentTimeMillis(), detail = detail,
            conflicts = if (status == SyncStatus.CONFLICT) listOf("same.txt") else emptyList())
        repository.insert(record)
        return record
    }

    private fun launch(intent: Intent): Activity = instrumentation.startActivitySync(
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    ).also {
        activities += it
        instrumentation.waitForIdleSync()
    }

    private fun openTaskScreen(click: () -> Unit): Activity {
        val monitor = instrumentation.addMonitor(SyncTaskActivity::class.java.name, null, false)
        try {
            onMain(click)
            val activity = instrumentation.waitForMonitorWithTimeout(monitor, 5_000)
            assertNotNull("Task row/add action should open a separate activity", activity)
            activities += activity
            instrumentation.waitForIdleSync()
            return activity
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    private fun choose(activity: Activity, button: Int, choice: String) {
        onMain { activity.findViewById<View>(button).performClick() }
        await("Policy choice should be accessible: $choice") {
            val matches = instrumentation.uiAutomation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByText(choice).orEmpty()
            val node = matches.firstOrNull { it.text?.toString() == choice } ?: return@await false
            var clickable: AccessibilityNodeInfo? = node
            while (clickable != null && !clickable.isClickable) clickable = clickable.parent
            clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        instrumentation.waitForIdleSync()
    }

    private fun globalChoice(activity: Activity, on: Boolean): String = activity.getString(
        R.string.sync_override_use_global,
        activity.getString(if (on) R.string.sync_override_value_on else R.string.sync_override_value_off)
    )

    private fun text(activity: Activity, id: Int): String {
        var result = ""
        onMain { result = activity.findViewById<TextView>(id)?.text?.toString().orEmpty() }
        return result
    }

    private fun capture(name: String) {
        instrumentation.waitForIdleSync()
        SystemClock.sleep(250)
        val screenshot = instrumentation.uiAutomation.takeScreenshot() ?: return
        val directory = File(instrumentation.targetContext.getExternalFilesDir(null), "sync-ui-verification")
        directory.mkdirs()
        File(directory, "$name.png").outputStream().use {
            screenshot.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        screenshot.recycle()
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync(action)

    private fun await(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        fail(message)
    }
}
