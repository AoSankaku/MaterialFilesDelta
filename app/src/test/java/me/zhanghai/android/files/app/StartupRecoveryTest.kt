/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.app

import android.app.Activity
import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.filelist.OpenFileActivity
import me.zhanghai.android.files.storage.EditNextcloudActivity
import me.zhanghai.android.files.storageanalysis.StorageAnalysisActivity
import me.zhanghai.android.files.sync.SyncActivity
import me.zhanghai.android.files.viewer.text.TextEditorActivity
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class StartupRecoveryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun requiredInitializerFailureStopsTheRemainder() {
        val calls = mutableListOf<String>()
        val failures = mutableListOf<String>()
        val initializers = listOf(
            AppInitializer("first", AppInitializerPolicy.OPTIONAL) { calls += "first" },
            AppInitializer("required", AppInitializerPolicy.REQUIRED) {
                calls += "required"
                throw IllegalStateException("secret path")
            },
            AppInitializer("must-not-run", AppInitializerPolicy.REQUIRED) {
                calls += "must-not-run"
            }
        )

        val result = runAppInitializers(
            initializers,
            onRequiredFailure = { name, _ -> failures += name },
            onOptionalFailure = { _, _ -> error("No optional initializer should fail") }
        )

        assertEquals(listOf("first", "required"), calls)
        assertEquals(listOf("required"), failures)
        assertEquals("required", result.failedInitializer)
    }

    @Test
    fun optionalInitializerFailureDoesNotStopLaterInitializers() {
        val calls = mutableListOf<String>()
        val repairs = mutableListOf<String>()
        val result = runAppInitializers(
            listOf(
                AppInitializer("optional", AppInitializerPolicy.OPTIONAL) {
                    calls += "optional"
                    throw LinkageError("private value")
                },
                AppInitializer("required", AppInitializerPolicy.REQUIRED) { calls += "required" }
            ),
            onRequiredFailure = { _, _ -> error("No required initializer should fail") },
            onOptionalFailure = { name, _ -> repairs += name }
        )

        assertEquals(listOf("optional", "required"), calls)
        assertEquals(listOf("optional"), repairs)
        assertNull(result.failedInitializer)
    }

    @Test
    fun optionalInitializerCheckedFailureDoesNotStopLaterInitializers() {
        val calls = mutableListOf<String>()
        val repairs = mutableListOf<String>()
        val result = runAppInitializers(
            listOf(
                AppInitializer("folder-sync", AppInitializerPolicy.OPTIONAL) {
                    throw JSONException("Invalid persisted synchronization configuration")
                },
                AppInitializer("later", AppInitializerPolicy.REQUIRED) { calls += "later" }
            ),
            onRequiredFailure = { _, _ -> error("No required initializer should fail") },
            onOptionalFailure = { name, _ -> repairs += name }
        )

        assertEquals(listOf("later"), calls)
        assertEquals(listOf("folder-sync"), repairs)
        assertNull(result.failedInitializer)
    }

    @Test
    fun recoveryStorePersistsOnlySanitizedBoundedDiagnostics() {
        val application = RuntimeEnvironment.getApplication()
        val store = RecoveryStore(application)
        store.clearFailure()
        val failure = IllegalStateException("/private/user/file secret-value", IOExceptionLike())
        failure.stackTrace = arrayOf(StackTraceElement("example.Safe", "start", "Safe.kt", 12))

        store.recordFailure("filesystem/providers", failure)

        val diagnostic = RecoveryStore(application).readFailure()
        assertNotNull(diagnostic)
        assertTrue(diagnostic!!.contains("IllegalStateException"))
        assertTrue(diagnostic.contains("filesystemproviders"))
        assertFalse(diagnostic.contains("/private/user/file"))
        assertFalse(diagnostic.contains("secret-value"))
        assertFalse(diagnostic.contains("private value"))
        assertTrue(diagnostic.length <= 8 * 1024)
        store.clearFailure()
    }

    @Test
    fun repairNoticeIsConsumedOnceAcrossStoreInstances() {
        val application = RuntimeEnvironment.getApplication()
        val firstStore = RecoveryStore(application)
        firstStore.recordRepair("settings")

        assertTrue(RecoveryStore(application).takeRepairNotice())
        assertFalse(firstStore.takeRepairNotice())
    }

    @Test
    fun concurrentRepairWritersAndConsumersShareOneSerializedNotice() {
        val application = RuntimeEnvironment.getApplication()
        val store = RecoveryStore(application)
        store.takeRepairNotice()
        store.clearFailure()
        val writerCount = 12
        val ready = CountDownLatch(writerCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(writerCount)
        try {
            val writers = (0 until writerCount).map { index ->
                executor.submit {
                    ready.countDown()
                    start.await()
                    val writerStore = RecoveryStore(application)
                    if (index % 2 == 0) {
                        writerStore.recordRepair("settings-$index")
                    } else {
                        writerStore.recordFailure("startup-$index", IllegalStateException())
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            writers.forEach { it.get(5, TimeUnit.SECONDS) }
            assertNotNull(store.readFailure())

            val consumersReady = CountDownLatch(writerCount)
            val consumersStart = CountDownLatch(1)
            val consumers = (0 until writerCount).map {
                executor.submit<Boolean> {
                    consumersReady.countDown()
                    consumersStart.await()
                    RecoveryStore(application).takeRepairNotice()
                }
            }
            assertTrue(consumersReady.await(5, TimeUnit.SECONDS))
            consumersStart.countDown()

            assertEquals(1, consumers.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun uncaughtHandlerRecordsThenDelegatesToPreviousHandler() {
        val application = RuntimeEnvironment.getApplication()
        val store = RecoveryStore(application)
        store.clearFailure()
        var delegated: Throwable? = null
        val previous = Thread.UncaughtExceptionHandler { _, throwable -> delegated = throwable }
        val throwable = IllegalStateException("path/to/private/file")

        StartupRecovery.createUncaughtExceptionHandler(application, previous)
            .uncaughtException(Thread.currentThread(), throwable)

        assertTrue(delegated === throwable)
        assertTrue(store.readFailure()!!.contains("IllegalStateException"))
        assertFalse(store.readFailure()!!.contains("path/to/private/file"))
        store.clearFailure()
    }

    @Test
    fun forwardingIntentKeepsContentAndGrantsWithoutRepeatingTaskLaunch() {
        val source = Intent("example.OPEN")
            .addCategory(Intent.CATEGORY_DEFAULT)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .setData(android.net.Uri.parse("content://example/tree"))
            .putExtra("keep", "value")

        val target = StartupActivity.createFileListIntent(source, "example.package")

        assertEquals(source.action, target.action)
        assertEquals(source.categories, target.categories)
        assertEquals(
            Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_GRANT_READ_URI_PERMISSION, target.flags
        )
        assertTrue(source.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertEquals(source.data, target.data)
        assertEquals("value", target.getStringExtra("keep"))
        assertEquals(FileListActivity::class.java.name, target.component!!.className)
        assertEquals("example.package", target.component!!.packageName)
    }

    @Test
    fun launcherTaskFlagsAreConsumedByTheStartupGate() {
        for (category in listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)) {
            // These are the flags sent by a real launcher, including when reopening after Back.
            val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            val source = Intent(Intent.ACTION_MAIN).addCategory(category).setFlags(flags)
                .setClassName("example.package", StartupActivity::class.java.name)

            val target = StartupActivity.createFileListIntent(source, "example.package")

            assertEquals("FileList must start inside the already opened launcher task", 0, target.flags)
            assertTrue(FileListActivity.isLauncherIntent(target))
            assertEquals(flags, source.flags)
            assertEquals(StartupActivity::class.java.name, source.component!!.className)
        }
    }

    @Test
    fun paneResetQuarantinesOnlyTheTwoPaneStateDirectories() {
        val noBackup = temporaryFolder.newFolder("no-backup")
        val cache = temporaryFolder.newFolder("cache")
        val backup = File(noBackup, "recovery-backups/session")
        val durablePanes = File(noBackup, "file-pane-state")
        val cachePanes = File(cache, "file-pane-state")
        val userOwned = File(noBackup, "unrelated-state")
        File(durablePanes, "pane").apply { parentFile!!.mkdirs(); writeText("saved") }
        File(cachePanes, "pane").apply { parentFile!!.mkdirs(); writeText("cached") }
        userOwned.writeText("keep")

        quarantinePaneStateDirectories(noBackup, cache, backup)

        assertFalse(durablePanes.exists())
        assertFalse(cachePanes.exists())
        assertEquals("saved", File(backup, "no-backup-pane-state/pane").readText())
        assertEquals("cached", File(backup, "cache-pane-state/pane").readText())
        assertEquals("keep", userOwned.readText())
    }

    @Test
    fun recoveryRestartStopsBeforeResetAndClearsOnlyAfterResetCompletes() {
        val events = mutableListOf<String>()
        val operations = object : RecoveryRestartOperations {
            override fun terminateMainProcessAndAwait() { events += "exit" }
            override fun resetBrowsingState() { events += "reset" }
            override fun clearFailure() { events += "clear" }
            override fun launchStartup() { events += "launch" }
        }

        performRecoveryAction(operations, resetBrowsingState = true)

        assertEquals(listOf("exit", "reset", "clear", "launch"), events)
    }

    @Test
    fun recoveryRetryLaunchesPersistentLauncherBrowsingSession() {
        val application = RuntimeEnvironment.getApplication()
        // Exercise the actual Android restart adapter without terminating a process or changing
        // browsing files. Its private implementation is deliberately kept out of the app API.
        val constructor = Class.forName(
            "me.zhanghai.android.files.app.AndroidRecoveryRestartOperations"
        ).declaredConstructors.single { it.parameterCount == 5 }.apply { isAccessible = true }
        val operations = constructor.newInstance(
            application, RecoveryStore(application),
            application.getSystemService(Context.ACTIVITY_SERVICE),
            { 0L }, { _: Long -> }
        ) as RecoveryRestartOperations

        operations.launchStartup()

        val restart = checkNotNull(shadowOf(application).nextStartedActivity)
        assertEquals(StartupActivity::class.java.name, restart.component!!.className)
        val fileListIntent = StartupActivity.createFileListIntent(restart, application.packageName)
        assertTrue(
            "Recovery retry must open the persistent launcher session",
            FileListActivity.isLauncherIntent(fileListIntent)
        )
        assertTrue(restart.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(restart.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK != 0)
        assertEquals("Recovery must clear the task once, before opening the startup gate", 0,
            fileListIntent.flags)
    }

    @Test
    fun recoveryActivityIsAFrameworkActivityAndCanRenderWithoutTheAppProvider() {
        RecoveryStore(RuntimeEnvironment.getApplication()).clearFailure()
        assertEquals(Activity::class.java, RecoveryActivity::class.java.superclass)
        Robolectric.buildActivity(RecoveryActivity::class.java).setup().use { controller ->
            assertNotNull(controller.get().window)
            assertNull(findCopyErrorButton(controller.get()))
        }
    }

    @Test
    fun recoveryCopyErrorCopiesTheSavedDiagnosticWithoutChangingRecoveryState() {
        val application = RuntimeEnvironment.getApplication()
        val store = RecoveryStore(application)
        val failure = IllegalStateException("/private/user/file", IOExceptionLike())
        failure.stackTrace = arrayOf(StackTraceElement("example.Safe", "start", "Safe.kt", 12))
        store.recordFailure("uncaught-exception", failure)
        val diagnostic = checkNotNull(store.readFailure())
        try {
            Robolectric.buildActivity(RecoveryActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                checkNotNull(findCopyErrorButton(activity)).performClick()

                val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = checkNotNull(clipboard.primaryClip)
                assertEquals(1, clip.itemCount)
                assertEquals(diagnostic, clip.getItemAt(0).text.toString())
                assertTrue(clip.description.hasMimeType("text/plain"))
                assertTrue(diagnostic.contains("IllegalStateException"))
                assertTrue(diagnostic.contains("IOExceptionLike"))
                assertTrue(diagnostic.contains("example.Safe.start(Safe.kt:12)"))
                assertFalse(diagnostic.contains("/private/user/file"))
                assertEquals(activity.getString(R.string.recovery_error_copied),
                    ShadowToast.getTextOfLatestToast())
                assertEquals(diagnostic, store.readFailure())
                assertFalse(activity.isFinishing)
            }
        } finally {
            store.clearFailure()
        }
    }

    @Test
    fun directOpenFileLaunchWithArchiveDoesNotStartFileJobDuringRecovery() {
        withRecoveryGate {
            val application = RuntimeEnvironment.getApplication()
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(Uri.parse("file:///private/recovery-test.zip"), "application/zip")

            Robolectric.buildActivity(OpenFileActivity::class.java, intent).setup().use { controller ->
                assertTrue(controller.get().isRecoveryRedirected)
                assertNull(shadowOf(application).getNextStartedService())
            }
        }
    }

    @Test
    fun textEditorIgnoresSavedFragmentStateWhileRedirectedAndCanBeDestroyed() {
        withRecoveryGate {
            Robolectric.buildActivity(TextEditorActivity::class.java, Intent()).create(Bundle()).use {
                assertTrue(it.get().isRecoveryRedirected)
                it.destroy()
            }
        }
    }

    @Test
    fun redirectedStorageAnalysisSurvivesResumeAndDestructionWithoutInitializedModel() {
        withRecoveryGate {
            Robolectric.buildActivity(StorageAnalysisActivity::class.java).setup()
                .pause().stop().apply { get().finish() }.destroy().use {
                    assertTrue(it.get().isRecoveryRedirected)
                }
        }
    }

    @Test
    fun syncAndNextcloudActivitiesStopBeforeCreatingFragmentsDuringRecovery() {
        withRecoveryGate {
            for (activityClass in listOf(SyncActivity::class.java, EditNextcloudActivity::class.java)) {
                Robolectric.buildActivity(activityClass, Intent()).setup().use { controller ->
                    val activity = controller.get()
                    assertTrue(activity.isRecoveryRedirected)
                    assertTrue(activity.isFinishing)
                    assertTrue(activity.supportFragmentManager.fragments.isEmpty())
                }
            }
        }
    }

    private fun findCopyErrorButton(activity: RecoveryActivity): Button? {
        val views = ArrayList<View>()
        activity.window.decorView.findViewsWithText(
            views, activity.getString(R.string.recovery_copy_error), View.FIND_VIEWS_WITH_TEXT
        )
        return views.filterIsInstance<Button>().singleOrNull()
    }

    private inline fun <T> withRecoveryGate(block: () -> T): T {
        val application = RuntimeEnvironment.getApplication()
        val store = RecoveryStore(application)
        store.clearFailure()
        StartupRecovery.initializeGate(application)
        StartupRecovery.recordRequiredFailure(
            application, "test", IllegalStateException("private failure details")
        )
        try {
            return block()
        } finally {
            store.clearFailure()
            StartupRecovery.initializeGate(application)
        }
    }

    private class IOExceptionLike : RuntimeException("private cause")
}
