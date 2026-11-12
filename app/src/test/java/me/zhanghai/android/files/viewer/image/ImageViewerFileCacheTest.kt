/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.viewer.image


import android.app.Application
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.cryptomator.CryptomatorFileSystemProvider
import me.zhanghai.android.files.provider.archive.ArchiveFileSystemProvider
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28], shadows = [AtomicRenameOsShadow::class])
class ImageViewerFileCacheTest {

    @Before
    fun installPathProvider() {
        TestFileSystemProvider.install()
    }

    @Test
    fun sameNamedEntriesFromDifferentArchivesHaveSeparateCachedCopies() {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val first = archivePath("first.zip", "same.png")
            val second = archivePath("second.zip", "same.png")
            val firstBytes = "first image".toByteArray()
            val secondBytes = "second image".toByteArray()
            val sourceBytes = mapOf(
                first.toUri().toString() to firstBytes,
                second.toUri().toString() to secondBytes
            )
            val opened = mutableListOf<Path>()
            val cache = ImageViewerFileCache(cacheDirectory) { path ->
                opened.add(path)
                ByteArrayInputStream(sourceBytes.getValue(path.toUri().toString()))
            }

            val firstCopy = runBlocking { cache.resolve(first) }
            val firstCopyAgain = runBlocking { cache.resolve(first) }
            val secondCopy = runBlocking { cache.resolve(second) }

            assertSame(firstCopy, firstCopyAgain)
            assertNotSame(firstCopy, secondCopy)
            assertEquals("same.png", firstCopy.toFile().name)
            assertEquals("same.png", secondCopy.toFile().name)
            assertArrayEquals(firstBytes, firstCopy.toFile().readBytes())
            assertArrayEquals(secondBytes, secondCopy.toFile().readBytes())
            assertEquals(listOf(first, second), opened)
            assertTrue(firstCopy.parent != secondCopy.parent)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun supportsJapaneseAndSpecialCharactersInCachedImageNames() {
        assertCachedMediaNames("png")
    }

    @Test
    fun supportsTheReportedReplacementCharactersInCachedJpegNames() {
        assertCachedMediaNames("jpg")
    }

    @Test
    fun successfulJpegCopyClosesTheArchiveDecoderExactlyOnce() {
        val (root, cacheDirectory) = createCacheDirectory()
        val closes = AtomicInteger()
        val bytes = "archive image bytes".toByteArray()
        val input = object : ByteArrayInputStream(bytes) {
            override fun close() {
                closes.incrementAndGet()
                super.close()
            }
        }
        try {
            val source = Paths.get("/tmp/images.zip").createArchiveRootPath().resolve("�T���l.jpg")
            val cache = ImageViewerFileCache(cacheDirectory) { input }

            val copied = runBlocking { cache.resolve(source) }

            assertEquals("Closing twice can free the native archive twice", 1, closes.get())
            assertEquals("�T���l.jpg", copied.fileName.toString())
            assertArrayEquals(bytes, copied.toFile().readBytes())
            assertSame(copied, runBlocking { cache.resolve(source) })
            assertEquals(1, closes.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun failedJpegCopyClosesTheArchiveDecoderExactlyOnceAndRemovesPartialOutput() {
        val (root, cacheDirectory) = createCacheDirectory()
        val closes = AtomicInteger()
        val input = object : InputStream() {
            override fun read(): Int = throw IOException("simulated archive read failure")
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int = read()
            override fun close() {
                closes.incrementAndGet()
            }
        }
        try {
            val cache = ImageViewerFileCache(cacheDirectory) { input }
            try {
                runBlocking { cache.resolve(archivePath("images.zip", "photo.jpg")) }
                throw AssertionError("Expected the archive read to fail")
            } catch (_: IOException) {
                // Failed extraction must still close exactly once and remove the partial copy.
            }

            assertEquals(1, closes.get())
            assertTrue(cacheDirectory.listFiles()!!.single().listFiles()!!.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun supportsJapaneseAndSpecialCharactersInCachedVideoNames() {
        for (extension in listOf("mp4", "webm")) {
            assertCachedMediaNames(extension)
        }
    }

    @Test
    fun failedCopyLeavesNoPartialFileAndCanBeRetried() {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val source = archivePath("retry.zip", "retry.png")
            val imageBytes = ByteArray(16 * 1024) { it.toByte() }
            var failFirstCopy = true
            val cache = ImageViewerFileCache(cacheDirectory) {
                if (failFirstCopy) {
                    failFirstCopy = false
                    failingInputStream(imageBytes)
                } else {
                    ByteArrayInputStream(imageBytes)
                }
            }

            try {
                runBlocking { cache.resolve(source) }
                throw AssertionError("Expected the first copy to fail")
            } catch (_: IOException) {
                // The second resolve verifies that failed copies are not cached.
            }
            val sourceDirectory = cacheDirectory.listFiles()!!.single()
            assertEquals(0, sourceDirectory.listFiles()!!.size)

            val copied = runBlocking { cache.resolve(source) }

            assertArrayEquals(imageBytes, copied.toFile().readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun oversizedArchiveEntryIsNotPersistedInTheImageCache() {
        val (root, cacheDirectory) = createCacheDirectory()
        val closes = AtomicInteger()
        try {
            val source = archivePath("large.zip", "large.mp4")
            val cache = ImageViewerFileCache(
                cacheDirectory,
                maxCachedArchiveEntrySize = 128,
                openArchiveInputStream = {
                    object : ByteArrayInputStream(ByteArray(129)) {
                        override fun close() {
                            closes.incrementAndGet()
                            super.close()
                        }
                    }
                }
            )

            try {
                runBlocking { cache.resolve(source) }
                throw AssertionError("Expected oversized archive media to be rejected")
            } catch (_: IOException) {
                // A partial temporary file must be removed on the size-limit failure.
            }

            val sourceDirectory = cacheDirectory.listFiles()!!.single()
            assertEquals(0, sourceDirectory.listFiles()!!.size)
            assertEquals("A size-limit failure must close the archive only once", 1, closes.get())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun anotherViewerCanReplaceTheSameUriWithoutRemovingTheCachedFile() {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val source = archivePath("reopened.zip", "same.png")
            val firstBytes = "first contents".toByteArray()
            val secondBytes = "updated contents".toByteArray()
            val firstCache = ImageViewerFileCache(cacheDirectory) {
                ByteArrayInputStream(firstBytes)
            }
            val secondCache = ImageViewerFileCache(cacheDirectory) {
                ByteArrayInputStream(secondBytes)
            }

            val firstCopy = runBlocking { firstCache.resolve(source) }
            assertArrayEquals(firstBytes, firstCopy.toFile().readBytes())
            val secondCopy = runBlocking { secondCache.resolve(source) }

            assertEquals(firstCopy, secondCopy)
            assertArrayEquals(secondBytes, firstCopy.toFile().readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun supportsLongOriginalFileNames() {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val fileName = "${"a".repeat(230)}.png"
            val source = archivePath("long-name.zip", fileName)
            val imageBytes = "image".toByteArray()
            val cache = ImageViewerFileCache(cacheDirectory) {
                ByteArrayInputStream(imageBytes)
            }

            val copied = runBlocking { cache.resolve(source) }

            assertEquals(fileName, copied.toFile().name)
            assertArrayEquals(imageBytes, copied.toFile().readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun nonArchivePathIsReturnedWithoutCopying() {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val path = Paths.get(URI.create("file:///tmp/local.png"))
            val cache = ImageViewerFileCache(cacheDirectory)

            assertSame(path, runBlocking { cache.resolve(path) })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun vaultBackedArchiveEntryIsRejectedBeforeCreatingPlaintextCache() {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val vaultRoot = CryptomatorFileSystemProvider.restorePath(
                Paths.get(URI.create("file:///tmp/vault")), UUID.randomUUID().toString(), null
            )
            val entry = vaultRoot.resolve("private.zip").createArchiveRootPath().resolve("photo.png")
            val cache = ImageViewerFileCache(cacheDirectory) {
                throw AssertionError("Vault content must never be opened by the disk cache")
            }

            try {
                runBlocking { cache.resolve(entry) }
                throw AssertionError("Vault archive entry must be rejected")
            } catch (_: IOException) {
                // The vault entry is blocked before creating any cache directory or file.
            }
            assertFalse(cacheDirectory.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun cancellationRemovesTheTemporaryCopy() = runBlocking {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val source = archivePath("cancel.zip", "blocked.png")
            val started = CountDownLatch(1)
            val cache = ImageViewerFileCache(cacheDirectory) { BlockingInputStream(started) }
            val job = async(Dispatchers.Default) { cache.resolve(source) }

            assertTrue(started.await(5, TimeUnit.SECONDS))
            job.cancelAndJoin()

            val sourceDirectory = cacheDirectory.listFiles()!!.single()
            assertFalse(sourceDirectory.listFiles()!!.any { it.name.endsWith(".tmp") })
            assertFalse(File(sourceDirectory, "blocked.png").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun assertCachedMediaNames(extension: String) {
        val (root, cacheDirectory) = createCacheDirectory()
        try {
            val archiveRoot = Paths.get("/tmp/メディア集 100%+#.zip").createArchiveRootPath()
            val fileNames = listOf(
                "ファイル", "フ\u3099ァイル", "映像 100%+#", "メディア%20", "メディア🖼️", "�T���l"
            ).map { "$it.$extension" }
            val opened = mutableListOf<Path>()
            val cache = ImageViewerFileCache(File(cacheDirectory, "メディア cache")) { path ->
                opened.add(path)
                ByteArrayInputStream(path.fileName.toString().toByteArray(Charsets.UTF_8))
            }

            for (fileName in fileNames) {
                val source = archiveRoot.resolve("日本語フォルダー").resolve(fileName)

                val copied = runBlocking { cache.resolve(source) }

                assertEquals(fileName, copied.toFile().name)
                assertEquals(fileName, copied.fileName.toString())
                assertArrayEquals(fileName.toByteArray(Charsets.UTF_8), copied.toFile().readBytes())
                assertEquals(copied, Paths.get(copied.toUri()))
                assertSame(copied, runBlocking { cache.resolve(source) })
            }
            assertEquals(fileNames.size, opened.size)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun archivePath(archiveName: String, entryName: String): Path =
        ArchiveFileSystemProvider.getPath(
            URI.create("archive:/file:///tmp/$archiveName?$entryName")
        )

    private fun createCacheDirectory(): Pair<File, File> {
        val root = File.createTempFile("image-viewer-cache", "").apply {
            check(delete())
            check(mkdir())
        }
        return root to File(root, "image_viewer")
    }

    private fun failingInputStream(bytes: ByteArray): InputStream = object : InputStream() {
        private var hasRead = false

        override fun read(): Int = throw UnsupportedOperationException()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (hasRead) {
                throw IOException("simulated interrupted source")
            }
            hasRead = true
            val count = minOf(length, bytes.size / 2)
            System.arraycopy(bytes, 0, buffer, offset, count)
            return count
        }
    }

    private class BlockingInputStream(private val started: CountDownLatch) : InputStream() {
        override fun read(): Int = blockUntilCancelled()

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            blockUntilCancelled()

        private fun blockUntilCancelled(): Int {
            started.countDown()
            try {
                Thread.sleep(TimeUnit.MINUTES.toMillis(1))
            } catch (e: InterruptedException) {
                throw IOException(e)
            }
            return -1
        }
    }
}

@Implements(Os::class)
class AtomicRenameOsShadow {
    companion object {
        @JvmStatic
        @Implementation
        fun rename(oldPath: String, newPath: String) {
            try {
                Files.move(
                    File(oldPath).toPath(), File(newPath).toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (e: IOException) {
                throw ErrnoException("rename", OsConstants.EIO, e)
            }
        }
    }
}
