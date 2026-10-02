package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import java8.nio.file.attribute.BasicFileAttributes
import java.net.URI
import java.text.Collator
import me.zhanghai.android.files.file.FileItem
import me.zhanghai.android.files.TestFileSystemProvider
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.filelist.*
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import me.zhanghai.android.files.util.extraPath
import me.zhanghai.android.files.util.use
import org.deltavault.core.LocalStore
import org.deltavault.core.VaultSession
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class VaultMetadataStateTest {
    @Before fun installDefaultPathProvider() {
        TestFileSystemProvider.install()
    }

    @Test fun jobFileItemsAndPaneSnapshotsNeverPersistDecryptedNames() {
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt").getDeclaredField("application")
            .apply { isAccessible = true }.set(null, application)
        val sessions = CryptomatorSessions(Handler(Looper.getMainLooper())) { 0L }
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/vault"))
        val entry = sessions.create(physical, mock(VaultSession::class.java), mock(LocalStore::class.java), 30, null)
        val root = CryptomatorFileSystemProvider.mount(physical, entry)
        val name = "secret-name-not-for-saved-state.txt"
        val path = root.resolve(name)
        val item = FileItem(path, Collator.getInstance().getCollationKeyForFileName(name),
            CryptomatorFileSystemProvider.readAttributes(root, BasicFileAttributes::class.java),
            null, null, false, MimeType.GENERIC)
        try {
            Parcel.obtain().use { parcel ->
                with(VaultFileItemParceler) { item.write(parcel, 0) }
                assertFalse(String(parcel.marshall(), Charsets.UTF_16LE).contains(name))
                parcel.setDataPosition(0)
                assertEquals(path, VaultFileItemParceler.create(parcel).path)
                sessions.revoke(entry, true)
                parcel.setDataPosition(0)
                assertEquals(physical, VaultFileItemParceler.create(parcel).path)
            }
        } finally {
            sessions.revoke(entry, false)
        }
    }

    @Test fun paneCacheSkipsSensitiveSnapshotsAndKeepsOnlyEncryptedRootDescriptor() {
        val application = RuntimeEnvironment.getApplication()
        Class.forName("me.zhanghai.android.files.app.AppProviderKt").getDeclaredField("application")
            .apply { isAccessible = true }.set(null, application)
        val sessions = CryptomatorSessions(Handler(Looper.getMainLooper())) { 0L }
        val physical = LinuxFileSystemProvider.getPath(URI.create("file:///storage/emulated/0/vault"))
        val entry = sessions.create(physical, mock(VaultSession::class.java), mock(LocalStore::class.java), 30, null)
        val path = CryptomatorFileSystemProvider.mount(physical, entry).resolve("private-folder")
        val store = FilePaneStateStore(File(application.cacheDir, "vault-state-test"))
        val id = FilePaneStateStore.newSessionId()
        try {
            store.writePaneState(id, 0, FileListSavedState(TrailData.of(path), false, "private-search",
                false, "private-search", FileItemSet(), true, true))
            assertNull(store.readPaneState(id, 0))
            store.writeSession(id, FilePaneSession(listOf(FilePaneDescriptor(0,
                FileListActivity.createViewIntent(path), "private-folder", path.toString())), 0, 1))
            val descriptor = store.readSession(id)!!.panes.single()
            assertEquals(physical, descriptor.intent.extraPath)
            assertEquals("vault", descriptor.title)
            assertFalse(descriptor.path.contains("private-folder"))
        } finally {
            store.deleteSession(id)
            sessions.revoke(entry, false)
        }
    }
}
