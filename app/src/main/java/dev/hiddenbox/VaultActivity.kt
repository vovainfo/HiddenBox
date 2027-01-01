package dev.hiddenbox

import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.DocumentsContract as Docs
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.lambdapioneer.argon2kt.Argon2Kt
import com.lambdapioneer.argon2kt.Argon2Mode
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.GeneralSecurityException
import java.text.Normalizer

internal enum class Route { LOADING, START, CREATE, UNLOCK, LIBRARY, PICKING, SETTINGS, UPDATES, APPEARANCE, CODE, VIEW, BUSY }
internal enum class Request { CREATE, OPEN, MANUAL, RESTORE, BACKUP, RECOVER, EXPORT, IMPORT, RESELECT }
internal data class Status(val title: String, val done: Long = 0, val total: Long = 0)
internal data class Next(val task: Request, val item: String = ROOT, val folder: String = ROOT,
                         val files: List<Uri> = emptyList(), val parent: Uri? = null)

@UnstableApi
class VaultActivity : ComponentActivity() {
    private val prefs by lazy { getSharedPreferences("collection", MODE_PRIVATE) }
    private val launcher by lazy { Launcher(this) }
    internal val updater by lazy { AppUpdater(this) }
    internal val codeGate by lazy { CalculatorGate(this) }
    private val calculatorMode get() = appearance == LauncherStyle.CALCULATOR
    internal val calculatorLocked get() = calculatorMode && !codeGate.admitted
    internal var appearance by mutableStateOf(LauncherStyle.BOX)
        private set
    private val kdf = PasswordKey { password, salt ->
        Argon2Kt().hash(Argon2Mode.ARGON2_ID, password, salt, 3, 65536, 4, 32).rawHashAsByteArray()
    }
    internal val crypto = VideoBox(kdf)
    private val linkStore by lazy { VaultLinkStore(applicationContext) }
    private var links by mutableStateOf(VaultLinks())
    private var selected by mutableStateOf<Uri?>(null)
    private var recoveryToken: String? = null
    internal var unavailable by mutableStateOf(false)
        private set
    internal var linksFailed by mutableStateOf(false)
        private set
    private var creatingAt: Uri? = null
    private var prompt: CancellationSignal? = null
    private var work: Job? = null
    private var generation = 0L
    private var playerSession: VideoSession? = null
    private var action: Next? = null
    private var lastTick = 0L
    private var authByPassword = false
    internal var screen by mutableStateOf(Route.LOADING)
        private set
    internal var vault by mutableStateOf<Vault?>(null)
        private set
    internal var items by mutableStateOf<List<Entry>>(emptyList())
    internal var directory by mutableStateOf(ROOT)
    internal var message by mutableStateOf("")
    internal var progress by mutableStateOf(Status(""))
    internal var now by mutableStateOf<Entry?>(null)
    internal var player by mutableStateOf<ExoPlayer?>(null)
    internal var fullscreen by mutableStateOf(false)
    internal var grid by mutableStateOf(true)
    internal var protect by mutableStateOf(true)
    internal var biometric by mutableStateOf(false)
    internal var retry by mutableStateOf<Batch?>(null)
    internal var selectedCount by mutableIntStateOf(0)
    internal var readOnly by mutableStateOf(false)
    internal var authVersion by mutableIntStateOf(0)
    internal var sheet by mutableStateOf("")
    internal var focused by mutableStateOf<Entry?>(null)
    internal var selection by mutableStateOf<Set<String>?>(null)
    internal val linked get() = selected?.let { links.find(it.documentId()) }?.let {
        it.headerHash.isEmpty() || it.headerHash == vault?.header?.let { bytes -> sha().digest(bytes).toHexString() }
    } == true
    internal val canEnroll get() = authByPassword && !readOnly && linked
    internal val hasVault get() = links.configured
    internal val commonLogin get() = screen == Route.UNLOCK && selected == null
    internal val manualLogin get() = action?.task == Request.MANUAL
    internal val connecting get() = action?.task == Request.OPEN
    internal val restoring get() = action?.task == Request.RESTORE
    private val localId get() = links.localId(checkNotNull(selected))
    private val journal get() = LocalJournal(this, localId)

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { screenTurnedOff() }
    }

    private val trees = registerForActivityResult(StartActivityForResult()) { result ->
        val uri = result.data?.data
        if (result.resultCode != RESULT_OK || uri == null) cancelSelection()
        else treeSelected(uri, result.data?.flags ?: 0)
    }
    private val photos = registerForActivityResult(PickMultipleVisualMedia()) { capture(it) }
    private val files = registerForActivityResult(StartActivityForResult()) { result ->
        val intent = result.data
        val chosen = mutableListOf<Uri>()
        if (result.resultCode == RESULT_OK && intent != null) {
            intent.data?.let(chosen::add)
            intent.clipData?.let { clip ->
                for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let(chosen::add)
            }
        }
        capture(chosen)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        appearance = launcher.current()
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        protect = prefs.getBoolean("protect", true)
        secureWindow(true)
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        lifecycleScope.launch {
            try {
                links = withContext(Dispatchers.IO) { ioLock.withLock { linkStore.load() } }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                linksFailed = true
                message = "Не удалось прочитать настройки входа. Откройте папку вручную."
            }
            if (hasVault) login() else screen = Route.START
        }
        setContent {
            BackHandler(enabled = !calculatorLocked && screen != Route.LOADING &&
                (screen != Route.START || calculatorMode)) { back() }
            when {
                // Upgrades from beta2 may already have the calculator icon but no code yet.
                calculatorLocked && !codeGate.configured -> key(codeGate.revision) {
                    CalculatorSetup(false, null, ::saveCalculatorCode)
                }
                calculatorLocked -> CalculatorScreen(codeGate)
                screen == Route.CODE -> CalculatorSetup(calculatorMode, ::back, ::saveCalculatorCode)
                else -> CollectionUI(this)
            }
        }
    }

    private fun secureWindow(enabled: Boolean) {
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    internal fun toggleShield() {
        protect = !protect
        prefs.edit().putBoolean("protect", protect).apply()
        secureWindow(protect)
    }

    internal fun toggleGrid() {
        grid = !grid
        if (selected != null) prefs.edit().putBoolean("grid-$localId", grid).apply()
    }

    private fun login() {
        secureWindow(true)
        screen = Route.UNLOCK
        authVersion++
        biometric = selected == null && links.biometricId != null && Build.VERSION.SDK_INT >= 28
    }

    internal fun legacy() {
        if (!calculatorLocked) startActivity(Intent(this, MainActivity::class.java))
    }
    internal fun preferencesScreen() { screen = Route.SETTINGS; message = "" }

    internal fun updatesScreen() {
        if (calculatorLocked || (!commonLogin && screen !in listOf(Route.START, Route.SETTINGS))) return
        closeAccess()
        selected = null
        screen = Route.UPDATES
    }

    internal fun appearanceScreen() {
        if (screen != Route.SETTINGS || vault == null) return
        if (codeGate.configured) { dialog("confirmAppearance"); return }
        message = ""
        screen = Route.APPEARANCE
    }

    internal suspend fun confirmLauncher(code: String): Boolean {
        val mode = sheet
        val token = generation
        if (screen != Route.SETTINGS || vault == null || calculatorLocked ||
            mode !in listOf("confirmAppearance", "confirmCode")) return false
        if (!codeGate.checkCode(code) || generation != token || sheet != mode) return false
        sheet = ""
        message = ""
        if (mode == "confirmCode") {
            secureWindow(true)
            screen = Route.CODE
        } else screen = Route.APPEARANCE
        return true
    }

    internal fun applyAppearance(choice: LauncherStyle) {
        if (screen != Route.APPEARANCE || vault == null) return
        if (choice == LauncherStyle.CALCULATOR) {
            editCalculatorCode()
            return
        }
        val applied = launcher.select(choice)
        appearance = launcher.current()
        preferencesScreen()
        message = if (applied) "Выбрано «${getString(appearance.title)}». Обновление значка может занять несколько секунд."
            else "Android не смог изменить значок. Попробуйте ещё раз."
    }

    internal fun editCalculatorCode() {
        if (screen !in listOf(Route.SETTINGS, Route.APPEARANCE) || vault == null || calculatorLocked) return
        if (screen == Route.SETTINGS && codeGate.configured) { dialog("confirmCode"); return }
        secureWindow(true)
        screen = Route.CODE
    }

    internal suspend fun saveCalculatorCode(code: String): Boolean {
        val migrated = calculatorLocked && !codeGate.configured
        if (!migrated && (screen != Route.CODE || vault == null || calculatorLocked)) return false
        if (!codeGate.save(code)) return false
        if (!calculatorMode) {
            // Never activate the alias before the verifier is written and read back.
            if (!launcher.select(LauncherStyle.CALCULATOR)) return false
            appearance = LauncherStyle.CALCULATOR
        }
        lock()
        return true
    }

    internal fun choose(task: Request, item: String = ROOT) {
        if (calculatorLocked || screen == Route.LOADING) return
        val fromSettings = vault != null && screen == Route.SETTINGS
        if (fromSettings && links.legacy != null && task in listOf(Request.CREATE, Request.OPEN, Request.RESTORE)) {
            message = "Для переноса настроек сначала заблокируйте хранилище и откройте его по паролю."
            return
        }
        when (task) {
            Request.CREATE, Request.OPEN, Request.RESTORE ->
                if (linksFailed || (hasVault && !fromSettings)) return
            Request.MANUAL -> if (!fromSettings && !unavailable && !linksFailed) return
            Request.IMPORT, Request.RESELECT -> return
            else -> if (vault == null || selected == null) return
        }
        val next = Next(task, item, directory)
        val source = selected.takeIf { task in listOf(Request.EXPORT, Request.BACKUP, Request.RECOVER) }
        closeAccess()
        selected = source
        action = next
        if (hasVault || selected != null) login() else screen = Route.START
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
            .addFlags(RW or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        if (task == Request.CREATE || task == Request.BACKUP || task == Request.RECOVER)
            intent.putExtra(Docs.EXTRA_INITIAL_URI, SafParts.documentsHint)
        try { trees.launch(intent) } catch (_: Exception) { cancelSelection() }
    }

    private fun treeSelected(tree: Uri, flags: Int) {
        val next = action ?: return cancelSelection()
        if (!SafParts.supports(tree)) {
            cancelSelection()
            message = "Выберите локальную папку телефона, SD или USB."
            return
        }
        val location = tree.directory()
        val requiresWrite = next.task !in listOf(Request.OPEN, Request.MANUAL, Request.RESTORE)
        if (requiresWrite && (flags and RW) != RW) {
            cancelSelection()
            message = "Нет разрешения на запись в выбранную папку."
            return
        }
        if (next.task in listOf(Request.OPEN, Request.CREATE, Request.RECOVER) ||
            (next.task == Request.MANUAL && links.find(location.documentId()) != null)) {
            try {
                contentResolver.takePersistableUriPermission(tree, flags and RW)
            } catch (_: SecurityException) {
                message = "Доступ временный. После перезапуска выберите папку снова."
            }
        }
        when (next.task) {
            Request.CREATE -> { creatingAt = location; action = null; screen = Route.CREATE; authVersion++ }
            Request.OPEN, Request.MANUAL, Request.RESTORE -> {
                selected = location
                login()
            }
            else -> { action = next.copy(parent = location); login() }
        }
    }

    private fun cancelSelection() {
        home()
        message = "Выбор отменён."
    }

    internal fun pick(gallery: Boolean, reselect: Boolean = false) {
        if (screen != Route.LIBRARY || vault == null || readOnly || calculatorLocked) return
        if (reselect != (retry != null) || (reselect && retry?.partial == null)) return
        action = Next(if (reselect) Request.RESELECT else Request.IMPORT, folder = directory)
        sheet = ""
        message = ""
        secureWindow(true)
        screen = Route.PICKING
        try {
            if (gallery) photos.launch(PickVisualMediaRequest(PickVisualMedia.ImageAndVideo))
            else files.launch(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .addFlags(RW or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .putExtra(Intent.EXTRA_LOCAL_ONLY, true).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, !reselect))
        } catch (_: Exception) {
            capture(emptyList())
            message = "Не удалось открыть окно выбора файлов."
        }
    }

    private fun capture(uris: List<Uri>) {
        val next = action ?: return
        if (next.task !in listOf(Request.IMPORT, Request.RESELECT) || next.files.isNotEmpty()) return
        val sources = uris.filter { it.scheme == "content" }.distinct()
        action = null
        val active = screen == Route.PICKING && vault != null && !calculatorLocked
        if (active) {
            secureWindow(protect)
            screen = Route.LIBRARY
        }
        if (sources.isEmpty() || sources.size > 4096) {
            if (active && next.task == Request.RESELECT) sheet = "resume"
            if (sources.size > 4096) message = "Выберите не более 4096 файлов за раз."
            return
        }
        val result = next.copy(files = sources)
        if (active) {
            offerImport(result)
        } else if (selected != null && vault == null) {
            // Screen-off revoked access while the picker was open. Keep only the selection.
            action = result
            login()
        }
    }

    private fun failure(error: Throwable) = when (error) {
        is MissingVolume -> "Накопитель недоступен. Подключите его или откройте папку вручную."
        is ActionError -> error.reason
        is FolderUnavailable, is SecurityException -> "Нет доступа к папке. Подключите накопитель или откройте папку снова."
        is GeneralSecurityException -> "Неверный пароль или повреждённые данные."
        is InvalidBox -> "Неполное или повреждённое хранилище. Выберите папку HiddenBox-… либо копию HB-Backup-…"
        is OutOfMemoryError -> "Недостаточно памяти. Закройте другие приложения."
        else -> "Не удалось завершить операцию. Проверьте накопитель, права доступа и свободное место."
    }

    // Serialize jobs across recreations. An interrupted writer must finish closing
    // its streams before another unlock can reopen its journal.
    private fun <T> task(title: String, io: (() -> Unit, Tick) -> T, success: (T) -> Unit) {
        if (work?.isActive == true) return
        val token = ++generation
        val previous = screen
        selection = null
        message = ""; sheet = ""; focused = null
        progress = Status(title)
        screen = Route.BUSY
        lastTick = 0L
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        work = lifecycleScope.launch {
            var candidate: T? = null
            try {
                ioLock.withLock {
                    withContext(Dispatchers.IO) {
                        val job = currentCoroutineContext().job
                        val check = { job.ensureActive() }
                        val tick: Tick = { phase, pos, total ->
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastTick >= 150) {
                                lastTick = now
                                runOnUiThread { if (generation == token) progress = Status(phase, pos, total) }
                            }
                        }
                        candidate = io(check, tick)
                        check()
                    }
                }
                if (token == generation) {
                    work = null
                    @Suppress("UNCHECKED_CAST")
                    success(candidate as T)
                    candidate = null
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Throwable) {
                if (generation == token) {
                    if (vault != null && e is ActionError) {
                        items = vault!!.entries
                        screen = Route.LIBRARY
                    } else if (previous == Route.CREATE) screen = Route.CREATE
                    else if (previous == Route.UNLOCK && vault == null) {
                        unavailable = e is MissingVolume
                        login()
                    }
                    else lock()
                    message = failure(e)
                }
            } finally {
                (candidate as? Vault)?.close()
                if (generation == token && screen != Route.BUSY)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    // Called only under ioLock. Never replace an unreadable directory with an empty one.
    private fun saveLinks(updated: VaultLinks) {
        if (links === updated) return
        demand(!linksFailed, "Настройки входа недоступны.")
        try { linkStore.save(updated) }
        catch (_: Exception) { throw ActionError("Не удалось сохранить настройки входа. Файлы в папке сохранены.") }
        links = updated
    }

    private fun connect(v: Vault, token: String) {
        val uri = (v.disk as FolderDisk).folder
        val candidate = VaultLink(uri.documentId(), uri.toString(), links.localId(uri), token,
            sha().digest(v.header).toHexString())
        saveLinks(links.connect(candidate))
    }

    internal fun authenticate(text: String) {
        if (text.isEmpty() || calculatorLocked || screen !in listOf(Route.CREATE, Route.UNLOCK)) return
        val creating = screen == Route.CREATE
        val explicit = if (creating) creatingAt ?: return else selected
        val request = action?.task
        unavailable = false
        val password = Normalizer.normalize(text, Normalizer.Form.NFC).toByteArray()
        var restoreSelector: String? = null
        task(if (creating) "Создание хранилища" else "Открытие хранилища", { check, _ ->
            try {
                check()
                val token = links.token(kdf, password)
                check()
                val v = when {
                    explicit == null -> links.unlock(token, password, crypto) { FolderDisk(this, it.address.toUri()) }
                    creating -> Vault.create(FolderDisk.fresh(this, explicit), crypto, password)
                    else -> Vault.unlock(FolderDisk(this, explicit), crypto, password)
                }
                try {
                    check()
                    if (request == Request.RECOVER) restoreSelector = token
                    val refreshGrant = request == Request.MANUAL && explicit != null &&
                        links.find(explicit.documentId())?.token == token
                    if (!v.backup && !v.recovery && !linksFailed &&
                        (creating || request == Request.OPEN || refreshGrant ||
                            (explicit == null && links.legacy != null))) connect(v, token)
                    v
                } catch (e: Throwable) { v.close(); throw e }
            } finally { password.fill(0) }
        }) {
            recoveryToken = restoreSelector
            opened(it, true)
        }
    }

    internal fun biometrics() {
        if (calculatorLocked || Build.VERSION.SDK_INT < 28 || prompt != null) return
        val enrolling = vault
        if (enrolling != null && (!canEnroll || screen != Route.SETTINGS)) return
        if (enrolling == null && !commonLogin) return
        val link = if (enrolling != null) links.find(checkNotNull(selected).documentId()) else links.biometric
        if (link == null) return
        val uri = link.address.toUri()
        val token = generation
        val signal = CancellationSignal()
        prompt = signal
        try {
            QuickUnlock(this, link.localId).request(this, signal, enrolling) { header, key, error ->
                if (generation != token || signal.isCanceled) { key?.fill(0); return@request }
                prompt = null
                if (error != null) message = error
                else if (key != null && header != null) {
                    task("Быстрый вход", { _, _ ->
                        try { Vault.openKey(FolderDisk(this, uri), header, crypto, key.clone()) }
                        finally { key.fill(0) }
                    }) { opened(it, false) }
                } else setBiometric(link.localId)
            }
        } catch (_: Exception) {
            prompt = null
            message = "Сильная биометрия недоступна. Войдите по паролю."
        }
    }

    private fun setBiometric(id: String?) {
        val previous = links.biometricId
        task("Настройка входа", { check, _ ->
            check()
            saveLinks(links.designate(id))
            if (previous != null && previous != id) runCatching { QuickUnlock(this, previous).disable() }
        }) {
            biometric = id != null
            screen = Route.SETTINGS
            message = if (biometric) "Вход по биометрии подключён." else "Вход по биометрии отключён."
        }
    }

    internal fun disableQuick() {
        if (vault != null && linked && links.biometricId == localId) setBiometric(null)
    }

    internal fun forgetCurrent(text: String) {
        val v = vault ?: return
        if (text.isEmpty() || !linked || screen != Route.SETTINGS || sheet != "forget") return
        val id = localId
        val password = Normalizer.normalize(text, Normalizer.Form.NFC).toByteArray()
        task("Отключение входа", { check, _ ->
            try {
                check()
                try { v.confirmPassword(crypto, password) }
                catch (_: GeneralSecurityException) { throw ActionError("Неверный пароль. Вход по паролю сохранён.") }
                check()
                val assigned = links.biometricId == id
                saveLinks(links.forget(id))
                if (assigned) runCatching { QuickUnlock(this, id).disable() }
            } finally { password.fill(0) }
        }) {
            home()
            message = "Привязка удалена. Файлы остались в папке."
        }
    }

    private fun opened(v: Vault, password: Boolean) {
        val uri = (v.disk as FolderDisk).folder
        if (restoring && !v.backup && !v.recovery) throw ActionError("Это рабочая папка. Выберите её через «Открыть».")
        selected = uri
        creatingAt = null
        display(v)
        authByPassword = password
        biometric = linked && links.biometricId == localId
        grid = prefs.getBoolean("grid-$localId", true)
        if (!readOnly && !linked && !manualLogin) {
            message = "Вход по паролю для этой папки не настроен. Открывайте её вручную."
        }
        val next = action
        action = null
        directory = next?.folder?.takeIf { f -> items.any { it.id == f && it.folder } } ?: ROOT
        retry = if (readOnly) null else try {
            v.pending(journal)?.let { b ->
                if (b.partial != null && items.any { it.id == b.partial.id }) {
                    val rest = b.copy(sources = b.sources.drop(1), partial = null)
                    v.save(rest, journal)
                    message = "Файл уже сохранён. Проверьте оригинал перед удалением."
                    rest.takeIf { it.sources.isNotEmpty() }
                } else b
            }
        } catch (_: Exception) { message = "Журнал прерванного импорта не читается."; null }
        if (prefs.getBoolean("exportOpen-$localId", false)) {
            message = "Прерван экспорт. Проверьте, не осталась ли открытая копия в папке назначения."
            prefs.edit().remove("exportOpen-$localId").apply()
        }
        if (v.recovery) message = "Повреждена последняя версия. Открыта предыдущая только для чтения."
        when (next?.task) {
            Request.IMPORT, Request.RESELECT -> offerImport(next)
            Request.EXPORT -> next.parent?.let { parent ->
                items.find { it.id == next.item }?.let { export(it, parent) }
            }
            Request.BACKUP, Request.RECOVER -> next.parent?.let { duplicate(it, next.task == Request.BACKUP) }
            else -> if (retry != null) sheet = "resume"
        }
    }

    private fun offerImport(next: Next) {
        if (readOnly || next.files.isEmpty()) return
        val pending = retry
        if (next.task == Request.IMPORT && pending == null) {
            action = next
            selectedCount = next.files.size
            sheet = "mode"
        } else if (next.task == Request.RESELECT && pending?.partial != null) {
            val updated = pending.reselect(next.files.first().toString())
            if (updated.sources.first() != pending.sources.first()) releaseSource(Uri.parse(pending.sources.first()))
            retry = updated
            sheet = "resume"
        }
    }

    internal fun display(v: Vault) {
        vault = v
        items = v.entries
        readOnly = v.backup || v.recovery
        secureWindow(protect)
        screen = Route.LIBRARY
    }

    companion object { private val ioLock = Mutex() }

    private fun keepSource(uri: Uri, move: Boolean) {
        val flags = if (move) RW else Intent.FLAG_GRANT_READ_URI_PERMISSION
        try { contentResolver.takePersistableUriPermission(uri, flags) }
        catch (_: SecurityException) {
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            catch (_: SecurityException) { /* The picker may only grant temporary access. */ }
        }
    }

    private fun releaseSource(uri: Uri) {
        if (Docs.isTreeUri(uri)) return
        runCatching { contentResolver.releasePersistableUriPermission(uri, RW) }
    }

    internal fun importSelection(move: Boolean) {
        val chosen = action ?: return
        action = null
        selectedCount = 0
        importBatch(Batch(chosen.files.map { it.toString() }, directory, move))
    }

    internal fun discard() {
        val b = retry ?: return
        val v = vault ?: return
        val log = journal
        task("Отмена импорта", { _, _ ->
            v.discard(b, log)
            b.sources.forEach { releaseSource(Uri.parse(it)) }
        }) {
            retry = null
            screen = Route.LIBRARY
            message = "Незавершённый импорт отменён. Оригиналы не удалены."
        }
    }

    private fun availableName(v: Vault, folder: String, name: String): String {
        var result = name
        var index = 2
        while (v.entries.any { it.parent == folder && it.name.equals(result, true) }) {
            val ext = name.substringAfterLast('.', "").takeIf { it.length in 1..16 }?.let { ".$it" }.orEmpty()
            result = name.removeSuffix(ext).take(225) + " (" + index++ + ")" + ext
        }
        return result
    }

    internal fun importBatch(initial: Batch) {
        val v = vault ?: return
        val log = journal
        val location = checkNotNull(selected)
        val total = initial.sources.size
        task("Подготовка импорта", { check, tick ->
            var batch = initial
            val reports = mutableListOf<String>()
            v.writable()
            v.save(batch, log)
            initial.sources.forEach { keepSource(Uri.parse(it), initial.move) }
            while (batch.sources.isNotEmpty()) {
                check()
                val uri = Uri.parse(batch.sources.first())
                val index = total - batch.sources.size + 1
                val stage: Tick = { phase, done, size ->
                    tick(if (total > 1) "$index / $total · $phase" else phase, done, size)
                }
                try {
                    if (Docs.isDocumentUri(this, uri) && overlaps(uri, location))
                        throw ActionError("Файл находится внутри хранилища.")
                    val (name, type) = sourceInfo(uri)
                    val entry = v.receive(batch, log, availableName(v, batch.folder, name), type,
                        { sourceStream(uri) }, check, stage, ::makePreview)
                    check()
                    val status = when {
                        !batch.move -> "Скопирован"
                        removeOriginal(uri, v, entry, check, stage) -> "Перемещён"
                        else -> "Копия проверена. Удаление оригинала не подтверждено"
                    }
                    reports.add(entry.name + " — " + status)
                    batch = batch.copy(sources = batch.sources.drop(1), partial = null)
                    v.save(batch, log)
                    releaseSource(uri)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    reports.add("Файл $index — " + failure(e))
                    break
                }
            }
            reports to v.pending(log)
        }) { (reports, pending) ->
            screen = Route.LIBRARY
            items = v.entries
            directory = initial.folder
            retry = pending
            if (pending?.partial != null && items.any { it.id == pending.partial.id }) {
                lock()
                message = "Импорт прерван после публикации. Войдите снова для проверки."
            } else {
                message = reports.joinToString("\n")
                if (pending != null || reports.size > 1) sheet = "results"
            }
        }
    }

    private fun export(entry: Entry, parent: Uri) {
        val v = vault ?: return
        val location = checkNotNull(selected)
        val warningKey = "exportOpen-$localId"
        task("Экспорт", { check, tick ->
            demand(!overlaps(location, parent), "Для экспорта выберите отдельную папку вне хранилища.")
            check()
            v.reader(entry).use { it.verify(check) { pos -> tick("Проверка файла", pos, entry.size) } }
            check()
            prefs.edit().putBoolean(warningKey, true).commit()
            val created = Docs.createDocument(contentResolver, parent, entry.mime, entry.name)
                ?: throw IOException()
            try {
                (contentResolver.openOutputStream(created, "w") ?: throw IOException()).use { v.export(entry, it, check, tick) }
                val copy = sourceStream(created).use { stream ->
                    fingerprint(stream, check) { tick("Проверка экспорта", it, entry.size) }
                }
                checkBox(entry.same(copy))
                prefs.edit().remove(warningKey).apply()
                sourceInfo(created).first
            } catch (e: Throwable) {
                val removed = runCatching { Docs.deleteDocument(contentResolver, created) }.getOrDefault(false)
                if (removed) prefs.edit().remove(warningKey).apply()
                if (e is CancellationException) throw e
                throw ActionError(if (removed) "Экспорт прерван. Неполная копия удалена."
                    else "Экспорт не удался. В папке могла остаться открытая копия.")
            }
        }) {
            screen = Route.LIBRARY
            message = "Открытая копия проверена · $it"
        }
    }

    private fun duplicate(parent: Uri, backup: Boolean) {
        val v = vault ?: return
        val location = checkNotNull(selected)
        val selector = recoveryToken
        recoveryToken = null
        task(if (backup) "Резервное копирование" else "Восстановление", { check, tick ->
            demand(!overlaps(location, parent), "Выберите отдельную папку. Исходное хранилище и копия не должны пересекаться.")
            val out = FolderDisk.fresh(this, parent, backup)
            val copy = v.duplicate(out, crypto, backup, check) { n, total -> tick("Копирование и проверка", n, total) }
            if (!backup && selector != null && !linksFailed) {
                try { check(); connect(copy, selector) }
                catch (e: Throwable) { copy.close(); throw e }
            }
            copy
        }) { copy ->
            val uri = (copy.disk as FolderDisk).folder
            val label = Docs.getDocumentId(uri).substringAfterLast('/')
            if (backup) {
                copy.close()
                screen = Route.LIBRARY
                message = "Копия проверена · $label"
            } else {
                v.close()
                opened(copy, false)
                message = "Открыта восстановленная коллекция · $label. Исходные папки сохранены." +
                    if (linked) "" else " Для повторного входа откройте папку вручную."
            }
        }
    }

    internal fun change(edit: Vault.() -> String) {
        val v = vault ?: return
        task("Обновление каталога", { check, _ -> check(); v.edit() }) {
            items = v.entries
            message = it
            screen = Route.LIBRARY
        }
    }

    internal fun toggleSelected(entry: Entry) {
        if (readOnly || screen != Route.LIBRARY || sheet.isNotEmpty()) return
        val ids = selection.orEmpty()
        selection = if (entry.id in ids) ids - entry.id else ids + entry.id
    }

    internal val deleteIds get() = focused?.let { setOf(it.id) } ?: selection.orEmpty()

    internal fun confirmDelete() {
        val v = vault ?: return
        if (readOnly || sheet != "delete" || screen !in listOf(Route.LIBRARY, Route.VIEW)) return
        val ids = deleteIds
        if (ids.isEmpty()) return
        val pending = retry?.folder
        releasePlayer()
        now = null
        val before = items.size
        task("Удаление из хранилища", { check, _ ->
            check()
            v.delete(ids, pending)
        }) { complete ->
            items = v.entries
            if (directory != ROOT && items.none { it.id == directory }) directory = ROOT
            screen = Route.LIBRARY
            message = if (complete) "Удалено объектов: ${before - items.size}"
                else "Записи удалены. Часть зашифрованных данных осталась на накопителе."
        }
    }

    internal fun go(folder: String) {
        directory = folder
        message = ""; sheet = ""; focused = null
        screen = Route.LIBRARY
    }

    internal fun dialog(type: String, entry: Entry? = null) {
        sheet = type
        focused = entry
    }

    internal fun open(entry: Entry) {
        if (entry.folder) { go(entry.id); return }
        if (!entry.video && !entry.photo && !entry.text) { dialog("export", entry); return }
        val v = vault ?: return
        now = entry
        message = ""
        screen = Route.VIEW
        if (!entry.video) return
        try {
            val token = generation
            val session = v.reader(entry)
            playerSession = session
            val media = ProgressiveMediaSource.Factory(DataSource.Factory { VaultDataSource(session) })
                .createMediaSource(MediaItem.fromUri(VaultDataSource.VIDEO_URI))
            val exo = ExoPlayer.Builder(this).build()
            player = exo
            exo.addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    window.decorView.post {
                        if (token == generation && player === exo) {
                            releasePlayer()
                            message = "Видео не удалось открыть. Проверьте формат, целостность и доступ к накопителю."
                        }
                    }
                }
                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (player === exo && playbackState == Player.STATE_READY && !exo.isCurrentMediaItemSeekable)
                        message = "У этого видео нет доступной перемотки."
                }
            })
            exo.setMediaSource(media)
            exo.prepare()
            exo.playWhenReady = true
        } catch (_: Exception) {
            releasePlayer()
            message = "Видео недоступно или повреждено."
        }
    }

    internal fun full(value: Boolean) {
        fullscreen = value
        val bars = WindowCompat.getInsetsController(window, window.decorView)
        bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (value) bars.hide(WindowInsetsCompat.Type.systemBars())
        else bars.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun releasePlayer() {
        playerSession?.close()
        playerSession = null
        player?.let { it.pause(); it.clearVideoSurface(); it.release() }
        player = null
        if (fullscreen) full(false)
    }

    private fun closeAccess() {
        generation++
        prompt?.cancel()
        prompt = null
        secureWindow(true)
        work?.cancel(); work = null
        unavailable = false
        recoveryToken = null
        vault?.close()
        vault = null
        releasePlayer()
        items = emptyList()
        selection = null
        retry = null
        authByPassword = false
        directory = ROOT
        sheet = ""; focused = null; now = null; action = null; selectedCount = 0
        message = ""; progress = Status("")
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    internal fun lock() {
        if (calculatorMode || screen == Route.CODE) codeGate.reset()
        home()
    }

    internal fun home() {
        closeAccess()
        selected = null
        creatingAt = null
        if (hasVault) login() else screen = Route.START
    }

    internal fun back() {
        when {
            calculatorLocked -> return
            screen == Route.CODE -> {
                secureWindow(protect)
                if (calculatorMode) preferencesScreen() else screen = Route.APPEARANCE
            }
            calculatorMode && (screen == Route.START || commonLogin) -> lock()
            commonLogin -> moveTaskToBack(true)
            sheet.isNotEmpty() -> {
                if (sheet == "mode") { action = null; selectedCount = 0 }
                sheet = ""; focused = null
            }
            screen == Route.LIBRARY && selection != null -> selection = null
            fullscreen -> full(false)
            screen == Route.VIEW -> { releasePlayer(); now = null; go(directory) }
            screen == Route.APPEARANCE -> preferencesScreen()
            screen == Route.UPDATES -> {
                updater.cancel()
                home()
            }
            screen == Route.SETTINGS -> go(directory)
            screen == Route.LIBRARY && directory != ROOT -> go(items.firstOrNull { it.id == directory }?.parent ?: ROOT)
            screen == Route.LIBRARY -> home()
            screen in listOf(Route.PICKING, Route.BUSY) -> lock()
            else -> home()
        }
    }

    internal fun screenTurnedOff() {
        if (screen != Route.PICKING) return securePause()
        val pending = action
        val source = selected
        lock()
        selected = source
        action = pending
        if (source != null) login()
    }

    private fun securePause() {
        // The picker takes focus and pauses us. The vault UI stays hidden until its result.
        if (screen == Route.PICKING) return
        unavailable = false
        if (vault != null || screen == Route.BUSY) lock()
        else {
            authVersion++
            if (calculatorMode) {
                // Keep pending system picker results behind the calculator. No vault is open.
                codeGate.reset()
                prompt?.cancel()
                prompt = null
            }
        }
    }

    @android.annotation.TargetApi(29)
    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        if (!isTopResumedActivity) securePause()
    }
    override fun onResume() {
        super.onResume()
        if (screen == Route.UPDATES && updater.ready) updater.refreshPermission()
    }
    override fun onPause() { securePause(); super.onPause() }
    override fun onDestroy() {
        unregisterReceiver(screenOff)
        closeAccess()
        super.onDestroy()
    }
}
