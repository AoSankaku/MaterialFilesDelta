/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.provider.webdav

import android.app.Application
import java.io.IOException
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.Files
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.common.ForeignCopyMove
import me.zhanghai.android.files.sync.SyncDavTestServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class NextcloudCopyTest {
    @Before fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test fun oneDestinationProbeBeforeUploading() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            val content = ByteArray(1024 * 1024 + 5) { (it * 17).toByte() }
            server.left.resolve("source.bin").writeBytes(content)
            val source = server.leftPath.resolve("source.bin")
            val oldTarget = server.rightPath.resolve("old.bin")
            val newTarget = server.rightPath.resolve("new.bin")

            // The old foreign copy checked exists() before opening CREATE_NEW.
            assertFalse(Files.exists(oldTarget))
            Files.newOutputStream(oldTarget, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                .use { it.write(content) }
            ForeignCopyMove.copy(source, newTarget)

            assertEquals(listOf("PROPFIND", "PROPFIND", "PUT"),
                server.requests.filter { it.path.endsWith("/old.bin") }.map { it.method })
            assertEquals(listOf("PROPFIND", "PUT"),
                server.requests.filter { it.path.endsWith("/new.bin") }.map { it.method })
            assertArrayEquals(content, server.right.resolve("new.bin").readBytes())
        }
    }

    @Test fun existingFileRemainsUntouched() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            val existing = byteArrayOf(9, 7, 4)
            server.left.resolve("source.bin").writeBytes(byteArrayOf(1, 2, 3))
            val destination = server.right.resolve("existing.bin").apply { writeBytes(existing) }
            assertThrows(FileAlreadyExistsException::class.java) {
                ForeignCopyMove.copy(server.leftPath.resolve("source.bin"), server.rightPath.resolve("existing.bin"))
            }
            assertArrayEquals(existing, destination.readBytes())
            assertEquals(listOf("PROPFIND"),
                server.requests.filter { it.path.endsWith("/existing.bin") }.map { it.method })
        }
    }

    @Test fun failedSourceReadRemovesPartialCopy() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            server.left.resolve("source.bin").writeBytes(ByteArray(128 * 1024) { it.toByte() })
            server.truncateGetResponse = { it.path.endsWith("/source.bin") }

            assertThrows(IOException::class.java) {
                ForeignCopyMove.copy(server.leftPath.resolve("source.bin"), server.rightPath.resolve("partial.bin"))
            }
            assertFalse(server.right.resolve("partial.bin").exists())
        }
    }
}
