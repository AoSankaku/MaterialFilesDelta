/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.remote

import android.os.Parcel
import android.os.Parcelable
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java8.nio.file.DirectoryStream
import java8.nio.file.FileSystem
import java8.nio.file.LinkOption
import java8.nio.file.Path
import java8.nio.file.attribute.FileAttributeView
import java8.nio.file.spi.FileSystemProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.RETURNS_DEFAULTS
import org.mockito.Mockito.mock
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

    private class TestRemoteFileSystemProvider(
        provider: FileSystemProvider
    ) : RemoteFileSystemProvider(
        RemoteInterface { RemoteFileSystemProviderInterface(provider) }
    ) {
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

    private object AcceptAllFilter : DirectoryStream.Filter<Path>, Parcelable {
        override fun accept(entry: Path): Boolean = true

        override fun describeContents(): Int = 0

        override fun writeToParcel(dest: Parcel, flags: Int) {}
    }
}
