package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.util.AtomicFile
import android.util.Base64
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.json.JSONObject

internal enum class VaultExitAction { LOCK, KEEP_UNLOCKED }

/** Only opaque folder identifiers and the user's choices are saved. */
internal class VaultExitSettings(context: Context) {
    private val file = AtomicFile(context.noBackupFilesDir.resolve("vault-exit.json"))

    class Choices internal constructor(
        private var secret: ByteArray?,
        private var global: VaultExitAction?,
        private val folders: MutableMap<String, VaultExitAction>
    ) {
        fun action(folder: List<String>): VaultExitAction? =
            secret?.let { folders[folderKey(it, folder)] } ?: global

        fun remember(folder: List<String>, action: VaultExitAction, forAll: Boolean) {
            if (forAll) {
                global = action
                folders.clear()
                secret = null
            } else {
                val key = secret ?: ByteArray(32).also {
                    SecureRandom().nextBytes(it)
                    secret = it
                }
                folders[folderKey(key, folder)] = action
            }
        }

        internal fun encode(): ByteArray = JSONObject().apply {
            global?.let { put("global", it.name) }
            secret?.let { put("key", Base64.encodeToString(it, Base64.NO_WRAP)) }
            put("folders", JSONObject(folders.mapValues { it.value.name }))
        }.toString().toByteArray(Charsets.UTF_8)
    }

    fun read(): Choices = runCatching {
        val state = JSONObject(file.readFully().toString(Charsets.UTF_8))
        val global = VaultExitAction.entries.firstOrNull { it.name == state.optString("global") }
        val secret = state.optString("key").takeIf { it.isNotEmpty() }?.let {
            Base64.decode(it, Base64.DEFAULT).takeIf { key -> key.size == 32 }
        }
        val saved = state.optJSONObject("folders")
        val folders = mutableMapOf<String, VaultExitAction>()
        if (secret != null && saved != null) {
            for (key in saved.keys()) {
                VaultExitAction.entries.find { it.name == saved.optString(key) }?.let { folders[key] = it }
            }
        }
        Choices(secret, global, folders)
    }.getOrElse { Choices(null, null, mutableMapOf()) }

    fun save(choices: Choices) {
        val output = file.startWrite()
        try {
            output.write(choices.encode())
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    fun reset() = save(Choices(null, null, mutableMapOf()))

    companion object {
        private fun folderKey(secret: ByteArray, folder: List<String>): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret, "HmacSHA256"))
            for (component in folder) {
                val bytes = component.toByteArray(Charsets.UTF_8)
                try {
                    mac.update(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(bytes.size).array())
                    mac.update(bytes)
                } finally {
                    bytes.fill(0)
                }
            }
            return Base64.encodeToString(mac.doFinal(), Base64.NO_WRAP)
        }
    }
}
