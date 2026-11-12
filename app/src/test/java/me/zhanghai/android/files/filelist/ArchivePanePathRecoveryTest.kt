package me.zhanghai.android.files.filelist

import android.app.Application
import java.util.concurrent.CancellationException
import java8.nio.file.Path
import java8.nio.file.Paths
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.archive.createArchiveRootPath
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ArchivePanePathRecoveryTest {
    @Before
    fun setUp() = TestFileSystemProvider.install()

    @Test
    fun archiveErrorsDoNotReplaceThePaneWithTheFallbackDirectory() {
        val fallback = Paths.get("/storage/emulated/0")
        for (name in listOf("broken.zip", "broken.7z", "download.zip.crdownload", "download.zip.part")) {
            val file = Paths.get("/downloads/$name")
            val root = file.createArchiveRootPath()

            assertNull("$name must keep its error page instead of jumping home",
                recoverPanePath(root, fallback))
            assertEquals("Back must still reach the folder containing the archive",
                file.parent, TrailData.of(root).navigateUp()!!.currentPath)
        }
    }

    @Test
    fun nestedArchiveErrorsKeepTheContainingArchiveAndItsNavigationContext() {
        val folder = Paths.get("/downloads/outer.zip").createArchiveRootPath().resolve("chapter")
        val innerRoot = folder.resolve("broken.zip").createArchiveRootPath()

        assertNull(recoverPanePath(innerRoot, Paths.get("/storage/emulated/0")))
        assertEquals(folder, TrailData.of(innerRoot).navigateUp()!!.currentPath)
    }

    @Test
    fun ordinaryMissingLocationsStillUseTheExistingFallback() {
        val unavailableRoot = mock(Path::class.java)
        val fallback = Paths.get("/storage/emulated/0")
        assertEquals(fallback, recoverPanePath(unavailableRoot, fallback))
    }

    @Test(expected = CancellationException::class)
    fun archiveNoOpRecoveryStillHonorsCancellation() {
        val archive = Paths.get("/downloads/broken.zip").createArchiveRootPath()
        recoverPanePath(archive, Paths.get("/storage/emulated/0")) { true }
    }
}
