package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.Toolbar
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.ReadableByteChannel
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import java8.nio.file.AccessDeniedException
import java8.nio.file.LinkOption
import java8.nio.file.FileSystem
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.FileSystemNotFoundException
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import java8.nio.file.attribute.BasicFileAttributeView
import java8.nio.file.attribute.BasicFileAttributes
import java8.nio.file.attribute.FileTime
import java8.nio.file.spi.FileSystemProvider
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.R
import me.zhanghai.android.files.filelist.FileItemSet
import me.zhanghai.android.files.filelist.FileListSavedState
import me.zhanghai.android.files.filelist.FilePaneStateStore
import me.zhanghai.android.files.filelist.TrailData
import me.zhanghai.android.files.filelist.VaultReopenLocation
import me.zhanghai.android.files.filelist.afterVaultLock
import me.zhanghai.android.files.provider.common.FileChangeNotifications
import me.zhanghai.android.files.provider.common.ForeignCopyMove
import me.zhanghai.android.files.provider.common.ProgressCopyOption
import me.zhanghai.android.files.provider.common.moveTo
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.solidexplorer.SolidExplorerFolder
import me.zhanghai.android.files.solidexplorer.SolidExplorerWriteSettings
import me.zhanghai.android.files.solidexplorer.SolidExplorerWritesDisabledException
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultCreator
import org.deltavault.core.VaultSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.TimeUnit

private const val SAMPLE_SEC_KEY_NAME = "cH09dxvNAvxFA47kTOJyGG8nloU"
private const val SAMPLE_SEC_FILE_NAME = "uPM9LnKIYqUNZDwhrQZl53NBOQ_2Na6w"
private const val SAMPLE_SEC_KEY_BYTES =
    "b6f7da809b5e8c331cbe4cc2c0258499647558088413189c912dd76764044f076dd65415"
