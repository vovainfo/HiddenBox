package dev.hiddenbox

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileNotFoundException
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator

class VaultLinksTest {
    @get:Rule val temp = TemporaryFolder()
    private val kdf = PasswordKey { password, salt -> sha().digest(salt + password) }
    private val crypto = VideoBox(kdf)
    private var links = VaultLinks()
    private val disks = mutableMapOf<String, TestDisk>()
    private fun token(password: String) = links.token(kdf, password.toByteArray())
    private fun link(name: String, password: String): VaultLink {
        val disk = TestDisk(temp.newFolder())
        disks[name] = disk
        return Vault.create(disk, crypto, password.toByteArray()).use {
            it.mkdir(ROOT, name)
            VaultLink(name, "content://test/$name", "local-$name", token(password), sha().digest(it.header).toHexString())
        }
    }

    private fun open(password: String) = links.unlock(token(password), password.toByteArray(), crypto) {
        disks.getValue(it.document)
    }

    @Test fun passwordsSelectOnlyTheirOwnFolderAfterRestart() {
        val phone = link("phone", "секрет")
        val card = link("sd", "second")
        links = links.connect(phone).connect(card)
        val encoded = links.encode()
        assertFalse(String(encoded).contains("секрет"))
        links = VaultLinks.decode(encoded)
        val previous = open("секрет")
        assertEquals("phone", previous.entries.single().name)
        previous.close()
        open("second").use { assertEquals("sd", it.entries.single().name) }
        assertThrows(SessionClosed::class.java) { previous.localSecret() }
        assertThrows(ActionError::class.java) {
            links.unlock(token("wrong"), "wrong".toByteArray(), crypto) { error("should not access any volume") }
        }
        assertThrows(GeneralSecurityException::class.java) {
            links.unlock(phone.token, "wrong".toByteArray(), crypto) { disks.getValue("phone") }
        }
    }

    @Test fun missingDriveDoesNotBlockOrProbeOtherFolders() {
        val phone = link("phone", "a")
        val usb = link("usb", "b")
        links = links.connect(phone).connect(usb)
        val calls = mutableListOf<String>()
        assertThrows(MissingVolume::class.java) {
            links.unlock(usb.token, "b".toByteArray(), crypto) {
                calls.add(it.document)
                throw FileNotFoundException()
            }
        }
        assertEquals(listOf("usb"), calls)
        assertThrows(MissingVolume::class.java) {
            links.unlock(usb.token, "b".toByteArray(), crypto) { disks.getValue("phone") }
        }
        open("a").close()
        open("b").close()
    }

    @Test fun matchingPasswordOrRestoredCopyDoesNotReplaceMapping() {
        val original = link("one", "shared")
        val other = link("two", "shared")
        links = links.connect(original)
        assertSame(links, links.connect(other))
        val copy = original.copy(document = "copy", address = "content://test/copy", localId = "copy-id")
        assertSame(links, links.connect(copy))
        assertNull(links.find("two"))
        assertNull(links.find("copy"))
        open("shared").use { assertEquals("one", it.entries.single().name) }
        Vault.unlock(disks.getValue("two"), crypto, "shared".toByteArray()).use {
            assertEquals("two", it.entries.single().name)
        }
    }

    @Test fun legacyPasswordMustUnlockTheRealFolderBeforeBinding() {
        val one = link("one", "previous")
        links = VaultLinks.migrate(one.copy(token = "", headerHash = ""), true)
        links = VaultLinks.decode(links.encode())
        assertNotNull(links.legacy)
        assertThrows(GeneralSecurityException::class.java) { open("wrong") }
        assertNotNull(links.legacy)
        open("previous").use { assertEquals("one", it.entries.single().name) }
        links = links.connect(one.copy(token = token("previous")))
        assertNull(links.legacy)
        assertEquals(one.localId, links.biometricId)
        assertNull(links.resolve(token("wrong")))
        open("previous").close()
    }

