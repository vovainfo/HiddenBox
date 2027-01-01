package dev.hiddenbox

import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException

class UpdateProvider : FileProvider()

internal data class ApkInfo(val id: String, val version: String?, val code: Long, val signers: Set<String>)

@Suppress("DEPRECATION")
private fun PackageInfo.apkInfo(): ApkInfo {
    val certificates = if (Build.VERSION.SDK_INT >= 28) signingInfo?.apkContentsSigners else signatures
    val code = if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()
    return ApkInfo(packageName, versionName, code, certificates.orEmpty().map { it.toCharsString() }.toSet())
}

internal fun verifyUpdate(installed: ApkInfo, apk: ApkInfo, tag: String) {
    if (apk.id != installed.id) throw ActionError("APK предназначен для другого приложения.")
    if (apk.signers.isEmpty() || apk.signers != installed.signers)
        throw ActionError("Подпись APK отличается от установленной. Обновление отменено.")
    val version = apk.version?.let(::parseVersion)
    if (version == null || version != parseVersion(tag))
        throw ActionError("Версия APK не соответствует тегу релиза.")
    val current = installed.version?.let(::parseVersion)
    if (current == null || version <= current || apk.code <= installed.code)
        throw ActionError("Версия APK не новее установленной.")
}

@Suppress("DEPRECATION")
private fun signerFlags() = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
    else PackageManager.GET_SIGNATURES

@Suppress("DEPRECATION")
internal fun PackageManager.readUpdateApk(file: File): ApkInfo {
    // Android 10 only collects archive certificates when GET_SIGNATURES is set.
    // On API 28+ still compare the current signers from SigningInfo, not signing history.
    val apk = getPackageArchiveInfo(file.absolutePath, signerFlags() or PackageManager.GET_SIGNATURES)
        ?: throw ActionError("Android не смог прочитать APK.")
    if ((apk.applicationInfo?.minSdkVersion ?: Int.MAX_VALUE) > Build.VERSION.SDK_INT)
        throw ActionError("Для обновления нужна более новая версия Android.")
    return apk.apkInfo()
}

@Suppress("DEPRECATION")
private fun ComponentActivity.verifyApk(file: File, release: AppRelease) {
    val installed = packageManager.getPackageInfo(packageName, signerFlags())
    verifyUpdate(installed.apkInfo(), packageManager.readUpdateApk(file), release.tag)
}

private val downloadLock = Mutex()

internal class AppUpdater(private val activity: ComponentActivity) {
    var release by mutableStateOf<AppRelease?>(null)
        private set
    var message by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var percent by mutableIntStateOf(0)
        private set
    var canInstall by mutableStateOf(false)
        private set
    private var verified by mutableStateOf<File?>(null)
    val ready get() = verified != null
    private var job: Job? = null

    fun refreshPermission() {
        canInstall = try { activity.packageManager.canRequestPackageInstalls() }
        catch (_: SecurityException) { false }
    }

    fun cancel() {
        job?.cancel()
        job = null
        busy = false
        message = ""
    }

    private fun runTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        message = ""
        percent = 0
        job = activity.lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                message = when (e) {
                    is ActionError -> e.reason
                    is IOException -> "Не удалось завершить запрос. Проверьте интернет и свободное место."
                    else -> "Не удалось проверить обновление. Повторите попытку позже."
                }
            } finally {
                if (isActive) busy = false
            }
        }
    }

    fun check() = runTask {
        release = null
        verified = null
        release = withContext(Dispatchers.IO) {
            val context = currentCoroutineContext()
            checkGitHub(BuildConfig.VERSION_NAME) { context.ensureActive() }
        }
        if (release == null) message = "Новых версий для этой сборки нет."
    }

    fun download() {
        val update = release ?: return
        runTask {
            verified = withContext(Dispatchers.IO) {
                val context = currentCoroutineContext()
                downloadLock.withLock {
                    val dir = File(activity.cacheDir, "updates")
                    dir.mkdirs()
                    dir.listFiles()?.forEach { it.delete() }
                    val file = File.createTempFile("HiddenBox-", ".apk", dir)
                    try {
                        var last = -1
                        file.outputStream().buffered().use { output ->
                            downloadApk(update, output, { context.ensureActive() }) { bytes ->
                                val value = (100 * bytes / update.size).toInt()
                                if (value != last) {
                                    last = value
                                    activity.runOnUiThread { if (context.isActive) percent = value }
                                }
                            }
                        }
                        context.ensureActive()
                        activity.verifyApk(file, update)
                        context.ensureActive()
                        file
                    } catch (e: Throwable) {
                        file.delete()
                        throw e
                    }
                }
            }
            refreshPermission()
        }
    }

    fun install() {
        val file = verified ?: return
        message = ""
        if (!file.isFile) {
            verified = null
            message = "Загруженный APK удалён из кеша. Скачайте его снова."
            return
        }
        try {
            refreshPermission()
            val intent = if (!canInstall) {
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, ("package:" + activity.packageName).toUri())
            } else {
                val uri = FileProvider.getUriForFile(activity, activity.packageName + ".updates", file)
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(intent)
        } catch (_: Exception) {
            message = if (canInstall) "Не удалось открыть установщик Android."
                else "Откройте настройки Android и разрешите установку из этого источника."
        }
    }
}
