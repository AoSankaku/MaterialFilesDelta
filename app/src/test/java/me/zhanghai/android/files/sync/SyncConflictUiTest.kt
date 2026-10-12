/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.materialswitch.MaterialSwitch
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
import java.util.UUID
import java.security.MessageDigest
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

    @Test fun recoveryRequiredTaskRoutesItsSyncAndResumeButtonsToRecoveryScreen() {
        val application = RuntimeEnvironment.getApplication()
        val repository = (managerField("repository\$delegate").get(SyncManager) as Lazy<*>).value as SyncRepository
        val id = UUID.randomUUID().toString()
        val task = SyncTask(id, "Recover", "file:///left", "file:///right", SyncMode.TWO_WAY)
        repository.insert(SyncRecord(task, status = SyncStatus.PAUSED, detail = "recovery_required"))
        SyncManager.refresh()
        try {
            for (buttonId in listOf(R.id.recoveryButton, R.id.syncNowButton, R.id.pauseButton)) {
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
                        activity.findViewById<MaterialButton>(R.id.recoveryButton)?.visibility == View.VISIBLE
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
            val recoveryRows = activity.findViewById<ViewGroup>(R.id.recoveryRows)
            await(condition = {
                recoveryRows.childCount == 1 &&
                    descendants(recoveryRows).filterIsInstance<TextView>().any {
                        it.text.contains(digest("legacy staged text"))
                    }
            }, failureDescription = {
                val status = activity.findViewById<TextView>(R.id.statusText)?.text
                val renderedRows = descendants(recoveryRows).filterIsInstance<TextView>()
                    .map { it.text.toString() }.toList().take(8)
                "Recovery artifact hash did not render; status=$status, rows=${recoveryRows.childCount}, " +
                    "rendered=$renderedRows, records=${SyncManager.records.value}"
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
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as AlertDialog
        val message = dialog.findViewById<TextView>(android.R.id.message)?.text?.toString().orEmpty()
        dialog.dismiss()
        return message
    }

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it.toInt() and 255) }
}
