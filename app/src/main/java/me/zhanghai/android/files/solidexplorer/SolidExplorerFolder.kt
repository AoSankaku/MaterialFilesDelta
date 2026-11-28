package me.zhanghai.android.files.solidexplorer

import com.google.crypto.tink.subtle.AesSiv
import com.google.crypto.tink.subtle.Hkdf
import java.io.DataInputStream
import java.io.InputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.CharBuffer
import java.nio.channels.ReadableByteChannel
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore
import org.deltavault.core.VaultResumeCipher

/** Access to an intact Solid Explorer .sec directory. Legacy layouts remain read-only. */
internal class SolidExplorerFolder private constructor(
    private val tree: LocalStore.DocumentTree,
    private val key: ByteArray,
    private val metadata: Header,
    private val sivNames: Boolean,
    private val writeSettings: SolidExplorerWriteSettings?
) : AutoCloseable {
    class Entry internal constructor(
        val name: String,
        internal val document: LocalStore.Document,
        private val owner: SolidExplorerFolder
    ) {
        val isDirectory: Boolean get() = document.directory
        val listedPlaintextSize: Long?
            get() = document.size.takeIf { !isDirectory && it >= HEADER_SIZE }?.minus(HEADER_SIZE)

        internal fun belongsTo(folder: SolidExplorerFolder): Boolean = owner === folder
    }

    private val keyLock = Any()
    private val writeLock = Any()
    private var closed = false

    val supportsWrite: Boolean get() = writeSettings != null
    val isWritable: Boolean get() = synchronized(keyLock) { !closed && writeSettings?.isAllowed == true }

    fun sealPaneState(binding: ByteArray, clear: ByteArray): ByteArray =
        withKey { VaultResumeCipher.seal(it, "solid-explorer", binding, clear) }

    fun openPaneState(binding: ByteArray, sealed: ByteArray): ByteArray =
        withKey { VaultResumeCipher.open(it, "solid-explorer", binding, sealed) }

    /** Routing hint only. Opening the nested vault still authenticates both metadata files. */
    fun hasCryptomatorMarkers(directory: Entry?): Boolean {
        if (directory != null) requireEntry(directory)
        val markerNames = listOf("vault.cryptomator", "masterkey.cryptomator")
        val listed = if (supportsWrite) null else list(directory).associateBy { it.name }
        val id = directory?.document?.id ?: tree.rootId()
        val documents = markerNames.map { name ->
            checkInterrupted()
            val document = if (listed != null) listed[name]?.document else {
                val encoded = withKey { encodeName(it, name) }
                val padded = encoded.padEnd((encoded.length + 3) / 4 * 4, '=')
                tree.findChild(id, encoded) ?: padded.takeIf { it != encoded }?.let {
                    tree.findChild(id, it)
                }
            } ?: return false
            if (document.directory) return false
            document
        }
        for (document in documents) {
            tree.read(document.id).use { source ->
                val header = readHeader(source)
                try {
                    checkHeader(header)
                } finally {
                    header.close()
                }
            }
        }
        withKey {}
        return true
    }

    fun list(directory: Entry? = null): List<Entry> {
        require(directory == null || directory.isDirectory)
        if (directory != null) requireEntry(directory)
        val names = withKey { NameDecoder(it, metadata.iv, sivNames) }
        return names.use {
            val decodedNames = mutableSetOf<String>()
            tree.children(directory?.document?.id ?: tree.rootId())
                .mapNotNull { document ->
                    checkInterrupted()
                    val name = names.decode(document.name) ?: return@mapNotNull null
                    if (!decodedNames.add(name)) throw IOException("Duplicate decoded Solid Explorer filename")
                    if (directory == null && name == KEY_NAME) return@mapNotNull null
                    Entry(name, document, this)
                }
                .sortedWith(compareBy<Entry> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                .also { withKey {} }
        }
    }

    fun openReader(entry: Entry): RemoteStore.Reader {
        require(!entry.isDirectory)
        requireEntry(entry)
        withKey {}
        val source = tree.openReader(entry.document.id)
        try {
            val header = readHeader(source)
            checkHeader(header)
            return PlaintextReader(source, header.iv)
        } catch (e: Exception) {
            source.close()
            throw e
        }
    }

    /** Reads a bounded file from a provider which may only offer a sequential stream. */
    fun readFile(entry: Entry, limit: Int): ByteArray {
        require(!entry.isDirectory && limit in 0..MAX_BOUNDED_READ_BYTES)
        requireEntry(entry)
        withKey {}
        return tree.read(entry.document.id).use { source ->
            val header = readHeader(source)
            checkHeader(header)
            val bytes = ByteArray(limit + 1)
            try {
                var length = 0
                while (length < bytes.size) {
                    checkInterrupted()
                    val count = source.read(bytes, length, bytes.size - length)
                    if (count == -1) break
                    if (count == 0) throw IOException("Solid Explorer file read made no progress")
                    length += count
                }
                if (length > limit) throw IOException("Solid Explorer file exceeds the preview limit")
                val cipher = withKey { ctr(it, header.iv) }
                val plaintext = cipher.doFinal(bytes, 0, length)
                try {
                    withKey {}
                    plaintext
                } catch (e: IOException) {
                    plaintext.fill(0)
                    throw e
                }
            } finally {
                bytes.fill(0)
            }
        }
    }

    /** Creates a directory entry with a deterministic authenticated encrypted name. */
    fun createDirectory(parent: Entry?, name: String): Entry = synchronized(writeLock) {
        val permission = requireWriteAccess()
        require(parent == null || parent.isDirectory) { "The parent must be a folder" }
        if (parent != null) requireEntry(parent)
        validatePlaintextName(name)
        if (parent == null && name == KEY_NAME) throw IOException("The .key marker name is reserved")
        val parentId = parent?.document?.id ?: tree.rootId()
        val encryptedName = withKey { encodeName(it, name) }
        ensureNameAbsent(parent, name, encryptedName)
        var created: LocalStore.Document? = null
        try {
            checkInterrupted()
            val document = permission.withWriteAccess { tree.create(parentId, encryptedName, true) }
            created = document
            verifyExactDocument(parentId, document, encryptedName, directory = true)
            checkInterrupted()
            Entry(name, document, this)
        } catch (error: Exception) {
            created?.let { deleteQuietly(it.id, error) }
            throw error
        }
    }

    /** Writes one new file using a hidden stage, then publishes it with an exact rename. */
    fun writeNew(
        parent: Entry?, name: String, source: RemoteStore.Reader, lastModifiedMillis: Long? = null
    ): Entry = synchronized(writeLock) {
        val permission = requireWriteAccess()
        require(parent == null || parent.isDirectory) { "The parent must be a folder" }
        if (parent != null) requireEntry(parent)
        validatePlaintextName(name)
        if (parent == null && name == KEY_NAME) throw IOException("The .key marker name is reserved")
        val plaintextSize = source.size()
        if (plaintextSize < 0 || plaintextSize > MAX_STREAM_BYTES - HEADER_SIZE) {
            throw IOException("Solid Explorer file exceeds the streaming size limit")
        }
        val parentId = parent?.document?.id ?: tree.rootId()
        val encryptedName = withKey { encodeName(it, name) }
        ensureNameAbsent(parent, name, encryptedName)

        val expectedSize = HEADER_SIZE.toLong() + plaintextSize
        val fileIv = ByteArray(AES_BLOCK_SIZE)
        var headerBytes: ByteArray? = null
        var output: EncryptingChannel? = null
        var temporary: LocalStore.Document? = null
        var published = false
        var failure: Exception? = null
        try {
            if (plaintextSize == 0L) {
                withKey { metadata.iv.copyInto(fileIv) }
            } else {
                SECURE_RANDOM.nextBytes(fileIv)
            }
            val header = withKey { createHeader(metadata.salt, fileIv, it) }
            headerBytes = header
            val encryptor = withKey { ctr(it, fileIv, Cipher.ENCRYPT_MODE) }
            val channel = EncryptingChannel(source, plaintextSize, header, encryptor) {
                checkInterrupted()
                withKey {}
                permission.checkAllowed()
            }
            output = channel
            checkInterrupted()
            val temporaryName = "${UUID.randomUUID()}$UPLOAD_SUFFIX"
            val stage = permission.withWriteAccess { tree.create(parentId, temporaryName, false) }
            temporary = stage
            verifyExactDocument(parentId, stage, temporaryName, directory = false)
            channel.use { tree.write(stage.id, it, expectedSize, lastModifiedMillis) }
            checkInterrupted()
            verifyExactDocument(parentId, stage, temporaryName, directory = false)
            ensureNameAbsent(parent, name, encryptedName)
            checkInterrupted()
            val renamed = permission.withWriteAccess { tree.rename(stage.id, encryptedName) }
            temporary = renamed
            verifyExactDocument(parentId, renamed, encryptedName, directory = false)
            checkInterrupted()
            published = true
            Entry(name, renamed, this)
        } catch (error: Exception) {
            failure = error
            throw error
        } finally {
            output?.close()
            fileIv.fill(0)
            headerBytes?.fill(0)
            if (!published) temporary?.let { deleteQuietly(it.id, failure) }
        }
    }

    private fun requireWriteAccess(): SolidExplorerWriteSettings {
        withKey {}
        val permission = writeSettings ?: throw IOException("This Solid Explorer folder is read-only")
        permission.checkAllowed()
        return permission
    }

    private fun requireEntry(entry: Entry) {
        if (!entry.belongsTo(this)) throw IOException("Solid Explorer entry belongs to another folder")
    }

    private fun ensureNameAbsent(parent: Entry?, clearName: String, encryptedName: String) {
        if (list(parent).any { it.name == clearName || it.document.name == encryptedName }) {
            throw IOException("A Solid Explorer entry with this name already exists")
        }
    }

    private fun verifyExactDocument(
        parentId: String,
        document: LocalStore.Document,
        expectedName: String,
        directory: Boolean
    ) {
        verifyExactDocument(tree, parentId, document, expectedName, directory)
        withKey {}
    }

    private fun deleteQuietly(id: String, failure: Exception?) {
        val thread = Thread.currentThread()
        val interrupted = Thread.interrupted()
        try {
            tree.delete(id)
        } catch (cleanup: Exception) {
            failure?.addSuppressed(cleanup)
        } finally {
            if (interrupted) thread.interrupt()
        }
    }

    private fun validatePlaintextName(name: String) {
        if (name.isEmpty() || name.length > MAX_CLEAR_NAME_CHARS || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it.isISOControl() }) {
            throw IOException("Invalid Solid Explorer filename")
        }
        var encoded: ByteBuffer? = null
        try {
            val nameBytes = Charsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .encode(CharBuffer.wrap(name))
            encoded = nameBytes
            if (nameBytes.remaining() > MAX_CLEAR_NAME_CHARS) throw IOException("Solid Explorer filename is too long")
        } catch (error: CharacterCodingException) {
            throw IOException("Invalid UTF-8 Solid Explorer filename", error)
        } finally {
            encoded?.let { if (it.hasArray()) it.array().fill(0) }
        }
    }

    private fun encodeName(key: ByteArray, name: String): String {
        return encodeSivName(key, name)
    }

    private fun checkHeader(header: Header) {
        if (!header.salt.contentEquals(metadata.salt) || !withKey { header.accepts(it) }) {
            throw IOException("Invalid Solid Explorer file header")
        }
    }

    private inner class PlaintextReader(
        private val source: RemoteStore.Reader,
        private val iv: ByteArray
    ) : RemoteStore.Reader {
        override fun size(): Long {
            withKey {}
            return source.size() - HEADER_SIZE
        }

        override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
            RemoteStore.checkRange(size(), position, destination, offset, length)
            if (length == 0) return
            val prefix = (position % AES_BLOCK_SIZE).toInt()
            val counter = counterAt(iv, position / AES_BLOCK_SIZE)
            val encrypted = ByteArray(prefix + length)
            try {
                source.readFully(HEADER_SIZE + position, encrypted, prefix, length)
                val cipher = withKey { ctr(it, counter) }
                val plaintext = cipher.doFinal(encrypted)
                try {
                    withKey { plaintext.copyInto(destination, offset, prefix, plaintext.size) }
                } finally {
                    plaintext.fill(0)
                }
            } finally {
                counter.fill(0)
                encrypted.fill(0)
            }
        }

        override fun close() = source.close()
    }

    internal fun ensureOpen() {
        withKey {}
    }

    private inline fun <T> withKey(block: (ByteArray) -> T): T = synchronized(keyLock) {
        if (closed) throw IOException("Solid Explorer folder is locked")
        block(key)
    }

    override fun close() {
        synchronized(keyLock) {
            if (closed) return
            closed = true
            key.fill(0)
            metadata.close()
        }
        tree.close()
    }

    companion object {
        /**
         * Takes ownership of the scoped storage. Password checks and the decoded .key name
         * must both match, since empty files have the same length as the metadata file.
         */
        fun unlock(
            tree: LocalStore.DocumentTree,
            password: CharArray,
            writeSettings: SolidExplorerWriteSettings? = null
        ): SolidExplorerFolder {
            val keys = mutableMapOf<List<Byte>, MutableList<ByteArray>>()
            var matchedKey: ByteArray? = null
            var matchedHeader: Header? = null
            var matchedSivNames = false
            var matchedModern = false
            var succeeded = false
            try {
                val rootEntries = tree.children(tree.rootId())
                if (rootEntries.isEmpty()) throw java.io.FileNotFoundException("Missing Solid Explorer metadata")
                for (entry in rootEntries) {
                    checkInterrupted()
                    if (entry.directory) continue
                    val encoded = decodeBase64(entry.name) ?: continue
                    val siv = when (encoded.size) {
                        KEY_NAME.length + AES_BLOCK_SIZE -> true
                        KEY_NAME.length -> false
                        else -> continue
                    }
                    val header = try {
                        tree.read(entry.id).use { source ->
                            val header = readHeader(source)
                            if (source.read() != -1) continue
                            header
                        }
                    } catch (e: InterruptedIOException) {
                        throw e
                    } catch (_: IOException) {
                        continue
                    }
                    val salt = header.salt.toList()
                    // Intact containers share one salt. Bound KDF work on unrelated folders.
                    if (salt !in keys && keys.size >= MAX_CANDIDATE_SALTS) continue
                    val derived = keys.getOrPut(salt) { mutableListOf() }
                    for ((index, kdf) in KDFS.withIndex()) {
                        checkInterrupted()
                        val key = derived.getOrNull(index) ?: kdf.derive(password, header.salt).also(derived::add)
                        if (!header.accepts(key)) continue
                        if (NameDecoder(key, header.iv, siv).use { it.decode(entry.name) } != KEY_NAME) continue
                        if (matchedKey != null) throw IOException("Duplicate Solid Explorer key marker")
                        matchedKey = key
                        matchedHeader = header
                        matchedSivNames = siv
                        matchedModern = siv && index == 0 && header.hasModernVerifier(key)
                    }
                }
                val key = matchedKey ?: throw IOException("Incorrect password or unsupported Solid Explorer folder")
                val header = matchedHeader ?: throw IOException("Missing Solid Explorer key metadata")
                val folder = SolidExplorerFolder(
                    tree, key, header, matchedSivNames, writeSettings.takeIf { matchedModern }
                )
                succeeded = true
                return folder
            } finally {
                keys.values.flatten().filter { !succeeded || it !== matchedKey }.forEach { it.fill(0) }
                if (!succeeded) tree.close()
            }
        }

        /** Creates a modern, writable .sec marker in an empty scoped folder. */
        fun create(
            tree: LocalStore.DocumentTree,
            password: CharArray,
            writeSettings: SolidExplorerWriteSettings
        ): SolidExplorerFolder {
            var key: ByteArray? = null
            var marker: LocalStore.Document? = null
            var createdMetadata: Header? = null
            var succeeded = false
            val salt = ByteArray(AES_BLOCK_SIZE)
            val iv = ByteArray(AES_BLOCK_SIZE)
            var headerBytes: ByteArray? = null
            try {
                writeSettings.checkAllowed()
                val rootId = tree.rootId()
                if (tree.children(rootId).isNotEmpty()) throw IOException("A new Solid Explorer folder must be empty")
                SECURE_RANDOM.nextBytes(salt)
                SECURE_RANDOM.nextBytes(iv)
                val derivedKey = MODERN_KDF.derive(password, salt)
                key = derivedKey
                val markerBytes = createHeader(salt, iv, derivedKey)
                headerBytes = markerBytes
                val encryptedKeyName = encodeSivName(derivedKey, KEY_NAME)
                val created = writeSettings.withWriteAccess { tree.create(rootId, encryptedKeyName, false) }
                marker = created
                verifyExactDocument(tree, rootId, created, encryptedKeyName, directory = false)
                writeSettings.withWriteAccess { tree.write(created.id, markerBytes) }
                verifyExactDocument(tree, rootId, created, encryptedKeyName, directory = false)
                val observedHeader = ByteArray(HEADER_SIZE)
                try {
                    tree.read(created.id).use { input ->
                        DataInputStream(input).readFully(observedHeader)
                        if (input.read() != -1 || !MessageDigest.isEqual(markerBytes, observedHeader)) {
                            throw IOException("Solid Explorer key marker was not written exactly")
                        }
                    }
                } finally {
                    observedHeader.fill(0)
                }
                val metadata = Header(markerBytes)
                createdMetadata = metadata
                if (!metadata.hasModernVerifier(derivedKey) || !metadata.salt.contentEquals(salt) ||
                    !metadata.iv.contentEquals(iv)) {
                    metadata.close()
                    throw IOException("Solid Explorer key marker verification failed")
                }
                if (tree.children(rootId).size != 1) {
                    metadata.close()
                    throw IOException("A new Solid Explorer folder changed while it was being created")
                }
                succeeded = true
                return SolidExplorerFolder(tree, derivedKey, metadata, sivNames = true, writeSettings)
            } finally {
                salt.fill(0)
                iv.fill(0)
                headerBytes?.fill(0)
                if (!succeeded) {
                    key?.fill(0)
                    createdMetadata?.close()
                    marker?.let { try { tree.delete(it.id) } catch (_: Exception) { } }
                    tree.close()
                }
            }
        }
    }
}

