/* Copyright (c) 2026 Material Files contributors. */

package me.zhanghai.android.files.sync

import android.app.job.JobScheduler
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.system.OsConstants
import android.test.InstrumentationTestCase
import android.test.InstrumentationTestRunner
import java.io.File
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java8.nio.file.FileSystem
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.Files
import java8.nio.file.LinkOption
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.Paths
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.provider.linux.LinuxPath
import me.zhanghai.android.files.provider.linux.syscall.Syscall
import me.zhanghai.android.files.provider.linux.syscall.SyscallException
import me.zhanghai.android.files.provider.root.RootStrategy
import me.zhanghai.android.files.provider.sftp.SftpFileSystemProvider
import me.zhanghai.android.files.provider.sftp.client.Authority as SftpAuthority
import me.zhanghai.android.files.provider.sftp.client.PasswordAuthentication as SftpPasswordAuthentication
import me.zhanghai.android.files.provider.webdav.WebDavFileSystemProvider
import me.zhanghai.android.files.provider.webdav.client.Authority as WebDavAuthority
import me.zhanghai.android.files.provider.webdav.client.PasswordAuthentication as WebDavPasswordAuthentication
import me.zhanghai.android.files.provider.webdav.client.Protocol
import me.zhanghai.android.files.settings.Settings
import me.zhanghai.android.files.storage.SftpServer
import me.zhanghai.android.files.storage.Storage
import me.zhanghai.android.files.storage.WebDavServer
import me.zhanghai.android.files.util.valueCompat
import me.zhanghai.android.files.provider.common.NetworkTransferContext
import org.json.JSONArray
import org.json.JSONObject

/** Device-side sync coverage against the real Linux, SFTP, and WebDAV providers. */
class SyncDeviceIntegrationTest : InstrumentationTestCase() {
    fun testDavBandwidthCap() = exerciseBandwidth(Provider.DAV)
    fun testSftpBandwidthCap() = exerciseBandwidth(Provider.SFTP)
    fun testDavBandwidthCancellationPreservesDestination() = exerciseCancellation(Provider.DAV, quotaCancellation = true)
    fun testSftpBandwidthCancellationPreservesDestination() = exerciseCancellation(Provider.SFTP, quotaCancellation = true)

    private fun exerciseBandwidth(provider: Provider) {
        val fixture = createFixture(provider, "${javaClass.simpleName}-${getName()}")
        val previousLimit = SyncManager.bandwidthLimitMbps
        val content = ByteArray(256 * 1024) { (it % 251).toByte() }
        var passed = false
        try {
            SyncManager.setBandwidthLimitMbps(8)
            val limiter = SyncBandwidthLimiter({ SyncManager.bandwidthLimitMbps }, {})
            NetworkTransferContext.withControl(limiter) {
                val remoteFile = fixture.right.resolve("paced.bin")
                var started = SystemClock.elapsedRealtime()
                writeBytes(remoteFile, content)
                val uploadMillis = SystemClock.elapsedRealtime() - started
                assertTrue("$provider upload exceeded 8 Mbps: ${uploadMillis}ms", uploadMillis >= 250)
                started = SystemClock.elapsedRealtime()
                assertTrue("$provider download changed the file", content.contentEquals(Files.newInputStream(remoteFile).use { it.readBytes() }))
                val downloadMillis = SystemClock.elapsedRealtime() - started
                assertTrue("$provider download exceeded 8 Mbps: ${downloadMillis}ms", downloadMillis >= 250)
                writeBytes(fixture.left.resolve("left.bin"), content)
                val result = run(fixture, SyncMode.TWO_WAY, emptyMap(), null, RecordingCallbacks())
                assertEquals("Limited two-way synchronization must complete", SyncStatus.COMPLETE, result.status)
                assertEquals(manifest(fixture.left), manifest(fixture.right))
            }
            assertNull("The provider control must not leak outside synchronization", NetworkTransferContext.current)
            passed = true
        } finally {
            SyncManager.setBandwidthLimitMbps(previousLimit)
            fixture.storageId?.let(::removeStorage)
            fixture.finish(passed)
        }
    }

    fun testLocalOneWay() = exerciseScenario(Provider.LOCAL, SyncMode.ONE_WAY)
    fun testLocalTwoWay() = exerciseScenario(Provider.LOCAL, SyncMode.TWO_WAY)
    fun testSftpOneWay() = exerciseScenario(Provider.SFTP, SyncMode.ONE_WAY)
    fun testSftpTwoWay() = exerciseScenario(Provider.SFTP, SyncMode.TWO_WAY)
    fun testDavOneWay() = exerciseScenario(Provider.DAV, SyncMode.ONE_WAY)
    fun testDavTwoWay() = exerciseScenario(Provider.DAV, SyncMode.TWO_WAY)

    fun testLocalCancellationPreservesDestinationAndRequiresRecovery() =
        exerciseCancellation(Provider.LOCAL)

    fun testSftpCancellationPreservesDestinationAndRequiresRecovery() =
        exerciseCancellation(Provider.SFTP)

    fun testDavCancellationPreservesDestinationAndRequiresRecovery() =
        exerciseCancellation(Provider.DAV)

    fun testLocalDeleteCaptureRacePreservesOutsideReplacement() =
        exerciseDeleteCaptureRace(Provider.LOCAL)

    fun testSftpDeleteCaptureRacePreservesOutsideReplacement() =
        exerciseDeleteCaptureRace(Provider.SFTP)

    fun testDavDeleteCaptureRacePreservesOutsideReplacement() =
        exerciseDeleteCaptureRace(Provider.DAV)

