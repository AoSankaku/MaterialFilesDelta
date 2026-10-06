/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import java8.nio.file.Path
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.use
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.net.URI

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class FilePaneRecoveryTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun invalidTrailsAreQuarantinedWithoutDiscardingAnotherPanesState() {
        val root = File(temporaryFolder.root, "panes")
        var repairs = 0
        val store = FilePaneStateStore(root, onRecovery = { repairs++ })
        val session = FilePaneStateStore.newSessionId()
        store.writePaneState(session, 4, state(TrailData.of(path("/healthy"))))
        val invalidTrails = listOf(
            trail(emptyList<Any>(), mutableListOf<Parcelable?>(), 0),
            trail(listOf(path("/folder")), mutableListOf<Parcelable?>(null), 1),
            trail(listOf(path("/folder")), mutableListOf<Parcelable?>(), 0),
            trail(listOf(Bundle()), mutableListOf<Parcelable?>(null), 0)
        )
        for ((index, invalid) in invalidTrails.withIndex()) {
            val file = File(root, "$session/pane-$index")
            write(file, state(invalid))

            assertNull(store.readPaneState(session, index.toLong()))
            assertFalse(file.exists())
            assertNull(store.readPaneState(session, index.toLong()))
        }

        assertEquals(4, repairs)
        assertEquals(4, File(root, "recovered").listFiles()!!.size)
        assertEquals("/healthy", store.readPaneState(session, 4)!!.trailData.currentPath.toString())
    }

    @Test
    fun obsoleteProviderResetsOnlyThatPanesPathAndPreservesPickerOptions() {
        val root = File(temporaryFolder.root, "panes")
        var repairs = 0
        val store = FilePaneStateStore(root, onRecovery = { repairs++ })
        val session = FilePaneStateStore.newSessionId()
        val healthy = FilePaneDescriptor(0, FileListActivity.createViewIntent(path("/healthy")), "Healthy")
        val broken = FilePaneDescriptor(1,
            Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                .putExtra("${BuildConfig.APPLICATION_ID}.extra.PATH_URI", "obsolete://server/folder")
        )
        write(File(root, "$session/session"), FilePaneSession(listOf(healthy, broken), 1, 2))

        val restored = checkNotNull(store.readSession(session))

        assertEquals(listOf(0L, 1L), restored.panes.map { it.id })
        assertEquals(1L, restored.selectedId)
        assertEquals("/healthy", restored.panes[0].intent.extraPath!!.toString())
        assertEquals("/", restored.panes[1].intent.extraPath!!.toString())
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, restored.panes[1].intent.action)
        assertEquals("image/*", restored.panes[1].intent.type)
        assertTrue(restored.panes[1].intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        assertEquals(1, repairs)
        assertNotNull(store.readSession(session))
        assertEquals(1, repairs)
    }

    @Test
    fun savingAnObsoleteIncomingPathPreservesPickerOptionsAndCanBeRestored() {
        val root = File(temporaryFolder.root, "panes")
        var repairs = 0
        val store = FilePaneStateStore(root, onRecovery = { repairs++ })
        val session = FilePaneStateStore.newSessionId()
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*")
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .putExtra("${BuildConfig.APPLICATION_ID}.extra.PATH_URI", "obsolete://server/folder")

        store.writeSession(session, FilePaneSession(listOf(FilePaneDescriptor(0, intent)), 0, 1))
        val restored = checkNotNull(store.readSession(session)).panes.single()

        assertEquals("/", restored.intent.extraPath!!.toString())
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, restored.intent.action)
        assertEquals("image/*", restored.intent.type)
        assertTrue(restored.intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        assertEquals(1, repairs)
        store.writeSession(session, FilePaneSession(listOf(restored), 0, 1))
        assertEquals(1, repairs)
    }

    @Test
    fun anOrdinaryMissingFolderIsKeptForTheLoaderToReport() {
        val root = File(temporaryFolder.root, "panes")
        var repairs = 0
        val store = FilePaneStateStore(root, onRecovery = { repairs++ })
        val session = FilePaneStateStore.newSessionId()
        val missing = path("/this-folder-does-not-exist")
        store.writeSession(session, FilePaneSession(
            listOf(FilePaneDescriptor(0, FileListActivity.createViewIntent(missing))), 0, 1
        ))
        store.writePaneState(session, 0, state(TrailData.of(missing)))

        // The default provider registry may outlive Robolectric's sandbox. Persisted paths must
        // keep their URI even when the reconstructed provider belongs to a different sandbox.
        assertEquals(missing.toUri(), store.readSession(session)!!.panes.single().intent.extraPath!!.toUri())
        assertEquals(missing.toUri(), store.readPaneState(session, 0)!!.trailData.currentPath.toUri())
        assertEquals(0, repairs)
    }

    @Test
    fun wrongStateTypeAndBadLauncherReferenceAreBackedUpAndDoNotFailAgain() {
        val root = File(temporaryFolder.root, "panes")
        var repairs = 0
        val store = FilePaneStateStore(root, onRecovery = { repairs++ })
        val session = FilePaneStateStore.newSessionId()
        write(File(root, "$session/pane-0"), Bundle().apply { putString("private", "original") })
        File(root, "active-session").writeText("not-a-session-id")

        assertNull(store.readPaneState(session, 0))
        assertNull(store.readLatestSessionId())
        assertEquals(2, repairs)
        assertNull(store.readPaneState(session, 0))
        assertNull(store.readLatestSessionId())
        assertEquals(2, repairs)
        assertEquals(2, File(root, "recovered").listFiles()!!.size)
    }

    private fun path(value: String): Path =
        LinuxFileSystemProvider.getPath(URI.create("file://$value"))

    private fun state(trail: TrailData) = FileListSavedState(
        trail, false, "", false, "", fileItemSetOf(), false, false
    )

    private fun trail(paths: List<*>, states: MutableList<Parcelable?>, index: Int): TrailData =
        TrailData::class.java.declaredConstructors.single { it.parameterCount == 3 }
            .apply { isAccessible = true }.newInstance(paths, states, index) as TrailData

    private fun write(file: File, value: Parcelable) {
        file.parentFile!!.mkdirs()
        file.writeBytes(Parcel.obtain().use { parcel ->
            parcel.writeParcelable(value, 0)
            parcel.marshall()
        })
    }
}
