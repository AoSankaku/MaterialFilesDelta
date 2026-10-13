/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.view.ViewGroup
import androidx.appcompat.view.ContextThemeWrapper
import java8.nio.file.Path
import me.zhanghai.android.files.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class BreadcrumbLayoutTest {
    @Test
    fun clickingCurrentBreadcrumbRefreshesWithoutNavigating() {
        val paths = List(3) { mock(Path::class.java) }
        val listener = RecordingListener()
        val layout = breadcrumbLayout(paths, 1, listener)

        repeat(2) { itemViews(layout).getChildAt(1).performClick() }

        assertEquals(2, listener.refreshCount)
        assertTrue(listener.navigatedPaths.isEmpty())
        assertTrue(itemViews(layout).getChildAt(1).isActivated)
    }

    @Test
    fun clickingRootBreadcrumbRefreshesWithoutNavigating() {
        val listener = RecordingListener()
        val layout = breadcrumbLayout(listOf(mock(Path::class.java)), 0, listener)

        itemViews(layout).getChildAt(0).performClick()

        assertEquals(1, listener.refreshCount)
        assertTrue(listener.navigatedPaths.isEmpty())
    }

    @Test
    fun clickingAncestorOrDescendantNavigatesWithoutRefreshing() {
        val paths = List(3) { mock(Path::class.java) }
        val listener = RecordingListener()
        val layout = breadcrumbLayout(paths, 1, listener)

        itemViews(layout).getChildAt(0).performClick()
        itemViews(layout).getChildAt(2).performClick()

        assertEquals(listOf(paths[0], paths[2]), listener.navigatedPaths)
        assertEquals(0, listener.refreshCount)
    }

    private fun breadcrumbLayout(
        paths: List<Path>,
        selectedIndex: Int,
        listener: RecordingListener
    ): BreadcrumbLayout {
        val context = ContextThemeWrapper(
            RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles
        )
        return BreadcrumbLayout(context).apply {
            setListener(listener)
            setData(
                BreadcrumbData(
                    paths, paths.mapIndexed { index, _ -> { "Folder $index" } }, selectedIndex
                )
            )
        }
    }

    private fun itemViews(layout: BreadcrumbLayout): ViewGroup = layout.getChildAt(0) as ViewGroup

    private class RecordingListener : BreadcrumbLayout.Listener {
        var refreshCount = 0
        val navigatedPaths = mutableListOf<Path>()

        override fun refresh() {
            ++refreshCount
        }

        override fun navigateTo(path: Path) {
            navigatedPaths.add(path)
        }

        override fun copyPath(path: Path) = Unit
    }
}