private const val AES_BLOCK_SIZE = 16
private const val HEADER_SIZE = 36
private const val KEY_NAME = ".key"
private const val MAX_CANDIDATE_SALTS = 8
private const val MAX_ENCRYPTED_NAME_BYTES = 255
private const val MAX_CLEAR_NAME_CHARS = 175
private const val MAX_BOUNDED_READ_BYTES = 17 * 1024 * 1024
private const val CHANNEL_BUFFER_SIZE = 64 * 1024
private const val UPLOAD_SUFFIX = ".upload"
private const val MAX_STREAM_BYTES = 1L shl 40
private val CHECK_LABEL = "SE-check".toByteArray(Charsets.US_ASCII)
private val NAME_KEY_INFO = "SE-names-v1".toByteArray(Charsets.US_ASCII)
private val EMPTY_BYTES = ByteArray(0)
private val LEGACY_CHECK = byteArrayOf(0x04, 0x0a, 0xfe.toByte(), 0x37)
private val BASE64_URL_NAME = Regex("[A-Za-z0-9_-]+={0,2}")
private val SECURE_RANDOM = SecureRandom()

private class Kdf(private val algorithm: String, private val iterations: Int) {
    fun derive(password: CharArray, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, 256)
        return try {
            SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}

private val MODERN_KDF = Kdf("PBKDF2WithHmacSHA256", 100_001)
private val KDFS = listOf(MODERN_KDF, Kdf("PBKDF2WithHmacSHA1", 1024))

private fun verifyExactDocument(
    tree: LocalStore.DocumentTree,
    parentId: String,
    document: LocalStore.Document,
    expectedName: String,
    directory: Boolean
) {
    if (document.name != expectedName || document.directory != directory) {
        throw IOException("Storage provider did not preserve the exact Solid Explorer entry name")
    }
    val observed = tree.findChild(parentId, expectedName)
    if (observed == null || observed.name != expectedName || observed.id != document.id ||
        observed.directory != directory) {
        throw IOException("Storage provider returned an ambiguous Solid Explorer entry")
    }
}

private fun createHeader(salt: ByteArray, iv: ByteArray, key: ByteArray): ByteArray {
    if (salt.size != AES_BLOCK_SIZE || iv.size != AES_BLOCK_SIZE) throw IOException("Invalid Solid Explorer header input")
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    mac.update(CHECK_LABEL)
    val digest = mac.doFinal(iv)
    return try {
        ByteArray(HEADER_SIZE).also { header ->
            salt.copyInto(header)
            iv.copyInto(header, AES_BLOCK_SIZE)
            digest.copyInto(header, AES_BLOCK_SIZE * 2, 0, HEADER_SIZE - AES_BLOCK_SIZE * 2)
        }
    } finally {
        digest.fill(0)
    }
}

private fun encodeSivName(key: ByteArray, name: String): String {
    val clearName = name.toByteArray(Charsets.UTF_8)
    var derivedKey: ByteArray? = null
    var encryptedName: ByteArray? = null
    return try {
        val nameKey = Hkdf.computeHkdf("HmacSHA256", key, EMPTY_BYTES, NAME_KEY_INFO, 64)
        derivedKey = nameKey
        val encrypted = AesSiv(nameKey).encryptDeterministically(clearName, EMPTY_BYTES)
        encryptedName = encrypted
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(encrypted)
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_ENCRYPTED_NAME_BYTES) {
            throw IOException("Encrypted Solid Explorer filename exceeds the provider limit")
        }
        encoded
    } catch (error: GeneralSecurityException) {
        throw IOException("Unable to encrypt Solid Explorer filename", error)
    } finally {
        clearName.fill(0)
        derivedKey?.fill(0)
        encryptedName?.fill(0)
    }
}