private const val SAMPLE_SEC_FILE_BYTES =
    "b6f7da809b5e8c331cbe4cc2c02584995de64e2513a197a6ef857053502e08f51ab44d28558b3a2a8ac59f9f37836365"

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorFileSystemTest {
    @Test
    fun fullScreenVaultEditorAcceptsImeInputAndKeepsEditingAfterSave() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        val sessions = CryptomatorSessions.forApplication(application)
        val fixture = Fixture()
        try {
            val file = fixture.mount(sessions).resolve("private-notes.md")
            write(file, "vault text".toByteArray(StandardCharsets.UTF_8))
            val intent = VaultTextEditorActivity.createIntent(application, file)
            Robolectric.buildActivity(VaultTextEditorActivity::class.java, intent).setup()
                .use { controller ->
                    val activity = controller.get()
                    val editor = activity.findViewById<EditText>(R.id.textEdit)
                    val toolbar = activity.findViewById<Toolbar>(R.id.toolbar)
                    await { editor.isEnabled && editor.text.toString() == "vault text" }
                    assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    assertEquals(0, activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                    assertTrue(editor.inputType and android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
                    assertFalse(editor.isSaveEnabled)

                    val save = checkNotNull(toolbar.menu.findItem(R.id.action_save))
                    assertFalse(save.isEnabled)
                    for (suffix in listOf(" 日本語", "\n次の行")) {
                        val expected = editor.text.toString() + suffix
                        assertTrue(editor.requestFocus())
                        editor.setSelection(editor.length())
                        val input = checkNotNull(editor.onCreateInputConnection(EditorInfo()))
                        assertTrue(input.commitText(suffix, 1))
                        assertEquals(expected, editor.text.toString())
                        assertTrue(save.isEnabled)
                        assertTrue(toolbar.menu.performIdentifierAction(R.id.action_save, 0))
                        await { read(file).toString(StandardCharsets.UTF_8) == expected && editor.isEnabled }
                        assertFalse(save.isEnabled)
                        assertFalse(activity.isFinishing)
                    }
                    editor.append(" unsaved")
                    fixture.revoke()
                    await { activity.isFinishing && editor.length() == 0 }
                }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun vaultEditorKeepsDraftAcrossRecreationAndConfirmsBackAndUpBeforeClosing() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        val fixture = Fixture()
        try {
            val file = fixture.mount(CryptomatorSessions.forApplication(application)).resolve("draft.txt")
            write(file, "original".toByteArray(StandardCharsets.UTF_8))
            val intent = VaultTextEditorActivity.createIntent(application, file)
            Robolectric.buildActivity(VaultTextEditorActivity::class.java, intent).setup()
                .use { controller ->
                    val initialEditor = controller.get().findViewById<EditText>(R.id.textEdit)
                    await { initialEditor.isEnabled && initialEditor.text.toString() == "original" }
                    initialEditor.append(" draft")
                    controller.recreate()
                    val activity = controller.get()
                    val editor = activity.findViewById<EditText>(R.id.textEdit)
                    await { editor.isEnabled && editor.text.toString() == "original draft" }

                    activity.onBackPressedDispatcher.onBackPressed()
                    val backDialog = ShadowDialog.getLatestDialog() as AlertDialog
                    assertTrue(backDialog.isShowing)
                    backDialog.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                    assertFalse(activity.isFinishing)
                    assertEquals("original draft", editor.text.toString())
                    assertEquals("original", read(file).toString(StandardCharsets.UTF_8))

                    assertTrue(activity.onSupportNavigateUp())
                    val upDialog = ShadowDialog.getLatestDialog() as AlertDialog
                    assertTrue(upDialog.isShowing)
                    assertFalse(activity.isFinishing)
                    upDialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                    await { activity.isFinishing }
                    assertEquals("original", read(file).toString(StandardCharsets.UTF_8))
                }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun vaultEditorSaveAndCloseWaitsForSuccessfulWriteAndPreservesDraftOnConflict() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }.set(null, application)
        val fixture = Fixture()
        try {
            val root = fixture.mount(CryptomatorSessions.forApplication(application))
            for (conflict in listOf(false, true)) {
                val file = root.resolve(if (conflict) "conflict.txt" else "save-and-close.txt")
                write(file, "original".toByteArray(StandardCharsets.UTF_8))
                val intent = VaultTextEditorActivity.createIntent(application, file)
                Robolectric.buildActivity(VaultTextEditorActivity::class.java, intent).setup()
                    .use { controller ->
                        val activity = controller.get()
                        val editor = activity.findViewById<EditText>(R.id.textEdit)
                        await { editor.isEnabled && editor.text.toString() == "original" }
                        editor.append(" draft")
                        if (conflict) {
                            val current = CryptomatorFileSystemProvider.readVaultFile(file)
                            current.use {
                                CryptomatorFileSystemProvider.overwriteVaultFile(
                                    file, "other edit".toByteArray(StandardCharsets.UTF_8), it.etag
                                )
                            }
                        }

                        activity.onBackPressedDispatcher.onBackPressed()
                        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                        val saveAndClose = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        assertEquals(activity.getString(R.string.text_editor_save_and_close), saveAndClose.text)
                        saveAndClose.performClick()
                        if (conflict) {
                            shadowOf(Looper.getMainLooper()).idle()
                            await { editor.isEnabled }
                            assertFalse(activity.isFinishing)
                            assertEquals("original draft", editor.text.toString())
                            assertEquals("other edit", read(file).toString(StandardCharsets.UTF_8))
                            activity.onBackPressedDispatcher.onBackPressed()
                            assertTrue(ShadowDialog.getLatestDialog().isShowing)
                        } else {
                            await { activity.isFinishing }
                            assertEquals("original draft", read(file).toString(StandardCharsets.UTF_8))
                        }
                    }
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun persistedVaultTrailsRequireEachVaultKeyAndStayBoundToTheirPane() {
        TestFileSystemProvider.install()
        val disk = temporaryFolder.newFolder()
        val sessionId = FilePaneStateStore.newSessionId()
        val password = "vault resume fixture password".toCharArray()
        val wrongPassword = "wrong password".toCharArray()

        fun persistentTree(): LocalStore.DocumentTree = object : LocalStore.DocumentTree by MemoryDocuments().view() {
            override fun close() = Unit
        }

        fun owner() = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        try {
            for ((index, solidOutside) in listOf(false, true).withIndex()) {
                val physical = LinuxFileSystemProvider.getPath(
                    URI.create(if (solidOutside) "file:///outer.sec" else "file:///outer-vault")
                )
                val nestedName = if (solidOutside) "private-cryptomator-vault" else "private-solid-folder.sec"
                val cryptomator = persistentTree()
                val solid = persistentTree()
                VaultCreator.create(LocalStore(cryptomator), password).close()
                SolidExplorerFolder.create(solid, password, enabledSolidExplorerWrites()).close()

                fun open(owner: CryptomatorSessions, path: Path, isSolid: Boolean): Path {
                    val entry = if (isSolid) {
                        owner.createSolid(path, SolidExplorerFolder.unlock(solid, password), 60)
                    } else {
                        val storage = LocalStore(cryptomator)
                        owner.create(path, VaultSession.unlock(storage, password), storage, 60, null)
                    }
                    return CryptomatorFileSystemProvider.mount(path, checkNotNull(entry))
                }

                val firstProcess = owner()
                val secondProcess = owner()
                val pane = index.toLong() * 2
                val expected = listOf("private-directory/作業中", "private-directory/別ペイン")
                try {
                    val outer = open(firstProcess, physical, solidOutside)
                    val inner = open(firstProcess, outer.resolve(nestedName), !solidOutside)
                    val store = FilePaneStateStore(disk)
                    for ((offset, relative) in expected.withIndex()) {
                        val directory = inner.resolve(relative)
                        val sealed = checkNotNull(VaultPaneResume(sessionId, pane + offset).seal(directory))
                        store.writeVaultResume(sessionId, pane + offset, sealed)
                        store.writePaneState(sessionId, pane + offset, FileListSavedState(
                            TrailData.of(directory), true, "private-search", true, "private-search",
                            FileItemSet(), true, true
                        ))
                    }
                    firstProcess.onScreenOff()
                    val freshStore = FilePaneStateStore(disk)
                    val saved = checkNotNull(freshStore.readVaultResume(sessionId, pane))
                    assertNull(VaultPaneResume(sessionId, pane).open(outer, saved))
                    assertThrows(IOException::class.java) { SolidExplorerFolder.unlock(solid, wrongPassword) }
                    assertThrows(IOException::class.java) { VaultSession.unlock(LocalStore(cryptomator), wrongPassword) }

                    val reopenedOuter = open(secondProcess, physical, solidOutside)
                    val reopenedInner = open(secondProcess, reopenedOuter.resolve(nestedName), !solidOutside)
                    for ((offset, relative) in expected.withIndex()) {
                        val paneId = pane + offset
                        val sealed = checkNotNull(freshStore.readVaultResume(sessionId, paneId))
                        val codec = VaultPaneResume(sessionId, paneId)
                        assertEquals(physical, freshStore.readPaneState(sessionId, paneId)?.trailData?.currentPath)
                        assertNull(codec.open(reopenedInner, sealed))
                        assertNull(VaultPaneResume(sessionId, paneId + 4).open(reopenedOuter, sealed))
                        val damaged = sealed.clone()
                        damaged[damaged.lastIndex] = (damaged.last().toInt() xor 1).toByte()
                        assertNull(codec.open(reopenedOuter, damaged))

                        val outerLayer = checkNotNull(codec.open(reopenedOuter, sealed))
                        assertEquals(nestedName, outerLayer.directory)
                        val child = checkNotNull(outerLayer.encryptedChild)
                        assertFalse(contains(child, relative.toByteArray(Charsets.UTF_8)))
                        assertNull(codec.open(reopenedOuter, child))
                        assertEquals(relative, codec.open(reopenedInner, child)?.directory)
                    }
                } finally {
                    firstProcess.revokeAll(false)
                    secondProcess.revokeAll(false)
                }
            }
            for (file in disk.walkTopDown().filter { it.isFile }) {
                val bytes = file.readBytes()
                for (value in listOf("private-directory", "private-search", "private-solid-folder", "private-cryptomator")) {
                    assertFalse(contains(bytes, value.toByteArray(Charsets.UTF_8)))
                    assertFalse(contains(bytes, value.toByteArray(Charsets.UTF_16LE)))
                }
            }
        } finally {
            password.fill('\u0000')
            wrongPassword.fill('\u0000')
        }
    }

    @Test
    fun lockedPaneKeepsItsOwnNestedDirectoryInMemoryAcrossMounts() {
        val owner = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        val physicalRoot = LinuxFileSystemProvider.getPath(URI.create("file:///outer"))
        fun openOuter(): Pair<CryptomatorSessions.Entry, Path> {
            val entry = checkNotNull(owner.create(
                physicalRoot, mock(VaultSession::class.java), mock(LocalStore::class.java), 60, null
            ))
            return entry to CryptomatorFileSystemProvider.mount(physicalRoot, entry)
        }
        fun openInner(location: Path): Pair<CryptomatorSessions.Entry, Path> {
            val entry = checkNotNull(owner.createSolid(location, mock(SolidExplorerFolder::class.java), 60))
            return entry to CryptomatorFileSystemProvider.mount(location, entry)
        }
        fun state(path: Path) = FileListSavedState(
            TrailData.of(path), true, "sensitive search", true, "sensitive search", FileItemSet(), true, true
        )

        try {
            val (outerEntry, outer) = openOuter()
            val innerLocation = outer.resolve("nested/private.sec")
            val (innerEntry, inner) = openInner(innerLocation)
            val first = state(inner.resolve("deep/first"))
            val second = state(inner.resolve("deep/second"))
            val onExit = checkNotNull(VaultReopenLocation.capture(first.trailData.currentPath, null, outerEntry))
            assertEquals(physicalRoot, onExit.root)

            owner.revoke(innerEntry, true)
            val firstWaitsForInner = checkNotNull(first.afterVaultLock())
            assertEquals(innerLocation, firstWaitsForInner.trailData.currentPath)
            assertEquals("", firstWaitsForInner.searchQuery)
            val secondWaitsForInner = checkNotNull(second.afterVaultLock())
            owner.onScreenOff()
            val firstWaitsForOuter = checkNotNull(firstWaitsForInner.afterVaultLock())
            val secondWaitsForOuter = checkNotNull(secondWaitsForInner.afterVaultLock())
            assertEquals(physicalRoot, firstWaitsForOuter.trailData.currentPath)
            assertEquals(CryptomatorSessions.LockReason.SCREEN_OFF, firstWaitsForOuter.vaultLockReason)

            val serialized = Parcel.obtain()
            try {
                firstWaitsForOuter.writeToParcel(serialized, 0)
                assertFalse(contains(serialized.marshall(), "deep/first".toByteArray(Charsets.UTF_16LE)))
            } finally {
                serialized.recycle()
            }
            val (_, reopenedOuter) = openOuter()
            val nextLocation = reopenedOuter.resolve("nested/private.sec")
            assertEquals(nextLocation, onExit.directoryIn(reopenedOuter))
            val (_, reopenedInner) = openInner(nextLocation)
            for ((saved, expected) in listOf(firstWaitsForOuter to "first", secondWaitsForOuter to "second")) {
                val pending = checkNotNull(saved.vaultReopenLocation)
                assertEquals(nextLocation, pending.directoryIn(reopenedOuter))
                val next = checkNotNull(pending.afterOpening(nextLocation))
                assertEquals(reopenedInner.resolve("deep/$expected"), next.directoryIn(reopenedInner))
                assertEquals(null, next.afterOpening(reopenedInner))
            }
        } finally {
            owner.revokeAll(false)
        }
    }

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun solidExplorerWritesRequirePersistedOptInAndStopWhenDisabled() {
        val settingFile = temporaryFolder.root.resolve("solid-explorer-write")
        val permission = SolidExplorerWriteSettings(settingFile)
        val backing = MemoryDocuments()
        val setupTree = object : LocalStore.DocumentTree by backing.view() {
            override fun close() = Unit
        }
        val password = "write permission fixture".toCharArray()
        assertFalse(permission.isAllowed)
        assertThrows(SolidExplorerWritesDisabledException::class.java) {
            SolidExplorerFolder.create(setupTree, password, permission)
        }
        assertTrue(setupTree.children(setupTree.rootId()).isEmpty())
        permission.setAllowed(true)
        SolidExplorerFolder.create(setupTree, password, permission).close()
        assertTrue(SolidExplorerWriteSettings(settingFile).isAllowed)
        permission.setAllowed(false)
        assertFalse(SolidExplorerWriteSettings(settingFile).isAllowed)

        val folder = SolidExplorerFolder.unlock(backing.view(), password, permission)
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///write-permission.sec"))
        val sessions = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        val entry = checkNotNull(sessions.createSolid(physical, folder, 60))
        try {
            val root = CryptomatorFileSystemProvider.mount(physical, entry)
            val target = root.resolve("file.txt")
            val directory = root.resolve("directory")
            assertTrue(root.supportsSolidExplorerWrites)
            assertTrue(root.fileSystem.isReadOnly)
            assertThrows(AccessDeniedException::class.java) {
                CryptomatorFileSystemProvider.createDirectory(directory)
            }
            assertThrows(AccessDeniedException::class.java) {
                CryptomatorFileSystemProvider.copyFrom(target, ByteArrayInputStream(byteArrayOf(1)), 1, false, 0, null)
            }
            assertTrue(folder.list().isEmpty())

            permission.setAllowed(true)
            assertFalse(root.fileSystem.isReadOnly)
            CryptomatorFileSystemProvider.createDirectory(directory)
            write(target, byteArrayOf(2))

            val pending = CryptomatorFileSystemProvider.newOutputStream(root.resolve("pending.txt"))
            pending.write(3)
            permission.setAllowed(false)
            assertThrows(SolidExplorerWritesDisabledException::class.java) { pending.close() }
            assertTrue(root.fileSystem.isReadOnly)

            permission.setAllowed(true)
            val stream = object : ByteArrayInputStream(ByteArray(16_384)) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    permission.setAllowed(false)
                    return super.read(bytes, offset, length)
                }
            }
            assertThrows(SolidExplorerWritesDisabledException::class.java) {
                CryptomatorFileSystemProvider.copyFrom(root.resolve("stream.txt"), stream, 16_384, false, 0, null)
            }
            assertArrayEquals(byteArrayOf(2), read(target))
            assertEquals(setOf("directory", "file.txt"), folder.list().map { it.name }.toSet())
            val raw = backing.view()
            assertEquals(3, raw.children(raw.rootId()).size)
        } finally {
            sessions.revoke(entry, true)
            password.fill('\u0000')
        }
    }

    private fun enabledSolidExplorerWrites() =
        SolidExplorerWriteSettings(temporaryFolder.newFile()).apply { setAllowed(true) }

    @Test
    fun solidExplorerListUsesOneEnumerationAndDoesNotReadFilePayloads() {
        val modifiedMillis = 1_693_587_605_000L
        val documents = MemoryDocuments(modifiedMillis).view()
        val backing = object : LocalStore.DocumentTree by documents {
            var enumerations = 0
            var openedReaders = 0
            var storageChanged = false

            override fun children(id: String): List<LocalStore.Document> {
                if (storageChanged) throw org.mockito.Mockito.mock(LocalDocumentTree.IdentityChangedException::class.java)
                enumerations++
                return documents.children(id)
            }

            override fun openReader(id: String): RemoteStore.Reader {
                openedReaders++
                return documents.openReader(id)
            }

            override fun write(id: String, ciphertext: ReadableByteChannel, size: Long) {
                documents.write(id, ciphertext, size)
            }
        }
        val password = "test solid directory performance".toCharArray()
        val folder = SolidExplorerFolder.create(backing, password, enabledSolidExplorerWrites())
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///fast-list.sec"))
        val sessions = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        val entry = checkNotNull(sessions.createSolid(physical, folder, 60))
        try {
            val root = CryptomatorFileSystemProvider.mount(physical, entry)
            for (size in 1..12) {
                val bytes = ByteArray(size)
                CryptomatorFileSystemProvider.copyFrom(
                    root.resolve("item-$size.txt"), ByteArrayInputStream(bytes), size.toLong(), false, 0, null
                )
            }
            backing.enumerations = 0
            backing.openedReaders = 0
            val sizes = mutableListOf<Long>()
            CryptomatorFileSystemProvider.visitFileList(root) { _, attrs, isNestedVault ->
                assertFalse(isNestedVault)
                assertEquals(modifiedMillis, attrs.lastModifiedTime().toMillis())
                sizes += attrs.size()
            }
            assertEquals((1L..12L).toList(), sizes.sorted())
            assertEquals(1, backing.enumerations)
            assertEquals(0, backing.openedReaders)
            val item = root.resolve("item-1.txt")
            assertEquals(modifiedMillis, item.readAttributes(BasicFileAttributes::class.java)
                .lastModifiedTime().toMillis())
            backing.storageChanged = true
            assertThrows(LocalDocumentTree.IdentityChangedException::class.java) {
                CryptomatorFileSystemProvider.visitFileList(root) { _, _, _ -> }
            }
            assertTrue(root.isLockedCryptomatorPath)
            assertEquals(physical to CryptomatorSessions.LockReason.STORAGE_CHANGED, root.vaultLockNotice())
        } finally {
            sessions.revoke(entry, true)
            password.fill('\u0000')
        }
    }

    @Test
    fun mountedSolidExplorerEncryptsCopiesAndRevokesTheSamePathOnLock() {
        val backing = MemoryDocuments().view()
        val password = "testing one solid container".toCharArray()
        val folder = SolidExplorerFolder.create(backing, password, enabledSolidExplorerWrites())
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///solid-folder.sec"))
        val sessions = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        val entry = checkNotNull(sessions.createSolid(physical, folder, 60))
        try {
            val root = CryptomatorFileSystemProvider.mount(physical, entry)
            val target = root.resolve("notes.txt")
            val original = ByteArray(196_735) { (it % 131).toByte() }
            CryptomatorFileSystemProvider.copyFrom(
                target, ByteArrayInputStream(original), original.size.toLong(), false, 0, null
            )
            val raw = backing.children(backing.rootId())
            assertEquals(2, raw.size)
            assertTrue(raw.none { it.name in setOf(".key", "notes.txt") })
            val stored = raw.map { document -> backing.openReader(document.id).use { it.size() } }
            assertEquals(listOf(36L, original.size.toLong() + 36), stored.sorted())
            assertArrayEquals(original, read(target))
            assertThrows(FileAlreadyExistsException::class.java) {
                CryptomatorFileSystemProvider.copyFrom(
                    target, ByteArrayInputStream(byteArrayOf(0)), 1, true, 0, null
                )
            }
            assertArrayEquals(original, read(target))
            assertThrows(IOException::class.java) {
                CryptomatorFileSystemProvider.copyFrom(
                    root.resolve("short.txt"), ByteArrayInputStream(byteArrayOf(0)), 2000, false, 0, null
                )
            }
            assertEquals(2, backing.children(backing.rootId()).size)
            CryptomatorFileSystemProvider.openMountedReader(target).use { reader ->
                sessions.lockAll()
                assertTrue(root.isLockedCryptomatorPath)
                assertEquals(physical, root.lockedVaultLocation)
                assertThrows(IOException::class.java) { reader.readFully(0, ByteArray(1), 0, 1) }
            }
        } finally {
            sessions.revoke(entry, true)
            password.fill('\u0000')
        }
    }

    @Test
    fun solidExplorerFolderInsideCryptomatorUsesScopedReadOnlyStorage() {
        val modifiedMillis = 1_693_587_605_000L
        val fixture = Fixture(modifiedMillis)
        try {
            val root = fixture.mount()
            val secPath = root.resolve("sample.sec")
            CryptomatorFileSystemProvider.createDirectory(secPath)
            write(secPath.resolve(SAMPLE_SEC_KEY_NAME), hex(SAMPLE_SEC_KEY_BYTES))
            write(secPath.resolve(SAMPLE_SEC_FILE_NAME), hex(SAMPLE_SEC_FILE_BYTES))

            val session = fixture.entry.session
            val directory = session.list("").single { it.name == "sample.sec" }
            val tree = cryptomatorFolderStorage(secPath as CryptomatorPath)
            val nodeTree = cryptomatorFolderStorage(session, directory)
            val folder = me.zhanghai.android.files.solidexplorer.SolidExplorerFolder.unlock(
                tree, "test".toCharArray()
            )
            try {
                val entry = folder.list().single()
                assertEquals("test.txt", entry.name)
                assertEquals(modifiedMillis, entry.document.lastModifiedMillis)
                assertEquals("testtesttest", folder.readFile(entry, 12).toString(Charsets.UTF_8))
                val reader = folder.openReader(entry)
                try {
                    assertEquals(12L, reader.size())
                    val range = ByteArray(7)
                    reader.readFully(3, range, 1, 5)
                    assertEquals("ttest", String(range, 1, 5, Charsets.UTF_8))
                    assertEquals(setOf(SAMPLE_SEC_KEY_NAME, SAMPLE_SEC_FILE_NAME),
                        nodeTree.children(nodeTree.rootId()).map { it.name }.toSet())

                    assertThrows(IOException::class.java) {
                        tree.create(tree.rootId(), "not-allowed", false)
                    }
                    val fileDocument = tree.children(tree.rootId()).single { it.name != SAMPLE_SEC_KEY_NAME }
                    assertThrows(IOException::class.java) {
                        tree.write(fileDocument.id, byteArrayOf(1))
                    }

                    // The dialog's child storage scope and any open preview reader must stop on parent lock.
                    fixture.revoke()
                    assertThrows(IOException::class.java) { tree.children(tree.rootId()) }
                    assertThrows(IOException::class.java) { nodeTree.children(nodeTree.rootId()) }
                    assertThrows(IOException::class.java) { folder.list() }
                    assertThrows(IOException::class.java) { reader.readFully(0, ByteArray(1), 0, 1) }
                } finally {
                    reader.close()
                }
            } finally {
                folder.close()
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun solidExplorerMetadataAndTextWorkWithNonSeekableCryptomatorStorage() {
        val backing = MemoryDocuments()
        val rawTree = NonSeekableTree(backing.view())
        val password = "nonseekable outer passphrase".toCharArray()
        val session = VaultCreator.create(LocalStore(rawTree), password)
        try {
            val directory = session.createDirectoryNode("", "sample.sec")
            session.writeNew(directory.directoryId, SAMPLE_SEC_KEY_NAME, hex(SAMPLE_SEC_KEY_BYTES))
            session.writeNew(directory.directoryId, SAMPLE_SEC_FILE_NAME, hex(SAMPLE_SEC_FILE_BYTES))

            val rawFile = rawTree.children(rawTree.rootId()).first { !it.directory }
            rawTree.read(rawFile.id).use { assertTrue(it.read() >= 0) }
            assertThrows(IOException::class.java) { rawTree.openReader(rawFile.id) }

            val scopedTree = cryptomatorFolderStorage(session, directory)
            me.zhanghai.android.files.solidexplorer.SolidExplorerFolder.unlock(
                scopedTree, "test".toCharArray()
            ).use { folder ->
                val entry = folder.list().single()
                assertEquals("test.txt", entry.name)
                assertEquals("testtesttest", folder.readFile(entry, 12).toString(Charsets.UTF_8))
                folder.openReader(entry).use { reader ->
                    val text = ByteArray(reader.size().toInt())
                    reader.readFully(0, text, 0, text.size)
                    assertEquals("testtesttest", String(text, Charsets.UTF_8))
                }
            }
        } finally {
            session.close()
            password.fill('\u0000')
        }
    }

    @Test
    fun cryptomatorVaultInsideSolidExplorerFolderUnlocksAndReadsNestedFile() {
        for (supportsSeekableReads in listOf(true, false)) {
            verifyCryptomatorVaultInsideSolidExplorerFolder(supportsSeekableReads)
        }
    }

    private fun verifyCryptomatorVaultInsideSolidExplorerFolder(supportsSeekableReads: Boolean) {
        val password = "nested vault passphrase".toCharArray()
        val backing = MemoryDocuments()
        val rawTree = backing.view()
        val rawStore = LocalStore(rawTree)
        val nestedSession = VaultCreator.create(rawStore, password)
        val content = "inside the nested vault".toByteArray(Charsets.UTF_8)
        val secTree = MemorySolidTree("outer folder password".toCharArray(), supportsSeekableReads)
        try {
            val innerDirectory = nestedSession.createDirectoryNode("", "nested")
            nestedSession.writeNew(innerDirectory.directoryId, "inside.txt", content)
            val outerRoot = secTree.create(secTree.rootId(), "vault", true)
            copyEncryptedTree(rawTree, rawTree.rootId(), secTree, outerRoot.id)
            nestedSession.close()

            val encryptedMetadata = secTree.children(secTree.rootId()).single { !it.directory }
            secTree.read(encryptedMetadata.id).use { assertTrue(it.read() >= 0) }
            if (supportsSeekableReads) {
                secTree.openReader(encryptedMetadata.id).close()
            } else {
                assertThrows(IOException::class.java) { secTree.openReader(encryptedMetadata.id) }
            }

            me.zhanghai.android.files.solidexplorer.SolidExplorerFolder.unlock(
                secTree, "outer folder password".toCharArray()
            ).use { solidFolder ->
                val rootEntry = solidFolder.list().single()
                val failedAttemptStore = SolidExplorerVaultStore(solidFolder, rootEntry)
                try {
                    assertThrows(IOException::class.java) {
                        VaultSession.unlock(failedAttemptStore, "wrong inner password".toCharArray())
                    }
                } finally {
                    failedAttemptStore.close()
                }
                assertEquals("vault", solidFolder.list().single().name)

                val remoteStore = SolidExplorerVaultStore(solidFolder, rootEntry)
                try {
                    assertThrows(IOException::class.java) {
                        remoteStore.put("d/forbidden", byteArrayOf(1), null, true)
                    }
                    val opened = VaultSession.unlock(remoteStore, password.clone())
                    try {
                        val directory = opened.list("").single()
                        assertEquals("nested", directory.name)
                        val node = opened.list(directory.directoryId).single()
                        assertEquals("inside.txt", node.name)
                        opened.read(node).use { assertArrayEquals(content, it.bytes) }
                        opened.openNestedReader(node).use { reader ->
                            assertEquals(content.size.toLong(), reader.size())
                            val range = ByteArray(9)
                            reader.readFully(4, range, 2, range.size - 2)
                            assertEquals(content.copyOfRange(4, 11).toString(Charsets.UTF_8),
                                String(range, 2, range.size - 2, Charsets.UTF_8))
                        }
                    } finally {
                        opened.close()
                    }
                    // Closing the inner session must not close the containing Solid Explorer folder.
                    assertEquals("vault", solidFolder.list().single().name)
                } finally {
                    remoteStore.close()
                }
            }
        } finally {
            // VaultSession.close() owns and closes the raw store, including this tree.
            nestedSession.close()
            password.fill('\u0000')
        }
    }

    @Test
    fun foreignMoveNotifiesTheRemovedSourceAndPublishedTarget() {
        TestFileSystemProvider.install()
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt")
            .getDeclaredField("application").apply { isAccessible = true }
            .set(null, application)
        shadowOf(application).grantPermissions(
            "me.zhanghai.android.files.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        )
        val fixture = Fixture()
        val content = "move content".toByteArray()
        val sourceProvider = mock(FileSystemProvider::class.java)
        val sourceFileSystem = mock(FileSystem::class.java).also {
            `when`(it.provider()).thenReturn(sourceProvider)
        }
        val source = mock(Path::class.java).also {
            `when`(it.fileSystem).thenReturn(sourceFileSystem)
            `when`(it.toString()).thenReturn("/fixture/move.txt")
        }
        val sourceAttributes = mock(BasicFileAttributes::class.java).also {
            `when`(it.isRegularFile).thenReturn(true)
            `when`(it.size()).thenReturn(content.size.toLong())
            `when`(it.lastModifiedTime()).thenReturn(FileTime.fromMillis(0))
            `when`(it.lastAccessTime()).thenReturn(FileTime.fromMillis(0))
            `when`(it.creationTime()).thenReturn(FileTime.fromMillis(0))
        }
        doReturn(sourceAttributes).`when`(sourceProvider).readAttributes(
            source, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        doReturn(ByteArrayInputStream(content)).`when`(sourceProvider).newInputStream(
            source, LinkOption.NOFOLLOW_LINKS
        )
        val events = mutableListOf<Pair<Path, Boolean>>()
        val listener: (Path, Boolean) -> Unit = { path, isRemoved -> events += path to isRemoved }
        try {
            val root = fixture.mount()
            val target = root.resolve("moved.txt")
            FileChangeNotifications.addListener(listener)

            source.moveTo(target)
            shadowOf(Looper.getMainLooper()).idle()

            verify(sourceProvider).delete(source)
            assertArrayEquals(content, read(target))
            assertTrue(events.contains(source to true))
            assertTrue(events.contains(target to false))
        } finally {
            FileChangeNotifications.removeListener(listener)
            fixture.close()
        }
    }

    @Test
    fun copiesAndReplacesLargeFilesThroughBothCopyPaths() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val size = 17L * 1024 * 1024 + 123
            val source = root.resolve("video.mp4")
            var imported = 0L
            CryptomatorFileSystemProvider.copyFrom(
                source, PatternInputStream(size, 7), size, false, 0, { imported += it }
            )
            assertEquals(size, imported)
            assertPattern(source, size, 7)

            val foreignTarget = root.resolve("foreign-copy.mp4")
            var foreignCopied = 0L
            ForeignCopyMove.copy(source, foreignTarget, ProgressCopyOption(0) { foreignCopied += it })
            assertEquals(size, foreignCopied)
            assertPattern(foreignTarget, size, 7)

            val vaultTarget = root.resolve("vault-copy.mp4")
            var vaultCopied = 0L
            CryptomatorFileSystemProvider.copy(source, vaultTarget,
                ProgressCopyOption(0) { vaultCopied += it })
            assertEquals(size, vaultCopied)
            assertPattern(vaultTarget, size, 7)

            val replacementSize = size + 321
            CryptomatorFileSystemProvider.copyFrom(
                source, PatternInputStream(replacementSize, 19), replacementSize, true, 0, null
            )
            ForeignCopyMove.copy(source, foreignTarget, StandardCopyOption.REPLACE_EXISTING)
            CryptomatorFileSystemProvider.copy(source, vaultTarget, StandardCopyOption.REPLACE_EXISTING)
            assertPattern(foreignTarget, replacementSize, 19)
            assertPattern(vaultTarget, replacementSize, 19)

            // A later transfer failure preserves a large existing target and publishes no new file.
            val failedNew = root.resolve("cancelled.mp4")
            for (target in listOf(foreignTarget, failedNew)) {
                expectCopyFailure {
                    ForeignCopyMove.copy(source, target, StandardCopyOption.REPLACE_EXISTING,
                        ProgressCopyOption(0) { throw InterruptedIOException("Cancelled transfer") })
                }
                expectCopyFailure {
                    CryptomatorFileSystemProvider.copyFrom(
                        target, PatternInputStream(replacementSize, 31, 16L * 1024 * 1024 + 1),
                        replacementSize, true, 0, null
                    )
                }
            }
            assertPattern(foreignTarget, replacementSize, 19)
            assertMissing(failedNew)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun copiesFromVaultInBatchesToAnOrdinaryDestination() {
        val fixture = Fixture()
        try {
            val source = fixture.mount().resolve("export.bin")
            val bufferSize = 64 * 1024
            val content = ByteArray(2 * bufferSize + 123) { (it * 31).toByte() }
            CryptomatorFileSystemProvider.newOutputStream(source).use { it.write(content) }

            val provider = mock(FileSystemProvider::class.java)
            val fileSystem = mock(FileSystem::class.java).also {
                `when`(it.provider()).thenReturn(provider)
            }
            val target = mock(Path::class.java).also {
                `when`(it.fileSystem).thenReturn(fileSystem)
            }
            val writes = mutableListOf<Int>()
            val output = object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    writes += length
                    super.write(bytes, offset, length)
                }
            }
            doReturn(output).`when`(provider).newOutputStream(
                target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
            )
            doReturn(mock(BasicFileAttributeView::class.java)).`when`(provider)
                .getFileAttributeView(target, BasicFileAttributeView::class.java)
            var copied = 0L

            ForeignCopyMove.copy(source, target, StandardCopyOption.REPLACE_EXISTING,
                ProgressCopyOption(0) { copied += it })

            assertEquals(listOf(bufferSize, bufferSize, 123), writes)
            assertEquals(content.size.toLong(), copied)
            assertArrayEquals(content, output.toByteArray())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun rejectsChangedSourceSizesWithoutPublishing() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val existing = root.resolve("existing.txt")
            val original = "keep the original".toByteArray()
            CryptomatorFileSystemProvider.newOutputStream(existing).use { it.write(original) }
            val newTarget = root.resolve("new.txt")
            for (target in listOf(existing, newTarget)) {
                for (declaredSize in listOf(0L, 2L, 4L)) {
                    expectCopyFailure {
                        CryptomatorFileSystemProvider.copyFrom(
                            target, ByteArrayInputStream(byteArrayOf(1, 2, 3)), declaredSize, true, 0, null
                        )
                    }
                    assertArrayEquals(original, read(existing))
                    assertMissing(newTarget)
                }
            }
            val empty = root.resolve("empty.txt")
            CryptomatorFileSystemProvider.copyFrom(empty, ByteArrayInputStream(ByteArray(0)), 0, false, 0, null)
            assertArrayEquals(ByteArray(0), read(empty))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun requestedLockWaitsForEncryptedCopyToPublishBeforeUnmounting() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val destination = root.resolve("completed-before-lock.bin")
            val input = PatternInputStream(2L * 1024 * 1024, 7)
            val operation = fixture.sessions.beginFileOperation()
            try {
                CryptomatorFileSystemProvider.copyFrom(destination, input, input.length, false, 0, {
                    fixture.sessions.lockAll()
                    assertFalse(destination.isLockedCryptomatorPath)
                })
                assertTrue(fixture.sessions.isLockPending)
                assertEquals(input.length, input.position)
                assertPattern(destination, input.length, 7)
            } finally {
                operation.close()
            }
            assertTrue(destination.isLockedCryptomatorPath)
            assertFalse(fixture.sessions.hasUnlockedSessions())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun lockingVaultClosesCopySourceAndStopsTransfer() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val input = PatternInputStream(17L * 1024 * 1024, 3)
            expectCopyFailure {
                CryptomatorFileSystemProvider.copyFrom(root.resolve("interrupted.mp4"), input,
                    input.length, false, 0, { fixture.revoke() })
            }
            assertTrue(input.closed)
            assertTrue(input.position < input.length)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun foreignCopiesReplaceFilesAndDiscardFailedTransfers() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val source = root.resolve("source.txt")
            val target = root.resolve("target.txt")
            val replacement = "new contents".toByteArray()
            val original = "original contents".toByteArray()
            CryptomatorFileSystemProvider.newOutputStream(source).use { it.write(replacement) }
            CryptomatorFileSystemProvider.newOutputStream(target).use { it.write(original) }
            ForeignCopyMove.copy(source, target, StandardCopyOption.REPLACE_EXISTING)
            assertArrayEquals(replacement, read(target))

            CryptomatorFileSystemProvider.newOutputStream(target).use { it.write(original) }
            val failedNewTarget = root.resolve("failed-new.txt")
            for (destination in listOf(target, failedNewTarget)) {
                try {
                    ForeignCopyMove.copy(source, destination, StandardCopyOption.REPLACE_EXISTING,
                        ProgressCopyOption(0) { throw IOException("Simulated transfer failure") })
                    throw AssertionError("A failed transfer must not commit")
                } catch (_: IOException) {
                    // The target's pending encrypted write must be discarded.
                }
            }
            assertArrayEquals(original, read(target))
            try {
                CryptomatorFileSystemProvider.newInputStream(failedNewTarget).close()
                throw AssertionError("A failed import must not create a partial file")
            } catch (_: NoSuchFileException) {
                // The new target was never published.
            }
            original.fill(0)
            replacement.fill(0)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun renamesMountedEntryInItsOwnDirectoryWithoutOverwriting() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val folder = root.resolve("docs")
            CryptomatorFileSystemProvider.createDirectory(folder)
            val source = folder.resolve("notes.txt")
            val content = "first line\n次の行\n".toByteArray(StandardCharsets.UTF_8)
            write(source, content)

            val target = folder.resolve("記録.md")
            CryptomatorFileSystemProvider.renameVaultEntry(source, "記録.md")
            assertArrayEquals(content, read(target))
            assertThrows(NoSuchFileException::class.java) { read(source) }
            assertThrows(IOException::class.java) {
                CryptomatorFileSystemProvider.renameVaultEntry(target, "../escape.md")
            }

            val other = folder.resolve("existing.md")
            val otherContent = "existing content".toByteArray(StandardCharsets.UTF_8)
            write(other, otherContent)
            assertThrows(FileAlreadyExistsException::class.java) {
                CryptomatorFileSystemProvider.renameVaultEntry(target, "existing.md")
            }
            assertArrayEquals(content, read(target))
            assertArrayEquals(otherContent, read(other))

            val longName = "${"長".repeat(60)}.md"
            val shortened = folder.resolve(longName)
            CryptomatorFileSystemProvider.renameVaultEntry(target, longName)
            assertArrayEquals(content, read(shortened))
            assertThrows(NoSuchFileException::class.java) { read(target) }

            val renamedAgain = folder.resolve("final.md")
            CryptomatorFileSystemProvider.renameVaultEntry(shortened, "final.md")
            assertArrayEquals(content, read(renamedAgain))
            assertThrows(NoSuchFileException::class.java) { read(shortened) }

            fixture.revoke()
            assertThrows(IOException::class.java) {
                CryptomatorFileSystemProvider.renameVaultEntry(renamedAgain, "locked.md")
            }
        } finally {
            fixture.close()
        }
    }

    @Test
    fun supportsFilesystemOperationsAndWipesPlaintextAtUnmount() {
        val fixture = Fixture()
        try {
            val root = fixture.mount()
            val clearName = "sensitive-visible-name.txt"
            val uriFile = root.resolve(clearName)
            val uri = uriFile.toUri()
            assertFalse(uri.rawPath.contains(clearName))
            assertEquals(fixture.entryMountId(root), uri.rawAuthority)
            assertEquals(uriFile, CryptomatorFileSystemProvider.getPath(uri))

            val parcel = Parcel.obtain()
            try {
                (uriFile as CryptomatorPath).writeToParcel(parcel, 0)
                val parcelBytes = parcel.marshall()
                assertFalse(contains(parcelBytes, clearName.toByteArray(Charsets.UTF_16LE)))
                parcel.setDataPosition(0)
                assertEquals(uriFile, CryptomatorPath.CREATOR.createFromParcel(parcel))
            } finally {
                parcel.recycle()
            }

            val folder = root.resolve("folder")
            CryptomatorFileSystemProvider.createDirectory(folder)
            val file = folder.resolve("notes.txt")
            val original = "keep this tail".toByteArray(StandardCharsets.UTF_8)
            CryptomatorFileSystemProvider.newOutputStream(
                file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
            ).use { it.write(original) }

            val editChannel = CryptomatorFileSystemProvider.newByteChannel(
                file, setOf(StandardOpenOption.WRITE)
            )
            editChannel.write(ByteBuffer.wrap("R".toByteArray(StandardCharsets.UTF_8)))
            editChannel.close()
            assertArrayEquals("Reep this tail".toByteArray(StandardCharsets.UTF_8), read(file))

            var copiedSize = -1L
            val copiedFile = folder.resolve("copy.txt")
            CryptomatorFileSystemProvider.copy(
                file, copiedFile, LinkOption.NOFOLLOW_LINKS,
                ProgressCopyOption(0) { copiedSize = it }
            )
            assertArrayEquals(read(file), read(copiedFile))
            assertEquals("Reep this tail".length.toLong(), copiedSize)
            CryptomatorFileSystemProvider.copy(
                file, copiedFile, StandardCopyOption.REPLACE_EXISTING
            )

            try {
                CryptomatorFileSystemProvider.newByteChannel(
                    file, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                )
                throw AssertionError("CREATE_NEW must reject an existing decrypted file")
            } catch (_: FileAlreadyExistsException) {
                // Expected: the existing encrypted node remains untouched.
            }

            val staleRead = CryptomatorFileSystemProvider.readVaultFile(file)
            val staleEtag = staleRead.etag
            staleRead.close()
            val currentRead = CryptomatorFileSystemProvider.readVaultFile(file)
            try {
                val replacement = "replacement".toByteArray(StandardCharsets.UTF_8)
                CryptomatorFileSystemProvider.overwriteVaultFile(file, replacement, currentRead.etag)
                assertArrayEquals(replacement, read(file))
                try {
                    CryptomatorFileSystemProvider.overwriteVaultFile(file, original, staleEtag)
                    throw AssertionError("An overwrite with a stale ETag must fail")
                } catch (_: IOException) {
                    // Expected: conditional writes protect edits from lost updates.
                }
                replacement.fill(0)
            } finally {
                currentRead.close()
            }
            assertEquals("replacement".length.toLong(), file.readAttributes(java8.nio.file.attribute.BasicFileAttributes::class.java).size())
            original.fill(0)

            val incompleteFile = root.resolve("failed-import.txt")
            val output = CryptomatorFileSystemProvider.newOutputStream(
                incompleteFile, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE
            )
            val firstHalf = ByteArray(8 * 1024 * 1024) { 1 }
            val tooMuch = ByteArray(8 * 1024 * 1024 + 1) { 2 }
            try {
                output.write(firstHalf)
                try {
                    output.write(tooMuch)
                    throw AssertionError("An over-limit import must fail")
                } catch (_: IOException) {
                    // The output stream aborts the pending write instead of publishing a prefix.
                }
            } finally {
                firstHalf.fill(0)
                tooMuch.fill(0)
                output.close()
            }
            try {
                CryptomatorFileSystemProvider.newInputStream(incompleteFile).close()
                throw AssertionError("A failed import must not publish a partial file")
            } catch (_: NoSuchFileException) {
                // Expected: failed output was discarded.
            }

            val pendingFile = root.resolve("pending-plaintext.txt")
            val channel = CryptomatorFileSystemProvider.newByteChannel(
                pendingFile, setOf(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            )
            channel.write(ByteBuffer.wrap("plaintext awaiting commit".toByteArray()))
            val backingBuffer = channel.javaClass.getDeclaredField("bytes").apply { isAccessible = true }
                .get(channel) as ByteArray
            val activeRead = CryptomatorFileSystemProvider.readVaultFile(file)

            fixture.revoke()

            assertTrue(backingBuffer.all { it == 0.toByte() })
            assertTrue(activeRead.bytes.all { it == 0.toByte() })
            assertTrue(pendingFile.isLockedCryptomatorPath)
            assertEquals(fixture.physicalRoot, pendingFile.cryptomatorVaultRoot)
            try {
                CryptomatorFileSystemProvider.getPath(uri)
                throw AssertionError("A URI token from an unmounted unlock must not resolve")
            } catch (_: FileSystemNotFoundException) {
                // Expected: URI resolution never recreates or unlocks a vault.
            }
            try {
                channel.write(ByteBuffer.wrap(byteArrayOf(1)))
                throw AssertionError("A revoked write channel must reject further writes")
            } catch (_: java.nio.channels.ClosedChannelException) {
                // Expected: the mount revokes open writers before returning.
            }
        } finally {
            fixture.close()
        }
    }

    private fun read(path: Path): ByteArray = CryptomatorFileSystemProvider.newInputStream(path).use { it.readBytes() }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            shadowOf(Looper.getMainLooper()).idle()
            if (System.nanoTime() >= deadline) throw AssertionError("Condition was not met")
            Thread.sleep(10)
        }
    }

    private fun write(path: Path, bytes: ByteArray) {
        CryptomatorFileSystemProvider.newOutputStream(path).use { it.write(bytes) }
    }

    private fun hex(value: String): ByteArray = ByteArray(value.length / 2) {
        value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }

    private fun copyEncryptedTree(
        source: LocalStore.DocumentTree,
        sourceParentId: String,
        destination: MemorySolidTree,
        destinationParentId: String
    ) {
        for (document in source.children(sourceParentId)) {
            if (document.directory) {
                val directory = destination.create(destinationParentId, document.name, true)
                copyEncryptedTree(source, document.id, destination, directory.id)
            } else {
                val bytes = source.read(document.id).use { it.readBytes() }
                try {
                    destination.addFile(destinationParentId, document.name, bytes)
                } finally {
                    bytes.fill(0)
                }
            }
        }
    }

    private class NonSeekableTree(
        private val delegate: LocalStore.DocumentTree
    ) : LocalStore.DocumentTree by delegate {
        override fun openReader(id: String): RemoteStore.Reader =
            throw IOException("Seekable reads are not supported")
    }

    /** Builds an in-memory, legacy-name .sec tree around a real format-8 vault. */
    private class MemorySolidTree(
        password: CharArray,
        private val supportsSeekableReads: Boolean
    ) : LocalStore.DocumentTree {
        private data class Item(
            val id: String,
            val parentId: String?,
            val name: String,
            val directory: Boolean,
            var bytes: ByteArray = ByteArray(0)
        )

        private val lock = Any()
        private val salt = ByteArray(16) { it.toByte() }
        private val nameIv = ByteArray(16) { (0x30 + it).toByte() }
        private val key: ByteArray
        private val items = linkedMapOf("root" to Item("root", null, "", true))
        private var nextId = 0
        private var nextFileIv = 1
        private var closed = false

        init {
            val spec = PBEKeySpec(password, salt, 1024, 256)
            try {
                key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                    .generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
                password.fill('\u0000')
            }
            addRaw("root", encryptName(".key"), false, makeHeader(nameIv))
        }

        override fun rootId(): String = "root"

        override fun children(id: String): List<LocalStore.Document> = synchronized(lock) {
            ensureOpen()
            val parent = item(id)
            if (!parent.directory) throw IOException("Not a folder")
            items.values.filter { it.parentId == id }
                .map { LocalStore.Document(it.id, it.name, it.directory) }
        }

        override fun read(id: String): InputStream = synchronized(lock) {
            ensureOpen()
            val value = item(id)
            if (value.directory) throw IOException("Cannot read a folder")
            ByteArrayInputStream(value.bytes.clone())
        }

        override fun openReader(id: String): RemoteStore.Reader {
            if (!supportsSeekableReads) throw IOException("Seekable reads are not supported")
            val bytes = synchronized(lock) {
                ensureOpen()
                val value = item(id)
                if (value.directory) throw IOException("Cannot read a folder")
                value.bytes.clone()
            }
            return object : RemoteStore.Reader {
                private var readerClosed = false
                override fun size(): Long = bytes.size.toLong()
                override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
                    if (readerClosed) throw IOException("Reader closed")
                    RemoteStore.checkRange(bytes.size.toLong(), position, destination, offset, length)
                    System.arraycopy(bytes, position.toInt(), destination, offset, length)
                }
                override fun close() {
                    if (readerClosed) return
                    readerClosed = true
                    bytes.fill(0)
                }
            }
        }

        override fun write(id: String, ciphertext: ByteArray) = readOnly()
        override fun write(id: String, ciphertext: ReadableByteChannel, size: Long) = readOnly()

        override fun create(parentId: String, name: String, directory: Boolean): LocalStore.Document {
            if (!directory) throw IOException("Files must be added with ciphertext")
            val encoded = encryptName(name)
            return addRaw(parentId, encoded, true, ByteArray(0))
        }

        fun addFile(parentId: String, name: String, plaintext: ByteArray): LocalStore.Document {
            val encoded = encryptName(name)
            val iv = ByteArray(16).also {
                val counter = nextFileIv++
                it[12] = (counter ushr 24).toByte()
                it[13] = (counter ushr 16).toByte()
                it[14] = (counter ushr 8).toByte()
                it[15] = counter.toByte()
            }
            val header = makeHeader(iv)
            val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            }
            val encrypted = cipher.doFinal(plaintext)
            val bytes = header + encrypted
            try {
                return addRaw(parentId, encoded, false, bytes)
            } finally {
                iv.fill(0)
                header.fill(0)
                encrypted.fill(0)
                bytes.fill(0)
            }
        }

        override fun rename(id: String, newName: String): LocalStore.Document = readOnly()
        override fun delete(id: String) = readOnly()

        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                key.fill(0)
                items.values.forEach { it.bytes.fill(0) }
                items.clear()
            }
        }

        private fun addRaw(
            parentId: String,
            encodedName: String,
            directory: Boolean,
            bytes: ByteArray
        ): LocalStore.Document = synchronized(lock) {
            ensureOpen()
            val parent = item(parentId)
            if (!parent.directory) throw IOException("Not a folder")
            if (items.values.any { it.parentId == parentId && it.name == encodedName }) {
                throw IOException("Duplicate encrypted name")
            }
            val id = "solid-${++nextId}"
            val item = Item(id, parentId, encodedName, directory, bytes.clone())
            items[id] = item
            LocalStore.Document(id, encodedName, directory)
        }

        private fun encryptName(name: String): String {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(nameIv))
            }
            return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(cipher.doFinal(name.toByteArray(Charsets.UTF_8)))
        }

        private fun makeHeader(iv: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256").apply {
                init(SecretKeySpec(key, "HmacSHA256"))
                update("SE-check".toByteArray(Charsets.US_ASCII))
            }
            val check = mac.doFinal(iv).copyOf(4)
            return (salt + iv + check).also { check.fill(0) }
        }

        private fun item(id: String): Item = items[id] ?: throw IOException("Unknown document")
        private fun ensureOpen() { if (closed) throw IOException("Tree is closed") }
        private fun readOnly(): Nothing = throw IOException("Read-only")
    }

    private fun expectCopyFailure(copy: () -> Unit) {
        try {
            copy()
            throw AssertionError("A failed copy must not publish its contents")
        } catch (_: IOException) {
            // Expected: a failed source never reaches ciphertext publication.
        }
    }

    private fun assertMissing(path: Path) {
        try {
            CryptomatorFileSystemProvider.newInputStream(path).close()
            throw AssertionError("An incomplete copy must not create a destination")
        } catch (_: NoSuchFileException) {
            // Expected.
        }
    }

    private fun assertPattern(path: Path, size: Long, seed: Int) {
        CryptomatorFileSystemProvider.newInputStream(path).use { input ->
            val buffer = ByteArray(8192)
            var position = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                assertTrue((0 until count).all { buffer[it] == ((position + it + seed) % 251).toByte() })
                position += count
            }
            assertEquals(size, position)
            buffer.fill(0)
        }
    }

    private class PatternInputStream(
        val length: Long,
        private val seed: Int,
        private val failureAt: Long = Long.MAX_VALUE
    ) : InputStream() {
        var position = 0L
            private set
        var closed = false
            private set

        override fun read(): Int {
            if (closed) throw IOException("Source closed")
            if (position >= failureAt) throw IOException("Source read failed")
            return if (position == length) -1 else ((position++ + seed) % 251).toInt()
        }

        override fun read(destination: ByteArray, offset: Int, length: Int): Int {
            if (closed) throw IOException("Source closed")
            if (position >= failureAt) throw IOException("Source read failed")
            if (length == 0) return 0
            if (position == this.length) return -1
            val count = minOf(length.toLong(), this.length - position, failureAt - position).toInt()
            for (index in 0 until count) destination[offset + index] = ((position + index + seed) % 251).toByte()
            position += count
            return count
        }

        override fun close() { closed = true }
    }

    private fun contains(bytes: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        return (0..bytes.size - needle.size).any { start ->
            needle.indices.all { index -> bytes[start + index] == needle[index] }
        }
    }

    private class Fixture(lastModifiedMillis: Long? = null) {
        val physicalRoot: Path = LinuxFileSystemProvider.getPath(URI.create("file:///vault-root"))
        private val backing = MemoryDocuments(lastModifiedMillis)
        private val store = LocalStore(backing.view())
        private val password = "mount integration test passphrase".toCharArray()
        private val session: VaultSession = VaultCreator.create(store, password)
        val sessions = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        lateinit var entry: CryptomatorSessions.Entry
            private set
        private var mountedPath: Path? = null

        private var activeSessions = sessions

        fun mount(sessionOwner: CryptomatorSessions = sessions): Path {
            activeSessions = sessionOwner
            entry = sessionOwner.create(physicalRoot, session, store, 60) { revoked ->
                CryptomatorFileSystemProvider.unmount(revoked)
            }!!
            return CryptomatorFileSystemProvider.mount(physicalRoot, entry).also { mountedPath = it }
        }

        fun entryMountId(root: Path): String = root.toUri().rawAuthority

        fun revoke() {
            activeSessions.revoke(entry, true)
        }

        fun close() {
            if (::entry.isInitialized) activeSessions.revoke(entry, true)
            password.fill('\u0000')
        }
    }

    private class MemoryDocuments(private val lastModifiedMillis: Long? = null) {
        private data class Item(
            val id: String,
            val parentId: String?,
            var name: String,
            val directory: Boolean,
            var bytes: ByteArray = ByteArray(0)
        )

        private val lock = Any()
        private val items = mutableMapOf("root" to Item("root", null, "", true))
        private var nextId = 0
        private var closed = false

        fun view(): LocalStore.DocumentTree = object : LocalStore.DocumentTree {
            override fun rootId(): String = "root"

            override fun children(id: String): List<LocalStore.Document> = synchronized(lock) {
                ensureOpen()
                val parent = item(id)
                if (!parent.directory) throw IOException("Not a folder")
                items.values.filter { it.parentId == id }.map {
                    LocalStore.Document(it.id, it.name, it.directory, it.bytes.size.toLong(), lastModifiedMillis)
                }
            }

            override fun read(id: String): java.io.InputStream = synchronized(lock) {
                ensureOpen()
                val value = item(id)
                if (value.directory) throw IOException("Cannot read a folder")
                WipingInputStream(value.bytes.clone())
            }

            override fun openReader(id: String): RemoteStore.Reader {
                val copy = synchronized(lock) {
                    ensureOpen()
                    val value = item(id)
                    if (value.directory) throw IOException("Cannot read a folder")
                    value.bytes.clone()
                }
                return object : RemoteStore.Reader {
                    private var readerClosed = false
                    override fun size(): Long = copy.size.toLong()
                    override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
                        if (readerClosed) throw IOException("Reader closed")
                        RemoteStore.checkRange(copy.size.toLong(), position, destination, offset, length)
                        System.arraycopy(copy, position.toInt(), destination, offset, length)
                    }
                    override fun close() {
                        if (readerClosed) return
                        readerClosed = true
                        copy.fill(0)
                    }
                }
            }

            override fun write(id: String, ciphertext: ByteArray) = synchronized(lock) {
                ensureOpen()
                val value = item(id)
                if (value.directory) throw IOException("Cannot write a folder")
                value.bytes.fill(0)
                value.bytes = ciphertext.clone()
            }

            override fun write(id: String, ciphertext: ReadableByteChannel, size: Long) {
                val output = ByteArrayOutputStream(size.toInt())
                val buffer = ByteBuffer.allocate(8192)
                var total = 0L
                while (true) {
                    buffer.clear()
                    val count = ciphertext.read(buffer)
                    if (count < 0) break
                    output.write(buffer.array(), 0, count)
                    total += count
                }
                if (total != size) throw IOException("Unexpected streamed ciphertext size")
                write(id, output.toByteArray())
            }

            override fun create(parentId: String, name: String, directory: Boolean): LocalStore.Document = synchronized(lock) {
                ensureOpen()
                val parent = item(parentId)
                if (!parent.directory) throw IOException("Not a folder")
                if (items.values.any { it.parentId == parentId && it.name == name }) throw IOException("Name already exists")
                val id = "doc-" + (++nextId)
                items[id] = Item(id, parentId, name, directory)
                LocalStore.Document(id, name, directory)
            }

            override fun rename(id: String, newName: String): LocalStore.Document = synchronized(lock) {
                ensureOpen()
                val value = item(id)
                if (items.values.any { it.parentId == value.parentId && it.name == newName && it.id != id }) {
                    throw IOException("Name already exists")
                }
                value.name = newName
                LocalStore.Document(value.id, value.name, value.directory)
            }

            override fun delete(id: String): Unit = synchronized(lock) {
                ensureOpen()
                if (id == "root") throw IOException("Cannot delete root")
                val value = items.remove(id) ?: throw IOException("Unknown item")
                items.values.filter { it.parentId == id }.map { it.id }.forEach { childId -> delete(childId) }
                value.bytes.fill(0)
            }

            override fun close() {
                synchronized(lock) {
                    if (closed) return
                    closed = true
                    items.values.forEach { it.bytes.fill(0) }
                }
            }
        }

        private fun item(id: String): Item = items[id] ?: throw IOException("Unknown document")

        private fun ensureOpen() {
            if (closed) throw IOException("Tree is closed")
        }
    }

    private class WipingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        override fun close() {
            buf.fill(0)
            pos = 0
            count = 0
        }
    }
}
