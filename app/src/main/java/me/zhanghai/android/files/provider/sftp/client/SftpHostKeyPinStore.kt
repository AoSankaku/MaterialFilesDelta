/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import android.util.AtomicFile
import android.util.Base64
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.IDN
import java.security.MessageDigest
import java.security.PublicKey
import java.util.Locale
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.transport.verification.HostKeyVerifier

/** Stores SSH host-key SHA-256 digests in app-private, no-backup storage. */
internal class SftpHostKeyPinStore(directory: File) {
    private val atomicFile = AtomicFile(File(directory, FILE_NAME))

    @Synchronized
    fun verify(host: String, port: Int, publicKey: PublicKey): Verification {
        val actual = keyDigest(publicKey)
        val pinned = readPins()[hostIdentityDigest(host, port).toHex()]
        return when {
            pinned == null -> Verification.Unknown(formatFingerprint(actual))
            MessageDigest.isEqual(pinned, actual) -> Verification.Trusted
            else -> Verification.Mismatch(formatFingerprint(pinned), formatFingerprint(actual))
        }
    }

    /**
     * Adds a pin only if the host is still unpinned. A confirmation can never replace an
     * existing pin, even if another connection changes it between verification and the click.
     */
    @Synchronized
    @Throws(IOException::class)
    fun pinIfAbsent(host: String, port: Int, fingerprint: String) {
        val digest = parseFingerprint(fingerprint)
        val pins = readPins()
        val identity = hostIdentityDigest(host, port).toHex()
        val existing = pins[identity]
        if (existing != null) {
            if (!MessageDigest.isEqual(existing, digest)) {
                throw IOException("An SSH host key is already pinned for ${displayHost(host, port)}")
            }
            return
        }
        pins[identity] = digest
        writePins(pins)
    }

    private fun readPins(): MutableMap<String, ByteArray> {
        val pins = LinkedHashMap<String, ByteArray>()
        try {
            DataInputStream(atomicFile.openRead()).use { input ->
                if (input.readInt() != MAGIC || input.readInt() != VERSION) {
                    throw IOException("Unsupported SFTP host-key pin store")
                }
                val count = input.readInt()
                if (count !in 0..MAX_PIN_COUNT) {
                    throw IOException("Invalid SFTP host-key pin count")
                }
                repeat(count) {
                    val identity = ByteArray(DIGEST_SIZE).also(input::readFully).toHex()
                    val digest = ByteArray(DIGEST_SIZE).also(input::readFully)
                    if (pins.put(identity, digest) != null) {
                        throw IOException("Duplicate SFTP host-key pin")
                    }
                }
                if (input.read() != -1) {
                    throw IOException("Trailing data in SFTP host-key pin store")
                }
            }
        } catch (_: FileNotFoundException) {
            // A missing store means no host keys have been approved yet.
        }
        return pins
    }

