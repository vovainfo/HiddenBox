package dev.hiddenbox

import android.annotation.TargetApi
import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class QuickUnlock(private val context: Context, folder: Uri) {
    private val alias = "hb-" + binding(folder)
    private val file = File(context.noBackupFilesDir, alias)
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val enabled get() = Build.VERSION.SDK_INT >= 28 && file.isFile

    fun disable() {
        file.delete()
        store().deleteEntry(alias)
    }

    @Suppress("DEPRECATION")
    private fun generate(): SecretKey {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).setUserAuthenticationRequired(true)
            .setInvalidatedByBiometricEnrollment(true)
        if (Build.VERSION.SDK_INT >= 30)
            spec.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        else spec.setUserAuthenticationValidityDurationSeconds(-1)
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec.build()); generateKey()
        }
    }

    @TargetApi(28)
    fun request(host: Activity, signal: CancellationSignal, enrollment: Vault?,
                result: (ByteArray?, ByteArray?, String?) -> Unit) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val data = if (enrollment == null) file.readBytes() else byteArrayOf()
        val header = enrollment?.header ?: data.copyOfRange(0, data.size - 60)
        if (enrollment != null) cipher.init(Cipher.ENCRYPT_MODE, generate())
        else {
            val iv = data.copyOfRange(header.size, header.size + 12)
            cipher.init(Cipher.DECRYPT_MODE, store().getKey(alias, null) as SecretKey, GCMParameterSpec(128, iv))
        }
        val prompt = BiometricPrompt.Builder(host)
            .setTitle(if (enrollment == null) "Открыть HiddenBox" else "Подключить быстрый вход")
            .setNegativeButton("Отмена", host.mainExecutor) { _, _ -> result(null, null, "Вход отменён") }
            .build()
        prompt.authenticate(BiometricPrompt.CryptoObject(cipher), signal, host.mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!signal.isCanceled) result(null, null, errString.toString())
                }
                override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                    if (signal.isCanceled) return
                    try {
                        val approved = checkNotNull(auth.cryptoObject?.cipher)
                        approved.updateAAD(header + alias.toByteArray())
                        if (enrollment == null) {
                            result(header, approved.doFinal(data, header.size + 12, 48), null)
                        } else {
                            val secret = enrollment.localSecret()
                            try {
                                checkBox(approved.iv.size == 12)
                                val encrypted = approved.doFinal(secret)
                                checkBox(encrypted.size == 48)
                                file.writeBytes(header + approved.iv + encrypted)
                            } finally { secret.fill(0) }
                            result(null, null, null)
                        }
                    } catch (_: Exception) {
                        result(null, null, "Биометрический ключ недоступен. Используйте пароль.")
                    }
                }
            })
    }
}
