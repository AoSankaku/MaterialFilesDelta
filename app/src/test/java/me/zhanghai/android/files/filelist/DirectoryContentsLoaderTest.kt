/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.filelist

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.Path
import java8.nio.file.spi.FileSystemProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import me.zhanghai.android.files.util.Loading
import me.zhanghai.android.files.util.Failure
import me.zhanghai.android.files.util.Success
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

class DirectoryContentsLoaderTest {
    @Test
    fun queuedSiblingsShareAncestorChecksAndRefreshDiscardsThem(): Unit = runBlocking {
        val fs = DirectoryContentsTestFileSystem()
        val parent = fs.directory("parent")
        val left = fs.directory("left")
        val right = fs.directory("right")
        fs.setChildren(parent, left, right)
        fs.setChildren(left, fs.file("left-file", 5))
        fs.setChildren(right, fs.file("right-file", 7))
        var parentReads = 0
        fs.beforeReadAttributes = { if (it == parent) parentReads++ }
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        try {
            loader.setVisiblePaths(setOf(left, right))
            loader.load(left)
            loader.load(right)
            withTimeout(5000) { repeat(2) { changes.receive() } }

            assertEquals(1, parentReads)
            assertEquals(Success(DirectoryContents(1, 5)), loader.load(left))
            assertEquals(Success(DirectoryContents(1, 7)), loader.load(right))

            fs.setChildren(parent, left, right, fs.file("vault.cryptomator", 20))
            loader.clear()
            loader.load(left)
            withTimeout(5000) { changes.receive() }

            assertEquals(2, parentReads)
            assertEquals(Success(DirectoryContents(0, 0)), loader.load(left))
        } finally {
            loader.clear()
        }
    }

    @Test
    fun idleBatchDiscardsAncestorChecksBeforeLaterWork(): Unit = runBlocking {
        val fs = DirectoryContentsTestFileSystem()
        val parent = fs.directory("parent")
        val first = fs.directory("first")
        val later = fs.directory("later")
        fs.setChildren(parent, first, later)
        fs.setChildren(later, fs.file("file", 5))
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        try {
            loader.load(first)
            withTimeout(5000) { changes.receive() }
            yield()
            fs.setChildren(parent, first, later, fs.file("vault.cryptomator", 20))
            loader.load(later)
            withTimeout(5000) { changes.receive() }

            assertEquals(Success(DirectoryContents(0, 0)), loader.load(later))
        } finally {
            loader.clear()
        }
    }

    @Test
    fun onlyVisibleDirectoriesScanAfterScrollingStops(): Unit = runBlocking {
        val (visible, visibleProvider) = emptyDirectory()
        val (offscreen, offscreenProvider) = emptyDirectory()
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        loader.setVisiblePaths(setOf(visible))
        loader.setPaused(true)
        loader.load(visible)
        loader.load(offscreen)
        yield()
        verify(visibleProvider, times(0)).newDirectoryStream(eq(visible), any())
        verify(offscreenProvider, times(0)).newDirectoryStream(eq(offscreen), any())
        loader.setPaused(false)
        assertEquals(visible, withTimeout(5000) { changes.receive() })
        verify(visibleProvider, times(1)).newDirectoryStream(eq(visible), any())
        verify(offscreenProvider, times(0)).newDirectoryStream(eq(offscreen), any())
        loader.setVisiblePaths(setOf(offscreen))
        assertEquals(offscreen, withTimeout(5000) { changes.receive() })
        assertTrue(loader.load(visible) is Success)
    }

    @Test
    fun scrollingInterruptsScanWithoutPublishingAndCanResume(): Unit = runBlocking {
        val (path, provider) = emptyDirectory()
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val blocker = CountDownLatch(1)
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        `when`(provider.newDirectoryStream(eq(path), any())).thenAnswer {
            started.countDown()
            try { blocker.await() } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
            object : DirectoryStream<Path> {
                override fun iterator() = mutableListOf<Path>().iterator()
                override fun close() = Unit
            }
        }
        try {
            loader.load(path)
            withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
            loader.setPaused(true)
            withContext(Dispatchers.IO) { assertTrue(interrupted.await(5, TimeUnit.SECONDS)) }
            yield()
            assertTrue(changes.tryReceive().isFailure)
            blocker.countDown()
            loader.setPaused(false)
            assertEquals(path, withTimeout(5000) { changes.receive() })
            assertTrue(loader.load(path) is Success)
        } finally {
            blocker.countDown()
            loader.clear()
        }
    }

