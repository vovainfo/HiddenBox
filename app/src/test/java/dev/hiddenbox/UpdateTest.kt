package dev.hiddenbox

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.URL
import java.util.concurrent.CancellationException

class UpdateTest {
    private val installed = "1.0-beta4"
    private val asset = """{"name":"HiddenBox-1.0-beta5.apk","size":3,"state":"uploaded","digest":null}"""
    private fun release(tag: String, assets: String = asset, draft: Boolean = false, pre: Boolean = true) =
        """{"tag_name":"$tag","draft":$draft,"prerelease":$pre,"body":" Исправления ","assets":[$assets]}"""

    @Test fun numericOrderingAndEquivalentTags() {
        val versions = listOf("1.0-alpha1", "1.0-beta2", "v1.0-beta10", "1.0-rc.1",
            "1.0", "1.0.1", "1.2", "1.10", "2.0")
        versions.map { parseVersion(it)!! }.zipWithNext { a, b -> assertTrue(a < b) }
        assertEquals(parseVersion("v1.0.0"), parseVersion("1.0"))
        assertEquals(parseVersion("1.0-beta.4"), parseVersion(installed))
        listOf("v1", "../2.0", "1.0-beta", "1.0.0/../", "999999999999.0").forEach {
            assertNull(parseVersion(it))
        }
    }

    @Test fun betaChoosesNewestUploadedApkRegardlessOfOrder() {
        val json = listOf(release("v4.0", draft = true), release("v1.0-beta5"),
            release("v1.0-beta3"), release("2.0", assets = ""), release("nightly"))
        val update = findUpdate(json.toString(), installed)!!
        assertEquals("https://github.com/vovainfo/HiddenBox/releases/download/v1.0-beta5/HiddenBox-1.0-beta5.apk", update.url)
        assertEquals("Исправления", update.notes)
        assertEquals(3L, update.size)
        assertNull(update.digest)
    }

    @Test fun stableExcludesPreviewsAndNeverDowngrades() {
        val json = listOf(release("2.0-beta2", pre = false), release("2.0"), release("1.1", pre = false))
        assertEquals("1.1", findUpdate(json.toString(), "1.0")!!.tag)
        assertNull(findUpdate(json.toString(), "1.1"))
        assertNull(findUpdate(listOf(release("1.0-beta3"), release("v1.0.0-beta4")).toString(), installed))
    }

    @Test fun emptyReleasesAndUnusableAssetsAreReported() {
        assertThrows(ActionError::class.java) { findUpdate("[]", installed) }
        for (assets in listOf("", asset.replace("uploaded", "new"), asset.replace("3", "999999999"),
            asset.replace("HiddenBox", "../HiddenBox"), asset.replace("null", "\"sha256:bad\""),
            asset.replace("apk", "zip"), asset.replace("HiddenBox", "one") + "," + asset.replace("HiddenBox", "two"))) {
            assertThrows(ActionError::class.java) { findUpdate(listOf(release("1.0-beta5", assets)).toString(), installed) }
        }
    }

    @Test fun canonicalFilenameWinsOverExtraApks() {
        val assets = asset.replace("HiddenBox", "test") + "," + asset
        val update = findUpdate(listOf(release("v1.0-beta5", assets)).toString(), installed)
        assertEquals("HiddenBox-1.0-beta5.apk", update?.name)
    }

    @Test fun onlyGithubHttpsRedirects() {
        assertTrue(trustedGithubUrl(URL("https://release-assets.githubusercontent.com/a?token=test")))
        for (url in listOf("http://github.com/a", "https://github.com.evil.test/", "https://example.com@github.com/",
            "https://github.com:8443/a", "https://raw.githubusercontent.com/a", "file:///a"))
            assertFalse(trustedGithubUrl(URL(url)))
    }

    @Test fun rejectSubstitutionDowngradeAndWrongTag() {
        val current = ApkInfo("dev.hiddenbox.prototype", installed, 7, setOf("key"))
        val apk = current.copy(version = "1.0-beta5", code = 8)
        verifyUpdate(current, apk, "v1.0-beta5")
        for (other in listOf(apk.copy(id = "other"), apk.copy(signers = emptySet()), apk.copy(signers = setOf("other")),
            apk.copy(code = 7), apk.copy(code = 1), apk.copy(version = null), apk.copy(version = "1.0-beta6")))
            assertThrows(ActionError::class.java) { verifyUpdate(current, other, "v1.0-beta5") }
        assertThrows(ActionError::class.java) { verifyUpdate(current, apk.copy(version = "1.0-beta2"), "v1.0-beta2") }
    }

    @Test fun requireCompleteDownloadAndMatchingChecksum() {
        val digest = "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val update = AppRelease("1.0", "app.apk", 3, digest, "")
        val output = ByteArrayOutputStream()
        copyApk(update, "abc".byteInputStream(), output, {}) { assertEquals(3L, it) }
        assertEquals("abc", output.toString("UTF-8"))
        for (body in listOf("ab", "abcd", "abd")) {
            assertThrows(ActionError::class.java) {
                copyApk(update, body.byteInputStream(), ByteArrayOutputStream(), {}) {}
            }
        }
        assertThrows(CancellationException::class.java) {
            copyApk(update, "abc".byteInputStream(), ByteArrayOutputStream(), { throw CancellationException() }) {}
        }
    }
}
