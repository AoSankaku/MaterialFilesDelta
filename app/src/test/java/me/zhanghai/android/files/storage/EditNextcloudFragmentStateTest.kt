/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.storage

import android.app.Application
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import java.util.UUID
import me.zhanghai.android.files.R
import me.zhanghai.android.files.util.putArgs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class EditNextcloudFragmentStateTest {
    class Host : AppCompatActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_MaterialFiles_Immersive)
            super.onCreate(savedInstanceState)
        }
    }

    @Test
    fun freshFragmentAndViewModelRestoreTheSameSignInSessionReference() {
        // Stay CREATED so restoration can be checked before a missing test record is read.
        val firstHost = Robolectric.buildActivity(Host::class.java).create()
        lateinit var savedState: Fragment.SavedState
        lateinit var firstViewModel: EditNextcloudViewModel
        lateinit var reference: Pair<String, String>
        try {
            val first = EditNextcloudFragment().putArgs(EditNextcloudFragment.Args())
            firstHost.get().supportFragmentManager.beginTransaction()
                .add(android.R.id.content, first).commitNow()
            val attemptId = UUID.randomUUID().toString()
            EditNextcloudFragment::class.java.getDeclaredField("signInAttemptId")
                .apply { isAccessible = true }.set(first, attemptId)
            firstViewModel = fragmentViewModel(first)
            assertEquals(attemptId, viewModelAttemptId(firstViewModel))
            reference = sessionReference(first)
            savedState = firstHost.get().supportFragmentManager.saveFragmentInstanceState(first)!!
        } finally {
            firstHost.destroy()
        }

        val secondHost = Robolectric.buildActivity(Host::class.java).create()
        try {
            val restored = EditNextcloudFragment().putArgs(EditNextcloudFragment.Args())
            restored.setInitialSavedState(savedState)
            secondHost.get().supportFragmentManager.beginTransaction()
                .add(android.R.id.content, restored).commitNow()
            val secondViewModel = fragmentViewModel(restored)
            assertNotSame(firstViewModel, secondViewModel)
            assertEquals(reference, sessionReference(restored))
            assertEquals(reference.second, viewModelAttemptId(secondViewModel))
        } finally {
            secondHost.destroy()
        }
    }

    private fun fragmentViewModel(fragment: EditNextcloudFragment): EditNextcloudViewModel =
        (EditNextcloudFragment::class.java.getDeclaredField("viewModel\$delegate")
            .apply { isAccessible = true }.get(fragment) as Lazy<*>).value as EditNextcloudViewModel

    private fun viewModelAttemptId(viewModel: EditNextcloudViewModel): String? =
        EditNextcloudViewModel::class.java.getDeclaredField("currentAttemptId")
            .apply { isAccessible = true }.get(viewModel) as? String

    private fun sessionReference(fragment: EditNextcloudFragment): Pair<String, String> {
        val state = Bundle()
        fragment.onSaveInstanceState(state)
        val references = state.keySet().mapNotNull { key ->
            val value = state.get(key) as? String ?: return@mapNotNull null
            val uuid = runCatching { UUID.fromString(value) }.getOrNull()
                ?: return@mapNotNull null
            (key to value).takeIf { uuid.toString() == value }
        }
        assertEquals("Only a UUID may reference the durable sign-in attempt", 1, references.size)
        assertTrue(state.keySet().none { it.contains("password", ignoreCase = true) ||
            it.contains("token", ignoreCase = true) })
        return references.single()
    }
}