    @Test fun onlyOneBiometricTargetAndForgetDoesNotDeleteData() {
        val one = link("one", "a")
        val two = link("two", "b")
        links = links.connect(one).connect(two).designate(one.localId)
        links = VaultLinks.decode(links.designate(two.localId).encode())
        assertEquals(two, links.biometric)
        val files = disks.getValue("one").names()
        open("a").use {
            assertThrows(GeneralSecurityException::class.java) { it.confirmPassword(crypto, "b".toByteArray()) }
            it.confirmPassword(crypto, "a".toByteArray())
        }
        links = links.forget(one.localId)
        assertNull(links.resolve(token("a")))
        assertEquals(two, links.biometric)
        assertEquals(files, disks.getValue("one").names())
        open("b").close()
        links = links.forget(two.localId)
        assertFalse(links.configured)
        assertNull(links.biometric)
        Vault.unlock(disks.getValue("one"), crypto, "a".toByteArray()).close()
    }

    @Test fun newGrantPreservesIdentityAndLocalStateButDifferentHeaderDoesNot() {
        val first = link("one", "pass")
        links = links.connect(first).designate(first.localId)
        val replacement = first.copy(address = "content://new-grant/one", localId = "new")
        links = links.connect(replacement)
        assertEquals(first.localId, links.find("one")!!.localId)
        assertEquals(replacement.address, links.biometric!!.address)
        assertSame(links, links.connect(replacement.copy(headerHash = "different")))
        assertThrows(IllegalArgumentException::class.java) { links.designate("unknown") }
    }

    @Test fun encryptedDirectoryRequiresTheSameDeviceKeyAndAuthenticData() {
        val keygen = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = keygen.generateKey()
        val first = link("local-folder", "secret")
        links = links.connect(first).designate(first.localId)
        val sealed = links.seal(key)
        assertFalse(String(sealed).contains(first.address))
        assertFalse(String(sealed).contains(first.token))
        assertFalse(sealed.contentEquals(links.seal(key)))
        assertEquals(first, VaultLinks.unseal(key, sealed).biometric)
        assertThrows(GeneralSecurityException::class.java) { VaultLinks.unseal(keygen.generateKey(), sealed) }
        sealed[20]++
        assertThrows(GeneralSecurityException::class.java) { VaultLinks.unseal(key, sealed) }
    }

    @Test fun importsRemainSeparateEvenWithTheSamePassword() {
        link("one", "same")
        link("two", "same")
        val journal = TestJournal()
        val pending = Batch(listOf("content://test/first"), ROOT, false)
        Vault.unlock(disks.getValue("one"), crypto, "same".toByteArray()).use {
            it.save(pending, journal)
        }
        Vault.unlock(disks.getValue("two"), crypto, "same".toByteArray()).use { other ->
            assertThrows(GeneralSecurityException::class.java) { other.pending(journal) }
            assertNull(other.pending(TestJournal()))
        }
        Vault.unlock(disks.getValue("one"), crypto, "same".toByteArray()).use {
            assertEquals(pending, it.pending(journal))
        }
    }

    @Test fun restoredCopyCanBeLinkedOnlyAfterExplicitlyForgettingOriginal() {
        val original = link("original", "password")
        links = links.connect(original)
        val backup = TestDisk(temp.newFolder())
        val restored = TestDisk(temp.newFolder())
        open("password").use { v ->
            v.duplicate(backup, crypto, true, {}, { _, _ -> }).use { copy ->
                copy.duplicate(restored, crypto, false, {}, { _, _ -> }).close()
            }
        }
        disks["restored"] = restored
        val candidate = original.copy(document = "restored", address = "new", localId = "new-key")
        links = links.connect(candidate)
        open("password").use { assertSame(disks["original"], it.disk) }
        links = links.forget(original.localId)
        links = links.connect(candidate.copy(token = token("password")))
        open("password").use { assertSame(restored, it.disk) }
    }

    @Test fun noSmallFixedLimitAndNoLookupAfterCorruptRecord() {
        repeat(150) { i ->
            links = links.connect(VaultLink("doc$i", "uri$i", "key$i", token("pw$i"), "header$i"))
        }
        val encoded = links.encode()
        val reloaded = VaultLinks.decode(encoded)
        repeat(150) { i -> assertEquals("doc$i", reloaded.resolve(token("pw$i"))!!.document) }
        assertThrows(Exception::class.java) { VaultLinks.decode(encoded.copyOf(encoded.size - 5)) }
        assertThrows(InvalidBox::class.java) { VaultLinks.decode(encoded + 1.toByte()) }
    }
}
