package dev.hiddenbox

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.compose.runtime.*
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import kotlinx.coroutines.*
import java.security.GeneralSecurityException
import java.text.Normalizer

internal sealed interface Page {
    data object Home : Page
    data object CheckingFolder : Page
    data class Destination(val error: String? = null) : Page
    data class Password(val creating: Boolean, val error: String? = null, val revision: Long = 0,
                        val destination: SaveFolder? = null) : Page
    data class Working(val done: Long, val total: Long, val phase: String) : Page
    data class Viewing(val name: String, val size: Long, val step: Int, val player: ExoPlayer) : Page
    data class Notice(val text: String) : Page
}

@UnstableApi
class MainActivity : ComponentActivity() {
    private val codeGate by lazy { CalculatorGate(this) }
    private var calculatorMode = false
    private var requireCode by mutableStateOf(false)
    internal var page by mutableStateOf<Page>(Page.Home)
        private set
    private var fullscreen by mutableStateOf(false)
    private var metric by mutableStateOf("Загрузка…")
    private var source: Uri? = null
    private var target: Uri? = null
    private var lastBox: Uri? = null
    private var active: VideoSession? = null
    private var player: ExoPlayer? = null
    private var operation: Job? = null
    private var epoch = 0L
    internal lateinit var saveFolders: SaveFolders

    internal val box = VideoBox(PasswordKey { password, salt ->
        Argon2Kt().hash(Argon2Mode.ARGON2_ID, password, salt, 3, 65536, 4, 32)
            .rawHashAsByteArray()
    })

