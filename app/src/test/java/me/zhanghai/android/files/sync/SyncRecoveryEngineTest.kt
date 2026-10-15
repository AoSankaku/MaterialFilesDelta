/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.Application
import java.io.IOException
import java.net.UnknownHostException
import java.security.MessageDigest
import java.text.Normalizer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Authority
import me.zhanghai.android.files.provider.webdav.client.Client
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class SyncRecoveryEngineTest {
    @Before
    fun setUp() {
        TestFileSystemProvider.install()
        if (FileSystemProvider.installedProviders().none { it.scheme.equals("dav", ignoreCase = true) }) {
            FileSystemProvider.installProvider(WebDavFileSystemProvider)
        }
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, RuntimeEnvironment.getApplication())
    }

    @Test
    fun oldDecomposedNextcloudJournalMatchesComposedArtifactAndPreservesSourceSpelling() {
        val local = SyncDavTestServer()
        val nextcloud = SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true)
        try {
            val decomposedDirectory = "ほ\u3099くら"
            val composedDirectory = Normalizer.normalize(decomposedDirectory, Normalizer.Form.NFC)
            val relativePath = "$decomposedDirectory/file.txt"
            val physicalRelativePath = "$composedDirectory/file.txt"
            val sourceContent = "recovered unicode source"
            local.left.resolve(relativePath).apply {
                parentFile!!.mkdirs()
                writeText(sourceContent)
            }
            val id = UUID.randomUUID().toString()
            val stageRelativePath = "$decomposedDirectory/.materialfiles-sync-$id.stage"
            val physicalStageRelativePath = "$composedDirectory/.materialfiles-sync-$id.stage"
            nextcloud.right.resolve(physicalStageRelativePath).apply {
                parentFile!!.mkdirs()
                writeText(sourceContent)
            }
            val task = SyncTask(
                id = "unicode-recovery-test",
                name = "Unicode recovery",
                leftUri = local.leftPath.toUri().toString(),
                rightUri = nextcloud.rightPath.toUri().toString(),
                mode = SyncMode.TWO_WAY
            )
            val sourceEntry = fileEntry(sourceContent)
            // Simulate an older journal written with the user's decomposed path spelling.
            val journal = SyncRecoveryJournal(
                id = id,
                kind = SyncRecoveryKind.COPY,
                side = SyncSide.RIGHT,
                relativePath = relativePath,
                sourceSide = SyncSide.LEFT,
                sourceRelativePath = relativePath,
                sourceRootUri = local.leftPath.toUri().toString(),
                targetRootUri = nextcloud.rightPath.toUri().toString(),
                stageRelativePath = stageRelativePath,
                expectedSource = sourceEntry,
                expectedSourceSha256 = sourceEntry.digest
            )

            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()
            assertEquals(physicalRelativePath, item.targetRelativePath)
            assertEquals(physicalStageRelativePath, item.stageRelativePath)
            val comparison = SyncRecoveryEngine.compare(task, item)
            assertEquals(relativePath, comparison.versions.single { it.role == SyncRecoveryRole.SOURCE }.relativePath)
            assertEquals(physicalStageRelativePath,
                comparison.versions.single { it.role == SyncRecoveryRole.STAGE }.relativePath)
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CONTINUE))

            val updatedJournals = mutableListOf<SyncRecoveryJournal>()
            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CONTINUE,
                callbacks(onJournal = { updatedJournals += it }, onFinished = { finished += it }))

            assertEquals(sourceContent, nextcloud.right.resolve(physicalRelativePath).readText())
            assertFalse(nextcloud.right.resolve(physicalStageRelativePath).exists())
            assertTrue(finished.contains(id))
            val oldJournalUpdates = updatedJournals.filter { it.id == id }
            assertTrue(updatedJournals.toString(), oldJournalUpdates.isNotEmpty())
            assertTrue(updatedJournals.toString(), oldJournalUpdates.all {
                it.relativePath == physicalRelativePath && it.stageRelativePath == physicalStageRelativePath &&
                    it.sourceRelativePath == relativePath
            })
            assertTrue(updatedJournals.toString(), updatedJournals.all {
                it.relativePath == Normalizer.normalize(it.relativePath, Normalizer.Form.NFC) &&
                    listOfNotNull(it.stageRelativePath, it.backupRelativePath, it.cleanupRelativePath,
                        it.cleanupCaptureRelativePath).all { path ->
                        path == Normalizer.normalize(path, Normalizer.Form.NFC)
                    }
            })
        } finally {
            local.close()
            nextcloud.close()
        }
    }

    @Test
    fun manualDecomposedRecoveryTargetKeepsSourceSpellingOnNonNextcloudSide() {
        val local = SyncDavTestServer()
        val nextcloud = SyncDavTestServer(nextcloudLayout = true, normalizeNfcLookup = true)
        try {
            val decomposedDirectory = "ほ\u3099くら"
            val composedDirectory = Normalizer.normalize(decomposedDirectory, Normalizer.Form.NFC)
            val sourceRelativePath = "$decomposedDirectory/file.txt"
            val physicalRelativePath = "$composedDirectory/file.txt"
            val id = UUID.randomUUID().toString()
            val stageRelativePath = "$decomposedDirectory/.materialfiles-sync-$id.stage"
            val physicalStageRelativePath = "$composedDirectory/.materialfiles-sync-$id.stage"
            local.left.resolve(sourceRelativePath).apply {
                parentFile!!.mkdirs()
                writeText("source")
            }
            nextcloud.right.resolve(physicalStageRelativePath).apply {
                parentFile!!.mkdirs()
                writeText("stage")
            }
            val task = SyncTask(
                id = "unicode-manual-recovery-test",
                name = "Unicode manual recovery",
                leftUri = local.leftPath.toUri().toString(),
                rightUri = nextcloud.rightPath.toUri().toString(),
                mode = SyncMode.TWO_WAY
            )
            val discovered = SyncRecoveryEngine.discover(task, emptyList()).single()
            val item = discovered.copy(
                parentRelativePath = decomposedDirectory,
                stageRelativePath = stageRelativePath,
                candidateTargetPaths = listOf(sourceRelativePath)
            )

            val refreshed = SyncRecoveryEngine.refreshItem(
                task, item, emptyList(), emptyMap(), targetRelativePath = sourceRelativePath
            )
            val comparison = SyncRecoveryEngine.compare(task, refreshed, sourceRelativePath)

            val source = comparison.versions.single { it.role == SyncRecoveryRole.SOURCE }
            val stage = comparison.versions.single { it.role == SyncRecoveryRole.STAGE }
            assertEquals(sourceRelativePath, source.relativePath)
            assertEquals(SyncRecoveryVersionState.PRESENT, source.state)
            assertEquals(physicalStageRelativePath, stage.relativePath)
            assertEquals(SyncRecoveryVersionState.PRESENT, stage.state)
            assertEquals(sourceRelativePath, comparison.targetRelativePath)

            val journals = mutableListOf<SyncRecoveryJournal>()
            SyncRecoveryEngine.apply(
                task, comparison, SyncRecoveryAction.RESTORE_STAGE,
                callbacks(onJournal = { journals += it })
            )
            assertEquals("stage", nextcloud.right.resolve(physicalRelativePath).readText())
            assertFalse(nextcloud.right.resolve(physicalStageRelativePath).exists())
            assertTrue(journals.isNotEmpty())
            assertTrue(journals.all { it.relativePath == physicalRelativePath })
        } finally {
            local.close()
            nextcloud.close()
        }
    }

    @Test
    fun legacyArtifactCanBeInspectedBeforeMappingAndMappingIsPersistedBeforeRestore() {
        val fixture = SyncDavTestServer()
        try {
            val token = UUID.randomUUID().toString()
            val stageName = ".materialfiles-sync-$token.stage"
            val backupName = ".materialfiles-sync-$token.backup"
            val content = "recovered contents"
            fixture.left.resolve(stageName).writeText(content)
            fixture.left.resolve(backupName).writeText("previous content")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()

            assertNull(item.targetRelativePath)
            assertEquals(stageName, item.stageRelativePath)
            val unassociated = SyncRecoveryEngine.compare(task, item)
            assertNull(unassociated.targetRelativePath)
            assertTrue(unassociated.versions.none {
                it.role == SyncRecoveryRole.SOURCE || it.role == SyncRecoveryRole.TARGET
            })
            assertEquals(setOf(SyncRecoveryRole.STAGE, SyncRecoveryRole.BACKUP),
                unassociated.versions.map { it.role }.toSet())
            assertTrue(unassociated.availableActions.isEmpty())

            val mapped = SyncRecoveryEngine.compare(task, item, "restored.txt")
            assertTrue(mapped.availableActions.contains(SyncRecoveryAction.RESTORE_STAGE))
            assertFalse(mapped.availableActions.contains(SyncRecoveryAction.CONTINUE))
            assertFalse(mapped.availableActions.contains(SyncRecoveryAction.CLEANUP))
            val journals = mutableListOf<SyncRecoveryJournal>()
            val finished = mutableListOf<String>()
            val callbacks = callbacks(
                onJournal = { journal ->
                    if (journal.stageRelativePath == stageName && journal.id != token &&
                        journal.phase == SyncRecoveryPhase.PREPARED && journal.cleanupRelativePath == null
                    ) {
                        assertTrue(fixture.requests.none { it.method == "PUT" || it.method == "MOVE" })
                    }
                    journals += journal
                },
                onFinished = { finished += it }
            )

            SyncRecoveryEngine.apply(task, mapped, SyncRecoveryAction.RESTORE_STAGE, callbacks)

            val adopted = journals.first { it.id != token && it.stageRelativePath == stageName }
            assertEquals(SyncRecoveryKind.COPY, adopted.kind)
            assertEquals("restored.txt", adopted.relativePath)
            assertEquals(fixture.leftPath.toUri().toString(), adopted.sourceRootUri)
            assertEquals(stageName, adopted.sourceRelativePath)
            assertEquals(backupName, adopted.backupRelativePath)
            assertEquals(unassociated.versions.single { it.role == SyncRecoveryRole.STAGE }.sha256,
                adopted.expectedSourceSha256)
            assertEquals(content, fixture.left.resolve("restored.txt").readText())
            assertFalse(fixture.left.resolve(stageName).exists())
            assertFalse(fixture.left.resolve(backupName).exists())
            assertTrue(finished.contains(adopted.id))
            assertTrue(fixture.requests.any { it.method == "PUT" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun discoveryEmitsPartialRowsBeforeDirectoryFailureAndDoesNotDownloadFileContents() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("staged")
            fixture.left.resolve("large.bin").writeBytes(ByteArray(1024 * 1024))
            fixture.left.resolve("slow").mkdir()
            fixture.forbiddenPaths += "/left/slow"
            val snapshots = mutableListOf<List<SyncRecoveryItem>>()
            val failure = assertThrows(SyncRecoveryReadException::class.java) {
                SyncRecoveryEngine.discover(task(fixture), emptyList(), onItems = { snapshots += it })
            }

            assertEquals(SyncSide.LEFT, failure.side)
            assertEquals("slow", failure.relativePath)
            assertTrue(snapshots.any { items -> items.any { it.stageRelativePath == stageName } })
            assertTrue(fixture.requests.none { it.method == "GET" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun discoveryKeepsLeftRecoveryRowsWhenRightRootCannotBeReached() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("local staged copy")
            fixture.forbiddenPaths += "/right"
            val snapshots = mutableListOf<List<SyncRecoveryItem>>()

            val failure = assertThrows(SyncRecoveryReadException::class.java) {
                SyncRecoveryEngine.discover(task(fixture), emptyList(), onItems = { snapshots += it })
            }

            assertEquals(SyncSide.RIGHT, failure.side)
            assertTrue(snapshots.any { items -> items.any { it.stageRelativePath == stageName } })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun discoveryReadsRightRecoveryRowsBeforeReturningLeftRootFailure() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.right.resolve(stageName).writeText("right staged copy")
            fixture.forbiddenPaths += "/left"
            val snapshots = mutableListOf<List<SyncRecoveryItem>>()

            val failure = assertThrows(SyncRecoveryReadException::class.java) {
                SyncRecoveryEngine.discover(task(fixture), emptyList(), onItems = { snapshots += it })
            }

            assertEquals(SyncSide.LEFT, failure.side)
            assertEquals("", failure.relativePath)
            assertTrue(snapshots.any { items ->
                items.any { it.side == SyncSide.RIGHT && it.stageRelativePath == stageName }
            })
            assertTrue(fixture.requests.none { it.method == "GET" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun refreshItemReadsOnlyTheArtifactParentAndRebuildsCandidateNames() {
        val fixture = SyncDavTestServer()
        try {
            val token = UUID.randomUUID().toString()
            val parent = "parent"
            val stage = "$parent/.materialfiles-sync-$token.stage"
            fixture.left.resolve(parent).mkdir()
            fixture.left.resolve(stage).writeText("staged")
            fixture.left.resolve(parent).resolve("item.txt").writeText("target")
            fixture.forbiddenPaths += "/right"
            val task = task(fixture)
            val item = SyncRecoveryItem("legacy:LEFT:$parent:$token", SyncSide.LEFT, parent, null, stage, null,
                null, listOf("$parent/item.txt"))

            val refreshed = SyncRecoveryEngine.refreshItem(task, item, emptyList(), emptyMap())
            val comparison = SyncRecoveryEngine.compare(task, refreshed, null, callbacks())

            assertEquals(listOf("$parent/item.txt"), refreshed.candidateTargetPaths)
            assertEquals(SyncRecoveryVersionState.PRESENT,
                comparison.versions.single { it.role == SyncRecoveryRole.STAGE }.state)
            assertTrue(comparison.availableActions.isEmpty())
            assertTrue(fixture.requests.none { it.path.startsWith("/right") })
            assertTrue(fixture.requests.any { it.path == "/left/parent" && it.method == "PROPFIND" })

            val beforeMutations = fixture.requests.count {
                it.method == "PUT" || it.method == "MOVE" || it.method == "DELETE"
            }
            assertEquals("staged", fixture.left.resolve(stage).readText())
            assertEquals("target", fixture.left.resolve(parent).resolve("item.txt").readText())
            val refreshFailure = assertThrows(SyncRecoveryReadException::class.java) {
                SyncRecoveryEngine.refreshItem(task, item, emptyList(), emptyMap(),
                    targetRelativePath = "$parent/item.txt")
            }
            val compareFailure = assertThrows(SyncRecoveryReadException::class.java) {
                SyncRecoveryEngine.compare(task, refreshed, "$parent/item.txt", callbacks())
            }

            assertEquals(SyncSide.RIGHT, refreshFailure.side)
            assertEquals(SyncSide.RIGHT, compareFailure.side)
            assertEquals(beforeMutations, fixture.requests.count {
                it.method == "PUT" || it.method == "MOVE" || it.method == "DELETE"
            })
            assertEquals("staged", fixture.left.resolve(stage).readText())
            assertEquals("target", fixture.left.resolve(parent).resolve("item.txt").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun compareReportsCurrentFileAndBytesWhileHashing() {
        val fixture = SyncDavTestServer()
        try {
            val content = ByteArray(1024 * 1024) { (it % 251).toByte() }
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeBytes(content)
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val progress = mutableListOf<SyncRecoveryProgress>()

            SyncRecoveryEngine.compare(task, item, "restored.bin", callbacks(), onProgress = { progress += it })

            val stageChecks = progress.filter {
                it.stage == SyncRecoveryStage.COMPARING && it.side == SyncSide.LEFT &&
                    it.relativePath == stageName
            }
            assertTrue(stageChecks.isNotEmpty())
            assertEquals(content.size.toLong(), stageChecks.maxOf { it.checkedBytes })
            assertEquals(content.size.toLong(), stageChecks.last().totalBytes)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun changedLegacyStageInvalidatesPinnedComparisonBeforeAnyMutation() {
        val fixture = SyncDavTestServer()
        try {
            val token = UUID.randomUUID().toString()
            val stageName = ".materialfiles-sync-$token.stage"
            fixture.left.resolve(stageName).writeText("original")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "restored.txt")

            fixture.left.resolve(stageName).writeText("modified")
            fixture.refresh(fixture.leftPath.resolve(stageName))
            val mutationsBeforeApply = fixture.requests.count {
                it.method == "PUT" || it.method == "MOVE" || it.method == "DELETE"
            }
            val callbackCount = mutableListOf<SyncRecoveryJournal>()

            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.RESTORE_STAGE,
                    callbacks(onJournal = { callbackCount += it }))
            }

            assertTrue(callbackCount.isEmpty())
            assertFalse(fixture.left.resolve("restored.txt").exists())
            assertEquals(mutationsBeforeApply, fixture.requests.count {
                it.method == "PUT" || it.method == "MOVE" || it.method == "DELETE"
            })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun failedRevalidationReportsUnderlyingReadFailureWithoutAnyMutation() {
        val fixture = SyncDavTestServer()
        val clientField = Client::class.java.getDeclaredField("clients").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val clients = clientField.get(Client) as MutableMap<Authority, OkHttpClient>
        var originalClient: OkHttpClient? = null
        val networkReads = AtomicInteger()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("staged copy")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "restored.txt")
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.RESTORE_STAGE))

            originalClient = requireNotNull(clients[fixture.authority])
            clients[fixture.authority] = originalClient!!.newBuilder()
                .addInterceptor { chain ->
                    if (chain.request().method == "GET" &&
                        chain.request().url.encodedPath.endsWith("/$stageName")
                    ) {
                        networkReads.incrementAndGet()
                        throw IOException("WebDAV request failed", UnknownHostException("nextcloud.test"))
                    }
                    chain.proceed(chain.request())
                }
                .build()

            fun mutationCount() = fixture.requests.count {
                it.method == "PUT" || it.method == "MOVE" || it.method == "DELETE"
            }
            val mutationsBefore = mutationCount()
            val journals = mutableListOf<SyncRecoveryJournal>()
            val failure = assertThrows(SyncRecoveryReadException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.RESTORE_STAGE,
                    callbacks(onJournal = { journals += it }))
            }

            assertEquals(SyncSide.LEFT, failure.side)
            assertEquals(stageName, failure.relativePath)
            var cause: Throwable? = failure
            var hasUnknownHostCause = false
            while (cause != null) {
                if (cause is UnknownHostException) hasUnknownHostCause = true
                cause = cause.cause
            }
            assertTrue("the network failure should remain in the cause chain", hasUnknownHostCause)
            assertEquals("the initial read and two retries should be attempted", 3, networkReads.get())
            assertEquals(mutationsBefore, mutationCount())
            assertTrue(journals.isEmpty())
            assertTrue(fixture.left.resolve(stageName).exists())
            assertFalse(fixture.left.resolve("restored.txt").exists())
        } finally {
            originalClient?.let { clients[fixture.authority] = it }
            fixture.close()
        }
    }

    @Test
    fun transientReadFailureRetriesFreshComparisonBeforeApplyingOnce() {
        val fixture = SyncDavTestServer()
        val clientField = Client::class.java.getDeclaredField("clients").apply {
            isAccessible = true
        }
        @Suppress("UNCHECKED_CAST")
        val clients = clientField.get(Client) as MutableMap<Authority, OkHttpClient>
        var originalClient: OkHttpClient? = null
        val networkReads = AtomicInteger()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("staged copy")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "restored.txt")

            originalClient = requireNotNull(clients[fixture.authority])
            clients[fixture.authority] = originalClient!!.newBuilder()
                .addInterceptor { chain ->
                    if (chain.request().method == "GET" &&
                        chain.request().url.encodedPath.endsWith("/$stageName") &&
                        networkReads.getAndIncrement() == 0
                    ) {
                        throw IOException("WebDAV request failed", UnknownHostException("nextcloud.test"))
                    }
                    chain.proceed(chain.request())
                }
                .build()

            val journals = mutableListOf<SyncRecoveryJournal>()
            var stageReadsBeforeMutation: Int? = null
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.RESTORE_STAGE,
                callbacks(onJournal = {
                    if (stageReadsBeforeMutation == null) stageReadsBeforeMutation = networkReads.get()
                    journals += it
                }))

            assertEquals("the failed read should be followed by a fresh successful read before mutation", 2,
                stageReadsBeforeMutation)
            assertEquals("staged copy", fixture.left.resolve("restored.txt").readText())
            assertFalse(fixture.left.resolve(stageName).exists())
            assertEquals(2, fixture.requests.count { it.method == "MOVE" })
            assertEquals(1, fixture.requests.count { it.method == "PUT" })
            assertTrue(journals.isNotEmpty())
        } finally {
            originalClient?.let { clients[fixture.authority] = it }
            fixture.close()
        }
    }

    @Test
    fun cleanupCannotDeleteTheOnlyRemainingCopy() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("only remaining copy")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "restored.txt")

            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP, callbacks())
            }
            assertTrue(fixture.left.resolve(stageName).exists())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cleanupRejectsAnOriginalThatChangedAfterComparison() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("staged version")
            fixture.left.resolve("item.txt").writeText("target v1")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))

            fixture.left.resolve("item.txt").writeText("target v2")
            fixture.refresh(fixture.leftPath.resolve("item.txt"))
            val deletesBeforeApply = fixture.requests.count { it.method == "DELETE" }
            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP, callbacks())
            }

            assertEquals("target v2", fixture.left.resolve("item.txt").readText())
            assertTrue(fixture.left.resolve(stageName).exists())
            assertEquals(deletesBeforeApply, fixture.requests.count { it.method == "DELETE" })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cleanupDoesNotDeleteAnArtifactChangedAfterTheFirstCapture() {
        val fixture = SyncDavTestServer(emitEntityTags = true)
        try {
            fixture.entityTagOverride = { _, file -> "\"${file.length()}-${file.lastModified()}\"" }
            val token = UUID.randomUUID().toString()
            val stageName = ".materialfiles-sync-$token.stage"
            val backupName = ".materialfiles-sync-$token.backup"
            val targetContent = "keeper target"
            val stageContent = "reviewed stage A"
            val backupContent = "reviewed backup B"
            val changedBackup = "modified backup B"
            assertEquals(backupContent.length, changedBackup.length)
            val timestamp = 1_700_000_000_000L
            fixture.left.resolve("item.txt").writeText(targetContent)
            fixture.left.resolve(stageName).apply {
                writeText(stageContent)
                assertTrue(setLastModified(timestamp))
            }
            fixture.left.resolve(backupName).apply {
                writeText(backupContent)
                assertTrue(setLastModified(timestamp))
            }
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))

            var replaced = false
            val finished = mutableListOf<String>()
            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                    callbacks(onJournal = { journal ->
                        if (!replaced && journal.cleanupRelativePath == stageName &&
                            journal.phase == SyncRecoveryPhase.BACKUP_CAPTURED
                        ) {
                            val changed = fixture.left.resolve(backupName)
                            changed.writeText(changedBackup)
                            assertTrue(changed.setLastModified(timestamp))
                            replaced = true
                        }
                    }, onFinished = { finished += it }))
            }

            assertTrue(replaced)
            assertFalse(fixture.left.resolve(stageName).exists())
            assertEquals(changedBackup, fixture.left.resolve(backupName).readText())
            assertEquals(targetContent, fixture.left.resolve("item.txt").readText())
            assertTrue(finished.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cleanupRejectsSameSizeSameTimestampReplacementBeforeCapture() {
        val fixture = SyncDavTestServer(emitEntityTags = true)
        try {
            fixture.entityTagOverride = { _, file -> "\"${file.length()}-${file.lastModified()}\"" }
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            val original = "reviewed-stage-bytes"
            val replacement = "replaced-stage-bytes"
            assertEquals(original.length, replacement.length)
            val timestamp = 1_700_000_000_000L
            fixture.left.resolve("item.txt").writeText("keeper target")
            fixture.left.resolve(stageName).apply {
                writeText(original)
                assertTrue(setLastModified(timestamp))
            }
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
            val mutationsBefore = fixture.requests.count {
                it.method == "MOVE" || it.method == "DELETE"
            }
            var replaced = false
            var capturePath: String? = null

            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                    callbacks(onJournal = { journal ->
                        if (journal.cleanupRelativePath == stageName &&
                            journal.phase == SyncRecoveryPhase.CLEANING_BACKUP
                        ) {
                            capturePath = journal.cleanupCaptureRelativePath
                            val file = fixture.left.resolve(stageName)
                            file.writeText(replacement)
                            assertTrue(file.setLastModified(timestamp))
                            replaced = true
                        }
                    }))
            }

            assertTrue(replaced)
            assertEquals(replacement, fixture.left.resolve(stageName).readText())
            assertEquals("keeper target", fixture.left.resolve("item.txt").readText())
            assertFalse(capturePath?.let { fixture.left.resolve(it).exists() } ?: false)
            assertEquals(mutationsBefore, fixture.requests.count {
                it.method == "MOVE" || it.method == "DELETE"
            })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cleanupJournalPersistenceFailureDoesNotMoveOrDeleteArtifact() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve("item.txt").writeText("keeper target")
            fixture.left.resolve(stageName).writeText("reviewed stage")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
            val mutationsBefore = fixture.requests.count {
                it.method == "MOVE" || it.method == "DELETE"
            }

            assertThrows(java.io.IOException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                    callbacks(onJournal = { journal ->
                        if (journal.cleanupRelativePath != null) throw java.io.IOException("journal write failed")
                    }))
            }

            assertTrue(fixture.left.resolve(stageName).exists())
            assertEquals("keeper target", fixture.left.resolve("item.txt").readText())
            assertEquals(mutationsBefore, fixture.requests.count {
                it.method == "MOVE" || it.method == "DELETE"
            })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun restoredStageCleanupContinuesWithJapaneseAndBangNamesAfterRestart() {
        SyncDavTestServer(nextcloudLayout = true).use { fixture ->
            val task = task(fixture)
            val filename = "04_でっかい剣にドーナツをのせないで(Instrumental).flac"
            val content = "opaque file content preserved by sync"
            for (folder in listOf("大発見だな～！！！", "Album!")) {
                fixture.left.resolve(folder).mkdir()
                val directory = fixture.right.resolve(folder).apply { mkdir() }
                val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
                val stageRelative = "$folder/$stageName"
                directory.resolve(stageName).writeText(content)
                directory.resolve(filename).writeText(content)
                val item = SyncRecoveryEngine.discover(task, emptyList()).single()
                val comparison = SyncRecoveryEngine.compare(task, item, filename)
                assertTrue(comparison.versions.toString(),
                    SyncRecoveryAction.RESTORE_STAGE in comparison.availableActions)
                val journals = linkedMapOf<String, SyncRecoveryJournal>()
                val record = callbacks(
                    onJournal = { journals[it.id] = it },
                    onFinished = { journals.remove(it) }
                )

                val interruption = assertThrows(java.io.IOException::class.java) {
                    SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.RESTORE_STAGE,
                        callbacks(
                            onJournal = { journal ->
                                record.onRecoveryJournal(journal)
                                if (journal.cleanupRelativePath == stageRelative) {
                                    throw java.io.IOException("interrupted before capturing cleanup file")
                                }
                            },
                            onFinished = record::onRecoveryFinished
                        ))
                }
                if (generateSequence<Throwable>(interruption) { it.cause }.none {
                        it.message == "interrupted before capturing cleanup file"
                    }
                ) throw AssertionError("Restore failed before the intended cleanup interruption", interruption)

                val interrupted = journals.values.single()
                assertEquals(SyncRecoveryPhase.CLEANING_BACKUP, interrupted.phase)
                assertEquals(SyncSide.RIGHT, interrupted.sourceSide)
                assertEquals(stageRelative, interrupted.sourceRelativePath)
                assertTrue(directory.resolve(stageName).exists())
                val captureRelative = interrupted.cleanupCaptureRelativePath!!
                assertFalse(fixture.right.resolve(captureRelative).exists())
                assertEquals(content, directory.resolve(filename).readText())

                val restartedItem = SyncRecoveryEngine.discover(task, journals.values.toList()).single()
                val restarted = SyncRecoveryEngine.compare(task, restartedItem)
                assertTrue(SyncRecoveryAction.CONTINUE in restarted.availableActions)
                SyncRecoveryEngine.apply(task, restarted, SyncRecoveryAction.CONTINUE, record)

                assertEquals(content, directory.resolve(filename).readText())
                assertFalse(directory.resolve(stageName).exists())
                assertFalse(fixture.right.resolve(captureRelative).exists())
                assertTrue(journals.isEmpty())
                assertTrue(SyncRecoveryEngine.discover(task, journals.values.toList()).isEmpty())
            }
        }
    }

    @Test
    fun cleanupContinuesAfterRestartWhenCaptureWasMovedButNotDeleted() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve("item.txt").writeText("keeper target")
            fixture.left.resolve(stageName).writeText("reviewed stage")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
            var persisted: SyncRecoveryJournal? = null

            assertThrows(java.io.IOException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                    callbacks(onJournal = { journal ->
                        if (journal.cleanupRelativePath != null) persisted = journal
                        if (journal.cleanupRelativePath == stageName &&
                            journal.phase == SyncRecoveryPhase.BACKUP_CAPTURED
                        ) throw java.io.IOException("simulated process interruption")
                    }))
            }

            val interrupted = persisted ?: throw AssertionError("cleanup journal was not saved")
            val capturePath = interrupted.cleanupCaptureRelativePath
                ?: throw AssertionError("private cleanup capture path was not saved")
            assertFalse(fixture.left.resolve(stageName).exists())
            assertEquals("reviewed stage", fixture.left.resolve(capturePath).readText())

            val restartedItem = SyncRecoveryEngine.discover(task, listOf(interrupted)).single()
            val restarted = SyncRecoveryEngine.compare(task, restartedItem)
            assertEquals(fileEntry("reviewed stage").digest, restarted.versions.single {
                it.role == SyncRecoveryRole.CLEANUP_CAPTURE
            }.sha256)
            assertTrue(restarted.availableActions.contains(SyncRecoveryAction.CONTINUE))
            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(task, restarted, SyncRecoveryAction.CONTINUE,
                callbacks(onFinished = { finished += it }))

            assertFalse(fixture.left.resolve(stageName).exists())
            assertFalse(fixture.left.resolve(capturePath).exists())
            assertEquals("keeper target", fixture.left.resolve("item.txt").readText())
            assertTrue(finished.contains(interrupted.id))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun replacedCleanupCaptureCanBeRestoredAfterOriginalNameIsOccupied() {
        val state = createStuckCleanup()
        try {
            val item = SyncRecoveryEngine.discover(state.task, listOf(state.journal)).single()
            val comparison = SyncRecoveryEngine.compare(state.task, item)
            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CONTINUE))
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE))
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))

            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(state.task, comparison, SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE,
                callbacks(onFinished = { finished += it }))

            assertEquals(state.changedCapture, state.fixture.left.resolve("item.txt").readText())
            assertFalse(state.fixture.left.resolve(state.stageName).exists())
            assertFalse(state.fixture.left.resolve(state.backupName).exists())
            assertFalse(state.fixture.left.resolve(state.capturePath).exists())
            assertTrue(finished.contains(state.journal.id))
        } finally {
            state.fixture.close()
        }
    }

    @Test
    fun cleanupChoiceCanResolveBothOccupiedOriginalAndChangedCapture() {
        val state = createStuckCleanup()
        try {
            val item = SyncRecoveryEngine.discover(state.task, listOf(state.journal)).single()
            val comparison = SyncRecoveryEngine.compare(state.task, item)
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))

            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(state.task, comparison, SyncRecoveryAction.CLEANUP,
                callbacks(onFinished = { finished += it }))

            assertEquals(state.targetContent, state.fixture.left.resolve("item.txt").readText())
            assertFalse(state.fixture.left.resolve(state.stageName).exists())
            assertFalse(state.fixture.left.resolve(state.backupName).exists())
            assertFalse(state.fixture.left.resolve(state.capturePath).exists())
            assertTrue(finished.contains(state.journal.id))
        } finally {
            state.fixture.close()
        }
    }

    @Test
    fun restoringCleanupCaptureDoesNotReapproveChangedOrdinaryBackup() {
        val state = createStuckCleanup()
        try {
            val item = SyncRecoveryEngine.discover(state.task, listOf(state.journal)).single()
            val comparison = SyncRecoveryEngine.compare(state.task, item)
            var backupChanged = false
            val finished = mutableListOf<String>()

            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(state.task, comparison,
                    SyncRecoveryAction.RESTORE_CLEANUP_CAPTURE,
                    callbacks(onJournal = { journal ->
                        if (!backupChanged && journal.id != state.journal.id &&
                            journal.phase == SyncRecoveryPhase.STAGING
                        ) {
                            val backup = state.fixture.left.resolve(state.backupName)
                            backup.writeText("modified backup B")
                            assertTrue(backup.setLastModified(1_700_000_000_000L))
                            backupChanged = true
                        }
                    }, onFinished = { finished += it }))
            }

            assertTrue(backupChanged)
            assertEquals(state.changedCapture, state.fixture.left.resolve("item.txt").readText())
            assertEquals("modified backup B", state.fixture.left.resolve(state.backupName).readText())
            assertFalse(state.fixture.left.resolve(state.capturePath).exists())
            assertFalse(finished.contains(state.journal.id))
        } finally {
            state.fixture.close()
        }
    }

    @Test
    fun artifactFreePreparedCopyCanBeRetiredOnlyWhileItsFullSourceIsPresent() {
        data class PreparedCopy(
            val fixture: SyncDavTestServer,
            val task: SyncTask,
            val journal: SyncRecoveryJournal,
            val item: SyncRecoveryItem
        )
        fun createPreparedCopy(content: String): PreparedCopy {
            val fixture = SyncDavTestServer()
            fixture.right.resolve("item.txt").writeText(content)
            val task = task(fixture)
            val entry = fileEntry(content)
            val journal = SyncRecoveryJournal(
                id = UUID.randomUUID().toString(),
                kind = SyncRecoveryKind.COPY,
                side = SyncSide.LEFT,
                relativePath = "item.txt",
                sourceSide = SyncSide.RIGHT,
                sourceRelativePath = "item.txt",
                sourceRootUri = fixture.rightPath.toUri().toString(),
                targetRootUri = fixture.leftPath.toUri().toString(),
                expectedSource = entry,
                expectedSourceSha256 = entry.digest
            )
            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()
            return PreparedCopy(fixture, task, journal, item)
        }

        val valid = createPreparedCopy("source content")
        try {
            val comparison = SyncRecoveryEngine.compare(valid.task, valid.item)
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(valid.task, comparison, SyncRecoveryAction.CLEANUP,
                callbacks(onFinished = { finished += it }))
            assertTrue(finished.contains(valid.journal.id))
            assertEquals("source content", valid.fixture.right.resolve("item.txt").readText())
            assertFalse(valid.fixture.left.resolve("item.txt").exists())
        } finally {
            valid.fixture.close()
        }

        val changed = createPreparedCopy("source content")
        try {
            changed.fixture.right.resolve("item.txt").writeText("source changed")
            val comparison = SyncRecoveryEngine.compare(changed.task, changed.item)
            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
        } finally {
            changed.fixture.close()
        }

        val missing = createPreparedCopy("source content")
        try {
            assertTrue(missing.fixture.right.resolve("item.txt").delete())
            val comparison = SyncRecoveryEngine.compare(missing.task, missing.item)
            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
        } finally {
            missing.fixture.close()
        }
    }

    @Test
    fun preparedCopyWithEditedExistingTargetCanBeRetiredWithoutPublishingSource() {
        val fixture = SyncDavTestServer()
        try {
            val targetContent = "original target A"
            val currentTargetContent = "externally edited target C"
            val sourceContent = "new source B"
            fixture.left.resolve("item.txt").writeText(targetContent)
            fixture.right.resolve("item.txt").writeText(sourceContent)
            val task = task(fixture)
            val id = UUID.randomUUID().toString()
            val target = fileEntry(targetContent)
            val source = fileEntry(sourceContent)
            val journal = SyncRecoveryJournal(
                id = id,
                kind = SyncRecoveryKind.COPY,
                side = SyncSide.LEFT,
                relativePath = "item.txt",
                sourceSide = SyncSide.RIGHT,
                sourceRelativePath = "item.txt",
                sourceRootUri = fixture.rightPath.toUri().toString(),
                targetRootUri = fixture.leftPath.toUri().toString(),
                stageRelativePath = ".materialfiles-sync-$id.stage",
                backupRelativePath = ".materialfiles-sync-$id.backup",
                expectedSource = source,
                expectedTarget = target,
                expectedSourceSha256 = source.digest,
                expectedTargetSha256 = target.digest
            )
            fixture.left.resolve("item.txt").writeText(currentTargetContent)
            fixture.refresh(fixture.leftPath.resolve("item.txt"))
            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()
            val comparison = SyncRecoveryEngine.compare(task, item)
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CONTINUE))

            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                callbacks(onFinished = { finished += it }))

            assertEquals(listOf(id), finished)
            assertEquals(currentTargetContent, fixture.left.resolve("item.txt").readText())
            assertEquals(sourceContent, fixture.right.resolve("item.txt").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun preparedDeleteWithReappearedTargetCanBeRetiredWithoutDeletingCurrentFiles() {
        val fixture = SyncDavTestServer()
        try {
            val expectedTargetContent = "original target A"
            val currentTargetContent = "externally edited target C"
            val sourceContent = "reappeared source B"
            fixture.left.resolve("item.txt").writeText(expectedTargetContent)
            val task = task(fixture)
            val id = UUID.randomUUID().toString()
            val expectedTarget = fileEntry(expectedTargetContent)
            val journal = SyncRecoveryJournal(
                id = id,
                kind = SyncRecoveryKind.DELETE,
                side = SyncSide.LEFT,
                relativePath = "item.txt",
                sourceSide = SyncSide.RIGHT,
                sourceRelativePath = "item.txt",
                sourceRootUri = fixture.rightPath.toUri().toString(),
                targetRootUri = fixture.leftPath.toUri().toString(),
                backupRelativePath = ".materialfiles-sync-$id.backup",
                expectedTarget = expectedTarget,
                expectedTargetSha256 = expectedTarget.digest
            )
            fixture.left.resolve("item.txt").writeText(currentTargetContent)
            fixture.refresh(fixture.leftPath.resolve("item.txt"))
            fixture.right.resolve("item.txt").writeText(sourceContent)
            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()
            val comparison = SyncRecoveryEngine.compare(task, item)
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CONTINUE))
            val deletesBefore = fixture.requests.count { it.method == "DELETE" }

            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                callbacks(onFinished = { finished += it }))

            assertEquals(listOf(id), finished)
            assertEquals(currentTargetContent, fixture.left.resolve("item.txt").readText())
            assertEquals(sourceContent, fixture.right.resolve("item.txt").readText())
            assertEquals(deletesBefore, fixture.requests.count { it.method == "DELETE" })
        } finally {
            fixture.close()
        }
    }

    private data class StuckCleanup(
        val fixture: SyncDavTestServer,
        val task: SyncTask,
        val journal: SyncRecoveryJournal,
        val stageName: String,
        val backupName: String,
        val capturePath: String,
        val targetContent: String,
        val changedCapture: String
    )

    private fun createStuckCleanup(): StuckCleanup {
        val fixture = SyncDavTestServer(emitEntityTags = true)
        fixture.entityTagOverride = { _, file -> "\"${file.length()}-${file.lastModified()}\"" }
        val token = UUID.randomUUID().toString()
        val stageName = ".materialfiles-sync-$token.stage"
        val backupName = ".materialfiles-sync-$token.backup"
        val originalStage = "reviewed-stage-bytes"
        val changedCapture = "changed-stage--bytes"
        val changedStage = "altered-stage--bytes"
        val targetContent = "keeper target"
        val timestamp = 1_700_000_000_000L
        assertEquals(originalStage.length, changedCapture.length)
        assertEquals(originalStage.length, changedStage.length)
        fixture.left.resolve("item.txt").writeText(targetContent)
        fixture.left.resolve(stageName).apply {
            writeText(originalStage)
            assertTrue(setLastModified(timestamp))
        }
        fixture.left.resolve(backupName).apply {
            writeText("reviewed backup B")
            assertTrue(setLastModified(timestamp))
        }
        val task = task(fixture)
        val item = SyncRecoveryEngine.discover(task, emptyList()).single()
        val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
        var interrupted: SyncRecoveryJournal? = null

        assertThrows(SyncRecoveryException::class.java) {
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP,
                callbacks(onJournal = { journal ->
                    if (journal.cleanupRelativePath != null) interrupted = journal
                    if (journal.cleanupRelativePath == stageName &&
                        journal.phase == SyncRecoveryPhase.BACKUP_CAPTURED
                    ) {
                        val capturePath = journal.cleanupCaptureRelativePath
                            ?: throw AssertionError("cleanup capture path was not persisted")
                        fixture.left.resolve(capturePath).apply {
                            writeText(changedCapture)
                            assertTrue(setLastModified(timestamp))
                        }
                        fixture.left.resolve(stageName).apply {
                            writeText(changedStage)
                            assertTrue(setLastModified(timestamp))
                        }
                    }
                }))
        }

        val journal = interrupted ?: throw AssertionError("cleanup journal was not persisted")
        val capturePath = journal.cleanupCaptureRelativePath
            ?: throw AssertionError("cleanup capture path was not persisted")
        assertEquals(changedCapture, fixture.left.resolve(capturePath).readText())
        assertEquals(changedStage, fixture.left.resolve(stageName).readText())
        assertEquals("reviewed backup B", fixture.left.resolve(backupName).readText())
        return StuckCleanup(fixture, task, journal, stageName, backupName, capturePath,
            targetContent, changedCapture)
    }

    @Test
    fun copyContinueRequiresCompleteStageAndUnchangedLiveSourceHash() {
        val fixture = SyncDavTestServer()
        try {
            val sourceName = "item.txt"
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            val original = "source-v1"
            val changed = "source-v2"
            val expected = fileEntry(original)
            val sameTimestamp = 1_700_000_000_000L
            fixture.right.resolve(sourceName).apply {
                writeText(original)
                setLastModified(sameTimestamp)
            }
            fixture.left.resolve(stageName).writeText(original.take(4))
            val task = task(fixture)
            val journal = copyJournal(fixture, sourceName, stageName, expected)
            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()

            val partial = SyncRecoveryEngine.compare(task, item)
            assertFalse(partial.availableActions.contains(SyncRecoveryAction.CONTINUE))

            fixture.left.resolve(stageName).writeText(original)
            fixture.refresh(fixture.leftPath.resolve(stageName))
            val complete = SyncRecoveryEngine.compare(task, item)
            assertTrue(complete.availableActions.contains(SyncRecoveryAction.CONTINUE))

            fixture.right.resolve(sourceName).apply {
                writeText(changed)
                setLastModified(sameTimestamp)
            }
            fixture.refresh(fixture.rightPath.resolve(sourceName))
            val mutatedSource = SyncRecoveryEngine.compare(task, item)
            assertFalse(mutatedSource.availableActions.contains(SyncRecoveryAction.CONTINUE))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun interruptedCopyContinueJournalUsesTheActualStageRoot() {
        val fixture = SyncDavTestServer()
        try {
            val sourceName = "item.txt"
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            val content = "staged source"
            val expected = fileEntry(content)
            fixture.right.resolve(sourceName).writeText(content)
            fixture.left.resolve(stageName).writeText(content)
            val task = task(fixture)
            val journal = copyJournal(fixture, sourceName, stageName, expected)
            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()
            val comparison = SyncRecoveryEngine.compare(task, item)
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CONTINUE))

            val persisted = linkedMapOf(journal.id to journal)
            assertThrows(java.io.IOException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CONTINUE,
                    callbacks(onJournal = { updated ->
                        persisted[updated.id] = updated
                        if (updated.id != journal.id && updated.phase == SyncRecoveryPhase.STAGING) {
                            throw java.io.IOException("interrupt before opening the new stage")
                        }
                    }))
            }

            val interruptedCopy = persisted.values.single { it.id != journal.id }
            assertEquals(SyncSide.LEFT, interruptedCopy.sourceSide)
            assertEquals(fixture.leftPath.toUri().toString(), interruptedCopy.sourceRootUri)
            val afterRestart = SyncRecoveryEngine.discover(task, persisted.values.toList())
            assertTrue(afterRestart.any { it.journal?.id == interruptedCopy.id })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun legacyBackupOnlyPublishedCopyCanContinueAndCleanVerifiedBackup() {
        val fixture = SyncDavTestServer()
        try {
            val targetName = "item.txt"
            val backupName = ".materialfiles-sync-${UUID.randomUUID()}.backup"
            val publishedContent = "published source"
            val priorContent = "prior target"
            fixture.left.resolve(targetName).writeText(publishedContent)
            fixture.right.resolve(targetName).writeText(publishedContent)
            fixture.left.resolve(backupName).writeText(priorContent)
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, targetName)

            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.CONTINUE))
            val saved = mutableListOf<SyncRecoveryJournal>()
            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CONTINUE,
                callbacks(onJournal = { saved += it }, onFinished = { finished += it }))

            val adopted = saved.first()
            assertEquals(fileEntry(publishedContent), adopted.expectedSource)
            assertEquals(fileEntry(priorContent), adopted.expectedTarget)
            assertEquals(SyncSide.RIGHT, adopted.sourceSide)
            assertEquals(fixture.rightPath.toUri().toString(), adopted.sourceRootUri)
            assertEquals(publishedContent, fixture.left.resolve(targetName).readText())
            assertFalse(fixture.left.resolve(backupName).exists())
            assertTrue(finished.contains(adopted.id))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun deleteContinueRequiresAbsentSourceAndMatchingBackupHash() {
        val fixture = SyncDavTestServer()
        try {
            val targetName = "item.txt"
            val backupName = ".materialfiles-sync-${UUID.randomUUID()}.backup"
            val priorContent = "old target"
            val expectedTarget = fileEntry(priorContent)
            fixture.left.resolve(backupName).writeText(priorContent)
            val task = task(fixture)
            val journal = SyncRecoveryJournal(
                id = UUID.randomUUID().toString(),
                kind = SyncRecoveryKind.DELETE,
                side = SyncSide.LEFT,
                relativePath = targetName,
                sourceSide = SyncSide.RIGHT,
                sourceRelativePath = targetName,
                sourceRootUri = fixture.rightPath.toUri().toString(),
                targetRootUri = fixture.leftPath.toUri().toString(),
                backupRelativePath = backupName,
                expectedTarget = expectedTarget,
                expectedTargetSha256 = expectedTarget.digest
            )
            val item = SyncRecoveryEngine.discover(task, listOf(journal)).single()

            val valid = SyncRecoveryEngine.compare(task, item)
            assertTrue(valid.availableActions.contains(SyncRecoveryAction.CONTINUE))

            fixture.left.resolve(backupName).writeText("bad target")
            fixture.refresh(fixture.leftPath.resolve(backupName))
            assertFalse(SyncRecoveryEngine.compare(task, item).availableActions
                .contains(SyncRecoveryAction.CONTINUE))

            fixture.left.resolve(backupName).writeText(priorContent)
            fixture.refresh(fixture.leftPath.resolve(backupName))
            fixture.right.resolve(targetName).writeText("replacement")
            fixture.refresh(fixture.rightPath.resolve(targetName))
            assertFalse(SyncRecoveryEngine.compare(task, item).availableActions
                .contains(SyncRecoveryAction.CONTINUE))

            fixture.delete(fixture.rightPath.resolve(targetName))
            val recovered = SyncRecoveryEngine.compare(task, item)
            assertTrue(recovered.availableActions.contains(SyncRecoveryAction.CONTINUE))
            val finished = mutableListOf<String>()
            SyncRecoveryEngine.apply(task, recovered, SyncRecoveryAction.CONTINUE,
                callbacks(onFinished = { finished += it }))
            assertFalse(fixture.left.resolve(backupName).exists())
            assertTrue(finished.contains(journal.id))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun nonEmptyDirectoryArtifactCannotBeCleanedButCanBeMovedToMissingTarget() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).apply {
                mkdir()
                resolve("nested.txt").writeText("nested data")
            }
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "restored-dir")

            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.RESTORE_STAGE))
            SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.RESTORE_STAGE, callbacks())

            assertEquals("nested data", fixture.left.resolve("restored-dir/nested.txt").readText())
            assertFalse(fixture.left.resolve(stageName).exists())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun cleanupDoesNotRecursivelyDeleteNonEmptyDirectoryArtifact() {
        val fixture = SyncDavTestServer()
        try {
            val backupName = ".materialfiles-sync-${UUID.randomUUID()}.backup"
            fixture.left.resolve("kept.txt").writeText("verified target")
            fixture.left.resolve(backupName).apply {
                mkdir()
                resolve("unknown-child.txt").writeText("must remain")
            }
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "kept.txt")

            assertFalse(comparison.availableActions.contains(SyncRecoveryAction.CLEANUP))
            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.CLEANUP, callbacks())
            }
            assertEquals("must remain", fixture.left.resolve("$backupName/unknown-child.txt").readText())
            assertEquals("verified target", fixture.left.resolve("kept.txt").readText())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun journalRootAndArtifactPathTamperingAreRejected() {
        val fixture = SyncDavTestServer()
        try {
            val stageName = ".materialfiles-sync-${UUID.randomUUID()}.stage"
            fixture.left.resolve(stageName).writeText("staged")
            val task = task(fixture)
            val journal = copyJournal(fixture, "item.txt", stageName, fileEntry("staged"))

            assertThrows(java.io.IOException::class.java) {
                SyncRecoveryEngine.discover(task, listOf(journal.copy(targetRootUri = fixture.rightPath.toUri().toString())))
            }
            assertThrows(IllegalArgumentException::class.java) {
                SyncRecoveryEngine.discover(task, listOf(journal.copy(stageRelativePath = "../outside.stage")))
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun restoringBackupKeepsCurrentTargetUntilSelectedCopyIsVerified() {
        val fixture = SyncDavTestServer()
        try {
            val backupName = ".materialfiles-sync-${UUID.randomUUID()}.backup"
            fixture.left.resolve("item.txt").writeText("current target")
            fixture.left.resolve(backupName).writeText("selected backup")
            val task = task(fixture)
            val item = SyncRecoveryEngine.discover(task, emptyList()).single()
            val comparison = SyncRecoveryEngine.compare(task, item, "item.txt")
            assertTrue(comparison.availableActions.contains(SyncRecoveryAction.RESTORE_BACKUP))
            val requestsBefore = fixture.requests.count { it.method == "MOVE" }

            assertThrows(SyncRecoveryException::class.java) {
                SyncRecoveryEngine.apply(task, comparison, SyncRecoveryAction.RESTORE_BACKUP,
                    callbacks(onJournal = { journal ->
                        if (journal.phase == SyncRecoveryPhase.CAPTURING_TARGET &&
                            journal.stageRelativePath != backupName
                        ) throw java.io.IOException("stop before capturing the existing target")
                    }))
            }

            assertEquals("current target", fixture.left.resolve("item.txt").readText())
            assertEquals("selected backup", fixture.left.resolve(backupName).readText())
            assertEquals(requestsBefore, fixture.requests.count { it.method == "MOVE" })
        } finally {
            fixture.close()
        }
    }

    private fun task(fixture: SyncDavTestServer) = SyncTask(
        id = "recovery-test",
        name = "Recovery",
        leftUri = fixture.leftPath.toUri().toString(),
        rightUri = fixture.rightPath.toUri().toString(),
        mode = SyncMode.TWO_WAY
    )

    private fun copyJournal(
        fixture: SyncDavTestServer,
        sourceRelativePath: String,
        stageRelativePath: String,
        expectedSource: SyncEntry
    ) = SyncRecoveryJournal(
        id = UUID.randomUUID().toString(),
        kind = SyncRecoveryKind.COPY,
        side = SyncSide.LEFT,
        relativePath = sourceRelativePath,
        sourceSide = SyncSide.RIGHT,
        sourceRelativePath = sourceRelativePath,
        sourceRootUri = fixture.rightPath.toUri().toString(),
        targetRootUri = fixture.leftPath.toUri().toString(),
        stageRelativePath = stageRelativePath,
        expectedSource = expectedSource,
        expectedSourceSha256 = expectedSource.digest
    )

    private fun fileEntry(content: String): SyncEntry {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return SyncEntry(directory = false, size = bytes.size.toLong(), digest = digest)
    }

    private fun callbacks(
        onJournal: (SyncRecoveryJournal) -> Unit = {},
        onFinished: (String) -> Unit = {},
        onProgress: (SyncStatus, Int, Int, Long, Long) -> Unit = { _, _, _, _, _ -> }
    ) = object : SyncCallbacks {
        override val loggingEnabled: Boolean get() = false
        override fun checkCancelled() = Unit
        override fun onProgress(status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long) =
            onProgress(status, completed, total, bytes, totalBytes)
        override fun onOperation(operation: SyncOperation) = Unit
        override fun onRecoveryJournal(journal: SyncRecoveryJournal) = onJournal(journal)
        override fun onRecoveryFinished(id: String) = onFinished(id)
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) = Unit
    }
}
