/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import java.io.File
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.provider.common.newDirectoryStream
import me.zhanghai.android.files.sync.SyncDavTestServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class WebDavDirectoryLoadingTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun listedDirectoriesReuseTheirAttributes() {
        SyncDavTestServer().use { server ->
            for (name in listOf("one", "two", "three")) File(server.right, name).mkdir()

            val items = server.rightPath.newDirectoryStream().use { stream ->
                stream.map { it.loadFileItem() }
            }

            assertEquals(3, items.size)
            assertTrue(items.all { it.attributes.isDirectory && !it.isCryptomatorVault })
            assertEquals(7, server.propfindRequests().size)
            assertFalse(server.propfindRequests().any {
                it.depth == "0" && it.path in setOf("/right/one", "/right/two", "/right/three")
            })
        }
    }

    @Test
    fun deepSiblingCalculationsShareAncestorProbesWithinOneBatch() {
        SyncDavTestServer().use { server ->
            val parent = File(server.right, "a/b/c/d/e").apply { mkdirs() }
            val names = listOf("one", "two", "three")
            names.forEach { name ->
                File(parent, name).apply { mkdir() }.resolve("file.txt").writeText("abc")
            }
            val paths = names.map { server.path("/right/a/b/c/d/e/$it") }
            val expected = List(3) { DirectoryContents(1, 3) }

            assertEquals(expected, paths.map { it.readDirectoryContents() })
            val separateRequests = server.propfindRequests().size
            server.requests.clear()

            val reader = DirectoryContentsReader()
            assertEquals(expected, paths.map(reader::read))
            val batchRequests = server.propfindRequests()
            assertEquals(69, separateRequests)
            assertEquals(33, batchRequests.size)
            assertEquals(1, batchRequests.count { it.path == "/right/a/b/c/d/e" && it.depth == "0" })
        }
    }

    @Test
    fun nextBatchDetectsNewVaultMarkers() {
        SyncDavTestServer().use { server ->
            val folder = File(server.right, "ordinary").apply { mkdir() }
            folder.resolve("file.txt").writeText("abc")
            val path = server.rightPath.resolve("ordinary")
            assertEquals(DirectoryContents(1, 3), DirectoryContentsReader().read(path))

            File(server.right, "vault.cryptomator").writeText("new marker")

            assertEquals(DirectoryContents(0, 0), DirectoryContentsReader().read(path))
        }
    }

    @Test
    fun listingStillDistinguishesRegularVaultMarkersFromDirectories() {
        SyncDavTestServer().use { server ->
            File(server.right, "vault").apply { mkdir() }.resolve("vault.cryptomator").writeText("marker")
            File(server.right, "ordinary").apply { mkdir() }.resolve("vault.cryptomator").mkdir()

            val items = server.rightPath.newDirectoryStream().use { stream ->
                stream.map { it.loadFileItem() }.associateBy { it.path.fileName.toString() }
            }

            assertTrue(items.getValue("vault").isCryptomatorVault)
            assertFalse(items.getValue("ordinary").isCryptomatorVault)
        }
    }

    private fun SyncDavTestServer.propfindRequests(): List<SyncDavTestServer.Request> =
        synchronized(requests) { requests.filter { it.method == "PROPFIND" } }
}