    @Test
    fun cachesCompletedContentsUntilCleared(): Unit = runBlocking {
        val (path, provider) = emptyDirectory()
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        val loading = loader.load(path)
        assertTrue(loading is Loading)
        assertSame(loading, loader.load(path))
        withTimeout(5000) { changes.receive() }
        val loaded = loader.load(path)
        assertEquals(Success(DirectoryContents(0, 0)), loaded)
        assertSame(loaded, loader.load(path))
        verify(provider, times(1)).newDirectoryStream(eq(path), any())

        loader.clear()
        assertTrue(loader.load(path) is Loading)
        withTimeout(5000) { changes.receive() }
        assertEquals(Success(DirectoryContents(0, 0)), loader.load(path))
        verify(provider, times(2)).newDirectoryStream(eq(path), any())
    }

    @Test
    fun removingQueuedDirectoryPreventsPublishingItsResult(): Unit = runBlocking {
        val (path, provider) = emptyDirectory()
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        loader.load(path)
        // The main-thread coroutine has not started yet; navigation removes its request.
        loader.retain(emptySet())
        val next = loader.load(path)
        assertTrue(next is Loading)
        withTimeout(5000) { changes.receive() }
        assertEquals(Success(DirectoryContents(0, 0)), loader.load(path))
        assertTrue(changes.tryReceive().isFailure)
        verify(provider, times(1)).newDirectoryStream(eq(path), any())
    }

    @Test
    fun destroyedOwnerCancelsQueuedWork(): Unit = runBlocking {
        val (path, provider) = emptyDirectory()
        val owner = Job(coroutineContext[Job])
        val scope = CoroutineScope(coroutineContext + owner)
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(scope) { changes.trySend(it) }
        loader.load(path)
        owner.cancelAndJoin()
        assertTrue(changes.tryReceive().isFailure)
        verify(provider, times(0)).newDirectoryStream(eq(path), any())
    }

    @Test
    fun destroyedOwnerInterruptsRunningScan(): Unit = runBlocking {
        val (path, provider) = emptyDirectory()
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val blocker = CountDownLatch(1)
        `when`(provider.newDirectoryStream(eq(path), any())).thenAnswer {
            started.countDown()
            try {
                blocker.await()
                throw AssertionError("Expected the blocked scan to be interrupted")
            } catch (e: InterruptedException) {
                interrupted.countDown()
                throw e
            }
        }
        val owner = Job(coroutineContext[Job])
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(CoroutineScope(coroutineContext + owner)) {
            changes.trySend(it)
        }
        try {
            loader.load(path)
            withContext(Dispatchers.IO) { assertTrue(started.await(5, TimeUnit.SECONDS)) }
            withTimeout(5000) { owner.cancelAndJoin() }
            assertEquals(0, interrupted.count)
            assertTrue(changes.tryReceive().isFailure)
        } finally {
            blocker.countDown()
            owner.cancelAndJoin()
        }
    }

    @Test
    fun failedDirectoryDoesNotPublishEmptyTotalsOrRetryOnEveryBind(): Unit = runBlocking {
        val (path, provider) = emptyDirectory()
        val exception = IOException("Directory is unreadable")
        `when`(provider.newDirectoryStream(eq(path), any())).thenThrow(exception)
        val changes = Channel<Path>(Channel.UNLIMITED)
        val loader = DirectoryContentsLoader(this) { changes.trySend(it) }
        loader.load(path)
        withTimeout(5000) { changes.receive() }
        val failed = loader.load(path) as Failure<DirectoryContents>
        assertNull(failed.value)
        assertTrue(failed.throwable is IOException)
        assertEquals(exception.message, failed.throwable.message)
        assertSame(failed, loader.load(path))
        verify(provider, times(1)).newDirectoryStream(eq(path), any())
    }

    private fun emptyDirectory(): Pair<Path, FileSystemProvider> {
        val path = mock(Path::class.java)
        val fileSystem = mock(FileSystem::class.java)
        val provider = mock(FileSystemProvider::class.java) { invocation ->
            if (invocation.method.name == "readAttributes") {
                throw IOException("No vault markers in this empty-directory fixture")
            }
            org.mockito.Mockito.RETURNS_DEFAULTS.answer(invocation)
        }
        org.mockito.Mockito.doThrow(UnsupportedOperationException("No real path for a fixture"))
            .`when`(path).toRealPath()
        `when`(path.fileSystem).thenReturn(fileSystem)
        `when`(fileSystem.provider()).thenReturn(provider)
        `when`(provider.newDirectoryStream(eq(path), any())).thenAnswer {
            object : DirectoryStream<Path> {
                override fun iterator(): MutableIterator<Path> =
                    mutableListOf<Path>().iterator()

                override fun close() = Unit
            }
        }
        return path to provider
    }
}
