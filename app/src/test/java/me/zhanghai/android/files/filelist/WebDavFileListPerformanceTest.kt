/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filelist

import android.app.Application
import android.os.Looper
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import me.zhanghai.android.files.R
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.app.defaultSharedPreferences
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.file.formatShort
import me.zhanghai.android.files.file.loadFileItem
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.sync.SyncDavTestServer
import me.zhanghai.android.files.util.Success
import me.zhanghai.android.files.util.valueCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class WebDavFileListPerformanceTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        Settings.FILE_LIST_REFRESH_ON_PANE_SWITCH.putValue(false)
        defaultSharedPreferences.edit().remove(PARALLELISM_KEY).commit()
    }

    @After
    fun tearDown() {
        defaultSharedPreferences.edit().remove(PARALLELISM_KEY).commit()
    }

    @Test
    fun siblingVaultChecksOverlapWithAtMostFourRequests() {
        assertSiblingParallelism(4)
    }

    @Test
    fun changedParallelismIsUsedByTheNextListing() {
        for (limit in listOf(1, 8)) {
            defaultSharedPreferences.edit().putInt(PARALLELISM_KEY, limit).commit()
            assertSiblingParallelism(limit)
        }
    }

    @Test
    fun restoredOutOfRangeParallelismStaysBounded() {
        for ((stored, expected) in listOf(0 to 1, Int.MAX_VALUE to 16)) {
            defaultSharedPreferences.edit().putInt(PARALLELISM_KEY, stored).commit()
            assertSiblingParallelism(expected)
        }
    }

    private fun assertSiblingParallelism(limit: Int) {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            val names = (1..maxOf(8, limit * 2)).map { "folder-${it.toString().padStart(2, '0')}" }
            names.forEach { File(server.right, it).mkdir() }
            File(server.right, "folder-03/masterkey.cryptomator").writeText("legacy marker")
            val entered = CountDownLatch(limit)
            val release = CountDownLatch(1)
            val active = AtomicInteger()
            val maximum = AtomicInteger()
            server.onRequest = { request ->
                if (request.path.startsWith("${server.davRoot}/right/folder-") &&
                    request.path.endsWith("/vault.cryptomator")
                ) {
                    maximum.accumulateAndGet(active.incrementAndGet(), ::maxOf)
                    entered.countDown()
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS))
                        // Keep the response in flight long enough to observe accidental overlap
                        // even when the configured limit is one.
                        Thread.sleep(50)
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(server.rightPath, null, executor)
            try {
                assertTrue("$limit sibling checks should start before any finishes",
                    entered.await(5, TimeUnit.SECONDS))
                assertEquals(limit, maximum.get())
                release.countDown()
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()

                val files = (liveData.value as Success<List<FileItem>>).value
                assertEquals(names, files.map { it.path.fileName.toString() })
                assertEquals(listOf("folder-03"), files.filter { it.isCryptomatorVault }
                    .map { it.path.fileName.toString() })
                assertEquals(limit, maximum.get())
                assertFalse(server.requests.any { it.depth == "0" &&
                    it.path in names.map { name -> "${server.davRoot}/right/$name" } })
            } finally {
                release.countDown()
                liveData.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun ancestorVaultChecksOverlapBeforeListing() {
        assertAncestorParallelism(4)
    }

    @Test
    fun ancestorVaultChecksUseConfiguredParallelism() {
        defaultSharedPreferences.edit().putInt(PARALLELISM_KEY, 8).commit()
        assertAncestorParallelism(8)
    }

    private fun assertAncestorParallelism(limit: Int) {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            val relativePath = (1..9).joinToString("/") { "level-$it" }
            File(server.right, relativePath).mkdirs()
            val entered = CountDownLatch(limit)
            val release = CountDownLatch(1)
            server.onRequest = { request ->
                if (request.path.startsWith("${server.davRoot}/right/") &&
                    request.path != "${server.davRoot}/right/$relativePath/vault.cryptomator" &&
                    request.path.endsWith("/vault.cryptomator")
                ) {
                    entered.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
            }
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(server.rightPath.resolve(relativePath), null, executor)
            try {
                assertTrue("Ancestor checks should overlap instead of waiting one at a time",
                    entered.await(5, TimeUnit.SECONDS))
                release.countDown()
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(emptyList<FileItem>(), (liveData.value as Success<List<FileItem>>).value)
            } finally {
                release.countDown()
                liveData.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun closingDuringChecksStopsQueuedSiblingsAndDiscardsResults() {
        SyncDavTestServer().use { server ->
            (1..12).forEach { File(server.right, "folder-$it").mkdir() }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            server.onRequest = { request ->
                if (request.path.startsWith("/right/folder-")) {
                    entered.countDown()
                    assertTrue(release.await(10, TimeUnit.SECONDS))
                }
            }
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(server.rightPath, null, executor)
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                liveData.close()
                release.countDown()
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                assertNull(FileListCache.get(server.rightPath))
                val checkedFolders = synchronized(server.requests) {
                    server.requests.filter { it.path.startsWith("/right/folder-") }
                        .map { it.path.substringBeforeLast('/') }.toSet()
                }
                assertTrue("Canceled work must not start another batch", checkedFolders.size <= 4)
            } finally {
                release.countDown()
                liveData.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun openingVaultRootDoesNotWaitForUnneededAncestorChecks() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            File(server.right, "vault").mkdir()
            File(server.right, "vault/vault.cryptomator").writeText("marker")
            val vault = server.rightPath.resolve("vault")
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(vault, null, executor)
            try {
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                val launcher = (liveData.value as Success<List<FileItem>>).value.single()
                assertTrue(launcher.isVaultLauncher)
                assertEquals(vault, launcher.path)
                assertFalse("Opening a known vault must not probe irrelevant ancestors",
                    server.requests.any { !it.path.startsWith(vault.toString()) })
                assertFalse(server.requests.any { it.depth == "1" })
            } finally {
                liveData.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun ciphertextDescendantStillRoutesToNearestVaultWithoutListingIt() {
        SyncDavTestServer(nextcloudLayout = true).use { server ->
            File(server.right, "vault/d/nested").mkdirs()
            File(server.right, "vault/vault.cryptomator").writeText("marker")
            File(server.right, "masterkey.cryptomator").writeText("outer marker")
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(server.rightPath.resolve("vault/d/nested"), null, executor)
            try {
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                val launcher = (liveData.value as Success<List<FileItem>>).value.single()
                assertTrue(launcher.isVaultLauncher)
                assertTrue(launcher.isCryptomatorVault)
                assertEquals(server.rightPath.resolve("vault"), launcher.path)
                assertFalse(server.requests.any { it.depth == "1" })
            } finally {
                liveData.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun refreshDetectsMarkerAddedAfterOrdinaryListing() {
        SyncDavTestServer().use { server ->
            File(server.right, "visible.txt").writeText("file")
            val executor = Executors.newSingleThreadExecutor()
            val liveData = FileListLiveData(server.rightPath, null, executor)
            try {
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("visible.txt", (liveData.value as Success<List<FileItem>>)
                    .value.single().path.fileName.toString())
                File(server.right, "vault.cryptomator").writeText("new marker")
                server.requests.clear()
                liveData.loadValue()
                executor.submit {}.get(20, TimeUnit.SECONDS)
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue((liveData.value as Success<List<FileItem>>).value.single().isVaultLauncher)
                assertFalse(server.requests.any { it.depth == "1" })
            } finally {
                liveData.close()
                executor.shutdownNow()
                assertTrue(executor.awaitTermination(20, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun bindingWebDavFolderDoesNotStartRecursiveTotals(): Unit = runBlocking {
        SyncDavTestServer().use { server ->
            File(server.right, "folder/nested").mkdirs()
            File(server.right, "folder/nested/data.txt").writeText("data")
            val item = server.rightPath.resolve("folder").loadFileItem()
            server.requests.clear()
            val job = Job()
            val scope = CoroutineScope(job + Dispatchers.Unconfined)
            val adapter = FileListAdapter(mock(FileListAdapter.Listener::class.java), scope).apply {
                viewType = FileViewType.LIST
                sortOptions = FileSortOptions(
                    FileSortOptions.By.NAME, FileSortOptions.Order.ASCENDING, true
                )
                nameEllipsize = Settings.FILE_NAME_ELLIPSIZE.valueCompat
            }
            try {
                val context = ContextThemeWrapper(
                    RuntimeEnvironment.getApplication(), R.style.Theme_MaterialFiles
                )
                for (viewType in FileViewType.entries) {
                    adapter.viewType = viewType
                    adapter.replaceListAndIsSearching(listOf(item), isSearching = false).join()
                    val holder = adapter.onCreateViewHolder(FrameLayout(context), viewType.ordinal)
                    adapter.onBindViewHolder(holder, 0, emptyList())
                    adapter.onViewAttachedToWindow(holder)
                    assertEquals(item.attributes.lastModifiedTime().toInstant().formatShort(context),
                        holder.descriptionText.text.toString())
                    assertNull(holder.boundDirectoryPath)
                    adapter.onViewDetachedFromWindow(holder)
                }
            } finally {
                adapter.clear()
                job.cancelAndJoin()
            }
            assertTrue("Row binding must not enumerate the remote subtree", server.requests.isEmpty())
        }
    }

    private companion object {
        const val PARALLELISM_KEY = "key_webdav_directory_parallelism"
    }
}
