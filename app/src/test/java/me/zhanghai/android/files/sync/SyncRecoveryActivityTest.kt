/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import android.content.Intent
import androidx.fragment.app.Fragment
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.RecoveryStore
import me.zhanghai.android.files.app.StartupRecovery
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.android.controller.ActivityController
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRecoveryActivityTest {
    private lateinit var controller: ActivityController<SyncRecoveryActivity>
    private lateinit var activity: SyncRecoveryActivity
    private lateinit var managerInitializedField: java.lang.reflect.Field
    private var managerWasInitialized = false

    @Before fun setUp() {
        val application = RuntimeEnvironment.getApplication()
        RecoveryStore(application).clearFailure()
        StartupRecovery.initializeGate(application)
        managerInitializedField = SyncManager.javaClass.getDeclaredField("initialized")
            .apply { isAccessible = true }
        managerWasInitialized = managerInitializedField.getBoolean(SyncManager)
        managerInitializedField.setBoolean(SyncManager, false)
    }

    @After fun tearDown() {
        if (::controller.isInitialized) controller.stop().destroy()
        if (::managerInitializedField.isInitialized) {
            managerInitializedField.setBoolean(SyncManager, managerWasInitialized)
        }
    }

    @Test fun sameTaskNotificationIntentKeepsCurrentRecoveryFragmentAndViewModel() {
        val taskId = UUID.randomUUID().toString()
        launch(taskId)
        val fragment = recoveryFragment()
        val viewModelStore = fragment.viewModelStore
        val incoming = SyncRecoveryActivity.createIntent(activity, taskId)

        deliverNewIntent(incoming)

        assertSame(fragment, recoveryFragment())
        assertSame(viewModelStore, recoveryFragment().viewModelStore)
        assertSame(incoming, activity.intent)
    }

    @Test fun differentTaskNotificationIntentReplacesRecoveryFragmentForNewTask() {
        val firstTaskId = UUID.randomUUID().toString()
        val nextTaskId = UUID.randomUUID().toString()
        launch(firstTaskId)
        val oldFragment = recoveryFragment()

        deliverNewIntent(SyncRecoveryActivity.createIntent(activity, nextTaskId))
        activity.supportFragmentManager.executePendingTransactions()

        val newFragment = recoveryFragment()
        assertNotSame(oldFragment, newFragment)
        assertEquals(nextTaskId,
            newFragment.arguments?.getString(SyncTaskActivity.EXTRA_TASK_ID))
        assertEquals(activity.getString(R.string.sync_recovery_title), activity.title)
    }

    private fun launch(taskId: String) {
        controller = Robolectric.buildActivity(
            SyncRecoveryActivity::class.java,
            SyncRecoveryActivity.createIntent(RuntimeEnvironment.getApplication(), taskId)
        ).create().start()
        activity = controller.get()
        activity.supportFragmentManager.executePendingTransactions()
    }

    private fun recoveryFragment(): Fragment =
        activity.supportFragmentManager.findFragmentById(R.id.syncTaskContent)!!

    private fun deliverNewIntent(intent: Intent) {
        val method = generateSequence(activity.javaClass as Class<*>?) { it.superclass }
            .mapNotNull { type -> runCatching { type.getDeclaredMethod("onNewIntent", Intent::class.java) }
                .getOrNull() }
            .first()
        method.isAccessible = true
        method.invoke(activity, intent)
    }
}
