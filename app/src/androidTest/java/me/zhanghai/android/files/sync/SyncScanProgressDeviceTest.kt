/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.system.Os
import android.test.InstrumentationTestCase
import java.io.File
import java.util.UUID
import java8.nio.file.Paths
import me.zhanghai.android.files.cryptomator.CryptomatorVault

/** Uses only disposable app-cache trees to exercise the Linux provider. */
class SyncScanProgressDeviceTest : InstrumentationTestCase() {
    private lateinit var root: File

    override fun setUp() {
        super.setUp()
        val directory = File(instrumentation.targetContext.cacheDir, "scan-progress-${UUID.randomUUID()}").apply { mkdirs() }
        root = File(CryptomatorVault.resolveRealPath(Paths.get(directory.toURI())).toString())
    }

    override fun tearDown() {
        try {
            check(root.canonicalPath.startsWith(instrumentation.targetContext.cacheDir.canonicalPath + File.separator))
            root.deleteRecursively()
        } finally { super.tearDown() }
    }

    fun testBothRootsShareStableTotalsAndFinalVerificationHasItsOwnProgress() {
        val left = File(root, "left").apply { mkdirs() }
        val right = File(root, "right").apply { mkdirs() }
        File(left, "large.bin").writeBytes(ByteArray(128 * 1024) { it.toByte() })
        File(right, "other.bin").writeBytes(ByteArray(64 * 1024) { (it * 3).toByte() })
        val events = mutableListOf<SyncScanProgress>()
        val callbacks = object : Callbacks() {
            override fun onScanProgress(progress: SyncScanProgress) { events += progress }
        }
        val result = SyncRunner.run(Paths.get(left.toURI()), Paths.get(right.toURI()), SyncMode.TWO_WAY,
            emptyMap(), null, callbacks)
        assertEquals(SyncStatus.COMPLETE, result.status)
        val initial = events.filter { it.stage == SyncScanStage.CHECKING && !it.finalCheck }
        assertTrue(initial.any { it.side == SyncSide.LEFT } && initial.any { it.side == SyncSide.RIGHT })
        assertTrue(initial.all { it.totalBytes == 192L * 1024 && it.totalEntries == 2 })
        assertTrue(initial.zipWithNext().all { (before, after) -> after.checkedBytes >= before.checkedBytes })
        assertEquals(192L * 1024, initial.last().checkedBytes)
        assertEquals(2, initial.last().completedEntries)
        assertTrue(initial.last().finished)
        val final = events.filter { it.stage == SyncScanStage.CHECKING && it.finalCheck }
        assertTrue(final.isNotEmpty())
        assertEquals(384L * 1024, final.last().totalBytes)
        assertEquals(4, final.last().completedEntries)
        assertTrue(final.last().finished)
    }

    fun testFileAddedWhileHashingTheLastCapturedChildIsDetected() {
        val nested = File(root, "nested").apply { mkdirs() }
        File(nested, "captured.bin").writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(nested.setLastModified(1_700_000_000_000L))
        var added = false
        val callbacks = object : Callbacks() {
            override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
                if (!added && status == SyncStatus.SCANNING && bytes > 0) {
                    File(nested, "added.bin").writeBytes(byteArrayOf(5, 6, 7, 8))
                    assertTrue(nested.setLastModified(1_800_000_000_000L))
                    added = true
                }
            }
        }
        val failure = runCatching { SyncScanner.scan(Paths.get(root.toURI()), callbacks, SyncSide.LEFT) }.exceptionOrNull()
        assertTrue("The hash callback must execute on the real Linux provider", added)
        assertTrue("A changed captured directory must stop scanning", failure is SyncPathFailure)
    }

    fun testNestedParentSymlinkReplacementIsRejectedBeforeContentRead() {
        val nested = File(root, "nested").apply { mkdirs() }
        File(nested, "sample.bin").writeBytes(byteArrayOf(1, 2, 3, 4))
        val moved = File(root, "original")
        var replaced = false
        var bytesRead = 0L
        val callbacks = object : Callbacks() {
            override fun onScanProgress(progress: SyncScanProgress) {
                if (!replaced && progress.stage == SyncScanStage.CHECKING && progress.completedEntries == 1) {
                    assertTrue(nested.renameTo(moved))
                    Os.symlink(moved.path, nested.path)
                    replaced = true
                }
            }
            override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) {
                bytesRead = bytes
            }
        }
        val reporter = SyncScanProgressReporter(callbacks, false)
        val inventory = SyncScanner.inventory(Paths.get(root.toURI()), callbacks, SyncSide.LEFT, reporter)
        reporter.setTotals(inventory.totalEntries, inventory.totalBytes)
        try {
            val failure = runCatching { SyncScanner.scanInventory(inventory, callbacks, null, reporter) }.exceptionOrNull()
            assertTrue(replaced)
            assertTrue("A nested symlink must stop scanning", failure is SyncPathFailure)
            assertEquals(0L, bytesRead)
        } finally {
            if (replaced) assertTrue(nested.delete())
            if (moved.exists()) assertTrue(moved.renameTo(nested))
        }
    }

    private open class Callbacks : SyncCallbacks {
        override val loggingEnabled = false
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) = Unit
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