    fun testManualForegroundServiceCompletesFromSyncActivity() {
        val fixture = createFixture(Provider.LOCAL, "${javaClass.simpleName}-${getName()}")
        var activity: Activity? = null
        var taskId: String? = null
        var passed = false
        try {
            writeText(fixture.left.resolve("manual-left.txt"), "manual source")
            writeText(fixture.right.resolve("manual-right.txt"), "manual destination")
            val before = SyncManager.records.value.map { it.task.id }.toSet()
            SyncManager.addTask("device-manual-sync", fixture.left, fixture.right, SyncMode.TWO_WAY)
            taskId = SyncManager.records.value.single { it.task.id !in before }.task.id
            activity = getInstrumentation().startActivitySync(
                Intent(targetContext, SyncActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            onMain { SyncManager.startNow(targetContext, checkNotNull(taskId)) }

            val deadline = SystemClock.elapsedRealtime() + MANUAL_WAIT_MILLIS
            var record: SyncRecord? = null
            while (SystemClock.elapsedRealtime() < deadline) {
                onMain { SyncManager.refresh() }
                record = SyncManager.records.value.firstOrNull { it.task.id == taskId }
                if (record?.status == SyncStatus.COMPLETE || record?.status == SyncStatus.ERROR ||
                    record?.status == SyncStatus.CONFLICT || record?.status == SyncStatus.PAUSED
                ) break
                SystemClock.sleep(200)
            }
            assertEquals("Manual foreground synchronization must complete", SyncStatus.COMPLETE, record?.status)
            val expected = mapOf(
                "manual-left.txt" to manifestFile("manual source"),
                "manual-right.txt" to manifestFile("manual destination")
            )
            assertEquals("Manual sync should preserve the seeded contents on the left", expected, manifest(fixture.left))
            assertEquals("Manual sync should preserve the seeded contents on the right", expected, manifest(fixture.right))
            assertTrue(SyncManager.logs(checkNotNull(taskId)).any { it.event == SyncStatus.COMPLETE.name })
            passed = true
        } finally {
            taskId?.let { id -> onMain { SyncManager.deleteTask(id) } }
            activity?.let { current -> onMain { current.finish() } }
            try {
                recordFixtureManifests("${javaClass.simpleName}-${getName()}", fixture, passed)
            } finally {
                fixture.finish(passed)
            }
        }
    }

    fun testLinuxRenameNoReplaceCollisionAndSymlinkRootRejection() {
        val previousRootStrategy = Settings.ROOT_STRATEGY.valueCompat
        onMain { Settings.ROOT_STRATEGY.putValue(RootStrategy.NEVER) }
        try {
            val context = targetContext
            val base = Paths.get(File(context.filesDir, "sync-device-${runId}-native").canonicalPath)
            createDirectories(base)
            val source = base.resolve("rename-source.txt")
            val target = base.resolve("rename-target.txt")
            val realRoot = base.resolve("real-root")
            val otherRoot = base.resolve("other-root")
            val linkRoot = base.resolve("root-link")
            createDirectories(realRoot)
            createDirectories(otherRoot)
            writeText(source, "source")
            writeText(target, "target")

            try {
                Syscall.renameNoReplace(
                    (source as LinuxPath).toByteString(), (target as LinuxPath).toByteString()
                )
                fail("renameNoReplace must reject an existing target")
            } catch (e: SyscallException) {
                assertEquals("Expected EEXIST from renameat2", OsConstants.EEXIST, e.errno)
            }
            assertEquals("source", readText(source))
            assertEquals("target", readText(target))

            Files.createSymbolicLink(linkRoot, realRoot)
            try {
                try {
                    SyncRunner.validateRoots(linkRoot, otherRoot)
                    fail("A symlink root must be rejected")
                } catch (e: IOException) {
                    assertEquals("Unsupported sync root", e.message)
                }
            } finally {
                Files.delete(linkRoot)
            }
            assertTrue("real root remains intact", Files.isDirectory(realRoot))

            val childDirectory = realRoot.resolve("child-data")
            createDirectories(childDirectory)
            writeText(childDirectory.resolve("preserved.txt"), "keep this child data")
            writeText(otherRoot.resolve("existing.txt"), "keep this peer data")
            val childLink = realRoot.resolve("child-link")
            Files.createSymbolicLink(childLink, childDirectory)
            val leftBefore = manifest(realRoot)
            val rightBefore = manifest(otherRoot)
            try {
                SyncScanner.scan(realRoot, RecordingCallbacks())
                fail("A symlink child must be rejected by the scanner")
            } catch (e: IOException) {
                assertEquals("Unsupported sync entry", e.message)
            }
            val symlinkChildResult = SyncRunner.run(
                realRoot, otherRoot, SyncMode.ONE_WAY, emptyMap(), null, RecordingCallbacks()
            )
            assertEquals("A symlink child must stop scanning", SyncStatus.ERROR, symlinkChildResult.status)
            assertEquals("A rejected symlink child must not alter its target tree", leftBefore, manifest(realRoot))
            assertEquals("A rejected symlink child must not alter the peer tree", rightBefore, manifest(otherRoot))
            Files.delete(childLink)
            deleteOwnedTree(base, base)
        } finally {
            onMain { Settings.ROOT_STRATEGY.putValue(previousRootStrategy) }
        }
    }

    fun testLinuxVaultMarkersInAncestorsAndChildrenPreserveContents() {
        val testName = "${javaClass.simpleName}-${getName()}"
        val fixture = createFixture(Provider.LOCAL, testName)
        var passed = false
        try {
            writeText(fixture.left.resolve("source.txt"), "source remains intact")
            writeText(fixture.right.resolve("destination.txt"), "destination remains intact")

            val leftBeforeAncestorMarker = manifest(fixture.left)
            val rightBeforeAncestorMarker = manifest(fixture.right)
            val ancestorMarker = fixture.base.resolve("vault.cryptomator")
            writeText(ancestorMarker, "marker")
            try {
                SyncScanner.validateRoot(fixture.left)
                fail("A vault marker above the selected root must be rejected")
            } catch (e: IOException) {
                assertEquals("Unsupported sync root", e.message)
            }
            val ancestorMarkerResult = run(
                fixture, SyncMode.ONE_WAY, emptyMap(), null, RecordingCallbacks()
            )
            assertEquals("A vault marker above the selected Documents root must reject sync", SyncStatus.ERROR, ancestorMarkerResult.status)
            assertEquals(leftBeforeAncestorMarker, manifest(fixture.left))
            assertEquals(rightBeforeAncestorMarker, manifest(fixture.right))
            Files.delete(ancestorMarker)

            val childDirectory = fixture.left.resolve("nested")
            createDirectories(childDirectory)
            writeText(childDirectory.resolve("vault.cryptomator"), "marker")
            val leftBeforeChildMarker = manifest(fixture.left)
            val rightBeforeChildMarker = manifest(fixture.right)
            try {
                SyncScanner.scan(fixture.left, RecordingCallbacks())
                fail("A vault marker inside the selected tree must be rejected")
            } catch (e: IOException) {
                assertEquals("Unsupported sync root", e.message)
            }
            val childMarkerResult = run(
                fixture, SyncMode.ONE_WAY, emptyMap(), null, RecordingCallbacks()
            )
            assertEquals("A vault marker inside a selected tree must reject sync", SyncStatus.ERROR, childMarkerResult.status)
            assertEquals("A rejected child marker must preserve all source contents", leftBeforeChildMarker, manifest(fixture.left))
            assertEquals("A rejected child marker must preserve all destination contents", rightBeforeChildMarker, manifest(fixture.right))
            passed = true
        } finally {
            try {
                recordFixtureManifests(testName, fixture, passed)
            } finally {
                fixture.finish(passed)
            }
        }
    }

    /** First phase: create one-way and two-way tasks for each real provider. */
    fun testPrepareBackground() {
        val context = targetContext
        val previousBackground = SyncManager.backgroundEnabled
        assertFalse("Background synchronization must default to off", previousBackground)
        assertFalse("No sync job should be pending before opt-in", hasSyncJob(context))
        assertTrue("Notifications must be available for the background job", SyncManager.notificationsAllowed(context))

        val cases = listOf(
            Provider.LOCAL to SyncMode.TWO_WAY,
            Provider.SFTP to SyncMode.TWO_WAY,
            Provider.DAV to SyncMode.TWO_WAY,
            Provider.LOCAL to SyncMode.ONE_WAY,
            Provider.SFTP to SyncMode.ONE_WAY,
            Provider.DAV to SyncMode.ONE_WAY
        )
        val fixtures = cases.map { (provider, mode) ->
            createFixture(provider, "background-${provider.name.lowercase()}-${mode.name.lowercase()}") to mode
        }
        val createdIds = mutableListOf<String>()
        try {
            for ((index, prepared) in fixtures.withIndex()) {
                val (fixture, mode) = prepared
                writeText(fixture.left.resolve("from-left.txt"), "left-${fixture.provider.name}")
                writeText(fixture.right.resolve("from-right.txt"), "right-${fixture.provider.name}")
                val union = expectedBackgroundManifest(fixture.provider)
                assertEquals("Background fixture should contain its independently seeded left file", union.filterKeys { it == "from-left.txt" }, manifest(fixture.left))
                assertEquals("Background fixture should contain its independently seeded right file", union.filterKeys { it == "from-right.txt" }, manifest(fixture.right))
                val before = SyncManager.records.value.map { it.task.id }.toSet()
                SyncManager.addTask(
                    "device-background-${fixture.provider.name.lowercase()}-${mode.name.lowercase()}",
                    fixture.left, fixture.right, mode, intervalMinutes = 15,
                    logEnabled = true
                )
                val record = SyncManager.records.value.single { it.task.id !in before }
                createdIds += record.task.id
                assertEquals("The background task should be fresh", SyncStatus.IDLE, record.status)
                assertEquals("Each task pair must use its isolated fixture", fixture.left.toUri().toString(), record.task.leftUri)
                assertEquals(index + 1, createdIds.size)
            }

            var enabled = false
            onMain { enabled = SyncManager.setBackgroundEnabled(context, true) }
            assertTrue("Explicit opt-in should schedule the periodic job", enabled)
            assertTrue("The sync JobService should now be scheduled", hasSyncJob(context))
            val state = JSONObject()
                .put("runId", runId)
                .put("priorBackgroundEnabled", previousBackground)
                .put("taskIds", JSONArray(createdIds))
                .put("storageIds", JSONArray(fixtures.mapNotNull { it.first.storageId }))
                .put("fixtures", JSONArray().apply {
                    fixtures.forEachIndexed { index, prepared ->
                        val (fixture, mode) = prepared
                        val union = expectedBackgroundManifest(fixture.provider)
                        val expectedLeft = if (mode == SyncMode.TWO_WAY) union else union.filterKeys { it == "from-left.txt" }
                        put(JSONObject()
                            .put("taskId", createdIds[index])
                            .put("provider", fixture.provider.name)
                            .put("mode", mode.name)
                            .put("baseUri", fixture.base.toUri().toString())
                            .put("leftUri", fixture.left.toUri().toString())
                            .put("rightUri", fixture.right.toUri().toString())
                            // Keep the union seed for the interrupted-before-run audit and
                            // record each side's expected post-sync tree independently.
                            .put("expected", manifestJson(union))
                            .put("expectedLeft", manifestJson(expectedLeft))
                            .put("expectedRight", manifestJson(union)))
                    }
                })
            writeJson(File(context.filesDir, "sync-device-state-$runId.json"), state)
        } catch (e: Throwable) {
            // Preserve this phase's fixtures and task records so the primary agent can inspect them.
            fixtures.forEach { (fixture, mode) ->
                recordFixtureManifests("background-prepare-${fixture.provider.name.lowercase()}-${mode.name.lowercase()}", fixture, false)
            }
            throw e
        }
    }

    /** Recovery phase for a scheduled run interrupted when instrumentation exits. */
    fun testResetInterruptedBackgroundPreservesFiles() {
        val context = targetContext
        val stateFile = File(context.filesDir, "sync-device-state-$runId.json")
        assertTrue("Prepare phase state file is missing", stateFile.isFile)
        val state = JSONObject(stateFile.readText(Charsets.UTF_8))
        assertEquals(runId, state.getString("runId"))
        val taskIds = state.getJSONArray("taskIds").strings()
        val storageIds = state.getJSONArray("storageIds").longs().toSet()
        val fixtures = state.getJSONArray("fixtures").let { array ->
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                item.toPersistedFixture()
            }
        }

        var auditRecorded = false
        try {
            onMain { SyncManager.refresh() }
            val records = SyncManager.records.value.filter { it.task.id in taskIds }.associateBy { it.task.id }
            assertEquals("All prepared tasks must remain available for interruption audit", taskIds.toSet(), records.keys)

            val interruptedRecords = JSONArray()
            for (id in taskIds) {
                val record = checkNotNull(records[id])
                assertEquals("Interrupted task should be paused", SyncStatus.PAUSED, record.status)
                assertEquals("Interrupted task should retain its interruption reason", "interrupted", record.detail)
                assertEquals("Interrupted tasks should not report completed operations", 0, record.completed)
                assertEquals("Interrupted tasks should not report copied bytes", 0L, record.bytes)
                assertFalse("Interrupted tasks should not be marked initialized", record.initialized)
                val interruptedLogPersisted = SyncManager.logs(id).any { it.event == "INTERRUPTED" }
                interruptedRecords.put(JSONObject()
                    .put("taskId", id)
                    .put("status", record.status.name)
                    .put("detail", record.detail)
                    .put("completed", record.completed)
                    .put("bytes", record.bytes)
                    .put("initialized", record.initialized)
                    .put("interruptedLogPersisted", interruptedLogPersisted))
            }

            fixtures.forEach { fixture ->
                val independentlySeeded = expectedBackgroundManifest(fixture.provider)
                assertEquals(
                    "Interrupted background sync must preserve the seeded left tree for ${fixture.provider}",
                    independentlySeeded.filterKeys { it == "from-left.txt" }, manifest(fixture.left)
                )
                assertEquals(
                    "Interrupted background sync must preserve the seeded right tree for ${fixture.provider}",
                    independentlySeeded.filterKeys { it == "from-right.txt" }, manifest(fixture.right)
                )
                assertEquals("Prepared expected tree must match the independent seed", independentlySeeded, fixture.expected)
                assertNoRecoveryFiles(fixture.left)
                assertNoRecoveryFiles(fixture.right)
                recordFixtureManifests(
                    "background-interrupted-${fixture.provider.name.lowercase()}-${fixture.mode?.name?.lowercase() ?: "unknown"}",
                    Fixture(fixture.provider, fixture.base, fixture.left, fixture.right, null, null),
                    true
                )
            }
            auditRecorded = true

            state.put("interruptedVerifiedAtMillis", System.currentTimeMillis())
                .put("interruptedRecords", interruptedRecords)
            writeJson(File(context.filesDir, "sync-device-interrupted-state-$runId.json"), state)

            // Remove only this phase's tasks and storage entries, then restore the saved opt-in.
            onMain {
                taskIds.forEach(SyncManager::deleteTask)
                SyncManager.setBackgroundEnabled(context, state.getBoolean("priorBackgroundEnabled"))
                Settings.STORAGES.putValue(
                    Settings.STORAGES.valueCompat.filterNot { it.id in storageIds }
                )
            }
            assertTrue("Interrupted phase state should be removed so preparation can start fresh", stateFile.delete())
        } catch (failure: Throwable) {
            if (!auditRecorded) {
                fixtures.forEach { fixture ->
                    recordFixtureManifests(
                        "background-interrupted-audit-${fixture.provider.name.lowercase()}",
                        Fixture(fixture.provider, fixture.base, fixture.left, fixture.right, null, null),
                        false
                    )
                }
            }
            throw failure
        }
    }

    /** Second phase: run after adb forced JobScheduler and the app process restarted. */
    fun testVerifyBackground() {
        val context = targetContext
        val stateFile = File(context.filesDir, "sync-device-state-$runId.json")
        assertTrue("Prepare phase state file is missing", stateFile.isFile)
        val state = JSONObject(stateFile.readText(Charsets.UTF_8))
        assertEquals(runId, state.getString("runId"))
        val taskIds = state.getJSONArray("taskIds").strings()
        val storageIds = state.getJSONArray("storageIds").longs().toSet()
        val fixtures = state.getJSONArray("fixtures").let { array ->
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                item.toPersistedFixture()
            }
        }

        var auditRecorded = false
        try {
            val deadline = SystemClock.elapsedRealtime() + BACKGROUND_WAIT_MILLIS
            var records: Map<String, SyncRecord> = emptyMap()
            while (SystemClock.elapsedRealtime() < deadline) {
                onMain { SyncManager.refresh() }
                records = SyncManager.records.value.filter { it.task.id in taskIds }.associateBy { it.task.id }
                if (records.size == taskIds.size && records.values.all { it.status == SyncStatus.COMPLETE }) break
                SystemClock.sleep(250)
            }
            assertEquals("All prepared tasks must survive app restart", taskIds.toSet(), records.keys)
            for (id in taskIds) {
                val record = checkNotNull(records[id])
                assertEquals("Scheduled run should complete for $id", SyncStatus.COMPLETE, record.status)
                assertTrue("Scheduled run should persist its initialized state", record.initialized)
                assertTrue("Scheduled run should record its start time", record.lastRunMillis > 0)
                assertEquals("Scheduled progress should finish all operations", record.total, record.completed)
                val mode = fixtures.singleOrNull { it.taskId == id }?.mode
                if (mode != null) {
                    val expectedOperations = if (mode == SyncMode.TWO_WAY) 2 else 1
                    assertEquals("Scheduled $mode run should report its expected operation count", expectedOperations, record.total)
                }
                assertTrue(
                    "Scheduled completion should be logged",
                    SyncManager.logs(id).any { it.event == SyncStatus.COMPLETE.name }
                )
            }
            fixtures.forEach { fixture ->
                assertEquals(
                    "Background sync should produce the seeded expected left tree for ${fixture.provider}/${fixture.mode}",
                    fixture.expectedLeft, manifest(fixture.left)
                )
                assertEquals(
                    "Background sync should produce the seeded expected right tree for ${fixture.provider}/${fixture.mode}",
                    fixture.expectedRight, manifest(fixture.right)
                )
                assertNoRecoveryFiles(fixture.left)
                assertNoRecoveryFiles(fixture.right)
                recordFixtureManifests(
                    "background-${fixture.provider.name.lowercase()}-${fixture.mode?.name?.lowercase() ?: "unknown"}",
                    Fixture(fixture.provider, fixture.base, fixture.left, fixture.right, null, null),
                    true
                )
            }
            auditRecorded = true

            // Close only the test-owned configuration; leave files in place for external server inspection.
            onMain {
                taskIds.forEach(SyncManager::deleteTask)
                SyncManager.setBackgroundEnabled(context, state.getBoolean("priorBackgroundEnabled"))
                Settings.STORAGES.putValue(
                    Settings.STORAGES.valueCompat.filterNot { it.id in storageIds }
                )
            }
            state.put("verifiedAtMillis", System.currentTimeMillis())
            writeJson(stateFile, state)
        } catch (failure: Throwable) {
            if (!auditRecorded) {
                fixtures.forEach { fixture ->
                    recordFixtureManifests(
                        "background-verify-${fixture.provider.name.lowercase()}",
                        Fixture(fixture.provider, fixture.base, fixture.left, fixture.right, null, null),
                        false
                    )
                }
            }
            throw failure
        }
    }