private class EncryptingChannel(
    private val source: RemoteStore.Reader,
    private val plaintextSize: Long,
    private val header: ByteArray,
    cipher: Cipher,
    private val checkActive: () -> Unit
) : ReadableByteChannel {
    private val plaintextBuffer = ByteArray(CHANNEL_BUFFER_SIZE)
    private var cipher: Cipher? = cipher
    private var headerOffset = 0
    private var position = 0L
    private var finalized = false
    @Volatile private var open = true

    override fun read(destination: ByteBuffer): Int {
        if (!open) throw IOException("Solid Explorer encryption stream is closed")
        if (!destination.hasRemaining()) return 0
        val start = destination.position()
        try {
            checkActive()
            if (headerOffset < header.size) {
                val count = minOf(destination.remaining(), header.size - headerOffset)
                destination.put(header, headerOffset, count)
                headerOffset += count
            }
            while (destination.hasRemaining() && position < plaintextSize) {
                checkActive()
                val count = minOf(
                    destination.remaining(), CHANNEL_BUFFER_SIZE,
                    minOf(plaintextSize - position, CHANNEL_BUFFER_SIZE.toLong()).toInt()
                )
                var encrypted: ByteArray? = null
                try {
                    source.readFully(position, plaintextBuffer, 0, count)
                    val encryptedBytes = cipher?.update(plaintextBuffer, 0, count)
                        ?: throw IOException("Solid Explorer encryption produced no output")
                    encrypted = encryptedBytes
                    if (encryptedBytes.size != count) throw IOException("Unexpected Solid Explorer ciphertext length")
                    destination.put(encryptedBytes)
                    position += count
                } finally {
                    plaintextBuffer.fill(0, 0, count)
                    encrypted?.fill(0)
                }
            }
            if (headerOffset == header.size && position == plaintextSize && !finalized) {
                val finalBytes = cipher?.doFinal() ?: ByteArray(0)
                cipher = null
                if (finalBytes.isNotEmpty()) {
                    finalBytes.fill(0)
                    throw IOException("Unexpected final Solid Explorer ciphertext")
                }
                finalized = true
            }
            val written = destination.position() - start
            return if (written == 0 && finalized) -1 else written
        } catch (error: Exception) {
            close()
            if (error is IOException) throw error
            throw IOException("Unable to encrypt Solid Explorer file", error)
        }
    }

    override fun isOpen(): Boolean = open

    override fun close() {
        if (!open) return
        open = false
        plaintextBuffer.fill(0)
        try {
            cipher?.doFinal()?.fill(0)
        } catch (_: GeneralSecurityException) {
        } finally {
            cipher = null
            header.fill(0)
        }
    }
}

