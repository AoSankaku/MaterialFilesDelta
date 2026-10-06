/*
 * Copyright (c) 2026 Material Files contributors
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import me.zhanghai.android.files.provider.webdav.client.PasswordAuthentication

internal object NextcloudCredentialEncryption {
    private const val KEY_ALIAS = "nextcloud_app_password"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_LENGTH_BITS = 128
    private const val SAFE_ERROR = "Nextcloud credentials could not be decrypted. Sign in again."

    class EncryptedCredential internal constructor(
        val ciphertext: String,
        val iv: String
    ) {
        override fun toString(): String = "EncryptedCredential(<redacted>)"
    }

    fun encrypt(context: Context, appPassword: String): EncryptedCredential {
        return encryptText(context, appPassword)
    }

    fun encryptText(context: Context, text: String): EncryptedCredential {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val encrypted = cipher.doFinal(text.toByteArray(Charsets.UTF_8))
            return EncryptedCredential(
                Base64.encodeToString(encrypted, Base64.NO_WRAP),
                Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
            )
        } catch (_: Exception) {
            throw IOException("Nextcloud credentials could not be stored securely. Sign in again.")
        }
    }

    fun decryptAuthentication(context: Context, ciphertext: String, iv: String): PasswordAuthentication {
        val appPassword = decryptText(context, ciphertext, iv)
        return PasswordAuthentication(appPassword)
    }

    fun decryptText(context: Context, ciphertext: String, iv: String): String {
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, getOrCreateKey(),
                GCMParameterSpec(GCM_TAG_LENGTH_BITS, Base64.decode(iv, Base64.NO_WRAP))
            )
            val appPassword = cipher.doFinal(Base64.decode(ciphertext, Base64.NO_WRAP))
                .toString(Charsets.UTF_8)
            if (appPassword.isEmpty()) {
                throw IOException(SAFE_ERROR)
            }
            return appPassword
        } catch (_: Exception) {
            throw IOException(SAFE_ERROR)
        }
    }

    @Synchronized
    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return keyGenerator.generateKey()
    }
}