    private fun writePins(pins: Map<String, ByteArray>) {
        val parent = atomicFile.baseFile.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Cannot create SFTP host-key pin directory")
        }
        val outputFile = atomicFile.startWrite()
        try {
            val output = DataOutputStream(outputFile)
            output.writeInt(MAGIC)
            output.writeInt(VERSION)
            output.writeInt(pins.size)
            pins.toSortedMap().forEach { (identity, digest) ->
                output.write(identity.hexToBytes())
                output.write(digest)
            }
            output.flush()
            atomicFile.finishWrite(outputFile)
        } catch (e: Exception) {
            atomicFile.failWrite(outputFile)
            if (e is IOException) throw e
            throw IOException("Cannot write SFTP host-key pin store", e)
        }
    }

    sealed interface Verification {
        data object Trusted : Verification
        data class Unknown(val fingerprint: String) : Verification
        data class Mismatch(val expectedFingerprint: String, val actualFingerprint: String) :
            Verification
    }

    companion object {
        private const val FILE_NAME = "sftp-host-key-pins"
        private const val MAGIC = 0x4D465350 // MFSP
        private const val VERSION = 1
        private const val DIGEST_SIZE = 32
        private const val MAX_PIN_COUNT = 10_000
        private const val FINGERPRINT_PREFIX = "SHA256:"

        fun keyDigest(publicKey: PublicKey): ByteArray {
            // SSH fingerprints hash the SSH wire-format public-key blob, not X.509 encoding.
            val keyBlob = Buffer.PlainBuffer().putPublicKey(publicKey).compactData
            return MessageDigest.getInstance("SHA-256").digest(keyBlob)
        }

        fun formatFingerprint(digest: ByteArray): String =
            FINGERPRINT_PREFIX + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)

        private fun parseFingerprint(fingerprint: String): ByteArray {
            if (!fingerprint.startsWith(FINGERPRINT_PREFIX)) {
                throw IOException("Invalid SSH host-key fingerprint")
            }
            val digest = try {
                Base64.decode(fingerprint.removePrefix(FINGERPRINT_PREFIX), Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw IOException("Invalid SSH host-key fingerprint", e)
            }
            if (digest.size != DIGEST_SIZE || formatFingerprint(digest) != fingerprint) {
                throw IOException("Invalid SSH host-key fingerprint")
            }
            return digest
        }

        private fun hostIdentityDigest(host: String, port: Int): ByteArray {
            val normalizedHost = canonicalHost(host)
            val identity = "sftp\u0000$normalizedHost\u0000$port"
            return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        }

        private fun canonicalHost(host: String): String {
            val unbracketed = host.removePrefix("[").removeSuffix("]")
            return if (unbracketed.contains(':')) {
                unbracketed.lowercase(Locale.ROOT)
            } else {
                IDN.toASCII(unbracketed.trimEnd('.'), IDN.USE_STD3_ASCII_RULES)
                    .lowercase(Locale.ROOT)
            }
        }

        private fun displayHost(host: String, port: Int): String = "$host:$port"

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        private fun String.hexToBytes(): ByteArray {
            if (length != DIGEST_SIZE * 2) throw IOException("Invalid SFTP host-key pin identity")
            return ByteArray(DIGEST_SIZE) { index ->
                substring(index * 2, index * 2 + 2).toIntOrNull(16)?.toByte()
                    ?: throw IOException("Invalid SFTP host-key pin identity")
            }
        }
    }
}

internal class SftpPinnedHostKeyVerifier(
    private val authority: Authority,
    private val pinStore: SftpHostKeyPinStore
) : HostKeyVerifier {
    @Volatile
    var rejection: IOException? = null
        private set

    override fun verify(host: String, port: Int, publicKey: PublicKey): Boolean {
        // SSHJ may pass the resolved socket address here; pins are scoped to the user's hostname.
        return when (val result = pinStore.verify(authority.host, authority.port, publicKey)) {
            SftpHostKeyPinStore.Verification.Trusted -> true
            is SftpHostKeyPinStore.Verification.Unknown -> {
                rejection = UnknownSftpHostKeyException(authority.host, authority.port, result.fingerprint)
                false
            }
            is SftpHostKeyPinStore.Verification.Mismatch -> {
                rejection = ChangedSftpHostKeyException(
                    authority.host, authority.port, result.expectedFingerprint, result.actualFingerprint
                )
                false
            }
        }
    }

    override fun findExistingAlgorithms(host: String, port: Int): List<String> = emptyList()
}

internal class UnknownSftpHostKeyException(
    val host: String,
    val port: Int,
    val fingerprint: String
) : IOException("Unrecognized SSH host key for $host:$port ($fingerprint)")

internal class ChangedSftpHostKeyException(
    val host: String,
    val port: Int,
    val expectedFingerprint: String,
    val actualFingerprint: String
) : IOException(
    "SSH host key mismatch for $host:$port (expected $expectedFingerprint, " +
        "received $actualFingerprint)"
)