private class Header(bytes: ByteArray) {
    val salt = bytes.copyOfRange(0, 16)
    val iv = bytes.copyOfRange(16, 32)
    private val check = bytes.copyOfRange(32, HEADER_SIZE)

    fun hasModernVerifier(key: ByteArray): Boolean {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(CHECK_LABEL)
        val digest = mac.doFinal(iv)
        val truncated = digest.copyOf(check.size)
        return try {
            MessageDigest.isEqual(truncated, check)
        } finally {
            digest.fill(0)
            truncated.fill(0)
        }
    }

    fun accepts(key: ByteArray): Boolean {
        if (hasModernVerifier(key)) return true
        val legacy = ctr(key, iv).doFinal(check)
        return try {
            MessageDigest.isEqual(legacy, LEGACY_CHECK)
        } finally {
            legacy.fill(0)
        }
    }

    fun close() {
        salt.fill(0)
        iv.fill(0)
        check.fill(0)
    }
}

private fun readHeader(source: RemoteStore.Reader): Header {
    if (source.size() < HEADER_SIZE) throw IOException("Truncated Solid Explorer header")
    val bytes = ByteArray(HEADER_SIZE)
    try {
        source.readFully(0, bytes, 0, bytes.size)
        return Header(bytes)
    } finally {
        bytes.fill(0)
    }
}