    private val gallery = registerForActivityResult(PickVisualMedia(), ::videoSelected)
    private val files = registerForActivityResult(StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) videoSelected(result.data?.data)
    }

    private fun videoSelected(uri: Uri?) {
        if (uri == null) return
        if (uri.scheme != "content") {
            showError("Не удалось получить доступ к видео. Выберите локальный ролик через «Файлы».")
            return
        }
        source = uri
        target = null
        resolveDestination { saveFolders.previous() }
    }

    private fun resolveDestination(resolve: () -> SaveFolder?) {
        val token = ++epoch
        page = Page.CheckingFolder
        operation = lifecycleScope.launch {
            try {
                val folder = withContext(Dispatchers.IO) { resolve() }
                if (token != epoch) return@launch
                target = folder?.tree
                page = if (folder == null) Page.Destination()
                    else Page.Password(creating = true, destination = folder)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (token == epoch) requestNewFolder()
            }
        }
    }

    private fun requestNewFolder() {
        target = null
        page = Page.Destination("Папка недоступна для записи. Подключите накопитель или выберите другую папку.")
    }

    internal fun chooseGalleryVideo() {
        try {
            gallery.launch(PickVisualMediaRequest(PickVisualMedia.VideoOnly))
        } catch (_: ActivityNotFoundException) {
            chooseVideoFile()
        }
    }

    internal fun chooseVideoFile() {
        try {
            files.launch(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("video/*")
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true))
        } catch (_: ActivityNotFoundException) {
            showError("На устройстве нет приложения для выбора видео.")
        }
    }

    private val pickTarget = registerForActivityResult(StartActivityForResult()) { result ->
        val tree = result.data?.data
        when {
            source == null -> showError("Выберите видео заново, чтобы Android вернул доступ к нему.")
            result.resultCode != RESULT_OK || tree == null -> Unit
            !SafParts.supports(tree) -> page = Page.Destination("Выберите папку во внутренней памяти телефона, на SD или USB.")
            else -> {
                val flags = result.data?.flags ?: 0
                resolveDestination { saveFolders.select(tree, flags) }
            }
        }
    }
    private val pickExisting = registerForActivityResult(StartActivityForResult()) { result ->
        val tree = result.data?.data
        if (result.resultCode == RESULT_OK && tree != null) {
            target = tree
            page = Page.Password(false)
        }
    }

    internal fun chooseTree(creating: Boolean) {
        val picker = if (creating) pickTarget else pickExisting
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        if (creating) {
            // A hint only. The user still chooses and grants access to a directory.
            val current = (page as? Page.Password)?.destination?.tree
            val start = current?.let { DocumentsContract.buildDocumentUriUsingTree(it, DocumentsContract.getTreeDocumentId(it)) }
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, start ?: SafParts.documentsHint)
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            picker.launch(intent)
        } catch (_: ActivityNotFoundException) {
            showError("Системный выбор папки недоступен. Проверьте, включено ли приложение «Файлы».")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        saveFolders = AndroidSaveFolders(contentResolver)
        calculatorMode = Launcher(this).current() == LauncherStyle.CALCULATOR
        // Only the authenticated parent can start this non-exported viewer.
        requireCode = calculatorMode && savedInstanceState != null
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        setContent {
            if (requireCode && !codeGate.admitted) {
                CalculatorScreen(codeGate)
                return@setContent
            }
            BackHandler(enabled = page != Page.Home) {
                if (fullscreen) setFull(false) else home()
            }
            HiddenBoxScreen(
                page, fullscreen, metric,
                onDestination = { chooseTree(true) },
                onOpen = { chooseTree(false) },
                onSubmit = ::process,
                onBack = { if (page == Page.Home) finish() else home() },
                onLock = { lock() },
                onFull = { setFull(!fullscreen) }
            )
        }
    }

    private fun process(text: String, step: Int) {
        val form = page as? Page.Password ?: return
        val input = source
        val tree = target
        val known = lastBox
        val token = ++epoch
        val password = Normalizer.normalize(text, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8)
        page = Page.Working(0, 0, "Открываем ключ")
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        operation = lifecycleScope.launch {
            var opened: VideoSession? = null
            var created: SafParts? = null
            try {
                val folder = withContext(Dispatchers.IO) {
                    val job = currentCoroutineContext().job
                    val store = when {
                        form.creating -> try {
                            SafParts.createFolder(contentResolver, checkNotNull(tree)).also { created = it }
                        } catch (_: java.io.IOException) {
                            throw FolderUnavailable()
                        } catch (_: SecurityException) {
                            throw FolderUnavailable()
                        }
                        tree != null -> SafParts.selected(contentResolver, tree)
                        else -> SafParts.reopen(contentResolver, checkNotNull(known))
                    }
                    job.ensureActive()
                    opened = if (form.creating) {
                        val uri = checkNotNull(input)
                        var actual = 0L
                        var next = 0L
                        var checking = false
                        val descriptor = try {
                            contentResolver.openAssetFileDescriptor(uri, "r") ?: throw VideoUnavailable()
                        } catch (e: SecurityException) {
                            throw VideoUnavailable()
                        } catch (e: java.io.FileNotFoundException) {
                            throw VideoUnavailable()
                        }
                        descriptor.use { fd ->
                            val total = fd.length
                            fd.createInputStream().use { stream ->
                                box.importVideo(store, stream, password, step * MIB, { job.ensureActive() }) { done, verify ->
                                    if (!verify) actual = done
                                    val now = SystemClock.elapsedRealtime()
                                    if (now >= next || checking != verify) {
                                        checking = verify
                                        next = now + 120
                                        val state = if (verify) Page.Working(done, actual, "Проверяем копию")
                                            else Page.Working(done, total, "Шифруем видео")
                                        runOnUiThread { if (token == epoch && page is Page.Working) page = state }
                                    }
                                }
                            }
                        }
                    } else box.unlock(store, password)
                    store
                }
                if (token == epoch) {
                    lastBox = folder.folder
                    source = null
                    target = null
                    showVideo(folder.label, checkNotNull(opened))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: FolderUnavailable) {
                if (token == epoch) requestNewFolder()
            } catch (e: Exception) {
                if (token == epoch) {
                    val message = when (e) {
                        is VideoUnavailable -> "Нет доступа к выбранному ролику. Выберите его заново в галерее или через «Файлы»."
                        is UnsupportedStorage -> "Выберите локальную папку телефона, SD или USB с поддержкой перемотки."
                        is GeneralSecurityException -> "Неверный пароль или повреждён заголовок."
                        is InvalidBox -> if (form.creating) "Не удалось проверить видео. Убедитесь, что файл не пуст."
                            else "Проверьте папку HB-… и целостность копии."
                        else -> "Не удалось прочитать или записать данные. Проверьте доступ к папке и свободное место."
                    }
                    if (!form.creating && e is GeneralSecurityException) page = Page.Password(false, message)
                    else showError(message)
                }
            } finally {
                password.fill(0)
                if (opened !== active) opened?.close()
                if (opened == null) withContext(NonCancellable + Dispatchers.IO) { created?.discardUnfinished() }
                if (token == epoch) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private class VideoUnavailable : java.io.IOException()

    internal fun showVideo(label: String, session: VideoSession) {
        active = session
        val token = epoch
        val factory = DataSource.Factory { VaultDataSource(session) }
        val media = ProgressiveMediaSource.Factory(factory)
            .createMediaSource(MediaItem.fromUri(VaultDataSource.VIDEO_URI))
        val exo = ExoPlayer.Builder(this).build()
        player = exo
        metric = "Загрузка…"
        var started = SystemClock.elapsedRealtime()
        var first = true
        exo.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) started = SystemClock.elapsedRealtime()
            }
            override fun onRenderedFirstFrame() {
                if (token != epoch) return
                val duration = SystemClock.elapsedRealtime() - started
                metric = (if (first) "Первый кадр" else "Кадр после перехода") + " · " + duration + " мс"
                first = false
            }
            override fun onPlayerError(error: PlaybackException) {
                window.decorView.post {
                    if (token == epoch) showError(
                        "Воспроизведение остановлено. Проверьте формат, целостность частей и доступ к накопителю."
                    )
                }
            }
        })
        page = Page.Viewing(label, session.size, session.partSize / MIB, exo)
        exo.setMediaSource(media)
        exo.prepare()
        exo.playWhenReady = true
    }

    private fun setFull(value: Boolean) {
        fullscreen = value
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (value) bars.hide(WindowInsetsCompat.Type.systemBars())
        else bars.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun stopSession() {
        ++epoch
        operation?.cancel()
        operation = null
        active?.close()
        active = null
        player?.let { it.pause(); it.clearVideoSurface(); it.release() }
        player = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (fullscreen) setFull(false)
    }

    private fun lock() {
        closeCalculatorAccess()
        val wasPlaying = page is Page.Viewing
        stopSession()
        page = if (wasPlaying) Page.Password(false) else
            Page.Notice("Операция прервана. Оригинал сохранён. Незавершённый импорт нужно начать заново.")
    }

    private fun closeCalculatorAccess() {
        if (calculatorMode) {
            requireCode = true
            codeGate.reset()
        }
    }

    internal fun home() {
        stopSession()
        source = null
        target = null
        lastBox = null
        page = Page.Home
    }

    private fun showError(text: String) {
        home()
        page = Page.Notice(text)
    }

    // In multi-window mode Android 10+ can keep multiple activities resumed.
    @android.annotation.TargetApi(29)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (!isTopResumedActivity) {
            if (page is Page.Viewing || page is Page.Working) lock() else closeCalculatorAccess()
        }
    }

    override fun onPause() {
        closeCalculatorAccess()
        val form = page as? Page.Password
        if (page is Page.Viewing || page is Page.Working) lock()
        else if (form != null) page = form.copy(revision = form.revision + 1)
        super.onPause()
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }
}
