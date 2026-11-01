/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Bundle
import java8.nio.file.Paths
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.text.Collator

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class NestedArchiveNavigationTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
    }

    @Test
    fun nestedArchivesUseTheFolderNavigationPath() {
        val outerRoot = Paths.get("/tmp/outer.zip").createArchiveRootPath()
        for ((name, mimeType) in listOf(
            "inner.zip" to MimeType("application/zip"),
            "inner.7z" to MimeType("application/x-7z-compressed"),
            "inner.tar" to MimeType("application/x-tar"),
            "inner.part1.rar" to MimeType.GENERIC
        )) {
            val path = outerRoot.resolve(name)
            val file = FileItem(
                path, Collator.getInstance().getCollationKey(name),
                mock(BasicFileAttributes::class.java), null, null, false, mimeType
            )

            assertTrue(name, file.isListable)
            assertEquals(path, file.listablePath.archiveFile)
            assertEquals(name, file.listablePath.name)
        }
        assertFalse(outerRoot.resolve("text.txt").isArchiveFile(MimeType("text/plain")))
        assertFalse(outerRoot.resolve("folder.zip").isArchiveFile(MimeType.DIRECTORY))
    }

    @Test
    fun navigatingOutOfMultipleNestedArchivesRestoresTheContainingFolderAndScroll() {
        val outerRoot = Paths.get("/tmp/outer.zip").createArchiveRootPath()
        val folder = outerRoot.resolve("folder")
        val innerRoot = folder.resolve("inner.zip").createArchiveRootPath()
        val deepestRoot = innerRoot.resolve("deepest.zip").createArchiveRootPath()
        val outerScroll = Bundle().apply { putInt("scroll", 12) }
        val innerScroll = Bundle().apply { putInt("scroll", 7) }

        val atInner = TrailData.of(folder).navigateTo(outerScroll, innerRoot)
        val atDeepest = atInner.navigateTo(innerScroll, deepestRoot)
        val backToInner = atDeepest.navigateUp()!!
        assertEquals(innerRoot, backToInner.currentPath)
        assertSame(innerScroll, backToInner.pendingState)
        val backToFolder = backToInner.navigateUp()!!
        assertEquals(folder, backToFolder.currentPath)
        assertSame(outerScroll, backToFolder.pendingState)
        assertEquals(outerRoot, backToFolder.navigateUp()!!.currentPath)
    }
}