    private fun exerciseScenario(provider: Provider, mode: SyncMode) {
        val testName = "${javaClass.simpleName}-${getName()}"
        val fixture = createFixture(provider, testName)
        var passed = false
        try {
            seedInitialTree(fixture)
            val callbacks = RecordingCallbacks()
            val initial = run(fixture, mode, emptyMap(), null, callbacks)
            assertSuccessfulRun(initial, callbacks)
            assertEquals("source and destination should contain the original common file", "common", readText(fixture.right.resolve("common.txt")))
            assertEquals("empty files must be copied", 0L, Files.size(fixture.right.resolve("empty.bin")))
            assertTrue("empty nested directories must be retained", Files.isDirectory(fixture.right.resolve("nested/日本語/empty-leaf")))
            assertTrue("source-only empty directories must be copied", Files.isDirectory(fixture.right.resolve("source-empty/branch")))
            assertEquals("256 KiB content must arrive intact", digest(fixture.left.resolve("large.bin")), digest(fixture.right.resolve("large.bin")))
            if (mode == SyncMode.ONE_WAY) {
                assertFalse("One-way mode keeps the destination-only extra out of the managed baseline", initial.baseline.containsKey("destination-extra.txt"))
                assertTrue(Files.exists(fixture.right.resolve("destination-extra.txt")))
                assertTrue(Files.isDirectory(fixture.right.resolve("destination-empty/branch")))
                assertFalse(Files.exists(fixture.left.resolve("destination-empty")))
            } else {
                assertTrue(Files.exists(fixture.left.resolve("destination-extra.txt")))
                assertTrue("destination-only empty directories must merge in two-way mode", Files.isDirectory(fixture.left.resolve("destination-empty/branch")))
            }
            assertNoRecoveryFiles(fixture.left)
            assertNoRecoveryFiles(fixture.right)

            val idleCallbacks = RecordingCallbacks()
            val idle = run(fixture, mode, initial.baseline, null, idleCallbacks)
            assertSuccessfulRun(idle, idleCallbacks)
            assertTrue("An unchanged second run must plan no mutations", idle.plan.operations.isEmpty())
            assertEquals(initial.baseline, idle.baseline)

            applyDisjointChanges(fixture, mode)
            val disjointCallbacks = RecordingCallbacks()
            val disjoint = run(fixture, mode, idle.baseline, null, disjointCallbacks)
            assertSuccessfulRun(disjoint, disjointCallbacks)
            assertEquals("left change propagated", "left-after", readText(fixture.right.resolve("edit-left.txt")))
            assertTrue(Files.exists(fixture.right.resolve("left-added.txt")))
            if (mode == SyncMode.TWO_WAY) {
                assertEquals("right change propagated", "right-after", readText(fixture.left.resolve("edit-right.txt")))
                assertTrue(Files.exists(fixture.left.resolve("right-added.txt")))
                assertFalse(Files.exists(fixture.left.resolve("delete-right.txt")))
            }
            assertFalse(Files.exists(fixture.left.resolve("delete-left.txt")))
            assertFalse(Files.exists(fixture.right.resolve("delete-left.txt")))
            assertTrue("Destination-only files remain preserved", Files.exists(fixture.right.resolve("destination-extra.txt")))

            val afterDisjoint = run(fixture, mode, disjoint.baseline, null, RecordingCallbacks())
            assertEquals("Disjoint changes should converge", SyncStatus.COMPLETE, afterDisjoint.status)
            assertTrue(afterDisjoint.plan.operations.isEmpty())

            writeText(fixture.left.resolve("conflict.txt"), "left-conflict")
            writeText(fixture.right.resolve("conflict.txt"), "right-conflict")
            val beforeLeftConflict = manifest(fixture.left)
            val beforeRightConflict = manifest(fixture.right)
            val conflict = run(fixture, mode, afterDisjoint.baseline, null, RecordingCallbacks())
            assertEquals("Divergent same-path edits must pause", SyncStatus.CONFLICT, conflict.status)
            assertTrue(conflict.plan.conflicts.contains("conflict.txt"))
            assertEquals("Conflict must not change the left tree", beforeLeftConflict, manifest(fixture.left))
            assertEquals("Conflict must not change the right tree", beforeRightConflict, manifest(fixture.right))

            // Resolve only the test fixture conflict, then establish a fresh managed baseline.
            writeText(fixture.left.resolve("conflict.txt"), "conflict-base")
            writeText(fixture.right.resolve("conflict.txt"), "conflict-base")
            val resolved = run(fixture, mode, afterDisjoint.baseline, null, RecordingCallbacks())
            assertEquals(SyncStatus.COMPLETE, resolved.status)

            val reviewDirectoryLeft = fixture.left.resolve("review")
            val reviewDirectoryRight = fixture.right.resolve("review")
            createDirectories(reviewDirectoryLeft)
            createDirectories(reviewDirectoryRight)
            for (index in 0 until DELETE_REVIEW_FILE_COUNT) {
                val name = "managed-%02d.txt".format(index)
                writeText(reviewDirectoryLeft.resolve(name), "managed-$index")
                writeText(reviewDirectoryRight.resolve(name), "managed-$index")
            }
            val reviewBaseline = run(fixture, mode, resolved.baseline, null, RecordingCallbacks())
            assertEquals(SyncStatus.COMPLETE, reviewBaseline.status)
            for (index in 0 until DELETE_REVIEW_FILE_COUNT) {
                Files.delete(reviewDirectoryLeft.resolve("managed-%02d.txt".format(index)))
            }

            val firstReview = run(fixture, mode, reviewBaseline.baseline, null, RecordingCallbacks())
            assertEquals("Ten tracked removals require review", SyncStatus.DELETION_REVIEW, firstReview.status)
            assertEquals(DELETE_REVIEW_FILE_COUNT, firstReview.plan.operations.count { it.kind == SyncOperationKind.DELETE })
            for (index in 0 until DELETE_REVIEW_FILE_COUNT) {
                assertTrue(Files.exists(reviewDirectoryRight.resolve("managed-%02d.txt".format(index))))
            }

            // Matched new entries change the reviewed plan fingerprint without adding mutations.
            writeText(fixture.left.resolve("unmanaged-after-review.txt"), "outside the old baseline")
            writeText(fixture.right.resolve("unmanaged-after-review.txt"), "outside the old baseline")
            val beforeStaleLeft = manifest(fixture.left)
            val beforeStaleRight = manifest(fixture.right)
            val stale = run(
                fixture, mode, reviewBaseline.baseline, firstReview.plan.fingerprint,
                RecordingCallbacks()
            )
            assertEquals("Changed snapshots invalidate the exact approval", SyncStatus.PAUSED, stale.status)
            assertEquals("plan_changed", stale.detail)
            assertEquals("Stale approval must not change left content", beforeStaleLeft, manifest(fixture.left))
            assertEquals("Stale approval must not change right content", beforeStaleRight, manifest(fixture.right))
            assertTrue(Files.exists(reviewDirectoryRight.resolve("managed-00.txt")))

            val refreshedReview = run(fixture, mode, reviewBaseline.baseline, null, RecordingCallbacks())
            assertEquals(SyncStatus.DELETION_REVIEW, refreshedReview.status)
            assertTrue(refreshedReview.plan.fingerprint != firstReview.plan.fingerprint)
            assertEquals(DELETE_REVIEW_FILE_COUNT, refreshedReview.plan.operations.count { it.kind == SyncOperationKind.DELETE })
            assertTrue(refreshedReview.plan.operations.all { it.kind == SyncOperationKind.DELETE })
            val approvedCallbacks = RecordingCallbacks()
            val approved = run(
                fixture, mode, reviewBaseline.baseline, refreshedReview.plan.fingerprint,
                approvedCallbacks
            )
            assertSuccessfulRun(approved, approvedCallbacks)
            assertEquals("Only the reviewed tracked files should be deleted", DELETE_REVIEW_FILE_COUNT,
                refreshedReview.plan.operations.count { it.kind == SyncOperationKind.DELETE })
            for (index in 0 until DELETE_REVIEW_FILE_COUNT) {
                assertFalse(Files.exists(reviewDirectoryRight.resolve("managed-%02d.txt".format(index))))
            }
            assertTrue(Files.exists(fixture.left.resolve("unmanaged-after-review.txt")))
            assertTrue(Files.exists(fixture.right.resolve("unmanaged-after-review.txt")))
            assertTrue(Files.exists(fixture.right.resolve("destination-extra.txt")))
            assertNoRecoveryFiles(fixture.left)
            assertNoRecoveryFiles(fixture.right)
            passed = true
        } finally {
            try {
                recordFixtureManifests(testName, fixture, passed)
            } finally {
                if (passed) fixture.storageId?.let(::removeStorage)
                fixture.finish(passed)
            }
        }
    }