private fun readHeader(source: InputStream): Header {
    val bytes = ByteArray(HEADER_SIZE)
    try {
        DataInputStream(source).readFully(bytes)
        return Header(bytes)
    } finally {
        bytes.fill(0)
    }
}

private class NameDecoder(key: ByteArray, private val iv: ByteArray, sivNames: Boolean) : AutoCloseable {
    private val siv = if (sivNames) {
        val nameKey = Hkdf.computeHkdf("HmacSHA256", key, EMPTY_BYTES, NAME_KEY_INFO, 64)
        try {
            AesSiv(nameKey)
        } finally {
            nameKey.fill(0)
        }
    } else null
    private val ctrKey = if (sivNames) null else key.copyOf()

    fun decode(encoded: String): String? {
        val bytes = decodeBase64(encoded) ?: return null
        val plaintext = try {
            siv?.decryptDeterministically(bytes, EMPTY_BYTES) ?: ctr(checkNotNull(ctrKey), iv).doFinal(bytes)
        } catch (_: GeneralSecurityException) {
            bytes.fill(0)
            return null
        }
        bytes.fill(0)
        try {
            val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plaintext))
            try {
                if (chars.isEmpty() || chars.any { it == '/' || it == '\\' || it.isISOControl() }) return null
                return chars.toString().takeUnless { it == "." || it == ".." }
            } finally {
                if (chars.hasArray()) chars.array().fill('\u0000')
            }
        } catch (_: CharacterCodingException) {
            return null
        } finally {
            plaintext.fill(0)
        }
    }

    override fun close() {
        ctrKey?.fill(0)
    }
}

private fun decodeBase64(name: String): ByteArray? {
    if (!BASE64_URL_NAME.matches(name)) return null
    return try {
        Base64.getUrlDecoder().decode(name)
    } catch (_: IllegalArgumentException) {
        null
    }
}

private fun ctr(key: ByteArray, iv: ByteArray, mode: Int = Cipher.DECRYPT_MODE): Cipher =
    Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

private fun counterAt(iv: ByteArray, block: Long): ByteArray {
    val counter = iv.copyOf()
    var carry = block
    for (index in counter.indices.reversed()) {
        if (carry == 0L) break
        val sum = (counter[index].toInt() and 0xff) + (carry and 0xff).toInt()
        counter[index] = sum.toByte()
        carry = (carry ushr 8) + (sum ushr 8)
    }
    return counter
}

private fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}
