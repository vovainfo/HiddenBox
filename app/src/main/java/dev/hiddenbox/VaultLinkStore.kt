package dev.hiddenbox

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.core.net.toUri
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

internal fun Uri.documentId(): String = DocumentsContract.getDocumentId(this)
internal fun Uri.localId() = sha().digest(documentId().toByteArray()).toHexString()
internal fun VaultLinks.localId(uri: Uri) = find(uri.documentId())?.localId ?: uri.localId()

// One authenticated, atomic record in private, non-backed-up storage.
internal class VaultLinkStore(private val app: Context) {
    private val file = AtomicFile(File(app.noBackupFilesDir, "vault-links"))
    private val prefs = app.getSharedPreferences("collection", Context.MODE_PRIVATE)
    private val alias = VaultLinks.ALIAS

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    fun load(): VaultLinks {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) {
            val address = prefs.getString("folder", null) ?: return VaultLinks()
            val uri = address.toUri()
            val id = binding(uri)
            val legacy = VaultLinks.migrate(VaultLink(uri.documentId(), address, id), QuickUnlock(app, id).enabled)
            prefs.edit().putBoolean("grid-$id", prefs.getBoolean("grid", true))
                .putBoolean("exportOpen-$id", prefs.getBoolean("exportOpen", false)).commit()
            save(legacy)
            return legacy
        }
        return VaultLinks.unseal(key(false), file.readFully())
    }

    fun save(links: VaultLinks) {
        val encrypted = links.seal(key(true))
        val out = file.startWrite()
        try {
            out.write(encrypted)
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        check(file.readFully().contentEquals(encrypted))
        if (prefs.contains("folder")) prefs.edit().remove("folder").remove("grid").remove("exportOpen").commit()
    }
}
