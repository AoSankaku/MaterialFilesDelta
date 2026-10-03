package me.zhanghai.android.files.storageanalysis

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.flow.MutableStateFlow
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class StorageAnalysisActivityTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        Settings.STORAGES.putValue(listOf(FileSystemRoot(null, true)))
    }

    @Test
    fun queuedProgressFromCancelledScanCannotOverwriteNewStorageSelection() {
        val controller = Robolectric.buildActivity(StorageAnalysisActivity::class.java).setup()
        try {
            ShadowLooper.idleMainLooper()
            val model = StorageAnalysisActivity::class.java.getDeclaredField("model")
                .apply { isAccessible = true }.get(controller.get()) as StorageAnalysisViewModel
            @Suppress("UNCHECKED_CAST")
            val state = StorageAnalysisViewModel::class.java.getDeclaredField("_state")
                .apply { isAccessible = true }.get(model) as MutableStateFlow<StorageAnalysisState>
            val generation = StorageAnalysisViewModel::class.java.getDeclaredField("generation")
                .apply { isAccessible = true }.getInt(model)
            val publish = StorageAnalysisViewModel::class.java.getDeclaredMethod(
                "publishProgress", Int::class.javaPrimitiveType, ScanProgress::class.java
            ).apply { isAccessible = true }
            state.value = state.value.copy(isRunning = true)
            val callback = Thread {
                publish.invoke(model, generation, ScanProgress(ScanPhase.SCANNING, 999, 0, 0, 0, 0, 0, 0))
            }
            val callbackFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            callback.setUncaughtExceptionHandler { _, error -> callbackFailure.set(error) }
            callback.start()
            callback.join(5000)
            assertTrue("The scanner callback must finish queuing its update", !callback.isAlive)
            callbackFailure.get()?.let { throw AssertionError("Scanner callback failed", it) }
            model.cancel()
            val next = AnalysisStorage("new-storage", "New storage", "/new/storage")
            model.clearResultsForStorageSelection(next)
            state.value = state.value.copy(isRunning = true)
            ShadowLooper.idleMainLooper()
            assertSame(next, model.state.value.activeStorage)
            assertNull(model.state.value.progress)
            assertTrue(model.state.value.isRunning)
            model.cancel()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun duplicatePaginationDoesNotRepeatExistingGroupsAndRotationKeepsResults() {
        val controller = Robolectric.buildActivity(StorageAnalysisActivity::class.java).setup()
        try {
            val activity = controller.get()
            ShadowLooper.idleMainLooper()
            val model = StorageAnalysisActivity::class.java.getDeclaredField("model")
                .apply { isAccessible = true }.get(activity) as StorageAnalysisViewModel
            val groups = (0 until 45).map { index ->
                DuplicateFileGroup("unique-hash-$index", 10,
                    listOf(StorageFileEntry("/a/$index", "a", 10, 1),
                        StorageFileEntry("/b/$index", "b", 10, 1)))
            }
            val result = StorageScanResult(emptyList(), groups,
                StorageDirectory("/storage", "Storage", 900, 900, 0, emptyList()),
                90, 0, 0, 0, 0, 0, 0)
            @Suppress("UNCHECKED_CAST")
            val state = StorageAnalysisViewModel::class.java.getDeclaredField("_state")
                .apply { isAccessible = true }.get(model) as MutableStateFlow<StorageAnalysisState>
            state.value = model.state.value.copy(result = result)
            ShadowLooper.idleMainLooper()
            val tabs = activity.findViewById<ViewGroup>(R.id.result_tabs)
            tabs.getChildAt(1).performClick()
            val content = activity.findViewById<ViewGroup>(R.id.result_content)
            assertEquals(1, texts(content).count { it.startsWith("unique-hash-0\n") })
            val more = (0 until content.childCount).map { content.getChildAt(it) }
                .filterIsInstance<MaterialButton>().last()
            more.performClick()
            assertEquals(1, texts(content).count { it.startsWith("unique-hash-0\n") })
            assertEquals(1, texts(content).count { it.startsWith("unique-hash-39\n") })

            controller.recreate()
            ShadowLooper.idleMainLooper()
            val rotatedModel = StorageAnalysisActivity::class.java.getDeclaredField("model")
                .apply { isAccessible = true }.get(controller.get()) as StorageAnalysisViewModel
            assertSame(result, rotatedModel.state.value.result)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun texts(view: View): List<String> = when (view) {
        is TextView -> listOf(view.text.toString())
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
