package dev.hiddenbox

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey

// A local presentation preference. The vault key and password are never used here.
internal class CalculatorGate(context: Context) {
    private val record = AtomicFile(File(context.noBackupFilesDir, "calculator-code"))
    var configured by mutableStateOf(record.baseFile.exists())
        private set
    var revision by mutableIntStateOf(0)
        private set
    var admitted by mutableStateOf(false)
        private set

    fun reset() {
        revision++
        admitted = false
    }

    private fun tag(code: String, create: Boolean): ByteArray {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(ALIAS, null) as? SecretKey ?: run {
            check(create)
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_HMAC_SHA256, "AndroidKeyStore")
            generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN).build())
            generator.generateKey()
        }
        val input = code.toByteArray(Charsets.US_ASCII)
        return try {
            Mac.getInstance("HmacSHA256").run { init(key); doFinal(input) }
        } finally { input.fill(0) }
    }

    suspend fun save(code: String): Boolean {
        if (!validCalculatorCode(code)) return false
        val start = revision
        val written = safely {
            val tag = tag(code, true)
            currentCoroutineContext().ensureActive()
            val out = record.startWrite()
            try {
                out.write(tag)
                record.finishWrite(out)
            } catch (e: Exception) {
                record.failWrite(out)
                throw e
            }
            MessageDigest.isEqual(record.readFully(), tag)
        }
        if (!written || revision != start) return false
        configured = true
        reset()
        return true
    }

    suspend fun checkCode(code: String): Boolean {
        if (!configured || !validCalculatorCode(code)) return false
        val start = revision
        val accepted = safely { MessageDigest.isEqual(record.readFully(), tag(code, false)) }
        if (!accepted || revision != start) return false
        admitted = true
        return true
    }

    private suspend fun safely(action: suspend () -> Boolean): Boolean = try {
        withContext(Dispatchers.IO) { codeLock.withLock { action() } }
    } catch (e: CancellationException) { throw e }
    catch (_: Exception) { false }

    private companion object {
        const val ALIAS = "hb-calculator-v1"
        val codeLock = Mutex()
    }
}
