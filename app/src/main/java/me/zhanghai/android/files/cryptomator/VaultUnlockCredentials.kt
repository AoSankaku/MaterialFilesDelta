package me.zhanghai.android.files.cryptomator

import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import java8.nio.file.Path
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal enum class VaultUnlockMode { PASSWORD, BIOMETRIC, UNTIL_RESTART }

/** Per-vault Keystore keys and authenticated password envelopes outside Android backups. */
internal class VaultUnlockCredentials(private val context: Context) {
    private val directory = context.noBackupFilesDir.resolve("vault-unlock")
    private val keyguard get() = context.getSystemService(KeyguardManager::class.java)

    class Record(
        val mode: VaultUnlockMode,
        val boot: Int? = null,
        val alias: String? = null,
        val iv: ByteArray? = null,
        val ciphertext: ByteArray? = null,
        val proof: ByteArray? = null,
        val label: String? = null
    ) {
        fun withLabel(label: String?) = Record(mode, boot, alias, iv, ciphertext, proof, label)
    }

    class Managed(val id: String, val record: Record) {
        val reference: String get() = id.take(8)
    }

    class EnrollmentRequired(cause: Exception) : IOException(cause)
    class RestrictionIncomplete(cause: Exception) : IOException(cause)

    class Draft internal constructor(
        private val alias: String,
        val cipher: Cipher,
        private val mode: VaultUnlockMode,
        private val boot: Int?,
        private val aad: ByteArray
    ) : AutoCloseable {
        private var published = false

        fun encrypt(password: CharArray, proof: ByteArray): Record {
            require(password.size in 1..MAX_PASSWORD_CHARS && proof.size == PROOF_BYTES)
            val bytes = ByteBuffer.allocate(password.size * Char.SIZE_BYTES)
            return try {
                for (char in password) bytes.putChar(char)
                cipher.updateAAD(aad)
                Record(mode, boot, alias, cipher.iv, cipher.doFinal(bytes.array()), proof)
            } finally {
                bytes.array().fill(0)
            }
        }

        @Synchronized fun markPublished() { published = true }
        @Synchronized override fun close() {
            if (!published) {
                published = true
                deleteKey(alias)
            }
        }
    }