    private fun exerciseCancellation(provider: Provider, quotaCancellation: Boolean = false) {
        val testName = "${javaClass.simpleName}-${getName()}"
        val fixture = createFixture(provider, testName)
        var passed = false
        try {
            writePattern(fixture.left.resolve("large.bin"), LARGE_FILE_BYTES)
            writeText(fixture.right.resolve("large.bin"), "previous destination")
            var quotaCancelled = false
            val callbacks = RecordingCallbacks().apply {
                onProgressAction = { status, _, _, bytes, _ ->
                    if (status == SyncStatus.SYNCING && bytes > 0) {
                        if (quotaCancellation) quotaCancelled = true else throw CancellationException()
                    }
                }
            }
            val cancelled = if (quotaCancellation) {
                val limiter = SyncBandwidthLimiter({ 8 }, {
                    if (quotaCancelled) throw java.io.InterruptedIOException()
                })
                NetworkTransferContext.withControl(limiter) {
                    run(fixture, SyncMode.ONE_WAY, emptyMap(), null, callbacks)
                }
            } else run(fixture, SyncMode.ONE_WAY, emptyMap(), null, callbacks)
            assertEquals(SyncStatus.PAUSED, cancelled.status)
            assertEquals(if (quotaCancellation) "recovery_required" else "cancelled", cancelled.detail)
            assertEquals("previous destination", readText(fixture.right.resolve("large.bin")))
            assertTrue("Interrupted stage must be left for explicit recovery", containsRecoveryFile(fixture.right))
            val resumed = run(fixture, SyncMode.ONE_WAY, emptyMap(), null, RecordingCallbacks())
            assertEquals(SyncStatus.PAUSED, resumed.status)
            assertEquals("recovery_required", resumed.detail)
            assertEquals("previous destination", readText(fixture.right.resolve("large.bin")))
            passed = true
        } finally {
            try {
                recordFixtureManifests(testName, fixture, passed)
            } finally {
                if (passed) fixture.storageId?.let(::removeStorage)
                fixture.finish(passed)
            }
        }
    }

