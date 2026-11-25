package me.zhanghai.android.files.cryptomator

import java.io.IOException
import java.nio.ByteBuffer
import java8.nio.file.Path
import me.zhanghai.android.files.provider.archive.archiveFile
import me.zhanghai.android.files.provider.archive.isArchivePath
import org.deltavault.core.VaultResumeCipher

/** Each decrypted vault layer reveals its own relative directory and an opaque inner layer. */
internal class VaultPaneResume(private val sessionId: String, private val paneId: Long) {
    class Layer(val directory: String, val encryptedChild: ByteArray?)

    fun seal(directory: Path): ByteArray? {
        return try {
            var path = directory
            var encrypted: ByteArray? = null
            while (path.isCryptomatorPath) {
                val absolute = path.toAbsolutePath().normalize()
                val root = absolute.cryptomatorVaultRoot
                val entry = activeEntry(absolute)
                val name = absolute.root.relativize(absolute).toString().toByteArray(Charsets.UTF_8)
                var clear: ByteArray? = null
                try {
                    val inner = encrypted
                    val size = Int.SIZE_BYTES + name.size + (inner?.size ?: 0)
                    if (size > MAX_BYTES - VaultResumeCipher.OVERHEAD) return null
                    val bytes = ByteBuffer.allocate(size).putInt(name.size).put(name)
                    if (inner != null) bytes.put(inner)
                    clear = bytes.array()
                    val binding = binding(root)
                    encrypted = entry.solidFolder?.sealPaneState(binding, clear)
                        ?: entry.session.sealPaneState(binding, clear)
                } finally {
                    name.fill(0)
                    clear?.fill(0)
                }
                path = root
            }
            encrypted
        } catch (_: IOException) {
            null
        }
    }

    fun open(mountedRoot: Path, encrypted: ByteArray): Layer? {
        if (encrypted.size !in MIN_BYTES..MAX_BYTES) return null
        return try {
            val entry = activeEntry(mountedRoot)
            val binding = binding(mountedRoot.cryptomatorVaultRoot)
            val clear = entry.solidFolder?.openPaneState(binding, encrypted)
                ?: entry.session.openPaneState(binding, encrypted)
            try {
                if (clear.size < Int.SIZE_BYTES) return null
                val input = ByteBuffer.wrap(clear)
                val length = input.int
                if (length !in 0..input.remaining()) return null
                val name = Charsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(clear, Int.SIZE_BYTES, length)).toString()
                if (name.isNotEmpty() && name.split('/').any {
                    it.isEmpty() || it == "." || it == ".." || '\\' in it || '\u0000' in it
                }) return null
                input.position(Int.SIZE_BYTES + length)
                val size = input.remaining()
                if (size != 0 && size < MIN_BYTES) return null
                Layer(name, if (size == 0) null else ByteArray(size).also(input::get))
            } finally {
                clear.fill(0)
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun activeEntry(path: Path): CryptomatorSessions.Entry {
        val entry = mountedVaultEntry(path)
        if (entry == null || path.isLockedCryptomatorPath) throw IOException("Vault is locked")
        return entry
    }

    // Root identifiers are stable across mounts. Nested names never leave memory as AAD.
    private fun binding(root: Path): ByteArray {
        val locations = mutableListOf<String>()
        var path = root
        while (path.isCryptomatorPath) {
            locations.add(path.toAbsolutePath().normalize().toString())
            path = path.cryptomatorVaultRoot
        }
        locations.add(path.toAbsolutePath().normalize().toUri().toASCIIString())
        return (listOf(sessionId, paneId.toString()) + locations.asReversed())
            .joinToString("\u0000").toByteArray(Charsets.UTF_8)
    }

    companion object {
        const val MIN_BYTES = Int.SIZE_BYTES + VaultResumeCipher.OVERHEAD
        const val MAX_BYTES = 64 * 1024
    }
}

/** Archives inside a vault resume at their containing directory. */
internal fun Path.vaultResumeDirectory(): Path? {
    var source = this
    while (source.isArchivePath) source = source.archiveFile
    if (!source.isCryptomatorPath) return null
    return if (source == this) source else source.parent
}
