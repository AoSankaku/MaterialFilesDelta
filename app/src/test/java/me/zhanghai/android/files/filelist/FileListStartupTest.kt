/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.FileSystemRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListStartupTest {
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
    fun recentObserverCanUpdateBackNavigationBeforeBreadcrumbBecomesActive() {
        verifyStartup("/", expectedCanNavigateUp = false)
    }

    @Test
    fun nestedFolderEnablesBackNavigationOnceBreadcrumbBecomesActive() {
        verifyStartup("/startup/child", expectedCanNavigateUp = true)
    }

    @Test
    fun alreadyStartedRootPaneWaitsForItsInitialTrail() {
        verifyDelayedStartup("/", expectedCanNavigateUp = false)
    }

    @Test
    fun alreadyStartedNestedPaneWaitsForItsInitialTrail() {
        verifyDelayedStartup("/startup/child", expectedCanNavigateUp = true)
    }

    private fun verifyDelayedStartup(path: String, expectedCanNavigateUp: Boolean) {
        val viewModel = FileListViewModel()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        try {
            // Disk restoration can resume after the view has already become STARTED, including
            // a fresh launch or a retry after the browsing state has been reset.
            viewModel.recentFilesLiveData.observe(owner) { }
            viewModel.breadcrumbLiveData.observe(owner) { }
            assertNull(viewModel.breadcrumbLiveData.value)
            assertFalse(viewModel.canNavigateUpBreadcrumb)
            Settings.STORAGES.putValue(listOf(FileSystemRoot("Updated root", true)))
            assertNull(viewModel.breadcrumbLiveData.value)

            viewModel.resetTo(Paths.get(path))

            val breadcrumb = checkNotNull(viewModel.breadcrumbLiveData.value)
            assertEquals(path, breadcrumb.paths[breadcrumb.selectedIndex].toString())
            assertEquals(expectedCanNavigateUp, viewModel.canNavigateUpBreadcrumb)
        } finally {
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
    }

    private fun verifyStartup(path: String, expectedCanNavigateUp: Boolean) {
        val viewModel = FileListViewModel()
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        val navigationStates = mutableListOf<Boolean>()
        // Match the Fragment's registration and STARTED delivery order on a cold launch.
        viewModel.recentFilesLiveData.observe(owner) {
            assertNull(viewModel.breadcrumbLiveData.value)
            navigationStates += viewModel.canNavigateUpBreadcrumb
        }
        viewModel.breadcrumbLiveData.observe(owner) {
            navigationStates += viewModel.canNavigateUpBreadcrumb
        }
        viewModel.resetTo(Paths.get(path))
        try {
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
            assertFalse(navigationStates.first())
            assertTrue(navigationStates.size >= 2)
            // Mediator sources may emit more than once; each breadcrumb notification must
            // enable the correct final navigation behavior after the safe initial fallback.
            navigationStates.drop(1).forEach { assertEquals(expectedCanNavigateUp, it) }
        } finally {
            owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
    }
}
