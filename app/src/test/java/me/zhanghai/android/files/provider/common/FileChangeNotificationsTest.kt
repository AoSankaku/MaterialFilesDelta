/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.common

import android.os.Looper
import java.io.IOException
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.spi.FileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class FileChangeNotificationsTest {
    @Test
    fun onlySuccessfulMutationsAreDeliveredInOrderOnMainThread() {
        val provider = mock(FileSystemProvider::class.java)
        val fileSystem = mock(FileSystem::class.java)
        `when`(fileSystem.provider()).thenReturn(provider)
        val removed = path(fileSystem)
        val missing = path(fileSystem)
        val failing = path(fileSystem)
        val deleted = path(fileSystem)
        val failingDelete = path(fileSystem)
        val source = path(fileSystem)
        val copied = path(fileSystem)
        val target = path(fileSystem)
        val events = mutableListOf<Triple<Path, Boolean, Boolean>>()
        val listener: (Path, Boolean) -> Unit = { path, isRemoved ->
            events += Triple(path, isRemoved, Looper.myLooper() == Looper.getMainLooper())
        }

        doReturn(true).`when`(provider).deleteIfExists(removed)
        doReturn(false).`when`(provider).deleteIfExists(missing)
        doThrow(IOException("deleteIfExists failed")).`when`(provider).deleteIfExists(failing)
        doThrow(IOException("delete failed")).`when`(provider).delete(failingDelete)
        FileChangeNotifications.addListener(listener)
        try {
            removed.deleteIfExists()
            missing.deleteIfExists()
            assertThrows(IOException::class.java) { failing.deleteIfExists() }
            deleted.delete()
            assertThrows(IOException::class.java) { failingDelete.delete() }
            source.copyTo(copied)
            source.moveTo(target)
            source.moveTo(source)
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            FileChangeNotifications.removeListener(listener)
        }

        assertEquals(
            listOf(
                Triple(removed, true, true),
                Triple(deleted, true, true),
                Triple(copied, false, true),
                Triple(source, true, true),
                Triple(target, false, true)
            ),
            events
        )
    }

    private fun path(fileSystem: FileSystem): Path = mock(Path::class.java).also {
        `when`(it.fileSystem).thenReturn(fileSystem)
    }
}
