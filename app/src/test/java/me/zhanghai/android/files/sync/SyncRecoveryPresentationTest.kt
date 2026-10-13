/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncRecoveryFragmentBinding
import me.zhanghai.android.files.databinding.SyncRecoveryItemBinding
import com.google.android.material.button.MaterialButton
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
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
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class SyncRecoveryPresentationTest {
    private lateinit var controller: ActivityController<HostActivity>
    private lateinit var activity: HostActivity
    private lateinit var fragment: SyncRecoveryFragment

    @Before fun setUp() {
        controller = Robolectric.buildActivity(HostActivity::class.java).setup()
        activity = controller.get()
        fragment = SyncRecoveryFragment.newInstance("presentation-test")
        activity.supportFragmentManager.beginTransaction()
            .add(fragment, "recovery-presentation-test")
            .setMaxLifecycle(fragment, Lifecycle.State.CREATED)
            .commitNow()
    }

    @After fun tearDown() {
        controller.pause().stop().destroy()
    }

    @Test fun cleanupSourceUsesMatchingStageVersion() {
        val path = "folder/.materialfiles-sync-stage.stage"
        val rendered = render(item(path), comparison(item(path), listOf(present(SyncRecoveryRole.STAGE, path))))

        assertCleanupState(rendered, path, R.string.sync_recovery_version_file)
    }

    @Test fun cleanupSourceUsesMatchingBackupVersion() {
        val path = "folder/.materialfiles-sync-backup.backup"
        val item = item(path, stage = null, backup = path)
        val rendered = render(item, comparison(item, listOf(present(SyncRecoveryRole.BACKUP, path))))

        assertCleanupState(rendered, path, R.string.sync_recovery_version_file)
    }

    @Test fun cleanupSourcePreservesMissingAndUnreadableStates() {
        val path = "folder/.materialfiles-sync-stage.stage"
        val item = item(path)
        val missing = SyncRecoveryVersion(
            SyncRecoveryRole.STAGE, item.side, path, state = SyncRecoveryVersionState.MISSING
        )
        val unreadable = SyncRecoveryVersion(
            SyncRecoveryRole.STAGE, item.side, path, state = SyncRecoveryVersionState.UNREADABLE
        )

        assertCleanupState(render(item, comparison(item, listOf(missing))), path,
            R.string.sync_recovery_version_missing)
        assertCleanupState(render(item, comparison(item, listOf(unreadable))), path,
            R.string.sync_recovery_version_unreadable)
    }

    @Test fun explicitCleanupSourceVersionTakesPrecedence() {
        val path = "folder/.materialfiles-sync-stage.stage"
        val item = item(path)
        val stage = present(SyncRecoveryRole.STAGE, path)
        val explicitMissing = SyncRecoveryVersion(
            SyncRecoveryRole.CLEANUP_SOURCE, item.side, path,
            state = SyncRecoveryVersionState.MISSING
        )

        val rendered = render(item, comparison(item, listOf(stage, explicitMissing)))

        assertCleanupState(rendered, path, R.string.sync_recovery_version_missing)
    }

    @Test fun cleanupSourceDoesNotReuseStageFromAnotherSide() {
        val path = "folder/.materialfiles-sync-stage.stage"
        val item = item(path)
        val stage = present(SyncRecoveryRole.STAGE, path, side = SyncSide.LEFT)

        assertCleanupState(render(item, comparison(item, listOf(stage))), path,
            R.string.sync_recovery_version_missing)
    }

    @Test fun cleanupSourceDoesNotReuseStageAtAnotherPath() {
        val path = "folder/.materialfiles-sync-stage.stage"
        val item = item(path)
        val stage = present(SyncRecoveryRole.STAGE, "another/stage.stage")

        assertCleanupState(render(item, comparison(item, listOf(stage))), path,
            R.string.sync_recovery_version_missing)
    }

    @Test fun previewFailureUsesDismissablePersistentDialogWithoutLaunchingViewer() {
        val binding = SyncRecoveryFragmentBinding.inflate(activity.layoutInflater)
        SyncRecoveryFragment::class.java.getDeclaredField("_binding")
            .apply { isAccessible = true }.set(fragment, binding)
        val showFailure = SyncRecoveryFragment::class.java
            .getDeclaredMethod("showPreviewFailure", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }

        showFailure.invoke(fragment, R.string.sync_recovery_preview_unreadable)
        shadowOf(Looper.getMainLooper()).idle()

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        assertTrue(dialog.isShowing)
        assertEquals(activity.getString(R.string.sync_recovery_preview_unreadable),
            dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text)
        assertEquals(activity.getString(android.R.string.ok),
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).text)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(dialog.isShowing)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
    }

    @Test fun applyFailureDialogIncludesUnwrappedOperationReason() {
        attachBinding()
        val showFailure = SyncRecoveryFragment::class.java
            .getDeclaredMethod("showApplyFailure", Throwable::class.java)
            .apply { isAccessible = true }

        showFailure.invoke(fragment,
            SyncRecoveryException(java.io.IOException("Recovery artifact changed before capture")))

        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val message = dialog.findViewById<android.widget.TextView>(android.R.id.message)?.text.toString()
        assertTrue(message.contains(activity.getString(R.string.sync_recovery_apply_failed)))
        assertTrue(message.contains("Recovery artifact changed before capture"))
        dialog.dismiss()
    }

    @Test fun wrappedApplyFailureKeepsSafeReasonAndRedactsCredentials() {
        val describe = SyncRecoveryFragment::class.java
            .getDeclaredMethod("safeFailureDescription", Throwable::class.java)
            .apply { isAccessible = true }
        val detail = describe.invoke(fragment, SyncRecoveryException(java.io.IOException(
            "HTTP 401\nAuthorization: Bearer hidden-access-value\n" +
                "Cookie: session=hidden-cookie\npassword=hidden-password token=hidden-token"
        ))) as String

        assertTrue(detail.contains("HTTP 401"))
        for (secret in listOf("hidden-access-value", "hidden-cookie", "hidden-password", "hidden-token")) {
            assertFalse(detail, detail.contains(secret))
        }
    }

    @Test fun previewFailureIsIgnoredAfterTheFragmentDetaches() {
        attachBinding()
        activity.supportFragmentManager.beginTransaction().remove(fragment).commitNow()
        val showFailure = SyncRecoveryFragment::class.java
            .getDeclaredMethod("showPreviewFailure", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }

        showFailure.invoke(fragment, R.string.sync_recovery_preview_unreadable)

        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    @Test fun unreadableMediaWithoutDigestShowsUnreadableInsteadOfStale() {
        val validate = SyncRecoveryFragment::class.java
            .getDeclaredMethod("requirePreviewableInspection", SyncMediaInspectionResult::class.java, String::class.java)
            .apply { isAccessible = true }

        val failure = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
            validate.invoke(fragment,
                SyncMediaInspectionResult(SyncMediaInspectionStatus.UNREADABLE), "expected-digest")
        }

        assertEquals("PreviewUnreadableException", failure.targetException.javaClass.simpleName)
    }

    @Test fun collapsedCardShowsFilenameAndCompactVersionsAndDeduplicatesPreviewAliases() {
        val item = displayItem()
        val digest = "a".repeat(64)
        val entry = SyncEntry(false, 8192, digest)
        val stagePath = item.stageRelativePath!!
        val comparison = comparison(item, listOf(
            SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
                item.targetRelativePath!!, entry, digest),
            SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT, stagePath, entry, digest),
            SyncRecoveryVersion(SyncRecoveryRole.CLEANUP_SOURCE, SyncSide.RIGHT,
                stagePath, entry, digest),
            SyncRecoveryVersion(SyncRecoveryRole.SOURCE, SyncSide.LEFT,
                "source/song.flac", SyncEntry(true, 0, digest), digest)
        )).copy(availableActions = setOf(SyncRecoveryAction.CONTINUE))

        val binding = bindRow(item, comparison)
        val compactText = binding.compactVersions.childrenText()
        val stagePreviewLabel = activity.getString(R.string.sync_recovery_preview,
            activity.getString(R.string.sync_recovery_stage))

        assertEquals("track! song.flac", binding.fileNameText.text.toString())
        assertFalse(binding.detailsContainer.isVisible)
        assertTrue(compactText.contains(activity.getString(R.string.sync_recovery_compact_same)))
        assertFalse(compactText.contains(digest))
        assertFalse(compactText.contains("materialfiles-sync-"))
        assertEquals(1, binding.previews.childrenButtons().count {
            it.text.toString() == stagePreviewLabel
        })

        binding.detailsButton.performClick()
        assertTrue(binding.detailsContainer.isVisible)
        assertTrue(binding.versionsText.text.contains(digest))
        assertTrue(binding.versionsText.text.contains(stagePath))
        bindRow(item, comparison, binding = binding)
        assertTrue("expanded state should survive a recycled row bind", binding.detailsContainer.isVisible)
    }

    @Test fun compactComparisonIncludesEntryTypeAndSizeAlongsideDigest() {
        val item = displayItem()
        val sameEmptyDigest = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        val comparison = comparison(item, listOf(
            SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
                item.targetRelativePath!!, SyncEntry(false, 0, sameEmptyDigest), sameEmptyDigest),
            SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT,
                item.stageRelativePath!!, SyncEntry(true, 0, sameEmptyDigest), sameEmptyDigest)
        ))

        val text = bindRow(item, comparison).compactVersions.childrenText()

        assertTrue(text.contains(activity.getString(R.string.sync_recovery_compact_different)))
        assertFalse(text.contains(activity.getString(R.string.sync_recovery_compact_same)))
        val details = render(item, comparison)
        assertTrue(details.contains(activity.getString(
            R.string.sync_recovery_different, activity.getString(R.string.sync_recovery_stage)
        )))
        assertFalse(details.contains(activity.getString(
            R.string.sync_recovery_same, activity.getString(R.string.sync_recovery_stage)
        )))
    }

    @Test fun onlyAvailableActionsAreShownAndBusyDoesNotDisableDetailsToggle() {
        val item = displayItem()
        val entry = SyncEntry(false, 8, "expected")
        val comparison = comparison(item, listOf(
            SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
                item.targetRelativePath!!, SyncEntry(false, 2, "old"), "old"),
            SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT,
                item.stageRelativePath!!, entry, "expected")
        )).copy(availableActions = setOf(SyncRecoveryAction.CONTINUE))

        val binding = bindRow(item, comparison, busy = true)

        assertEquals(View.VISIBLE, binding.continueButton.visibility)
        assertFalse(binding.continueButton.isEnabled)
        assertTrue(binding.continueDescriptionText.isVisible)
        assertEquals(View.GONE, binding.cleanupButton.visibility)
        assertEquals(View.GONE, binding.restoreStageButton.visibility)
        assertTrue(binding.detailsButton.isEnabled)
        assertFalse(binding.unavailableText.isVisible)
    }

    @Test fun continueCopyLabelsReplacementAndRecognizesAlreadyPublishedJournalAndLegacyTarget() {
        val digest = "c".repeat(64)
        val expected = SyncEntry(false, 10, "expected-entry")
        val base = displayItem(expectedSource = expected, expectedSourceSha256 = digest)
        val current = SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
            base.targetRelativePath!!, SyncEntry(false, 3, "old"), "old")
        val staged = SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT,
            base.stageRelativePath!!, expected, digest)
        val normal = comparison(base, listOf(current, staged))
            .copy(availableActions = setOf(SyncRecoveryAction.CONTINUE))
        val normalBinding = bindRow(base, normal)

        assertEquals(activity.getString(R.string.sync_recovery_finish_copy),
            normalBinding.continueButton.text.toString())
        assertTrue(normalBinding.continueDescriptionText.text.contains(
            activity.getString(R.string.sync_recovery_finish_copy_description)
        ))

        val publishedTarget = current.copy(entry = expected, sha256 = digest)
        val published = normal.copy(versions = listOf(publishedTarget, staged))
        val publishedBinding = bindRow(base, published)
        assertEquals(activity.getString(R.string.sync_recovery_finish_cleanup),
            publishedBinding.continueButton.text.toString())
        assertTrue(publishedBinding.continueDescriptionText.text.contains(
            activity.getString(R.string.sync_recovery_already_published_description)
        ))
        assertFalse(publishedBinding.continueDescriptionText.text.contains("Publish"))

        val legacyItem = base.copy(id = "legacy-published", journal = null)
        val source = SyncRecoveryVersion(SyncRecoveryRole.SOURCE, SyncSide.LEFT,
            "source/song.flac", expected, digest)
        val legacyComparison = comparison(legacyItem, listOf(source, publishedTarget, staged))
            .copy(availableActions = setOf(SyncRecoveryAction.CONTINUE))
        val legacyBinding = bindRow(legacyItem, legacyComparison)
        assertEquals(activity.getString(R.string.sync_recovery_finish_cleanup),
            legacyBinding.continueButton.text.toString())
        assertTrue(legacyBinding.continueDescriptionText.text.contains(
            activity.getString(R.string.sync_recovery_legacy_already_published_description)
        ))
    }

    @Test fun pendingCleanupExplainsResumeAndCleanupAsPreservingTheCurrentFile() {
        val item = displayItem(cleanupPath = "folder/.cleanup.stage")
        val entry = SyncEntry(false, 8, "content")
        val versions = listOf(
            SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
                item.targetRelativePath!!, SyncEntry(false, 8, "current"), "current"),
            SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT,
                item.stageRelativePath!!, entry, "content"),
            SyncRecoveryVersion(SyncRecoveryRole.CLEANUP_CAPTURE, SyncSide.RIGHT,
                item.journal!!.cleanupCaptureRelativePath!!, entry, "content")
        )
        val comparison = comparison(item, versions).copy(
            availableActions = setOf(SyncRecoveryAction.CONTINUE, SyncRecoveryAction.CLEANUP),
            removedArtifactRoles = mapOf(
                SyncRecoveryAction.CONTINUE to setOf(SyncRecoveryRole.STAGE,
                    SyncRecoveryRole.CLEANUP_CAPTURE),
                SyncRecoveryAction.CLEANUP to setOf(SyncRecoveryRole.STAGE,
                    SyncRecoveryRole.CLEANUP_CAPTURE)
            )
        )

        val binding = bindRow(item, comparison)

        assertEquals(activity.getString(R.string.sync_recovery_resume_cleanup),
            binding.continueButton.text.toString())
        assertEquals(activity.getString(R.string.sync_recovery_keep_current_file),
            binding.cleanupButton.text.toString())
        assertTrue(binding.continueDescriptionText.text.contains("current file"))
        assertTrue(binding.cleanupDescriptionText.text.contains("current file"))
        assertNotEquals(binding.continueDescriptionText.text, binding.cleanupDescriptionText.text)
    }

    @Test fun missingPendingCleanupKeepsRecordOnlyAndRemainingArtifactsDistinct() {
        val cleanupPath = "folder/.cleanup.stage"
        val capturePath = "folder/.cleanup.backup"
        val base = displayItem(cleanupPath = cleanupPath, cleanupCapturePath = capturePath,
            backupPath = "folder/.other.backup")
        val target = SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
            base.targetRelativePath!!, SyncEntry(false, 5, "target"), "target")
        val stageMissing = SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT,
            cleanupPath, state = SyncRecoveryVersionState.MISSING)
        val captureMissing = SyncRecoveryVersion(SyncRecoveryRole.CLEANUP_CAPTURE, SyncSide.RIGHT,
            capturePath, state = SyncRecoveryVersionState.MISSING)
        val backupPresent = SyncRecoveryVersion(SyncRecoveryRole.BACKUP, SyncSide.RIGHT,
            base.backupRelativePath!!, SyncEntry(false, 12, "other"), "other")
        val versions = listOf(target, stageMissing, captureMissing, backupPresent)
        val comparison = comparison(base, versions).copy(
            availableActions = setOf(SyncRecoveryAction.CONTINUE),
            removedArtifactRoles = mapOf(SyncRecoveryAction.CONTINUE to setOf(
                SyncRecoveryRole.STAGE, SyncRecoveryRole.CLEANUP_CAPTURE, SyncRecoveryRole.BACKUP
            ))
        )

        val binding = bindRow(base, comparison)

        assertEquals(activity.getString(R.string.sync_recovery_resume_cleanup),
            binding.continueButton.text.toString())
        assertTrue(binding.continueDescriptionText.text.contains(
            activity.getString(R.string.sync_recovery_resume_cleanup_remaining_description)
        ))

        val noOtherTemporary = comparison.copy(versions = listOf(target, stageMissing, captureMissing),
            removedArtifactRoles = mapOf(SyncRecoveryAction.CONTINUE to setOf(
                SyncRecoveryRole.STAGE, SyncRecoveryRole.CLEANUP_CAPTURE
            )))
        val recordOnlyBinding = bindRow(base, noOtherTemporary)
        assertEquals(activity.getString(R.string.sync_recovery_finish_cleanup),
            recordOnlyBinding.continueButton.text.toString())
        assertTrue(recordOnlyBinding.continueDescriptionText.text.contains(
            activity.getString(R.string.sync_recovery_cleanup_record_only_description)
        ))
    }

    @Test fun deletionAndCleanupActionsStateWhatTheyPreserveOrRemove() {
        val presentItem = displayItem(kind = SyncRecoveryKind.DELETE)
        val presentTarget = SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
            presentItem.targetRelativePath!!, SyncEntry(false, 22, "delete-me"), "delete-me")
        val deletion = comparison(presentItem, listOf(presentTarget))
            .copy(availableActions = setOf(SyncRecoveryAction.CONTINUE))
        val deletionBinding = bindRow(presentItem, deletion)
        assertEquals(activity.getString(R.string.sync_recovery_finish_deletion),
            deletionBinding.continueButton.text.toString())
        assertTrue(deletionBinding.continueDescriptionText.text.contains("Delete"))

        val missingItem = displayItem(kind = SyncRecoveryKind.DELETE)
        val missingTarget = presentTarget.copy(state = SyncRecoveryVersionState.MISSING,
            entry = null, sha256 = null)
        val missingDeletion = comparison(missingItem, listOf(missingTarget))
            .copy(availableActions = setOf(SyncRecoveryAction.CONTINUE))
        val missingDeletionBinding = bindRow(missingItem, missingDeletion)
        assertEquals(activity.getString(R.string.sync_recovery_finish_deletion_cleanup),
            missingDeletionBinding.continueButton.text.toString())
        assertTrue(missingDeletionBinding.continueDescriptionText.text.contains("without recreating"))

        val copyItem = displayItem()
        val copyTarget = SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
            copyItem.targetRelativePath!!, SyncEntry(false, 8, "current"), "current")
        val keepCurrent = comparison(copyItem, listOf(copyTarget))
            .copy(availableActions = setOf(SyncRecoveryAction.CLEANUP))
        val keepBinding = bindRow(copyItem, keepCurrent)
        assertEquals(activity.getString(R.string.sync_recovery_keep_current_file),
            keepBinding.cleanupButton.text.toString())
        assertTrue(keepBinding.cleanupDescriptionText.text.contains(
            activity.getString(R.string.sync_recovery_keep_current_record_only_description)
        ))

        val absentItem = displayItem()
        val absentTarget = copyTarget.copy(state = SyncRecoveryVersionState.MISSING,
            entry = null, sha256 = null)
        val clearRecord = comparison(absentItem, listOf(absentTarget))
            .copy(availableActions = setOf(SyncRecoveryAction.CLEANUP))
        val clearBinding = bindRow(absentItem, clearRecord)
        assertEquals(activity.getString(R.string.sync_recovery_clear_record),
            clearBinding.cleanupButton.text.toString())
        assertTrue(clearBinding.cleanupDescriptionText.text.contains("Leave the original absent"))

        val temp = SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT,
            absentItem.stageRelativePath!!, SyncEntry(false, 11, "temp"), "temp")
        val removeTemp = clearRecord.copy(versions = listOf(absentTarget, temp),
            removedArtifactRoles = mapOf(SyncRecoveryAction.CLEANUP to setOf(SyncRecoveryRole.STAGE)))
        val removeBinding = bindRow(absentItem, removeTemp)
        assertEquals(activity.getString(R.string.sync_recovery_remove_temporary),
            removeBinding.cleanupButton.text.toString())
        assertTrue(removeBinding.cleanupDescriptionText.text.contains("remove the reviewed"))
    }

    @Test fun compactConfirmationShowsEffectAndDetailsLeavesItOpen() {
        val digest = "d".repeat(64)
        val expected = SyncEntry(false, 24, "verified")
        val item = displayItem(expectedSource = expected, expectedSourceSha256 = digest)
        val stagePath = item.stageRelativePath!!
        val comparison = comparison(item, listOf(
            SyncRecoveryVersion(SyncRecoveryRole.TARGET, SyncSide.RIGHT,
                item.targetRelativePath!!, SyncEntry(false, 6, "old"), "old"),
            SyncRecoveryVersion(SyncRecoveryRole.STAGE, SyncSide.RIGHT, stagePath, expected, digest)
        )).copy(availableActions = setOf(SyncRecoveryAction.CONTINUE),
            removedArtifactRoles = mapOf(SyncRecoveryAction.CONTINUE to setOf(SyncRecoveryRole.STAGE)))
        val confirm = SyncRecoveryFragment::class.java.getDeclaredMethod(
            "confirmAction", SyncRecoveryItem::class.java, SyncRecoveryComparison::class.java,
            SyncRecoveryAction::class.java
        ).apply { isAccessible = true }

        confirm.invoke(fragment, item, comparison, SyncRecoveryAction.CONTINUE)
        val confirmation = ShadowDialog.getLatestDialog() as AlertDialog
        val compactMessage = confirmation.findViewById<TextView>(android.R.id.message)?.text.toString()

        assertTrue(compactMessage.contains("track! song.flac"))
        assertTrue(compactMessage.contains(activity.getString(R.string.sync_recovery_finish_copy)))
        assertFalse(compactMessage.contains(stagePath))
        assertFalse(compactMessage.contains(digest))
        assertTrue(compactMessage.contains(android.text.format.Formatter.formatFileSize(activity, expected.size)))

        confirmation.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val details = ShadowDialog.getLatestDialog() as AlertDialog
        val fullMessage = details.findViewById<TextView>(android.R.id.message)?.text.toString()
        assertNotSame(confirmation, details)
        assertTrue(confirmation.isShowing)
        assertTrue(fullMessage.contains(stagePath))
        assertTrue(fullMessage.contains(digest))
        assertEquals(activity.getString(android.R.string.ok), details.getButton(AlertDialog.BUTTON_POSITIVE).text)
        details.dismiss()
        confirmation.dismiss()
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun recoveryLoadWaitsWhenItsTaskHasAnActiveRecoveryOwner() {
        val model = SyncRecoveryViewModel()
        val taskId = "busy-recovery-${System.nanoTime()}"
        val application = RuntimeEnvironment.getApplication()
        me.zhanghai.android.files.app.RecoveryStore(application).clearFailure()
        me.zhanghai.android.files.app.StartupRecovery.initializeGate(application)
        val lock = SyncManager.javaClass.getDeclaredField("lock").apply { isAccessible = true }
            .get(SyncManager)
        val tasks = SyncManager.javaClass.getDeclaredField("recoveryTasks")
            .apply { isAccessible = true }.get(SyncManager) as MutableSet<String>
        val owners = SyncManager.javaClass.getDeclaredField("recoveryTaskOwners")
            .apply { isAccessible = true }.get(SyncManager) as MutableMap<String, Any>
        val owner = Any()
        val initialized = SyncManager.javaClass.getDeclaredField("initialized")
            .apply { isAccessible = true }
        val wasInitialized = initialized.getBoolean(SyncManager)
        synchronized(lock) {
            tasks += taskId
            owners[taskId] = owner
        }
        initialized.setBoolean(SyncManager, true)

        try {
            model.load(taskId)
            await {
                model.state.value.failed ||
                    model.state.value.progress?.stage == SyncRecoveryStage.WAITING
            }
            Thread.sleep(100)
            shadowOf(Looper.getMainLooper()).idle()

            val state = model.state.value
            assertFalse("An active recovery is a wait condition, not a read failure", state.failed)
            assertTrue("The recovery screen should continue to show progress while waiting", state.loading)
            assertEquals(SyncRecoveryStage.WAITING, state.progress?.stage)
            assertNull(state.failure)
        } finally {
            model.viewModelScope.cancel()
            synchronized(lock) {
                if (owners[taskId] === owner) {
                    owners.remove(taskId)
                    tasks.remove(taskId)
                }
            }
            initialized.setBoolean(SyncManager, wasInitialized)
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun failedApplyKeepsOriginalErrorWhileReloadFailureIsReportedSeparately() {
        val model = SyncRecoveryViewModel()
        val item = SyncRecoveryItem(
            id = "apply-failure",
            side = SyncSide.RIGHT,
            parentRelativePath = "",
            targetRelativePath = "song.flac",
            stageRelativePath = ".materialfiles-sync-apply-failure.stage",
            backupRelativePath = null,
            journal = null,
            candidateTargetPaths = emptyList()
        )
        val comparison = SyncRecoveryComparison(
            item = item,
            targetRelativePath = item.targetRelativePath,
            versions = emptyList(),
            fingerprint = "synthetic",
            availableActions = setOf(SyncRecoveryAction.CONTINUE)
        )
        val mutableStateField = SyncRecoveryViewModel::class.java
            .getDeclaredField("mutableState").apply { isAccessible = true }
        val mutableState = mutableStateField.get(model) as kotlinx.coroutines.flow.MutableStateFlow<SyncRecoveryUiState>
        mutableState.value = SyncRecoveryUiState(
            rows = listOf(SyncRecoveryRowState(item, comparison = comparison)),
            inventoryComplete = true
        )
        val initializedField = SyncManager.javaClass.getDeclaredField("initialized")
            .apply { isAccessible = true }
        val wasInitialized = initializedField.getBoolean(SyncManager)
        initializedField.setBoolean(SyncManager, false)

        try {
            model.apply("synthetic-task", item.id, SyncRecoveryAction.CONTINUE)
            await {
                model.state.value.notice == SyncRecoveryNotice.FAILED &&
                    model.state.value.busyItemId == null && !model.state.value.loading &&
                    SyncRecoveryViewModel::class.java.getDeclaredField("readJob")
                        .apply { isAccessible = true }.get(model) == null
            }

            val state = model.state.value
            assertTrue(state.noticeFailure is IllegalStateException)
            assertEquals("Sync is unavailable", state.noticeFailure?.message)
            assertTrue(state.failure is IllegalStateException)
            assertEquals("Sync is unavailable", state.failure?.message)
            assertNotSame(state.noticeFailure, state.failure)

            model.consumeNotice()
            assertNull(model.state.value.notice)
            assertNull(model.state.value.noticeFailure)
        } finally {
            model.viewModelScope.cancel()
            initializedField.setBoolean(SyncManager, wasInitialized)
        }

        model.consumeNotice()

        assertNull(model.state.value.notice)
        assertNull(model.state.value.noticeFailure)
    }

    private fun item(cleanupPath: String, stage: String? = cleanupPath, backup: String? = null) =
        SyncRecoveryItem(
            id = "cleanup-source",
            side = SyncSide.RIGHT,
            parentRelativePath = "folder",
            targetRelativePath = "folder/song.flac",
            stageRelativePath = stage,
            backupRelativePath = backup,
            journal = SyncRecoveryJournal(
                id = "cleanup-source",
                kind = SyncRecoveryKind.COPY,
                side = SyncSide.RIGHT,
                relativePath = "folder/song.flac",
                sourceRootUri = "file:///left",
                targetRootUri = "file:///right",
                stageRelativePath = stage,
                backupRelativePath = backup,
                cleanupRelativePath = cleanupPath,
                cleanupCaptureRelativePath = "folder/.captured.backup"
            ),
            candidateTargetPaths = emptyList()
        )

    private fun comparison(item: SyncRecoveryItem, versions: List<SyncRecoveryVersion>) =
        SyncRecoveryComparison(
            item = item,
            targetRelativePath = item.targetRelativePath,
            versions = versions,
            fingerprint = "presentation-test",
            availableActions = emptySet()
        )

    private fun displayItem(
        id: String = "display-row",
        kind: SyncRecoveryKind = SyncRecoveryKind.COPY,
        targetPath: String = "folder/track! song.flac",
        cleanupPath: String? = null,
        cleanupCapturePath: String? = null,
        backupPath: String? = null,
        expectedSource: SyncEntry? = null,
        expectedSourceSha256: String? = null
    ): SyncRecoveryItem {
        val stagePath = cleanupPath ?: "folder/.materialfiles-sync-$id.stage"
        val journal = SyncRecoveryJournal(
            id = id,
            kind = kind,
            side = SyncSide.RIGHT,
            relativePath = targetPath,
            sourceSide = SyncSide.LEFT,
            sourceRelativePath = "source/song.flac",
            sourceRootUri = "file:///left",
            targetRootUri = "file:///right",
            stageRelativePath = stagePath,
            backupRelativePath = backupPath,
            expectedSource = expectedSource,
            expectedSourceSha256 = expectedSourceSha256,
            cleanupRelativePath = cleanupPath,
            cleanupCaptureRelativePath = cleanupCapturePath ?: cleanupPath?.let {
                "folder/.materialfiles-sync-$id.capture"
            }
        )
        return SyncRecoveryItem(
            id = id,
            side = SyncSide.RIGHT,
            parentRelativePath = "folder",
            targetRelativePath = targetPath,
            stageRelativePath = stagePath,
            backupRelativePath = backupPath,
            journal = journal,
            candidateTargetPaths = emptyList()
        )
    }

    private fun present(
        role: SyncRecoveryRole,
        path: String,
        side: SyncSide = SyncSide.RIGHT
    ) = SyncRecoveryVersion(role, side, path, SyncEntry(false, 4, "test-digest"), "test-digest")

    private fun render(item: SyncRecoveryItem, comparison: SyncRecoveryComparison): String =
        SyncRecoveryFragment::class.java
            .getDeclaredMethod(
                "renderVersions", SyncRecoveryItem::class.java, SyncRecoveryComparison::class.java
            )
            .apply { isAccessible = true }
            .invoke(fragment, item, comparison) as String

    private fun attachBinding() {
        val binding = SyncRecoveryFragmentBinding.inflate(activity.layoutInflater)
        SyncRecoveryFragment::class.java.getDeclaredField("_binding")
            .apply { isAccessible = true }.set(fragment, binding)
    }

    private fun bindRow(
        item: SyncRecoveryItem,
        comparison: SyncRecoveryComparison?,
        busy: Boolean = false,
        binding: SyncRecoveryItemBinding = SyncRecoveryItemBinding.inflate(activity.layoutInflater)
    ): SyncRecoveryItemBinding {
        val row = SyncRecoveryRowState(
            item = item,
            targetRelativePath = comparison?.targetRelativePath ?: item.targetRelativePath,
            legacyTargetRequest = item.targetRelativePath,
            comparison = comparison
        )
        SyncRecoveryFragment::class.java.getDeclaredMethod(
            "bindRow", SyncRecoveryItemBinding::class.java, SyncRecoveryRowState::class.java,
            Boolean::class.javaPrimitiveType
        ).apply { isAccessible = true }.invoke(fragment, binding, row, busy)
        return binding
    }

    private fun LinearLayout.childrenText(): String = (0 until childCount).joinToString("\n") {
        (getChildAt(it) as? TextView)?.text?.toString().orEmpty()
    }

    private fun LinearLayout.childrenButtons(): List<MaterialButton> =
        (0 until childCount).mapNotNull { getChildAt(it) as? MaterialButton }

    private fun assertCleanupState(rendered: String, path: String, statusResource: Int) {
        val heading = activity.getString(
            R.string.sync_recovery_version,
            activity.getString(R.string.sync_recovery_cleanup_source),
            activity.getString(R.string.sync_side_right)
        )
        val block = rendered.split("\n\n").first { it.startsWith(heading) }

        assertTrue(block, block.contains("\n$path\n"))
        val status = if (statusResource == R.string.sync_recovery_version_file) {
            activity.getString(statusResource, 4, "test-digest")
        } else {
            activity.getString(statusResource)
        }
        assertTrue(block, block.contains(status))
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < deadline)
        assertTrue("Recovery operation and follow-up load did not finish", condition())
    }

    class HostActivity : AppCompatActivity()
}
