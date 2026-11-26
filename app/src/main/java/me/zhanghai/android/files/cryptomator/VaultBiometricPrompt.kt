package me.zhanghai.android.files.cryptomator

import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import javax.crypto.Cipher

@RequiresApi(30)
internal fun authenticateVaultCipher(
    context: Context,
    title: CharSequence,
    cipher: Cipher,
    signal: CancellationSignal,
    result: (Cipher?) -> Unit
) {
    val executor = context.mainExecutor
    val prompt = BiometricPrompt.Builder(context)
        .setTitle(title)
        .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
        .setNegativeButton(context.getString(android.R.string.cancel), executor) { _, _ -> result(null) }
        .build()
    prompt.authenticate(BiometricPrompt.CryptoObject(cipher), signal, executor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationError(code: Int, message: CharSequence) = result(null)

            override fun onAuthenticationSucceeded(authentication: BiometricPrompt.AuthenticationResult) {
                result(authentication.cryptoObject?.cipher?.takeIf { it === cipher })
            }
        })
}
