/* Copyright (c) 2026 Material Files contributors. */
package me.zhanghai.android.files.provider.archive

import android.app.Application
import android.os.Looper
import java.nio.charset.UnsupportedCharsetException
import java.util.UUID
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class ArchiveNameEncodingStateTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun undoDistinguishesAutomaticDetectionFromKeepingAppDefaults() {
        for (before in listOf(ArchiveNameEncodingPolicy.AUTOMATIC,
                ArchiveNameEncodingPolicy.APP_DEFAULT,
                ArchiveNameEncodingPolicy.explicit("UTF-8"))) {
            val root = root()
            root.archiveApplyNameEncoding(before)
            val change = root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("windows-31j"))
            assertTrue(change.undo())
            assertEquals(before, root.archiveNameEncodingState.policy)
        }
    }

    @Test fun undoOfInitialRepairCanShowOriginalNamesWithoutAnotherAutomaticPrompt() {
        val root = root()
        val change = root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("windows-31j"))
        assertTrue(change.undo(restoreAutomaticDetection = false))
        assertEquals(ArchiveNameEncodingPolicy.APP_DEFAULT, root.archiveNameEncodingState.policy)
        assertTrue(root.archiveHasNameEncodingDecision)
    }

    @Test fun aNewSelectionIncludingTheSameValueInvalidatesOldUndo() {
        val root = root()
        val japanese = ArchiveNameEncodingPolicy.explicit("windows-31j")
        val old = root.archiveApplyNameEncoding(japanese)
        root.archiveApplyNameEncoding(japanese)
        assertFalse(old.undo())
        val second = root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("UTF-8"))
        root.archiveApplyNameEncoding(japanese)
        assertFalse(second.undo())
        assertEquals(japanese, root.archiveNameEncodingState.policy)
    }

    @Test fun aStaleDialogCannotOverwriteANewerChoice() {
        val root = root()
        val revision = root.archiveNameEncodingState.revision
        val change = root.archiveTryApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT, revision)
        assertNotNull(change)
        assertNull(root.archiveTryApplyNameEncoding(
            ArchiveNameEncodingPolicy.explicit("windows-31j"), revision))
        assertEquals(ArchiveNameEncodingPolicy.APP_DEFAULT, root.archiveNameEncodingState.policy)
    }

    @Test fun unchangedDecodingDoesNotInvalidateTheNamesMapping() {
        val root = root()
        val initial = root.archiveNameEncodingState.nameMappingRevision
        root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)
        assertEquals(initial, root.archiveNameEncodingState.nameMappingRevision)
        root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("UTF-8"))
        assertEquals(initial, root.archiveNameEncodingState.nameMappingRevision)
        root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("windows-31j"))
        assertTrue(root.archiveNameEncodingState.nameMappingRevision > initial)
    }

    @Test fun refreshingPreservesThePolicyAndValidUndo() {
        val root = root()
        val change = root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("windows-31j"))
        val before = root.archiveNameEncodingState
        root.archiveRefresh()
        assertEquals(before.policy, root.archiveNameEncodingState.policy)
        assertEquals(before.revision, root.archiveNameEncodingState.revision)
        assertTrue(change.undo())
    }

    @Test fun recheckingClearsTheOverrideWithoutChangingAnotherArchive() {
        val root = root()
        val other = root()
        root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("windows-31j"))
        root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.AUTOMATIC)
        assertFalse(root.archiveHasNameEncodingDecision)
        assertNull(root.archiveFileNameCharset)
        assertEquals(ArchiveNameEncodingPolicy.AUTOMATIC, other.archiveNameEncodingState.policy)
        assertEquals(0L, other.archiveNameEncodingState.revision)
    }

    @Test fun invalidCharsetDoesNotMutateTheDecision() {
        val root = root()
        val before = root.archiveNameEncodingState
        assertThrows(UnsupportedCharsetException::class.java) {
            root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.explicit("not-a-real-charset"))
        }
        assertEquals(before, root.archiveNameEncodingState)
    }

    @Test fun completionCopiesTheChoiceAndInvalidatesPreviousTargetUndo() {
        val source = Paths.get("/tmp/${UUID.randomUUID()}.zip.part")
        val sourceRoot = source.createArchiveRootPath()
        val target = source.resolveSibling("${source.fileName}.zip")
        val targetRoot = target.createArchiveRootPath()
        val old = targetRoot.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)
        val policy = ArchiveNameEncodingPolicy.explicit("windows-31j")
        sourceRoot.archiveApplyNameEncoding(policy)
        val replacement = prepareArchiveSourceReplacement(listOf(sourceRoot), source, target)
        assertEquals(policy, replacement.map(sourceRoot).archiveNameEncodingState.policy)
        assertFalse(old.undo())
    }

    @Test fun aClosedFilesystemRejectsUndo() {
        val root = root()
        val change = root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)
        root.fileSystem.close()
        assertFalse(change.undo())
    }

    @Test fun listenersAreNotifiedOnMainAndCanBeRemovedBeforeDelivery() {
        val root = root()
        val changed = mutableListOf<Path>()
        val listener: (Path) -> Unit = { changed.add(it) }
        ArchiveNameEncodingNotifications.addListener(listener)
        try {
            root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.APP_DEFAULT)
            assertTrue(changed.isEmpty())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(root), changed)
            root.archiveApplyNameEncoding(ArchiveNameEncodingPolicy.AUTOMATIC)
            ArchiveNameEncodingNotifications.removeListener(listener)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(root), changed)
        } finally {
            ArchiveNameEncodingNotifications.removeListener(listener)
        }
    }

    private fun root(): Path = Paths.get("/tmp/${UUID.randomUUID()}.zip").createArchiveRootPath()
}