    private fun exerciseDeleteCaptureRace(provider: Provider) {
        val testName = "${javaClass.simpleName}-${getName()}"
        val fixture = createFixture(provider, testName)
        var passed = false
        try {
            val target = fixture.right.resolve("tracked.txt")
            writeText(target, "tracked-old")
            writeText(fixture.left.resolve("keep.txt"), "keep")
            val baseline = mapOf("tracked.txt" to entry("tracked-old"))
            var replacementCreated = false
            val callbacks = RecordingCallbacks().apply {
                onCheckCancelledAction = {
                    if (!replacementCreated && containsRecoveryFile(fixture.right) && !Files.exists(target)) {
                        writeText(target, "external replacement")
                        replacementCreated = true
                    }
                }
            }
            val result = run(fixture, SyncMode.ONE_WAY, baseline, null, callbacks)
            assertTrue("The race hook must observe the captured backup", replacementCreated)
            assertEquals(SyncStatus.PAUSED, result.status)
            assertEquals("recovery_required", result.detail)
            assertEquals("external replacement", readText(target))
            assertEquals("tracked-old", readText(fixture.right.resolve(recoveryNames(fixture.right).single())))
            passed = true
        } finally {
            try {
                recordFixtureManifests(testName, fixture, passed)
            } finally {
                if (passed) fixture.storageId?.let(::removeStorage)
                fixture.finish(passed)
            }
        }
    }

