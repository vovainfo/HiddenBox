package dev.hiddenbox

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private const val REPO = "vovainfo/HiddenBox"
private const val MAX_APK = 128L * MIB
private val versionPattern = Regex("""v?(\d+)\.(\d+)(?:\.(\d+))?(?:-(alpha|beta|rc)[.-]?(\d+))?""", RegexOption.IGNORE_CASE)

internal data class AppVersion(val major: Int, val minor: Int, val patch: Int, val stage: Int, val build: Int) :
    Comparable<AppVersion> {
    val stable get() = stage == 3
    override fun compareTo(other: AppVersion) = compareValuesBy(this, other,
        AppVersion::major, AppVersion::minor, AppVersion::patch, AppVersion::stage, AppVersion::build)
}

internal fun parseVersion(text: String): AppVersion? {
    val parts = versionPattern.matchEntire(text)?.groupValues ?: return null
    val stage = listOf("alpha", "beta", "rc", "").indexOf(parts[4].lowercase())
    return AppVersion(parts[1].toIntOrNull() ?: return null, parts[2].toIntOrNull() ?: return null,
        parts[3].ifEmpty { "0" }.toIntOrNull() ?: return null, stage,
        parts[5].ifEmpty { "0" }.toIntOrNull() ?: return null)
}

internal data class AppRelease(val tag: String, val name: String, val size: Long, val digest: String?, val notes: String) {
    val url get() = "https://github.com/$REPO/releases/download/$tag/$name"
}

private val apkName = Regex("""[A-Za-z0-9._-]+\.apk""", RegexOption.IGNORE_CASE)

private fun JsonObject.apk(tag: String): AppRelease? {
    val files = getAsJsonArray("assets").map { it.asJsonObject }
        .filter { it["state"].asString == "uploaded" && apkName.matches(it["name"].asString) }
    val version = tag.removePrefix("v").removePrefix("V")
    val asset = files.singleOrNull { it["name"].asString.equals("HiddenBox-$version.apk", true) }
        ?: files.singleOrNull() ?: return null
    val digest = asset["digest"]?.takeUnless { it.isJsonNull }?.asString
    val notes = get("body")?.takeUnless { it.isJsonNull }?.asString.orEmpty().trim().take(1500)
    return AppRelease(tag, asset["name"].asString, asset["size"].asLong, digest, notes)
}

// GitHub /latest omits pre-releases. Compare tags numerically, independent of publication order.
internal fun findUpdate(json: String, installed: String): AppRelease? {
    val current = parseVersion(installed) ?: throw ActionError("Не удалось определить установленную версию.")
    val releases = JsonParser.parseString(json).asJsonArray
    if (releases.size() == 0) throw ActionError("На GitHub пока нет опубликованных релизов.")
    val candidates = releases.mapNotNull {
        val release = it.asJsonObject
        if (release["draft"].asBoolean) return@mapNotNull null
        val tag = release["tag_name"].asString
        val version = parseVersion(tag) ?: return@mapNotNull null
        if (current.stable && (!version.stable || release["prerelease"].asBoolean)) return@mapNotNull null
        if (version <= current) return@mapNotNull null
        version to release.apk(tag)
    }
    if (candidates.isEmpty()) return null
    val update = candidates.filter { it.second != null }.maxByOrNull { it.first }?.second
        ?: throw ActionError("В новых релизах нет подходящего APK для HiddenBox.")
    if (update.size !in 1..MAX_APK) throw ActionError("Недопустимый размер APK.")
    if (update.digest != null && !update.digest.matches(Regex("sha256:[0-9a-fA-F]{64}")))
        throw ActionError("Не удалось прочитать контрольную сумму APK.")
    return update
}

private val hosts = setOf("api.github.com", "github.com", "release-assets.githubusercontent.com",
    "objects.githubusercontent.com", "github-releases.githubusercontent.com")

internal fun trustedGithubUrl(url: URL) = url.protocol == "https" && url.host in hosts &&
    url.userInfo == null && url.port in listOf(-1, 443)

private fun <T> get(url: String, check: () -> Unit, read: (InputStream) -> T): T {
    var target = URL(url)
    repeat(5) {
        check()
        if (!trustedGithubUrl(target)) throw ActionError("Недопустимый адрес загрузки.")
        val connection = target.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 12_000
            connection.readTimeout = 20_000
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "HiddenBox-Android")
            when (connection.responseCode) {
                200 -> return connection.inputStream.use(read)
                301, 302, 303, 307, 308 -> target = URL(target, connection.getHeaderField("Location")
                    ?: throw ActionError("GitHub не указал адрес загрузки."))
                403, 429 -> throw ActionError("GitHub ограничил доступ. Повторите попытку позже.")
                404 -> throw ActionError("Репозиторий или файл релиза недоступен.")
                else -> throw ActionError("GitHub недоступен. Повторите попытку позже.")
            }
        } finally {
            connection.disconnect()
        }
    }
    throw ActionError("Слишком много перенаправлений GitHub.")
}

internal fun checkGitHub(installed: String, check: () -> Unit): AppRelease? =
    get("https://api.github.com/repos/$REPO/releases?per_page=30", check) { input ->
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            check()
            val count = input.read(buffer)
            if (count == -1) break
            if (output.size() + count > 2 * MIB) throw ActionError("Слишком большой ответ GitHub.")
            output.write(buffer, 0, count)
        }
        try {
            findUpdate(output.toString("UTF-8"), installed)
        } catch (e: RuntimeException) {
            throw ActionError("Не удалось прочитать список релизов GitHub.")
        }
    }

internal fun downloadApk(release: AppRelease, output: OutputStream, check: () -> Unit, progress: (Long) -> Unit) =
    get(release.url, check) { input -> copyApk(release, input, output, check, progress) }

internal fun copyApk(release: AppRelease, input: InputStream, output: OutputStream,
                     check: () -> Unit, progress: (Long) -> Unit) {
    val hash = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var done = 0L
    while (true) {
        check()
        val count = input.read(buffer)
        if (count == -1) break
        done += count
        if (done > release.size) throw ActionError("Размер APK не совпадает с данными релиза.")
        hash.update(buffer, 0, count)
        output.write(buffer, 0, count)
        progress(done)
    }
    if (done != release.size) throw ActionError("APK загружен не полностью. Повторите загрузку.")
    if (release.digest != null && !release.digest.equals("sha256:" + hash.digest().toHexString(), true))
        throw ActionError("Контрольная сумма APK не совпадает. Установка отменена.")
}
