/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.StartupRecovery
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
import java.util.UUID
import java.security.MessageDigest
import me.zhanghai.android.files.viewer.video.VideoPreviewActivity

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class SyncConflictUiTest {
    @Before fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        TestFileSystemProvider.install()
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

    private fun exerciseScreen(fileName: String = "same.txt", test: (ActivityController<SyncConflictActivity>) -> Unit) {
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

    private fun layout(view: View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1080, 1920)
        shadowOf(Looper.getMainLooper()).idle()
    }
    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("Comparison screen did not become ready", condition())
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

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
}