    private fun seedInitialTree(fixture: Fixture) {
        createDirectories(fixture.left.resolve("nested/日本語/empty-leaf"))
        createDirectories(fixture.right.resolve("nested/日本語/empty-leaf"))
        createDirectories(fixture.left.resolve("source-empty/branch"))
        createDirectories(fixture.right.resolve("destination-empty/branch"))
        createDirectories(fixture.left.resolve("review"))
        createDirectories(fixture.right.resolve("review"))
        writeText(fixture.left.resolve("common.txt"), "common")
        writeText(fixture.right.resolve("common.txt"), "common")
        writeText(fixture.left.resolve("left-only.txt"), "left-only")
        writeText(fixture.right.resolve("destination-extra.txt"), "destination-only")
        writeText(fixture.left.resolve("nested/日本語/café-🧪.txt"), "unicode path and contents")
        writeBytes(fixture.left.resolve("empty.bin"), ByteArray(0))
        writePattern(fixture.left.resolve("large.bin"), LARGE_FILE_BYTES)
        writeText(fixture.left.resolve("edit-left.txt"), "left-before")
        writeText(fixture.right.resolve("edit-right.txt"), "right-before")
        writeText(fixture.left.resolve("delete-left.txt"), "delete from left")
        writeText(fixture.right.resolve("delete-right.txt"), "delete from right")
        writeText(fixture.left.resolve("conflict.txt"), "conflict-base")
        writeText(fixture.right.resolve("conflict.txt"), "conflict-base")
    }

    private fun applyDisjointChanges(fixture: Fixture, mode: SyncMode) {
        writeText(fixture.left.resolve("edit-left.txt"), "left-after")
        writeText(fixture.left.resolve("left-added.txt"), "left addition")
        Files.delete(fixture.left.resolve("delete-left.txt"))
        if (mode == SyncMode.TWO_WAY) {
            writeText(fixture.right.resolve("edit-right.txt"), "right-after")
            writeText(fixture.right.resolve("right-added.txt"), "right addition")
            Files.delete(fixture.right.resolve("delete-right.txt"))
        }
    }

    private fun assertSuccessfulRun(result: SyncRunResult, callbacks: RecordingCallbacks) {
        assertEquals("Sync should complete: ${result.detail}", SyncStatus.COMPLETE, result.status)
        val progress = callbacks.progress.lastOrNull()
        assertNotNull("Final progress must be reported", progress)
        assertEquals(SyncStatus.COMPLETE, progress!!.status)
        assertEquals("Progress completed count must match total", progress.total, progress.completed)
        assertTrue("Every completed mutation must be checkpointed", callbacks.checkpoints.isNotEmpty())
        assertEquals(result.baseline, callbacks.checkpoints.last())
    }

    private fun run(
        fixture: Fixture,
        mode: SyncMode,
        baseline: Map<String, SyncEntry>,
        approval: String?,
        callbacks: SyncCallbacks
    ): SyncRunResult = SyncRunner.run(fixture.left, fixture.right, mode, baseline, approval, callbacks)

