package dev.hiddenbox

import java.io.DataInputStream
import java.io.IOException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// The same directory may be granted through the parent tree or directly.
// Keep its local identity (journal, view preferences, Keystore alias) across a new grant.
internal data class VaultLink(
    val document: String, val address: String, val localId: String,
    val token: String = "", val headerHash: String = ""
)

internal class MissingVolume : IOException()

internal class VaultLinks(
    private val salt: ByteArray = ByteArray(16).also(SecureRandom()::nextBytes),
    private val records: List<VaultLink> = emptyList(),
    val biometricId: String? = null
) {
    val configured get() = records.isNotEmpty()
    val legacy get() = records.singleOrNull()?.takeIf { it.token.isEmpty() }
    val biometric get() = records.firstOrNull { it.localId == biometricId }

    fun find(document: String) = records.firstOrNull { it.document == document }

    fun token(kdf: PasswordKey, password: ByteArray): String {
        val key = kdf.derive(password, salt)
        return try { sha().digest(key).toHexString() } finally { key.fill(0) }
    }

    // A migrated 1.0.2 folder has no selector until the first successful password unlock.
    // Matching a selector never replaces authentication against the real vault header.
    fun resolve(token: String) = legacy ?: records.singleOrNull { it.token == token }

    fun unlock(token: String, password: ByteArray, crypto: VideoBox, open: (VaultLink) -> Bucket): Vault {
        val record = resolve(token) ?: throw ActionError("Неверный пароль.")
        val disk = try {
            open(record).also {
                if (record.headerHash.isNotEmpty() &&
                    sha().digest(it.bytes(HEADER, 512)).toHexString() != record.headerHash) throw MissingVolume()
            }
        } catch (_: IOException) { throw MissingVolume() }
        catch (_: SecurityException) { throw MissingVolume() }
        catch (_: IllegalArgumentException) { throw MissingVolume() }
        return Vault.unlock(disk, crypto, password)
    }

    fun connect(candidate: VaultLink): VaultLinks {
        require(candidate.token.isNotEmpty() && candidate.headerHash.isNotEmpty())
        val current = find(candidate.document)
        if (records.any { it.document != candidate.document &&
                (it.token == candidate.token || it.token.isEmpty()) }) return this
        if (current != null && current.headerHash.isNotEmpty() && current.headerHash != candidate.headerHash)
            return this
        val link = candidate.copy(localId = current?.localId ?: candidate.localId)
        if (link == current) return this
        return VaultLinks(salt, records.filterNot { it.document == link.document } + link, biometricId)
    }

    fun designate(id: String?): VaultLinks {
        require(id == null || records.any { it.localId == id })
        return VaultLinks(salt, records, id)
    }

    fun forget(id: String): VaultLinks {
        val rest = records.filterNot { it.localId == id }
        require(rest.size < records.size)
        return if (rest.isEmpty()) VaultLinks()
            else VaultLinks(salt, rest, biometricId?.takeUnless { it == id })
    }

    fun seal(key: SecretKey): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(ALIAS.toByteArray())
        val clear = encode()
        return try {
            check(cipher.iv.size == 12)
            cipher.iv + cipher.doFinal(clear)
        } finally { clear.fill(0) }
    }

    fun encode() = binary {
        writeInt(1)
        write(salt)
        writeUTF(biometricId.orEmpty())
        writeInt(records.size)
        for (link in records) {
            writeUTF(link.document)
            writeUTF(link.address)
            writeUTF(link.localId)
            writeUTF(link.token)
            writeUTF(link.headerHash)
        }
    }

    companion object {
        const val ALIAS = "hb-vault-links-v1"

        fun unseal(key: SecretKey, encrypted: ByteArray): VaultLinks {
            checkBox(encrypted.size >= 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, 12))
            cipher.updateAAD(ALIAS.toByteArray())
            val clear = cipher.doFinal(encrypted, 12, encrypted.size - 12)
            return try { decode(clear) } finally { clear.fill(0) }
        }

        fun migrate(link: VaultLink, biometric: Boolean) =
            VaultLinks(records = listOf(link), biometricId = link.localId.takeIf { biometric })

        fun decode(data: ByteArray): VaultLinks = DataInputStream(data.inputStream()).use { input ->
            checkBox(input.readInt() == 1)
            val salt = ByteArray(16).also(input::readFully)
            val assigned = input.readUTF().ifEmpty { null }
            val records = List(input.number(input.available() / 10)) {
                VaultLink(input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF(), input.readUTF())
            }
            checkBox(input.available() == 0 && records.distinctBy { it.document }.size == records.size &&
                records.distinctBy { it.localId }.size == records.size &&
                records.distinctBy { it.token }.size == records.size &&
                (assigned == null || records.any { it.localId == assigned }))
            VaultLinks(salt, records, assigned)
        }
    }
}
