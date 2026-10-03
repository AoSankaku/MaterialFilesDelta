/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import java.net.URI
import java.text.Collator
import java8.nio.file.Path
import java8.nio.file.attribute.FileTime
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.common.PosixFileType
import me.zhanghai.android.files.provider.linux.LinuxFileAttributes
import me.zhanghai.android.files.provider.linux.LinuxFileKey
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.readParcelable
import me.zhanghai.android.files.util.use
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FileListSavedStateTest {

    @Test
    fun parcelRoundTripRestoresPaneSearchPermissionsAndTrailHistory() {
        val root = path("file:///")
        val ancestor = path("file:///ancestor")
        val descendant = path("file:///ancestor/descendant")
        val ancestorScrollState = scrollState("ancestor")
        val descendantScrollState = scrollState("descendant")
        val trailData = TrailData.of(descendant)
            .navigateTo(descendantScrollState, ancestor)
            .snapshot(ancestorScrollState)
        val savedState = FileListSavedState(
            trailData = trailData,
            isSearching = true,
            searchQuery = "committed query",
            isSearchViewExpanded = true,
            searchViewQuery = "unsubmitted query",
            selectedFiles = fileItemSetOf(selectedFile(descendant.resolve("selected.txt"))),
            isStorageAccessRequested = true,
            isNotificationPermissionRequested = false
        )

        val restored = parcelRoundTrip(savedState)

        assertTrue(restored.isSearching)
        assertEquals("committed query", restored.searchQuery)
        assertTrue(restored.isSearchViewExpanded)
        assertEquals("unsubmitted query", restored.searchViewQuery)
        val restoredFile = restored.selectedFiles.single()
        assertEquals("/ancestor/descendant/selected.txt", restoredFile.path.toString())
        assertEquals(64L, restoredFile.attributes.size())
        assertEquals(MimeType.TEXT_PLAIN, restoredFile.mimeType)
        assertTrue(restored.isStorageAccessRequested)
        assertFalse(restored.isNotificationPermissionRequested)
        assertEquals(listOf(root, ancestor, descendant).map { it.toString() },
            restored.trailData.trail.map { it.toString() })
        assertEquals(1, restored.trailData.currentIndex)

        val trailLiveData = TrailLiveData()
        trailLiveData.restoreState(restored.trailData)
        val restoredTrailLiveData = TrailLiveData().apply {
            restoreState(trailLiveData.saveState(null)!!)
        }
        assertEquals(ancestor.toString(), restoredTrailLiveData.value!!.currentPath.toString())
        assertScrollState("ancestor", restoredTrailLiveData.value!!.pendingState)

        restoredTrailLiveData.navigateTo(ancestorScrollState, descendant)

        assertEquals(descendant.toString(), restoredTrailLiveData.value!!.currentPath.toString())
        assertScrollState("descendant", restoredTrailLiveData.value!!.pendingState)
    }

    @Test
    fun parcelledTrailSnapshotsDoNotShareConsumedScrollSlots() {
        val ancestor = path("file:///ancestor")
        val descendant = path("file:///ancestor/descendant")
        val trailData = TrailData.of(descendant)
            .navigateTo(scrollState("descendant"), ancestor)
            .snapshot(scrollState("ancestor"))

        val restoredTrailData = parcelRoundTrip(trailData)
        val firstSnapshot = restoredTrailData.snapshot()
        val secondSnapshot = restoredTrailData.snapshot()

        assertScrollState("ancestor", firstSnapshot.pendingState)
        assertScrollState("ancestor", secondSnapshot.pendingState)
        assertScrollState("ancestor", restoredTrailData.pendingState)

        val firstRestoredAtDescendant = firstSnapshot.navigateTo(
            scrollState("ancestor after visit"), descendant
        )
        val secondRestoredAtDescendant = secondSnapshot.navigateTo(
            scrollState("ancestor after visit"), descendant
        )
        assertScrollState("descendant", firstRestoredAtDescendant.pendingState)
        assertScrollState("descendant", secondRestoredAtDescendant.pendingState)
    }

    @Test
    fun recentModeRestoresItsOwnScrollWithoutReplacingDirectoryHistory() {
        val savedState = FileListSavedState(
            TrailData.of(path("file:///folder")).snapshot(scrollState("folder")),
            false, "", false, "", fileItemSetOf(), true, true,
            isShowingRecentFiles = true, recentLayoutState = scrollState("recent")
        )
        val restored = parcelRoundTrip(savedState)
        assertTrue(restored.isShowingRecentFiles)
        assertEquals("/folder", restored.trailData.currentPath.toString())
        assertScrollState("folder", restored.trailData.pendingState)
        assertScrollState("recent", restored.recentLayoutState)
    }

    private fun path(uri: String): Path = LinuxFileSystemProvider.getPath(URI.create(uri))

    private fun selectedFile(path: Path): FileItem {
        val time = FileTime.fromMillis(1234)
        val attributes = LinuxFileAttributes(
            time, time, time, PosixFileType.REGULAR_FILE, 64, LinuxFileKey(1, 2),
            null, null, null, null
        )
        return FileItem(
            path, Collator.getInstance().getCollationKeyForFileName("selected.txt"), attributes,
            null, null, false, MimeType.TEXT_PLAIN
        )
    }

    private fun scrollState(value: String) = Bundle().apply { putString(SCROLL_STATE_KEY, value) }

    private fun assertScrollState(expected: String, state: Parcelable?) {
        assertNotNull(state)
        assertEquals(expected, (state!! as Bundle).getString(SCROLL_STATE_KEY))
    }

    private inline fun <reified T : Parcelable> parcelRoundTrip(value: T): T {
        val bytes = Parcel.obtain().use { parcel ->
            parcel.writeParcelable(value, 0)
            parcel.marshall()
        }
        return Parcel.obtain().use { parcel ->
            parcel.unmarshall(bytes, 0, bytes.size)
            parcel.setDataPosition(0)
            parcel.readParcelable<T>()!!
        }
    }

    companion object {
        private const val SCROLL_STATE_KEY = "scroll-state"
    }
}
