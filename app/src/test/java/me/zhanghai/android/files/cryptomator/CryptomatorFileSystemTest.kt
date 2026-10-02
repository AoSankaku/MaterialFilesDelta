package me.zhanghai.android.files.cryptomator

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.Parcel
import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java8.nio.file.LinkOption
import java8.nio.file.FileAlreadyExistsException
import java8.nio.file.FileSystemNotFoundException
import java8.nio.file.NoSuchFileException
import java8.nio.file.Path
import java8.nio.file.StandardCopyOption
import java8.nio.file.StandardOpenOption
import me.zhanghai.android.files.provider.common.ProgressCopyOption
import me.zhanghai.android.files.provider.common.ForeignCopyMove
import me.zhanghai.android.files.provider.common.readAttributes
import me.zhanghai.android.files.provider.linux.LinuxFileSystemProvider
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultCreator
import org.deltavault.core.VaultSession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class CryptomatorFileSystemTest {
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

    private fun contains(bytes: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        return (0..bytes.size - needle.size).any { start ->
            needle.indices.all { index -> bytes[start + index] == needle[index] }
        }
    }

    private class Fixture {
        val physicalRoot: Path = LinuxFileSystemProvider.getPath(URI.create("file:///vault-root"))
        private val backing = MemoryDocuments()
        private val store = LocalStore(backing.view())
        private val password = "mount integration test passphrase".toCharArray()
        private val session: VaultSession = VaultCreator.create(store, password)
        private val sessions = CryptomatorSessions(Handler(Looper.getMainLooper()), android.os.SystemClock::elapsedRealtime)
        lateinit var entry: CryptomatorSessions.Entry
            private set
        private var mountedPath: Path? = null

        fun mount(): Path {
            entry = sessions.create(physicalRoot, session, store, 60) { revoked ->
                CryptomatorFileSystemProvider.unmount(revoked)
            }!!
            return CryptomatorFileSystemProvider.mount(physicalRoot, entry).also { mountedPath = it }
        }

        fun entryMountId(root: Path): String = root.toUri().rawAuthority

        fun revoke() {
            sessions.revoke(entry, true)
        }

        fun close() {
            if (::entry.isInitialized) sessions.revoke(entry, true)
            password.fill('\u0000')
        }
    }

    private class MemoryDocuments {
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
                items.values.filter { it.parentId == id }.map { LocalStore.Document(it.id, it.name, it.directory) }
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