    private fun createFixture(provider: Provider, label: String): Fixture {
        val safeLabel = label.map { if (it.isLetterOrDigit() || it == '-') it else '-' }.joinToString("")
        val baseName = "material-files-sync-${runId.take(30)}-$safeLabel-${UUID.randomUUID().toString().take(8)}"
        @Suppress("DEPRECATION")
        val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
        if (provider == Provider.LOCAL) {
            val base = Paths.get(File(documents, baseName).canonicalPath)
            val left = base.resolve("left")
            val right = base.resolve("right")
            createDirectories(left)
            createDirectories(right)
            return Fixture(provider, base, left, right, null, null)
        }

        val localBase = Paths.get(File(documents, "$baseName-local").canonicalPath)
        val localLeft = localBase.resolve("left")
        createDirectories(localLeft)
        val relativeRoot = baseName
        val remote = when (provider) {
            Provider.SFTP -> {
                val authority = SftpAuthority(syncHost, requiredPort("syncSftpPort"), SYNC_USER)
                val fileSystem = SftpFileSystemProvider.getOrNewFileSystem(authority)
                val base = fileSystem.getPath("/").resolve(relativeRoot)
                val storage = SftpServer(
                    null, "Device sync test $runId", authority,
                    SftpPasswordAuthentication(syncPassword), relativeRoot
                )
                appendStorage(storage)
                val right = base.resolve("right")
                createDirectories(right)
                Fixture(provider, base, localLeft, right, storage.id, fileSystem)
            }
            Provider.DAV -> {
                val authority = WebDavAuthority(
                    Protocol.DAV, syncHost, requiredPort("syncDavPort"), SYNC_USER
                )
                val fileSystem = WebDavFileSystemProvider.getOrNewFileSystem(authority)
                val base = fileSystem.getPath("/").resolve(relativeRoot)
                val storage = WebDavServer(
                    null, "Device sync test $runId", authority,
                    WebDavPasswordAuthentication(syncPassword), relativeRoot
                )
                appendStorage(storage)
                val right = base.resolve("right")
                createDirectories(right)
                Fixture(provider, base, localLeft, right, storage.id, fileSystem)
            }
            Provider.LOCAL -> error("Handled above")
        }
        return remote
    }

    private fun appendStorage(storage: Storage) = onMain {
        Settings.STORAGES.putValue(Settings.STORAGES.valueCompat + storage)
    }

    private fun removeStorage(storageId: Long) = onMain {
        Settings.STORAGES.putValue(Settings.STORAGES.valueCompat.filterNot { it.id == storageId })
    }

    private fun recordFixtureManifests(label: String, fixture: Fixture, requireSuccessfulCapture: Boolean) {
        try {
            recordFixtureManifestsImpl(label, fixture, requireSuccessfulCapture)
        } catch (error: Throwable) {
            if (requireSuccessfulCapture) {
                throw AssertionError("Fixture manifest audit failed for $label", error)
            }
            runCatching {
                File(targetContext.filesDir, "sync-device-manifest-errors-$runId.txt")
                    .appendText("$label: ${error.javaClass.simpleName}\n", Charsets.UTF_8)
            }
        }
    }

    private fun recordFixtureManifestsImpl(label: String, fixture: Fixture, requireSuccessfulCapture: Boolean) {
        val errors = mutableListOf<String>()
        val file = File(targetContext.filesDir, "sync-device-manifests-$runId.json")
        val root = try {
            if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
                .put("runId", runId).put("fixtures", JSONArray())
        } catch (error: Throwable) {
            errors += "manifestFileRead:${error.javaClass.simpleName}"
            JSONObject().put("runId", runId).put("fixtures", JSONArray())
        }
        val item = JSONObject()
            .put("test", label)
            .put("provider", fixture.provider.name)
            .put("leftUri", fixture.left.toUri().toString())
            .put("rightUri", fixture.right.toUri().toString())
        try {
            item.put("left", manifestJson(manifest(fixture.left)))
        } catch (error: Throwable) {
            errors += "leftCapture:${error.javaClass.simpleName}"
            item.put("leftCaptureError", error.javaClass.simpleName)
        }
        try {
            item.put("right", manifestJson(manifest(fixture.right)))
        } catch (error: Throwable) {
            errors += "rightCapture:${error.javaClass.simpleName}"
            item.put("rightCaptureError", error.javaClass.simpleName)
        }
        val fixtures = root.optJSONArray("fixtures") ?: JSONArray().also { root.put("fixtures", it) }
        fixtures.put(item)
        try {
            writeJson(file, root)
        } catch (error: Throwable) {
            errors += "manifestFileWrite:${error.javaClass.simpleName}"
            runCatching {
                File(targetContext.filesDir, "sync-device-manifest-errors-$runId.txt")
                    .appendText("$label: ${error.javaClass.simpleName}\n", Charsets.UTF_8)
            }
        }
        if (requireSuccessfulCapture && errors.isNotEmpty()) {
            throw AssertionError("Fixture manifest audit failed for $label: ${errors.joinToString()}")
        }
    }

    private fun manifestJson(manifest: Map<String, String>) = JSONObject().apply {
        manifest.toSortedMap().forEach { (path, value) -> put(path, value) }
    }

    private fun manifest(root: Path): Map<String, String> {
        val result = sortedMapOf<String, String>()
        fun visit(directory: Path, parent: String) {
            val stream = Files.newDirectoryStream(directory)
            try {
                for (child in stream) {
                    val name = checkNotNull(child.fileName).toString()
                    val relative = if (parent.isEmpty()) name else "$parent/$name"
                    val attributes = Files.readAttributes(
                        child, java8.nio.file.attribute.BasicFileAttributes::class.java,
                        LinkOption.NOFOLLOW_LINKS
                    )
                    if (attributes.isSymbolicLink || attributes.isOther) {
                        result[relative] = "UNSAFE"
                    } else if (attributes.isDirectory) {
                        result[relative] = "D"
                        visit(child, relative)
                    } else {
                        result[relative] = "F:${attributes.size()}:${digest(child)}"
                    }
                }
            } finally {
                stream.close()
            }
        }
        visit(root, "")
        return result
    }

