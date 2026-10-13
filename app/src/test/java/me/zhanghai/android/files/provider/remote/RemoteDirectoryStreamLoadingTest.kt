/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.remote

import android.os.Parcel
import android.os.Parcelable
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import java.io.IOException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java8.nio.file.DirectoryIteratorException
import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.eq
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RemoteDirectoryStreamLoadingTest {
    @Test
    fun opensAndProvidesInitialEntriesBeforeReadingTheWholeDirectory() {
        val paths = List(64) { mock(Path::class.java) }
        val tailReached = CountDownLatch(1)
        val releaseTail = CountDownLatch(1)
        val sourceStream = BlockingTailDirectoryStream(paths, tailReached, releaseTail)
        val provider = mock(FileSystemProvider::class.java) { invocation ->
            if (invocation.method.name == "newDirectoryStream") {
                sourceStream
            } else {
                RETURNS_DEFAULTS.answer(invocation)
            }
        }
        val remoteProvider = TestRemoteFileSystemProvider(provider)
        val executor = Executors.newSingleThreadExecutor()

        try {
            val open = executor.submit<DirectoryStream<Path>> {
                remoteProvider.newDirectoryStream(mock(Path::class.java), AcceptAllFilter)
            }
            val directoryStream = try {
                open.get(1, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                throw AssertionError(
                    "Opening a remote directory should not read all entries before returning", e
                )
            }

            val iterator = directoryStream.iterator()
            repeat(4) { index ->
                assertTrue(iterator.hasNext())
                assertSame(paths[index], iterator.next())
            }
            assertFalse(
                "Reading the initial entries should not require reaching the blocked tail",
                tailReached.await(100, TimeUnit.MILLISECONDS)
            )
            directoryStream.close()
        } finally {
            releaseTail.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun capsEachPageAndReturnsEveryPathInOrder() {
        val paths = List(33) { mock(Path::class.java) }
        val closeCount = AtomicInteger()
        val source = RecordingDirectoryStream(paths, closeCount)
        val remoteStream = RemoteDirectoryStreamInterface(source, Binder())

        val firstBatch = remoteStream.nextBatch(Int.MAX_VALUE, ParcelableException())
        val secondBatch = remoteStream.nextBatch(Int.MAX_VALUE, ParcelableException())
        val lastBatch = remoteStream.nextBatch(Int.MAX_VALUE, ParcelableException())

        val firstPaths = pathsFrom(firstBatch)
        val secondPaths = pathsFrom(secondBatch)
        val lastPaths = pathsFrom(lastBatch)
        assertEquals(16, firstPaths.size)
        assertEquals(16, secondPaths.size)
        assertEquals(1, lastPaths.size)
        assertEquals(paths, firstPaths + secondPaths + lastPaths)
        assertEquals(1, closeCount.get())

        remoteStream.close(ParcelableException())
        assertEquals("EOF and close must close the source exactly once", 1, closeCount.get())
    }

    @Test
    fun explicitCloseIsIdempotentAndIteratorConstraintsArePreserved() {
        val closeCount = AtomicInteger()
        val directoryStream = remoteProvider(RecordingDirectoryStream(emptyList(), closeCount))
            .newDirectoryStream(mock(Path::class.java), AcceptAllFilter)
        val iterator = directoryStream.iterator()

        assertThrows(IllegalStateException::class.java) { directoryStream.iterator() }
        assertThrows(UnsupportedOperationException::class.java) { iterator.remove() }
        directoryStream.close()
        directoryStream.close()

        assertEquals(1, closeCount.get())
        assertThrows(IllegalStateException::class.java) { directoryStream.iterator() }
    }

    @Test
    fun iteratorFailurePreservesIoCauseAndClosesSourceOnce() {
        val failure = IOException("directory read failed")
        val closeCount = AtomicInteger()
        val source = RecordingDirectoryStream(
            paths = List(3) { mock(Path::class.java) },
            closeCount = closeCount,
            failureAtIndex = 2,
            failure = failure
        )
        val directoryStream = remoteProvider(source)
            .newDirectoryStream(mock(Path::class.java), AcceptAllFilter)

        val iteratorFailure = assertThrows(DirectoryIteratorException::class.java) {
            directoryStream.iterator().hasNext()
        }

        assertSame(failure, iteratorFailure.cause)
        assertEquals(1, closeCount.get())
        directoryStream.close()
        assertEquals(1, closeCount.get())
    }

    @Test
    fun ownerBinderDeathClosesSourceAndUnlinksDeathRecipient() {
        val closeCount = AtomicInteger()
        val source = RecordingDirectoryStream(emptyList(), closeCount)
        val ownerToken = mock(IBinder::class.java)
        val deathRecipient = AtomicReference<IBinder.DeathRecipient>()
        doAnswer { invocation ->
            deathRecipient.set(invocation.getArgument(0))
            null
        }.`when`(ownerToken).linkToDeath(any(IBinder.DeathRecipient::class.java), eq(0))
        val remoteStream = RemoteDirectoryStreamInterface(source, ownerToken)

        deathRecipient.get().binderDied()

        assertEquals(1, closeCount.get())
        verify(ownerToken).unlinkToDeath(deathRecipient.get(), 0)
        remoteStream.close(ParcelableException())
        assertEquals(1, closeCount.get())
    }

    @Test
    fun closeDuringBlockedReadReturnsAndDefersSourceCloseUntilReadCompletes() {
        val closeCount = AtomicInteger()
        val readEntered = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val source = BlockingFirstReadDirectoryStream(
            mock(Path::class.java), readEntered, releaseRead, closeCount
        )
        val ownerToken = mock(IBinder::class.java)
        val deathRecipient = AtomicReference<IBinder.DeathRecipient>()
        doAnswer { invocation ->
            deathRecipient.set(invocation.getArgument(0))
            null
        }.`when`(ownerToken).linkToDeath(any(IBinder.DeathRecipient::class.java), eq(0))
        val remoteStream = RemoteDirectoryStreamInterface(source, ownerToken)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val read = executor.submit<ParcelableDirectoryStream?> {
                remoteStream.nextBatch(
                    RemoteDirectoryStreamInterface.MAX_BATCH_SIZE, ParcelableException()
                )
            }
            assertTrue(readEntered.await(1, TimeUnit.SECONDS))

            val close = executor.submit { remoteStream.close(ParcelableException()) }
            close.get(1, TimeUnit.SECONDS)
            assertEquals("Closing during a read must defer source close", 0, closeCount.get())

            releaseRead.countDown()
            assertEquals(1, pathsFrom(read.get(1, TimeUnit.SECONDS)).size)
            assertTrue(pathsFrom(remoteStream.nextBatch(16, ParcelableException())).isEmpty())
            assertEquals(1, closeCount.get())
            verify(ownerToken, times(1)).unlinkToDeath(deathRecipient.get(), 0)
        } finally {
            releaseRead.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun fallsBackOnlyWhenThePagedTransactionIsUnimplemented() {
        val paths = List(2) { LinuxFileSystemProvider.fileSystem.getPath("/entry-$it") }
        val source = RecordingDirectoryStream(paths, AtomicInteger())
        val provider = fileSystemProviderReturning(source)
        val service = RemoteFileSystemProviderInterface(provider)
        val (remote, oldTransactionCount) = remoteProxy(service) { _, _ -> false }
        val directory = LinuxFileSystemProvider.fileSystem.getPath("/directory")
        val directoryStream = TestRemoteFileSystemProvider(RemoteInterface { remote })
            .newDirectoryStream(directory, filesAcceptAllFilter)

        assertEquals(paths, directoryStream.use { it.toList() })
        assertEquals(1, oldTransactionCount.get())
    }

    @Test
    fun doesNotFallBackWhenPagedTransactionFails() {
        val service = RemoteFileSystemProviderInterface(mock(FileSystemProvider::class.java))
        val (remote, oldTransactionCount) = remoteProxy(service) { _, _ ->
            throw RemoteException("Binder transaction failed")
        }
        val provider = TestRemoteFileSystemProvider(RemoteInterface { remote })

        val exception = assertThrows(RemoteFileSystemException::class.java) {
            provider.newDirectoryStream(
                LinuxFileSystemProvider.fileSystem.getPath("/directory"), filesAcceptAllFilter
            )
        }

        assertTrue(exception.cause is RemoteException)
        assertEquals(0, oldTransactionCount.get())
    }

    @Test
    fun doesNotFallBackForRemotePermissionFailure() {
        val service = RemoteFileSystemProviderInterface(mock(FileSystemProvider::class.java))
        val (remote, oldTransactionCount) = remoteProxy(service) { _, reply ->
            reply.writeException(SecurityException("permission denied"))
            reply.setDataPosition(0)
            true
        }
        val provider = TestRemoteFileSystemProvider(RemoteInterface { remote })

        assertThrows(SecurityException::class.java) {
            provider.newDirectoryStream(
                LinuxFileSystemProvider.fileSystem.getPath("/directory"), filesAcceptAllFilter
            )
        }
        assertEquals(0, oldTransactionCount.get())
    }

    @Test
    fun doesNotFallBackForRemoteDirectoryIoFailure() {
        val failure = IOException("directory read failed")
        val provider = fileSystemProviderReturningFailure(failure)
        val service = RemoteFileSystemProviderInterface(provider)
        val (remote, oldTransactionCount) = remoteProxy(service)

        val exception = assertThrows(IOException::class.java) {
            TestRemoteFileSystemProvider(RemoteInterface { remote }).newDirectoryStream(
                LinuxFileSystemProvider.fileSystem.getPath("/directory"), filesAcceptAllFilter
            )
        }

        assertEquals(failure.message, exception.message)
        assertEquals(0, oldTransactionCount.get())
    }

    private class BlockingTailDirectoryStream(
        private val paths: List<Path>,
        private val tailReached: CountDownLatch,
        private val releaseTail: CountDownLatch
    ) : DirectoryStream<Path> {
        override fun iterator(): MutableIterator<Path> = object : MutableIterator<Path> {
            private var index = 0

            override fun hasNext(): Boolean {
                if (index == 16) {
                    tailReached.countDown()
                    releaseTail.await()
                }
                return index < paths.size
            }

            override fun next(): Path {
                if (!hasNext()) {
                    throw NoSuchElementException()
                }
                return paths[index++]
            }

            override fun remove() {
                throw UnsupportedOperationException()
            }
        }

        override fun close() {}
    }

    private class RecordingDirectoryStream(
        private val paths: List<Path>,
        private val closeCount: AtomicInteger,
        private val failureAtIndex: Int? = null,
        private val failure: IOException? = null
    ) : DirectoryStream<Path> {
        override fun iterator(): MutableIterator<Path> = object : MutableIterator<Path> {
            private var index = 0

            override fun hasNext(): Boolean {
                if (index == failureAtIndex) {
                    throw DirectoryIteratorException(failure!!)
                }
                return index < paths.size
            }

            override fun next(): Path {
                if (!hasNext()) {
                    throw NoSuchElementException()
                }
                return paths[index++]
            }

            override fun remove() {
                throw UnsupportedOperationException()
            }
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class BlockingFirstReadDirectoryStream(
        private val path: Path,
        private val readEntered: CountDownLatch,
        private val releaseRead: CountDownLatch,
        private val closeCount: AtomicInteger
    ) : DirectoryStream<Path> {
        override fun iterator(): MutableIterator<Path> = object : MutableIterator<Path> {
            private var hasReturnedPath = false

            override fun hasNext(): Boolean {
                if (!hasReturnedPath) {
                    readEntered.countDown()
                    releaseRead.await()
                    return true
                }
                return false
            }

            override fun next(): Path {
                if (hasReturnedPath) {
                    throw NoSuchElementException()
                }
                hasReturnedPath = true
                return path
            }

            override fun remove() {
                throw UnsupportedOperationException()
            }
        }

        override fun close() {
            closeCount.incrementAndGet()
        }
    }

    private class TestRemoteFileSystemProvider(
        remoteInterface: RemoteInterface<IRemoteFileSystemProvider>
    ) : RemoteFileSystemProvider(remoteInterface) {
        constructor(provider: FileSystemProvider) : this(
            RemoteInterface { RemoteFileSystemProviderInterface(provider) }
        )

        override fun getScheme(): String = "test"

        override fun newFileSystem(uri: URI, env: Map<String, *>): FileSystem =
            throw UnsupportedOperationException()

        override fun getFileSystem(uri: URI): FileSystem = throw UnsupportedOperationException()

        override fun getPath(uri: URI): Path = throw UnsupportedOperationException()

        override fun <V : FileAttributeView> getFileAttributeView(
            path: Path,
            type: Class<V>,
            vararg options: LinkOption
        ): V? = throw UnsupportedOperationException()
    }

    private fun remoteProvider(sourceStream: DirectoryStream<Path>): TestRemoteFileSystemProvider {
        val provider = mock(FileSystemProvider::class.java) { invocation ->
            if (invocation.method.name == "newDirectoryStream") {
                sourceStream
            } else {
                RETURNS_DEFAULTS.answer(invocation)
            }
        }
        return TestRemoteFileSystemProvider(provider)
    }

    private fun fileSystemProviderReturning(source: DirectoryStream<Path>) =
        mock(FileSystemProvider::class.java) { invocation ->
            if (invocation.method.name == "newDirectoryStream") {
                source
            } else {
                RETURNS_DEFAULTS.answer(invocation)
            }
        }

    private fun fileSystemProviderReturningFailure(failure: IOException) =
        mock(FileSystemProvider::class.java) { invocation ->
            if (invocation.method.name == "newDirectoryStream") {
                throw failure
            } else {
                RETURNS_DEFAULTS.answer(invocation)
            }
        }

    private fun remoteProxy(
        service: IRemoteFileSystemProvider,
        pagedTransaction: ((Parcel, Parcel) -> Boolean)? = null
    ): Pair<IRemoteFileSystemProvider, AtomicInteger> {
        val oldTransactionCount = AtomicInteger()
        val proxyBinder = mock(IBinder::class.java)
        doReturn(null).`when`(proxyBinder)
            .queryLocalInterface(IRemoteFileSystemProvider.DESCRIPTOR)
        doAnswer { invocation ->
            val code = invocation.getArgument<Int>(0)
            val data = invocation.getArgument<Parcel>(1)
            val reply = invocation.getArgument<Parcel>(2)
            val flags = invocation.getArgument<Int>(3)
            if (code == IRemoteFileSystemProvider.Stub.TRANSACTION_newPagedDirectoryStream &&
                pagedTransaction != null
            ) {
                pagedTransaction(data, reply)
            } else {
                if (code == IRemoteFileSystemProvider.Stub.TRANSACTION_newDirectoryStream) {
                    oldTransactionCount.incrementAndGet()
                }
                data.setDataPosition(0)
                val handled = service.asBinder().transact(code, data, reply, flags)
                reply.setDataPosition(0)
                handled
            }
        }.`when`(proxyBinder).transact(
            anyInt(), any(Parcel::class.java), any(Parcel::class.java), anyInt()
        )
        return IRemoteFileSystemProvider.Stub.asInterface(proxyBinder)!! to oldTransactionCount
    }

    private fun pathsFrom(batch: ParcelableDirectoryStream?): List<Path> {
        assertNotNull(batch)
        return batch!!.value.use { it.toList() }
    }

    private object AcceptAllFilter : DirectoryStream.Filter<Path>, Parcelable {
        override fun accept(entry: Path): Boolean = true

        override fun describeContents(): Int = 0

        override fun writeToParcel(dest: Parcel, flags: Int) {}
    }
}
