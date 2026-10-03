/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcel
import android.util.AtomicFile
import java.io.File
import java.net.URI
import java8.nio.file.Path
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.use
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FilePaneStateStoreTest {

    @Before
    fun installDefaultPathProvider() {
        TestFileSystemProvider.install()
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun sessionAndPaneStatesRoundTripAndCanBeOverwrittenIndependently() {
        val store = createStore()
        val sessionId = FilePaneStateStore.newSessionId()
        val firstState = fileListState("file:///first", "first scroll")
        val secondState = fileListState("file:///second", "second scroll")

        store.writePaneState(sessionId, 4L, firstState)
        val firstSnapshot = checkNotNull(store.readPaneState(sessionId, 4L))
        val secondSnapshot = checkNotNull(store.readPaneState(sessionId, 4L))

        assertEquals("first scroll", scrollState(firstSnapshot))
        assertEquals("first scroll", scrollState(secondSnapshot))
        firstSnapshot.trailData.saveScrollState(Bundle().apply {
            putString(SCROLL_STATE_KEY, "changed only in first snapshot")
        })
        assertEquals("first scroll", scrollState(secondSnapshot))

        store.writePaneState(sessionId, 4L, secondState)
        assertEquals("/second", store.readPaneState(sessionId, 4L)!!
            .trailData.currentPath.toString())
        assertEquals("second scroll", scrollState(checkNotNull(store.readPaneState(sessionId, 4L))))

        val pane = FilePaneDescriptor(
            id = 4L,
            intent = Intent(Intent.ACTION_VIEW).setData(Uri.parse("file:///second")),
            title = "first",
            path = "/second"
        )
        store.writeSession(sessionId, FilePaneSession(listOf(pane), 4L, 5L))
        store.writeSession(sessionId, FilePaneSession(listOf(
            FilePaneDescriptor(pane.id, pane.intent, title = "second", path = "/second")
        ), 4L, 5L))
        assertEquals("second", store.readSession(sessionId)!!.panes.single().title)
        assertEquals(4L, store.readSession(sessionId)!!.selectedId)
    }

    @Test
    fun manyLargePaneDescriptorsStayOutOfTheActivityBundle() {
        val store = createStore()
        val sessionId = FilePaneStateStore.newSessionId()
        val longPath = "/" + "folder/".repeat(290)
        val panes = (0L..<700L).map { id ->
            FilePaneDescriptor(
                id = id,
                intent = Intent(Intent.ACTION_VIEW).setData(Uri.parse("file:///folder/$id")),
                title = "Pane $id " + "x".repeat(2500),
                path = "$longPath/$id"
            )
        }

        store.writeSession(sessionId, FilePaneSession(panes, 699L, 700L))

        val savedStateReference = Bundle().apply { putString(PANE_SESSION_KEY, sessionId) }
        val bundleSize = Parcel.obtain().use { parcel ->
            parcel.writeBundle(savedStateReference)
            parcel.marshall().size
        }
        val sessionFile = File(File(temporaryFolder.root, "pane-cache/$sessionId"), "session")
        assertTrue(sessionFile.length() > 1_000_000)
        assertTrue("Only the session key belongs in the Bundle", bundleSize < 1024)
        assertEquals(700, store.readSession(sessionId)!!.panes.size)
    }

    @Test
    fun launcherSessionPointerSurvivesColdStoreAndExternalActionsDoNotRestoreIt() {
        val root = File(temporaryFolder.root, "durable-pane-state")
        val store = FilePaneStateStore(root)
        val sessionId = FilePaneStateStore.newSessionId()
        store.writeSession(sessionId, FilePaneSession(listOf(
            FilePaneDescriptor(3L, Intent(Intent.ACTION_VIEW), title = "Files", path = "/files")
        ), selectedId = 3L, nextId = 4L))
        store.writeLatestSessionId(sessionId)

        val processRestartedStore = FilePaneStateStore(root)
        assertEquals(sessionId, processRestartedStore.readLatestSessionId())
        assertEquals(3L, processRestartedStore.readSession(sessionId)!!.selectedId)

        val interruptedWrite = AtomicFile(File(root, "active-session")).startWrite()
        interruptedWrite.write(FilePaneStateStore.newSessionId().toByteArray(Charsets.US_ASCII))
        interruptedWrite.close()
        assertEquals("AtomicFile should restore the pointer from its backup",
            sessionId, processRestartedStore.readLatestSessionId())

        assertTrue(FileListActivity.isLauncherIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        ))
        assertFalse(FileListActivity.isLauncherIntent(Intent(Intent.ACTION_VIEW)))
        assertFalse(FileListActivity.isLauncherIntent(Intent(Intent.ACTION_OPEN_DOCUMENT)))
        assertFalse(FileListActivity.isLauncherIntent(Intent(Intent.ACTION_CREATE_DOCUMENT)))
    }

    @Test
    fun legacyCacheSnapshotsCanBeReadAndWrittenIntoDurableStore() {
        val durableRoot = File(temporaryFolder.root, "durable-pane-state")
        val cacheRoot = File(temporaryFolder.root, "pane-cache")
        val sessionId = FilePaneStateStore.newSessionId()
        val legacyStore = FilePaneStateStore(cacheRoot)
        legacyStore.writeSession(sessionId, FilePaneSession(listOf(
            FilePaneDescriptor(0L, Intent(Intent.ACTION_VIEW), title = "Legacy", path = "/legacy")
        ), selectedId = 0L, nextId = 1L))
        legacyStore.writePaneState(sessionId, 0L, fileListState("file:///legacy", "old scroll"))

        val migratedStore = FilePaneStateStore(durableRoot, cacheRoot)
        assertEquals("Legacy", migratedStore.readSession(sessionId)!!.panes.single().title)
        assertEquals("old scroll", scrollState(migratedStore.readPaneState(sessionId, 0L)!!))

        migratedStore.writeSession(sessionId, migratedStore.readSession(sessionId)!!)
        migratedStore.writePaneState(sessionId, 0L, fileListState("file:///legacy", "new scroll"))
        assertTrue(File(File(durableRoot, sessionId), "session").exists())
        assertEquals("new scroll", scrollState(migratedStore.readPaneState(sessionId, 0L)!!))
    }

    @Test
    fun missingMalformedAndWrongTypeSnapshotsFailGracefully() {
        val store = createStore()
        val sessionId = FilePaneStateStore.newSessionId()

        assertNull(store.readSession("not-a-uuid"))
        assertNull(store.readSession(sessionId))
        assertNull(store.readPaneState(sessionId, -1L))
        assertNull(store.readPaneState(sessionId, 0L))

        val sessionDirectory = File(File(temporaryFolder.root, "pane-cache"), sessionId)
        assertTrue(sessionDirectory.mkdirs())
        // Use a decodable Parcel with an invalid creator. Arbitrary bytes cause Robolectric's
        // shadow buffer to fail before it reaches Android's BadParcelableException behavior.
        val malformedParcel = Parcel.obtain().use { parcel ->
            parcel.writeString("invalid.parcelable.Creator")
            parcel.marshall()
        }
        File(sessionDirectory, "session").writeBytes(malformedParcel)
        assertNull(store.readSession(sessionId))

        @Suppress("UNCHECKED_CAST")
        val wrongPaneType = listOf(Intent(Intent.ACTION_VIEW)) as List<FilePaneDescriptor>
        val malformedListSession = FilePaneSession(wrongPaneType, selectedId = 1L, nextId = 2L)
        File(sessionDirectory, "session").writeBytes(parcelBytes(malformedListSession))
        assertNull(store.readSession(sessionId))

        store.writePaneState(sessionId, 2L, fileListState("file:///valid", "valid"))
        store.writeSession(sessionId, FilePaneSession(listOf(
            FilePaneDescriptor(2L, Intent(Intent.ACTION_VIEW))
        ), selectedId = 2L, nextId = 3L))
        // A valid descriptor file stored at another pane's key has the wrong Parcelable type.
        val paneFile = File(sessionDirectory, "pane-2")
        File(sessionDirectory, "session").copyTo(paneFile, overwrite = true)
        assertNull(store.readPaneState(sessionId, 2L))
        assertFalse(File(temporaryFolder.root, "pane-cache/not-a-uuid").exists())
    }

    private fun createStore() = FilePaneStateStore(File(temporaryFolder.root, "pane-cache"))

    private fun fileListState(uri: String, scroll: String): FileListSavedState {
        val trail = TrailData.of(path(uri)).snapshot(Bundle().apply { putString(SCROLL_STATE_KEY, scroll) })
        return FileListSavedState(
            trailData = trail,
            isSearching = false,
            searchQuery = "",
            isSearchViewExpanded = false,
            searchViewQuery = "",
            selectedFiles = fileItemSetOf(),
            isStorageAccessRequested = false,
            isNotificationPermissionRequested = false
        )
    }

    private fun scrollState(state: FileListSavedState): String? =
        (state.trailData.snapshot().pendingState as? Bundle)?.getString(SCROLL_STATE_KEY)

    private fun path(uri: String): Path = LinuxFileSystemProvider.getPath(URI.create(uri))

    private fun parcelBytes(value: android.os.Parcelable): ByteArray =
        Parcel.obtain().use { parcel ->
            parcel.writeParcelable(value, 0)
            parcel.marshall()
        }

    companion object {
        private const val PANE_SESSION_KEY = "filePaneSessionId"
        private const val SCROLL_STATE_KEY = "scroll-state"
    }
}