    private fun digest(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        Files.newInputStream(path).use { input ->
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun writeText(path: Path, contents: String) = writeBytes(path, contents.toByteArray(Charsets.UTF_8))

    private fun readText(path: Path): String = Files.newInputStream(path).use { it.readBytes().toString(Charsets.UTF_8) }

    private fun createDirectories(path: Path) {
        try {
            requireExistingDirectory(path)
            return
        } catch (e: NoSuchFileException) {
            val parent = path.parent ?: throw e
            if (parent == path) throw e
            createDirectories(parent)
        }
        try {
            Files.createDirectory(path)
        } catch (_: FileAlreadyExistsException) {
            requireExistingDirectory(path)
        }
    }

    private fun requireExistingDirectory(path: Path) {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attributes.isDirectory || attributes.isSymbolicLink) {
            throw IOException("Fixture path is not a directory")
        }
    }

    private fun writeBytes(path: Path, contents: ByteArray) {
        path.parent?.let(::createDirectories)
        Files.newOutputStream(
            path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE
        ).use { it.write(contents) }
    }

    private fun writePattern(path: Path, size: Int) {
        val pattern = ByteArray(8192) { index -> (index * 31 + 17).toByte() }
        path.parent?.let(::createDirectories)
        Files.newOutputStream(
            path, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE
        ).use { output ->
            var remaining = size
            while (remaining > 0) {
                val count = minOf(pattern.size, remaining)
                output.write(pattern, 0, count)
                remaining -= count
            }
        }
    }

    private fun entry(contents: String): SyncEntry {
        val bytes = contents.toByteArray(Charsets.UTF_8)
        return SyncEntry(
            directory = false,
            size = bytes.size.toLong(),
            digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        )
    }

    private fun manifestFile(contents: String): String {
        val value = entry(contents)
        return "F:${value.size}:${value.digest}"
    }

    private fun expectedBackgroundManifest(provider: Provider): Map<String, String> = mapOf(
        "from-left.txt" to manifestFile("left-${provider.name}"),
        "from-right.txt" to manifestFile("right-${provider.name}")
    )

    private fun assertNoRecoveryFiles(root: Path) {
        assertTrue("Successful sync must leave no staging or backup files", recoveryNames(root).isEmpty())
    }

    private fun containsRecoveryFile(root: Path): Boolean = recoveryNames(root).isNotEmpty()

    private fun recoveryNames(root: Path): List<String> = manifest(root).keys.filter { path ->
        path.split('/').any { it.startsWith(RECOVERY_PREFIX) }
    }

    private fun deleteOwnedTree(path: Path, ownedRoot: Path) {
        val normalizedRoot = ownedRoot.toAbsolutePath().normalize()
        val normalizedPath = path.toAbsolutePath().normalize()
        check(normalizedPath == normalizedRoot || normalizedPath.startsWith(normalizedRoot)) {
            "Refusing to delete outside the fixture root"
        }
        val attributes = Files.readAttributes(
            path, java8.nio.file.attribute.BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        if (attributes.isDirectory && !attributes.isSymbolicLink) {
            val stream = Files.newDirectoryStream(path)
            try {
                for (child in stream) deleteOwnedTree(child, normalizedRoot)
            } finally {
                stream.close()
            }
        }
        Files.delete(path)
    }

    private fun requiredPort(key: String): Int =
        checkNotNull(arguments.getString(key)?.toIntOrNull()) { "Instrumentation argument $key is required" }

    private val targetContext: Context get() = getInstrumentation().targetContext
    private val arguments: Bundle get() = (getInstrumentation() as InstrumentationTestRunner).arguments
    private val runId: String by lazy {
        arguments.getString("syncRunId")?.filter { it.isLetterOrDigit() || it == '-' }
            ?.takeIf(String::isNotEmpty) ?: UUID.randomUUID().toString()
    }
    private val syncHost: String get() = arguments.getString("syncHost")?.takeIf(String::isNotBlank) ?: DEFAULT_HOST
    private val syncPassword: String get() = checkNotNull(arguments.getString("syncPassword")) {
        "Instrumentation argument syncPassword is required for SFTP and DAV tests"
    }

    private fun hasSyncJob(context: Context): Boolean =
        context.getSystemService(JobScheduler::class.java).allPendingJobs.any {
            it.service.className == SyncJobService::class.java.name
        }

    private fun onMain(action: () -> Unit) {
        getInstrumentation().runOnMainSync(action)
    }

    private fun writeJson(file: File, json: JSONObject) {
        file.writeText(json.toString(2), Charsets.UTF_8)
    }

    private fun JSONArray.strings(): List<String> = (0 until length()).map { getString(it) }
    private fun JSONArray.longs(): List<Long> = (0 until length()).map { getLong(it) }
    private fun JSONObject.toPersistedFixture(): PersistedFixture {
        val expected = getJSONObject("expected").stringMap()
        return PersistedFixture(
            provider = Provider.valueOf(getString("provider")),
            base = Paths.get(URI(getString("baseUri"))),
            left = Paths.get(URI(getString("leftUri"))),
            right = Paths.get(URI(getString("rightUri"))),
            expected = expected,
            expectedLeft = optJSONObject("expectedLeft")?.stringMap() ?: expected,
            expectedRight = optJSONObject("expectedRight")?.stringMap() ?: expected,
            mode = optString("mode").takeIf(String::isNotEmpty)?.let { SyncMode.valueOf(it) },
            taskId = optString("taskId").takeIf(String::isNotEmpty)
        )
    }
    private fun JSONObject.stringMap(): Map<String, String> = buildMap {
        val iterator = this@stringMap.keys()
        while (iterator.hasNext()) {
            val key = iterator.next()
            put(key, this@stringMap.getString(key))
        }
    }

    private inline fun assertThrowsIOException(block: () -> Unit) {
        try {
            block()
            fail("Expected IOException")
        } catch (_: IOException) {
            // Expected.
        }
    }

    private enum class Provider { LOCAL, SFTP, DAV }

    private data class Fixture(
        val provider: Provider,
        val base: Path,
        val left: Path,
        val right: Path,
        val storageId: Long?,
        val fileSystem: FileSystem?
    ) {
        fun finish(passed: Boolean) {
            if (!passed) return // Preserve failed fixture contents and credentials for investigation.
            runCatching { fileSystem?.close() }
            // Successful trees are intentionally retained for independent WSL/server manifest checks.
        }
    }

    private data class PersistedFixture(
        val provider: Provider,
        val base: Path,
        val left: Path,
        val right: Path,
        val expected: Map<String, String>,
        val expectedLeft: Map<String, String> = expected,
        val expectedRight: Map<String, String> = expected,
        val mode: SyncMode? = null,
        val taskId: String? = null
    )

    private data class Progress(
        val status: SyncStatus,
        val completed: Int,
        val total: Int,
        val bytes: Long,
        val totalBytes: Long
    )

    private class RecordingCallbacks : SyncCallbacks {
        val progress = mutableListOf<Progress>()
        val checkpoints = mutableListOf<Map<String, SyncEntry>>()
        var onProgressAction: ((SyncStatus, Int, Int, Long, Long) -> Unit)? = null
        var onCheckCancelledAction: (() -> Unit)? = null

        override fun checkCancelled() = onCheckCancelledAction?.invoke() ?: Unit

        override fun onProgress(
            status: SyncStatus, completed: Int, total: Int, bytes: Long, totalBytes: Long
        ) {
            progress += Progress(status, completed, total, bytes, totalBytes)
            onProgressAction?.invoke(status, completed, total, bytes, totalBytes)
        }

        override fun onOperation(operation: SyncOperation) = Unit
        override fun onCheckpoint(baseline: Map<String, SyncEntry>) {
            checkpoints += baseline.toMap()
        }
    }

    companion object {
        private const val DEFAULT_HOST = "10.0.2.2"
        private const val SYNC_USER = "sync-test"
        private const val DELETE_REVIEW_FILE_COUNT = 10
        private const val LARGE_FILE_BYTES = 256 * 1024
        private const val IO_BUFFER_SIZE = 16 * 1024
        private const val RECOVERY_PREFIX = ".materialfiles-sync-"
        private const val BACKGROUND_WAIT_MILLIS = 180_000L
        private const val MANUAL_WAIT_MILLIS = 120_000L

    }
}