    fun canUseBiometrics(): Boolean = Build.VERSION.SDK_INT >= 30 &&
        context.getSystemService(BiometricManager::class.java)?.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        ) == BiometricManager.BIOMETRIC_SUCCESS

    fun canKeepUntilRestart(): Boolean = bootCount() != null && keyguard?.isDeviceSecure == true

    fun bootIsUsable(record: Record): Boolean = record.mode == VaultUnlockMode.UNTIL_RESTART &&
        record.alias != null && record.boot != null && record.boot == bootCount() &&
        keyguard?.let { it.isDeviceSecure && !it.isDeviceLocked } == true

    fun identity(root: Path, solid: Boolean, create: Boolean = false): String? = synchronized(fileGate) {
        if (!create && !directory.isDirectory) return null
        val keyStore = keyStore()
        val key = keyStore.getKey(INDEX_ALIAS, null) as? SecretKey ?: if (create) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, PROVIDER).apply {
                init(KeyGenParameterSpec.Builder(INDEX_ALIAS, KeyProperties.PURPOSE_SIGN).build())
            }.generateKey()
        } else return null
        val components = mutableListOf(if (solid) "solid" else "cryptomator")
        var outer = root
        while (outer.isCryptomatorPath) {
            components += outer.toAbsolutePath().normalize().toString()
            outer = outer.cryptomatorVaultRoot
        }
        components += LocalVaultAccess.backupIdentity(outer)
            ?: outer.toAbsolutePath().normalize().toUri().normalize().toASCIIString()
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        for (component in components.asReversed()) {
            val bytes = component.toByteArray(Charsets.UTF_8)
            try {
                mac.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                mac.update(bytes)
            } finally {
                bytes.fill(0)
            }
        }
        Base64.encodeToString(mac.doFinal(), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }

    fun prepare(id: String, mode: VaultUnlockMode): Draft {
        val boot = when (mode) {
            VaultUnlockMode.PASSWORD -> error("Password-only unlock has no credential")
            VaultUnlockMode.BIOMETRIC -> { check(canUseBiometrics()); null }
            VaultUnlockMode.UNTIL_RESTART -> { check(canKeepUntilRestart()); checkNotNull(bootCount()) }
        }
        val alias = KEY_PREFIX + UUID.randomUUID().toString()
        try {
            val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            if (mode == VaultUnlockMode.BIOMETRIC && Build.VERSION.SDK_INT >= 30) {
                spec.setUserAuthenticationRequired(true)
                    .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
                    .setInvalidatedByBiometricEnrollment(true)
            } else if (mode == VaultUnlockMode.UNTIL_RESTART && Build.VERSION.SDK_INT >= 35) {
                spec.setUnlockedDeviceRequired(true)
            }
            val key = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER).apply {
                init(spec.build())
            }.generateKey()
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.ENCRYPT_MODE, key)
            }
            return Draft(alias, cipher, mode, boot, binding(id, mode, boot))
        } catch (error: Exception) {
            deleteKey(alias)
            throw error
        }
    }

    fun decryptCipher(record: Record): Cipher {
        if (record.mode == VaultUnlockMode.UNTIL_RESTART && !bootIsUsable(record)) {
            throw IOException("Boot-scoped credential unavailable")
        }
        val key = keyStore().getKey(checkNotNull(record.alias), null) as? SecretKey
            ?: throw IOException("Vault unlock key unavailable")
        return Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, checkNotNull(record.iv)))
        }
    }

    fun decrypt(id: String, record: Record, cipher: Cipher): CharArray {
        cipher.updateAAD(binding(id, record.mode, record.boot))
        val bytes = cipher.doFinal(checkNotNull(record.ciphertext))
        try {
            check(bytes.size in 2..(MAX_PASSWORD_CHARS * 2) && bytes.size % 2 == 0)
            val input = ByteBuffer.wrap(bytes)
            return CharArray(bytes.size / 2) { input.char }
        } finally {
            bytes.fill(0)
        }
    }

    fun load(id: String): Record? = synchronized(fileGate) {
        val record = read(id) ?: return null
        if (record.mode == VaultUnlockMode.UNTIL_RESTART && record.alias != null &&
            runCatching { !keyStore().containsAlias(record.alias) }.getOrDefault(false)) {
            // A prior restriction may have deleted the key before Android finished writing.
            // Never re-arm that boot grant from an old record.
            runCatching { deleteRecord(id) }
            return null
        }
        if (record.mode == VaultUnlockMode.UNTIL_RESTART && record.alias != null &&
            (record.boot != bootCount() || keyguard?.isDeviceSecure != true)) {
            disarmBoot(id)
            return Record(record.mode, label = record.label)
        }
        record
    }

    fun save(id: String, record: Record, draft: Draft) = synchronized(fileGate) {
        require(record.mode != VaultUnlockMode.PASSWORD)
        if (record.mode == VaultUnlockMode.UNTIL_RESTART && !bootIsUsable(record)) {
            throw IOException("Boot-scoped credential unavailable")
        }
        val previous = read(id)
        write(id, record)
        if (read(id)?.alias != record.alias) throw IOException("Could not commit vault credential")
        draft.markPublished()
        previous?.alias?.let(::deleteKey)
    }

    fun listSaved(): List<Managed> = synchronized(fileGate) {
        recordIds().mapNotNull { id -> load(id)?.let { Managed(id, it) } }.toList()
    }

    /** Check the picked record again in case another pane changed it while confirming. */
    fun removeSaved(picked: Managed) = synchronized(fileGate) {
        requireCurrent(picked)
        forget(picked.id)
    }

    /** The management screen may replace only a boot grant, with a biometric key or enrollment. */
    fun requireBiometrics(picked: Managed, authenticatedDraft: Draft?) = synchronized(fileGate) {
        val current = requireCurrent(picked)
        require(current.mode == VaultUnlockMode.UNTIL_RESTART)
        val replacement = if (authenticatedDraft != null) {
            val password = try {
                decrypt(picked.id, current, decryptCipher(current))
            } catch (error: Exception) {
                throw EnrollmentRequired(error)
            }
            try {
                authenticatedDraft.encrypt(password, checkNotNull(current.proof)).withLabel(current.label)
            } finally {
                password.fill('\u0000')
            }
        } else Record(VaultUnlockMode.BIOMETRIC, label = current.label)
        require(replacement.mode == VaultUnlockMode.BIOMETRIC)
        // Invalidate the less restrictive key even if publishing the replacement fails.
        current.alias?.let(::deleteKeyChecked)
        try {
            write(picked.id, replacement)
            val observed = read(picked.id)
            if (observed?.mode != replacement.mode || observed.alias != replacement.alias) {
                throw IOException("Could not commit the restricted vault credential")
            }
            authenticatedDraft?.markPublished()
        } catch (error: Exception) {
            runCatching { deleteRecord(picked.id) }
            throw RestrictionIncomplete(error)
        }
    }

    fun rememberDisplayName(id: String, root: Path) = synchronized(fileGate) {
        val label = displayName(root) ?: return
        val record = read(id) ?: return
        if (record.label != label) write(id, record.withLabel(label))
    }

    private fun requireCurrent(picked: Managed): Record {
        val current = read(picked.id)
        if (current == null || current.mode != picked.record.mode || current.alias != picked.record.alias ||
            current.boot != picked.record.boot) throw IOException("The saved unlock method has changed")
        return current
    }

    fun forget(id: String) = synchronized(fileGate) {
        read(id)?.alias?.let(::deleteKeyChecked)
        try {
            deleteRecord(id)
        } catch (error: Exception) {
            throw RestrictionIncomplete(error)
        }
    }

    private fun deleteRecord(id: String) {
        val file = file(id)
        file.delete()
        if (file.baseFile.exists() || File(directory, "$id.bak").exists() || File(directory, "$id.new").exists()) {
            throw IOException("Could not remove saved vault credential")
        }
    }

    fun disarmBoot(id: String) = synchronized(fileGate) {
        val previous = read(id)
        if (previous?.mode != VaultUnlockMode.UNTIL_RESTART || previous.alias == null) return
        try {
            write(id, Record(previous.mode, label = previous.label))
        } catch (_: Exception) {
            file(id).delete()
        } finally {
            deleteKey(previous.alias)
        }
    }

    fun disarmAllBoot() = synchronized(fileGate) {
        for (id in recordIds()) disarmBoot(id)
    }

    fun hasArmedBoot(): Boolean = synchronized(fileGate) {
        recordIds().any { id -> load(id)?.let(::bootIsUsable) == true }
    }

    private fun recordIds() = directory.list().orEmpty().asSequence()
        // AtomicFile can recover a pre-Android 11 .bak on the next read.
        .map { it.removeSuffix(".bak") }.filter(ID::matches).distinct()

    private fun read(id: String): Record? {
        return try {
            val file = file(id)
            val bytes = file.openRead().use { it.readNBytesCompat(MAX_RECORD_BYTES + 1) }
            if (bytes.size > MAX_RECORD_BYTES) throw IOException("Vault credential envelope is oversized")
            val json = JSONObject(bytes.toString(Charsets.UTF_8))
            val mode = VaultUnlockMode.valueOf(json.getString("mode"))
            if (mode == VaultUnlockMode.PASSWORD) return null
            val label = json.optString("label").takeIf { it.isNotBlank() && it.length <= MAX_LABEL_CHARS }
            val alias = json.optString("alias")
            if (alias.isEmpty()) return Record(mode, label = label)
            require(ALIAS.matches(alias))
            val boot = if (mode == VaultUnlockMode.UNTIL_RESTART) json.getInt("boot").also { require(it >= 0) }
                else null
            val iv = Base64.decode(json.getString("iv"), Base64.NO_WRAP)
            val ciphertext = Base64.decode(json.getString("encrypted"), Base64.NO_WRAP)
            val proof = Base64.decode(json.getString("proof"), Base64.NO_WRAP)
            require(iv.size == 12 && ciphertext.size in 18..(MAX_PASSWORD_CHARS * 2 + 16) && proof.size == PROOF_BYTES)
            Record(mode, boot, alias, iv, ciphertext, proof, label)
        } catch (_: Exception) {
            null
        }
    }

    private fun write(id: String, record: Record) {
        val bytes = JSONObject().apply {
            put("mode", record.mode.name)
            record.label?.let { put("label", it) }
            record.alias?.let { put("alias", it) }
            record.boot?.let { put("boot", it) }
            record.iv?.let { put("iv", Base64.encodeToString(it, Base64.NO_WRAP)) }
            record.ciphertext?.let { put("encrypted", Base64.encodeToString(it, Base64.NO_WRAP)) }
            record.proof?.let { put("proof", Base64.encodeToString(it, Base64.NO_WRAP)) }
        }.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_RECORD_BYTES)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Could not create vault unlock storage")
        val file = file(id)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private fun file(id: String): AtomicFile {
        require(ID.matches(id))
        return AtomicFile(File(directory, id))
    }

    private fun bootCount(): Int? = runCatching {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 }
    }.getOrNull()

    private fun binding(id: String, mode: VaultUnlockMode, boot: Int?) =
        "material-files:vault-unlock:1:$id:${mode.name}:${boot ?: -1}".toByteArray(Charsets.US_ASCII)

    private fun java.io.InputStream.readNBytesCompat(maximum: Int): ByteArray {
        val bytes = ByteArray(maximum)
        var size = 0
        while (size < maximum) {
            val count = read(bytes, size, maximum - size)
            if (count < 0) break
            size += count
        }
        return bytes.copyOf(size)
    }

    companion object {
        private const val PROVIDER = "AndroidKeyStore"
        private const val KEY_PREFIX = "vault-unlock-key-"
        private const val INDEX_ALIAS = "vault-unlock-index"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val MAX_RECORD_BYTES = 16 * 1024
        private const val MAX_PASSWORD_CHARS = 4096
        private const val MAX_LABEL_CHARS = 160
        private const val PROOF_BYTES = org.deltavault.core.VaultResumeCipher.OVERHEAD
        private val ID = Regex("[A-Za-z0-9_-]{43}")
        private val ALIAS = Regex("$KEY_PREFIX[0-9a-f-]{36}")
        private val fileGate = Any()

        private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

        private fun deleteKey(alias: String) {
            runCatching { keyStore().deleteEntry(alias) }
        }

        private fun deleteKeyChecked(alias: String) {
            val store = keyStore()
            store.deleteEntry(alias)
            if (store.containsAlias(alias)) throw IOException("Could not delete vault key")
        }

        // A nested directory name belongs to the encrypted contents. Leave it out of settings.
        fun displayName(root: Path): String? = if (root.isCryptomatorPath) null else {
            root.fileName?.toString()?.filterNot {
                it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt()
            }?.take(MAX_LABEL_CHARS)?.takeIf { it.isNotBlank() }
        }
    }
}
