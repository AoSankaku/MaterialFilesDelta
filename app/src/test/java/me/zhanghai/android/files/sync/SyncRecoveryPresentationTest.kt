/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.os.Looper
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import me.zhanghai.android.files.R
import me.zhanghai.android.files.databinding.SyncRecoveryFragmentBinding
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
