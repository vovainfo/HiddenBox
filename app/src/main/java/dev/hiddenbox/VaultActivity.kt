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

internal enum class Route { START, CREATE, UNLOCK, LIBRARY, PICKING, SETTINGS, UPDATES, APPEARANCE, CODE, VIEW, BUSY }
internal enum class Request { CREATE, OPEN, RESTORE, BACKUP, RECOVER, EXPORT, IMPORT, RESELECT }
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
    internal val crypto = VideoBox(PasswordKey { password, salt ->
        Argon2Kt().hash(Argon2Mode.ARGON2_ID, password, salt, 3, 65536, 4, 32).rawHashAsByteArray()
    })
    private var selected: Uri? = null
    private var creatingAt: Uri? = null
    private var prompt: CancellationSignal? = null
    private var work: Job? = null
    private var generation = 0L
    private var playerSession: VideoSession? = null
    private var action: Next? = null
    private var lastTick = 0L
    private var authByPassword = false
    private var exportInProgress = false
    private var warningOnUnlock = false
    internal var screen by mutableStateOf(Route.START)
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
    internal val canEnroll get() = authByPassword && !readOnly
    internal val hasVault get() = prefs.contains("folder")
    internal val restoring get() = action?.task == Request.RESTORE
    private val journal get() = LocalJournal(this, checkNotNull(selected))
    private val quick get() = QuickUnlock(this, checkNotNull(selected))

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
        grid = prefs.getBoolean("grid", true)
        protect = prefs.getBoolean("protect", true)
        warningOnUnlock = prefs.getBoolean("exportOpen", false)
        secureWindow(true)
        ContextCompat.registerReceiver(this, screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        if (hasVault) last()
        setContent {
            BackHandler(enabled = !calculatorLocked && (screen != Route.START || calculatorMode)) { back() }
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
        prefs.edit().putBoolean("grid", grid).apply()
    }

    internal fun last() {
        val uri = prefs.getString("folder", null) ?: return
        selected = Uri.parse(uri)
        action = null
        login()
    }

    private fun login() {
        secureWindow(true)
        screen = Route.UNLOCK
        authVersion++
        biometric = selected != null && !restoring && quick.enabled
    }

    internal fun legacy() {
        if (!calculatorLocked) startActivity(Intent(this, MainActivity::class.java))
    }
    internal fun preferencesScreen() { screen = Route.SETTINGS; message = "" }

    internal fun updatesScreen() {
        if (calculatorLocked || screen !in listOf(Route.START, Route.SETTINGS)) return
        closeAccess()
        screen = Route.UPDATES
    }

    internal fun appearanceScreen() {
        if (screen != Route.SETTINGS || vault == null) return
        message = ""
        screen = Route.APPEARANCE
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
        val next = Next(task, item, directory)
        closeAccess()
        action = next
        if (selected != null) login() else screen = Route.START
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
        val requiresWrite = next.task !in listOf(Request.OPEN, Request.RESTORE)
        if (requiresWrite && (flags and RW) != RW) {
            cancelSelection()
            message = "Нет разрешения на запись в выбранную папку."
            return
        }
        if (next.task in listOf(Request.OPEN, Request.CREATE, Request.RECOVER)) {
            try {
                contentResolver.takePersistableUriPermission(tree, flags and RW)
            } catch (_: SecurityException) {
                message = "Доступ временный. После перезапуска выберите папку снова."
            }
        }
        when (next.task) {
            Request.CREATE -> { creatingAt = location; action = null; screen = Route.CREATE; authVersion++ }
            Request.OPEN, Request.RESTORE -> {
                selected = location
                if (next.task == Request.OPEN) action = null
                login()
            }
            else -> { action = next.copy(parent = location); login() }
        }
    }

    private fun cancelSelection() {
        action = null
        if (selected == null) screen = Route.START else login()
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
                    else if (previous == Route.UNLOCK && vault == null) login()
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

    internal fun authenticate(text: String) {
        if (text.isEmpty() || calculatorLocked) return
        val creating = screen == Route.CREATE
        val uri = if (creating) creatingAt else selected
        if (uri == null) return
        val password = Normalizer.normalize(text, Normalizer.Form.NFC).toByteArray()
        task(if (creating) "Создание хранилища" else "Открытие хранилища", { check, _ ->
            try {
                check()
                if (creating) Vault.create(FolderDisk.fresh(this, uri), crypto, password)
                else Vault.unlock(FolderDisk(this, uri), crypto, password)
            } finally { password.fill(0) }
        }) { opened(it, true) }
    }

    internal fun biometrics() {
        if (calculatorLocked || Build.VERSION.SDK_INT < 28 || selected == null || prompt != null) return
        val enrolling = vault
        if (enrolling != null && !canEnroll) return
        val uri = selected!!
        val token = generation
        val signal = CancellationSignal()
        prompt = signal
        try {
            quick.request(this, signal, enrolling) { header, key, error ->
                if (generation != token || signal.isCanceled) { key?.fill(0); return@request }
                prompt = null
                if (error != null) message = error
                else if (key != null && header != null) {
                    task("Быстрый вход", { _, _ ->
                        try { Vault.openKey(FolderDisk(this, uri), header, crypto, key.clone()) }
                        finally { key.fill(0) }
                    }) { opened(it, false) }
                } else {
                    biometric = quick.enabled
                    message = "Быстрый вход подключён на этом телефоне."
                }
            }
        } catch (_: Exception) {
            prompt = null
            message = "Сильная биометрия недоступна. Войдите по паролю."
        }
    }

    internal fun disableQuick() {
        runCatching { quick.disable() }
        biometric = quick.enabled
        message = if (biometric) "Не удалось отключить вход." else "Быстрый вход отключён."
    }

    private fun opened(v: Vault, password: Boolean) {
        val uri = (v.disk as FolderDisk).folder
        if (restoring && !v.backup && !v.recovery) throw ActionError("Это рабочая папка. Выберите её через «Открыть».")
        selected = uri
        creatingAt = null
        display(v)
        authByPassword = password
        biometric = quick.enabled
        if (!readOnly) prefs.edit().putString("folder", uri.toString()).apply()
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
        if (warningOnUnlock) {
            message = "Прерван экспорт. Проверьте, не осталась ли открытая копия в папке назначения."
            warningOnUnlock = false
            prefs.edit().remove("exportOpen").apply()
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
        exportInProgress = true
        task("Экспорт", { check, tick ->
            demand(!overlaps(location, parent), "Для экспорта выберите отдельную папку вне хранилища.")
            check()
            v.reader(entry).use { it.verify(check) { pos -> tick("Проверка файла", pos, entry.size) } }
            check()
            prefs.edit().putBoolean("exportOpen", true).commit()
            val created = Docs.createDocument(contentResolver, parent, entry.mime, entry.name)
                ?: throw IOException()
            try {
                (contentResolver.openOutputStream(created, "w") ?: throw IOException()).use { v.export(entry, it, check, tick) }
                val copy = sourceStream(created).use { stream ->
                    fingerprint(stream, check) { tick("Проверка экспорта", it, entry.size) }
                }
                checkBox(entry.same(copy))
                prefs.edit().remove("exportOpen").apply()
                sourceInfo(created).first
            } catch (e: Throwable) {
                val removed = runCatching { Docs.deleteDocument(contentResolver, created) }.getOrDefault(false)
                if (removed) prefs.edit().remove("exportOpen").apply()
                if (e is CancellationException) throw e
                throw ActionError(if (removed) "Экспорт прерван. Неполная копия удалена."
                    else "Экспорт не удался. В папке могла остаться открытая копия.")
            }
        }) {
            exportInProgress = false
            screen = Route.LIBRARY
            message = "Открытая копия проверена · $it"
        }
    }

    private fun duplicate(parent: Uri, backup: Boolean) {
        val v = vault ?: return
        val location = checkNotNull(selected)
        task(if (backup) "Резервное копирование" else "Восстановление", { check, tick ->
            demand(!overlaps(location, parent), "Выберите отдельную папку. Исходное хранилище и копия не должны пересекаться.")
            val out = FolderDisk.fresh(this, parent, backup)
            val copy = v.duplicate(out, crypto, backup, check) { n, total -> tick("Копирование и проверка", n, total) }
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
                message = "Открыта восстановленная коллекция · $label. Исходные папки сохранены."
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
        if (exportInProgress) warningOnUnlock = true
        exportInProgress = false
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
        closeAccess()
        if (selected != null) login() else screen = Route.START
    }

    internal fun home() {
        closeAccess()
        selected = null
        creatingAt = null
        screen = Route.START
    }

    internal fun back() {
        when {
            calculatorLocked -> return
            screen == Route.CODE -> {
                secureWindow(protect)
                if (calculatorMode) preferencesScreen() else screen = Route.APPEARANCE
            }
            calculatorMode && screen in listOf(Route.START, Route.UNLOCK) -> lock()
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
                if (selected != null) login() else home()
            }
            screen == Route.SETTINGS -> go(directory)
            screen == Route.LIBRARY && directory != ROOT -> go(items.firstOrNull { it.id == directory }?.parent ?: ROOT)
            screen in listOf(Route.LIBRARY, Route.PICKING, Route.BUSY) -> lock()
            else -> home()
        }
    }

    internal fun screenTurnedOff() {
        if (screen != Route.PICKING) return securePause()
        val pending = action
        lock()
        action = pending
    }

    private fun securePause() {
        // The picker takes focus and pauses us. The vault UI stays hidden until its result.
        if (screen == Route.PICKING) return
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
