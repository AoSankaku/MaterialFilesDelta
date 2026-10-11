/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.filejob

import java.io.IOException
import java.io.InterruptedIOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchRenameTransactionTest {
    private class FakeDirectory(vararg names: String) {
        val files = names.associateWith { "content:$it" }.toMutableMap()
        val moves = mutableListOf<Pair<String, String>>()
        var beforeMove: (String, String) -> Unit = { _, _ -> }
        var afterMove: (String, String) -> Unit = { _, _ -> }
        var lookup: (String) -> Boolean = files::containsKey
        var sameFile: (String, String) -> Boolean = { _, _ -> false }
        var normalizeTarget: (String) -> String = { it }

        fun rename(vararg renames: Pair<String, String>, checkCanceled: () -> Unit = {}) {
            performBatchRename(renames.toList(), { lookup(it) }, { ".$it.tmp" }, { source, target ->
                beforeMove(source, target)
                val actualTarget = normalizeTarget(target)
                check(source in files)
                check(actualTarget !in files) { "Attempted overwrite of $actualTarget" }
                files[actualTarget] = files.remove(source)!!
                moves += source to actualTarget
                afterMove(source, actualTarget)
                actualTarget
            }, checkCanceled, { source, target -> sameFile(source, target) })
        }
    }

    @Test
    fun swapsAndCyclesPreserveContentsAndPublishInSelectionOrder() {
        val directory = FakeDirectory("a", "b", "c", "untouched")
        directory.rename("c" to "a", "a" to "b", "b" to "c")
        assertEquals(mapOf("a" to "content:c", "b" to "content:a", "c" to "content:b",
            "untouched" to "content:untouched"), directory.files)
        assertEquals(listOf("c" to ".c.tmp", "a" to ".a.tmp", "b" to ".b.tmp",
            ".c.tmp" to "a", ".a.tmp" to "b", ".b.tmp" to "c"), directory.moves)
    }

    @Test
    fun duplicatesAndExistingTargetsFailBeforeMovingAnything() {
        for (renames in listOf(arrayOf("a" to "b"), arrayOf("a" to "c", "b" to "c"),
                arrayOf("a" to "c", "a" to "d"), arrayOf("missing" to "c"),
                arrayOf("a" to "b", "b" to "b"))) {
            val directory = FakeDirectory("a", "b")
            assertThrows(Exception::class.java) { directory.rename(*renames) }
            assertTrue(directory.moves.isEmpty())
            assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
        }
    }

    @Test
    fun exactUnchangedFilesAreNotMoved() {
        val directory = FakeDirectory("a", "b")
        directory.rename("a" to "a", "b" to "c")
        assertEquals(listOf("b" to ".b.tmp", ".b.tmp" to "c"), directory.moves)
        assertEquals("content:a", directory.files["a"])
    }

    @Test
    fun finalNamesWithRenameTemporaryPrefixRemainPublishable() {
        assertEquals(
            listOf(".materialfiles-rename-user-name"),
            batchRenameTargetsToNotify(
                listOf(
                    ".materialfiles-rename-random" to true,
                    ".materialfiles-rename-user-name" to false
                )
            )
        )
    }

    @Test
    fun failureDuringStagingRestoresEarlierSources() {
        val directory = FakeDirectory("a", "b")
        directory.beforeMove = { source, _ -> if (source == "b") throw IOException("staging failure") }
        assertThrows(IOException::class.java) { directory.rename("a" to "b", "b" to "a") }
        assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
    }

    @Test
    fun failureDuringPublishingRestoresSwappedSourcesInTwoPhases() {
        val directory = FakeDirectory("a", "b", "c")
        var failed = false
        directory.beforeMove = { source, target ->
            if (!failed && source == ".c.tmp" && target == "a") {
                failed = true
                throw IOException("publishing failure")
            }
        }
        assertThrows(IOException::class.java) { directory.rename("a" to "b", "b" to "c", "c" to "a") }
        assertEquals(mapOf("a" to "content:a", "b" to "content:b", "c" to "content:c"), directory.files)
    }

    @Test
    fun providerFailureAfterSuccessfulMoveStillRestoresSources() {
        val directory = FakeDirectory("a", "b")
        var failed = false
        directory.afterMove = { _, target ->
            if (!failed && target == "b") {
                failed = true
                throw IOException("provider failed after mutation")
            }
        }
        assertThrows(IOException::class.java) { directory.rename("a" to "b", "b" to "a") }
        assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
    }

    @Test
    fun cancellationClearsInterruptionForRecoveryAndRestoresInterruptFlag() {
        val directory = FakeDirectory("a", "b")
        var calls = 0
        directory.beforeMove = { _, _ -> assertFalse(Thread.currentThread().isInterrupted) }
        try {
            assertThrows(InterruptedIOException::class.java) {
                directory.rename("a" to "b", "b" to "a", checkCanceled = {
                    if (++calls == 4) {
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException()
                    }
                })
            }
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun collisionDuringRecoveryRetainsDataAndReportsLocation() {
        val directory = FakeDirectory("a", "b")
        var failed = false
        directory.beforeMove = { source, target ->
            if (!failed && source == ".b.tmp" && target == "a") {
                failed = true
                directory.files["a"] = "external file"
                throw IOException("destination appeared")
            }
        }
        val exception = assertThrows(BatchRenameRecoveryException::class.java) {
            directory.rename("a" to "b", "b" to "a")
        }
        assertEquals(setOf(".a.tmp", ".b.tmp", "a"), exception.locations.toSet())
        assertEquals(setOf("content:a", "content:b", "external file"), directory.files.values.toSet())
        assertEquals("external file", directory.files["a"])
    }

    @Test
    fun destinationAppearingAfterPreflightIsNeverOverwritten() {
        val directory = FakeDirectory("a", "b")
        var calls = 0
        assertThrows(IOException::class.java) {
            directory.rename("a" to "c", "b" to "d", checkCanceled = {
                if (++calls == 3) directory.files["c"] = "external file"
            })
        }
        assertEquals(mapOf("a" to "content:a", "b" to "content:b", "c" to "external file"), directory.files)
    }

    @Test
    fun uncertainMoveAfterProviderDisconnectRequiresManualRecovery() {
        val directory = FakeDirectory("a", "b")
        directory.afterMove = { _, _ ->
            directory.lookup = { throw IOException("network disconnected") }
            throw IOException("move completed but provider disconnected")
        }
        val exception = assertThrows(BatchRenameRecoveryException::class.java) {
            directory.rename("a" to "c", "b" to "d")
        }
        assertTrue(".a.tmp" in exception.locations)
        assertEquals(setOf("content:a", "content:b"), directory.files.values.toSet())
        assertEquals("content:a", directory.files[".a.tmp"])
    }

    @Test
    fun caseOnlyRenameUsesIdentityAndStillStagesBeforePublishing() {
        val directory = FakeDirectory("a.txt")
        directory.lookup = { path -> directory.files.keys.any { it.equals(path, ignoreCase = true) } }
        directory.sameFile = { source, target -> source.equals(target, ignoreCase = true) }
        directory.rename("a.txt" to "A.txt")
        assertEquals(mapOf("A.txt" to "content:a.txt"), directory.files)
        assertEquals(listOf("a.txt" to ".a.txt.tmp", ".a.txt.tmp" to "A.txt"), directory.moves)
    }

    @Test
    fun externalHardLinkAliasIsNotOverwrittenAfterStaging() {
        val directory = FakeDirectory("a", "alias")
        directory.sameFile = { source, target -> source == "a" && target == "alias" }
        assertThrows(IOException::class.java) { directory.rename("a" to "alias") }
        assertEquals(mapOf("a" to "content:a", "alias" to "content:alias"), directory.files)
    }

    @Test
    fun normalizedProviderNameAbortsAndRestoresUsingActualLocation() {
        val directory = FakeDirectory("a", "b")
        directory.normalizeTarget = { it.replace(':', '_') }
        assertThrows(IOException::class.java) { directory.rename("a" to "a:1", "b" to "b:2") }
        assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
        assertTrue(("a_1" to ".a.tmp") in directory.moves)
    }

    @Test
    fun normalizedTemporaryNameRestoresDirectlyToOriginalName() {
        val directory = FakeDirectory("a", "b")
        directory.normalizeTarget = { if (it.endsWith(".tmp")) "$it.txt" else it }
        assertThrows(IOException::class.java) { directory.rename("a" to "c", "b" to "d") }
        assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
        assertEquals(listOf("a" to ".a.tmp.txt", ".a.tmp.txt" to "a"), directory.moves)
    }

    @Test
    fun moveCompletedBeforeInterruptionIsReconciledWithInterruptCleared() {
        val directory = FakeDirectory("a", "b")
        directory.lookup = {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            directory.files.containsKey(it)
        }
        var failed = false
        directory.afterMove = { _, _ ->
            if (!failed) {
                failed = true
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
        }
        try {
            assertThrows(InterruptedIOException::class.java) { directory.rename("a" to "c", "b" to "d") }
            assertEquals(mapOf("a" to "content:a", "b" to "content:b"), directory.files)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }
}
