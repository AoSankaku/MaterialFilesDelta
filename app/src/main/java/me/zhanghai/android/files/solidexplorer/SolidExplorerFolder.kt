package me.zhanghai.android.files.solidexplorer

import com.google.crypto.tink.subtle.AesSiv
import com.google.crypto.tink.subtle.Hkdf
import java.io.DataInputStream
import java.io.InputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.deltavault.core.LocalStore
import org.deltavault.core.RemoteStore

/** Read-only access to an intact Solid Explorer .sec directory. */
internal class SolidExplorerFolder private constructor(
    private val tree: LocalStore.DocumentTree,
    private val key: ByteArray,
    private val metadata: Header,
    private val sivNames: Boolean
) : AutoCloseable {
    class Entry internal constructor(
        val name: String,
        internal val document: LocalStore.Document
    ) {
        val isDirectory: Boolean get() = document.directory
    }

    private val keyLock = Any()
    private var closed = false

    fun list(directory: Entry? = null): List<Entry> {
        require(directory == null || directory.isDirectory)
        val names = withKey { NameDecoder(it, metadata.iv, sivNames) }
        return names.use {
            tree.children(directory?.document?.id ?: tree.rootId())
                .mapNotNull { document ->
                    checkInterrupted()
                    val name = names.decode(document.name) ?: return@mapNotNull null
                    if (directory == null && name == KEY_NAME) return@mapNotNull null
                    Entry(name, document)
                }
                .sortedWith(compareBy<Entry> { !it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
                .also { withKey {} }
        }
    }

    fun openReader(entry: Entry): RemoteStore.Reader {
        require(!entry.isDirectory)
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
        require(!entry.isDirectory && limit >= 0 && limit < Int.MAX_VALUE)
        withKey {}
        return tree.read(entry.document.id).use { source ->
            val header = readHeader(source)
            checkHeader(header)
            val bytes = ByteArray(limit + 1)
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
        }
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
        override fun size(): Long = source.size() - HEADER_SIZE

        override fun readFully(position: Long, destination: ByteArray, offset: Int, length: Int) {
            RemoteStore.checkRange(size(), position, destination, offset, length)
            if (length == 0) return
            val prefix = (position % AES_BLOCK_SIZE).toInt()
            val counter = counterAt(iv, position / AES_BLOCK_SIZE)
            val encrypted = ByteArray(prefix + length)
            source.readFully(HEADER_SIZE + position, encrypted, prefix, length)
            val cipher = withKey { ctr(it, counter) }
            val plaintext = cipher.doFinal(encrypted)
            try {
                withKey { plaintext.copyInto(destination, offset, prefix, plaintext.size) }
            } finally {
                plaintext.fill(0)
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
        }
        tree.close()
    }

    companion object {
        /**
         * Takes ownership of the scoped storage. Password checks and the decoded .key name
         * must both match, since empty files have the same length as the metadata file.
         */
        fun unlock(tree: LocalStore.DocumentTree, password: CharArray): SolidExplorerFolder {
            val keys = mutableMapOf<List<Byte>, MutableList<ByteArray>>()
            var keptKey: ByteArray? = null
            try {
                for (entry in tree.children(tree.rootId())) {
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
                        return SolidExplorerFolder(tree, key, header, siv).also { keptKey = key }
                    }
                }
                throw IOException("Incorrect password or unsupported Solid Explorer folder")
            } finally {
                keys.values.flatten().filter { it !== keptKey }.forEach { it.fill(0) }
                if (keptKey == null) tree.close()
            }
        }
    }
}

private const val AES_BLOCK_SIZE = 16
private const val HEADER_SIZE = 36
private const val KEY_NAME = ".key"
private const val MAX_CANDIDATE_SALTS = 8
private val CHECK_LABEL = "SE-check".toByteArray(Charsets.US_ASCII)
private val NAME_KEY_INFO = "SE-names-v1".toByteArray(Charsets.US_ASCII)
private val EMPTY_BYTES = ByteArray(0)
private val LEGACY_CHECK = byteArrayOf(0x04, 0x0a, 0xfe.toByte(), 0x37)
private val BASE64_URL_NAME = Regex("[A-Za-z0-9_-]+={0,2}")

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

private val KDFS = listOf(Kdf("PBKDF2WithHmacSHA256", 100_001), Kdf("PBKDF2WithHmacSHA1", 1024))

private class Header(bytes: ByteArray) {
    val salt = bytes.copyOfRange(0, 16)
    val iv = bytes.copyOfRange(16, 32)
    private val check = bytes.copyOfRange(32, HEADER_SIZE)

    fun accepts(key: ByteArray): Boolean {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(CHECK_LABEL)
        val digest = mac.doFinal(iv)
        val truncated = digest.copyOf(check.size)
        val legacy = ctr(key, iv).doFinal(check)
        return try {
            MessageDigest.isEqual(truncated, check) || MessageDigest.isEqual(legacy, LEGACY_CHECK)
        } finally {
            digest.fill(0)
            truncated.fill(0)
            legacy.fill(0)
        }
    }
}

private fun readHeader(source: RemoteStore.Reader): Header {
    if (source.size() < HEADER_SIZE) throw IOException("Truncated Solid Explorer header")
    val bytes = ByteArray(HEADER_SIZE)
    source.readFully(0, bytes, 0, bytes.size)
    return Header(bytes)
}

private fun readHeader(source: InputStream): Header =
    Header(ByteArray(HEADER_SIZE).also { DataInputStream(source).readFully(it) })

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
            return null
        }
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

private fun ctr(key: ByteArray, iv: ByteArray): Cipher =
    Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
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
