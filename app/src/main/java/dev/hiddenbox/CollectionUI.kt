@file:androidx.annotation.OptIn(UnstableApi::class)

package dev.hiddenbox

import android.graphics.BitmapFactory
import android.os.Build
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*

private enum class ShapeIcon(val svg: String) {
    Folder("M2 6Q2 4 4 4H9L12 7H20Q22 7 22 9V18Q22 20 20 20H4Q2 20 2 18Z M2 10H22"),
    Film("M4 4H20Q22 4 22 6V18Q22 20 20 20H4Q2 20 2 18V6Q2 4 4 4 M10 8L16 12L10 16Z"),
    Image("M5 3H19Q21 3 21 5V19Q21 21 19 21H5Q3 21 3 19V5Q3 3 5 3 M3 17L10 10L15 15L18 12L21 15 M16 7H16.3"),
    File("M6 2H14L20 8V22H5V2H6 M14 2V8H20 M9 12H16 M9 16H15"),
    Add("M12 4V20 M4 12H20"),
    NewFolder("M2 6Q2 4 4 4H9L12 7H20Q22 7 22 9V18Q22 20 20 20H4Q2 20 2 18Z M12 10V17 M8.5 13.5H15.5"),
    Lock("M6 10H18Q20 10 20 12V20Q20 22 18 22H6Q4 22 4 20V12Q4 10 6 10 M7 10V7A5 5 0 0 1 17 7V10 M12 15V17"),
    Grid("M3 3H10V10H3Z M14 3H21V10H14Z M3 14H10V21H3Z M14 14H21V21H14Z"),
    List("M4 5H5 M9 5H21 M4 12H5 M9 12H21 M4 19H5 M9 19H21"),
    Adjust("M3 6H7 M11 6H21 M3 12H13 M17 12H21 M3 18H6 M10 18H21 M7 4H11V8H7Z M13 10H17V14H13Z M6 16H10V20H6Z"),
    Back("M21 12H4 M11 5L4 12L11 19"),
    Search("M17 10A7 7 0 1 1 3 10A7 7 0 1 1 17 10 M15 15L21 21"),
    Arrow("M9 6L15 12L9 18"),
    More("M12 5V5.5 M12 12V12.5 M12 19V19.5"),
    Trash("M3 6H21 M9 6V3H15V6 M5 6L6.5 21H17.5L19 6 M10 10V17 M14 10V17"),
    Down("M12 3V16 M6 10L12 16L18 10 M4 17V21H20V17"),
    Close("M6 6L18 18 M6 18L18 6"),
    Check("M4 12L10 18L21 6")
}

@Composable
private fun VaultActivity.Sheet() {
    val file = focused
    val v = vault ?: return
    val mode = sheet
    if (mode.isEmpty()) return
    Dialog(onDismissRequest = { back() }, properties = DialogProperties(securePolicy =
        if (protect || mode in listOf("confirmAppearance", "confirmCode", "forget")) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        Column(Modifier.widthIn(max = 480.dp).background(Ink, RoundedCornerShape(24.dp))
            .border(1.dp, Edge, RoundedCornerShape(24.dp)).verticalScroll(rememberScrollState()).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val title = when (mode) {
                "add" -> "Добавить файлы"
                "mode" -> "Импорт · $selectedCount"
                "resume" -> "Импорт на паузе"
                "results" -> "Итоги импорта"
                "mkdir" -> "Новая папка"
                "rename" -> "Переименовать"
                "move" -> "Куда переместить?"
                "delete" -> "Удалить из хранилища?"
                "export" -> "Экспорт файла"
                "capture" -> "Разрешить захват?"
                "backup" -> "Резервная копия"
                "recover" -> "Восстановление"
                "discard" -> "Отменить импорт?"
                "forget" -> "Отключить привязку?"
                "confirmAppearance", "confirmCode" -> "Подтвердите код"
                else -> file?.name.orEmpty()
            }
            Text(title, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 4, overflow = TextOverflow.Ellipsis)
            when (mode) {
                "confirmAppearance", "confirmCode", "forget" -> {
                    val forget = mode == "forget"
                    val scope = rememberCoroutineScope()
                    var secret by remember(mode) { mutableStateOf("") }
                    var checking by remember(mode) { mutableStateOf(false) }
                    var failed by remember(mode) { mutableStateOf(false) }
                    Hint(if (forget) "Для следующего входа понадобится выбрать папку вручную. Файлы останутся на диске. Запомните расположение папки."
                        else "Введите текущий код калькулятора. Эта настройка действует на всём телефоне.")
                    OutlinedTextField(secret, {
                        if (forget || (it.length <= 12 && it.all { c -> c in '0'..'9' })) {
                            secret = it
                            failed = false
                        }
                    }, Modifier.fillMaxWidth(), singleLine = true, enabled = !checking, shape = Round,
                        label = { Text(if (forget) "Пароль хранилища" else "Код калькулятора") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType =
                            if (forget) KeyboardType.Password else KeyboardType.NumberPassword))
                    if (failed) Text("Неверный код калькулятора.", color = Scheme.error)
                    Action(if (forget) "Отключить привязку" else "Подтвердить",
                        !checking && (if (forget) secret.isNotEmpty() else validCalculatorCode(secret))) {
                        val value = secret
                        secret = ""
                        if (forget) forgetCurrent(value) else {
                            checking = true
                            scope.launch {
                                failed = !confirmLauncher(value)
                                checking = false
                            }
                        }
                    }
                }
                "add" -> {
                    Hint("Можно отметить сразу несколько файлов. Затем выберите «Копировать» или «Переместить».")
                    Option(ShapeIcon.Image, "Галерея", "Фото и видео") { pick(true) }
                    Option(ShapeIcon.Folder, "Файлы", "Все типы файлов") { pick(false) }
                }
                "mode" -> {
                    Hint("При совпадении имён к новому имени добавится номер.")
                    Action("Копировать") { importSelection(false) }
                    Hint("При переносе удалим оригинал только после проверки и с разрешения Android. Галерея может разрешить только копирование. Копии могут остаться в корзине и облаке.")
                    Option(ShapeIcon.Folder, "Переместить", "Удалить проверенные оригиналы") { importSelection(true) }
                }
                "resume" -> {
                    Hint("Файлов в очереди: ${retry?.sources?.size}. Проверим источник и продолжим с последней сохранённой части.")
                    if (retry?.move == true) Hint("Выбрано перемещение. После проверки попробуем удалить оригинал.")
                    else Hint("Копирование. Оригиналы оставшихся файлов сохранятся.")
                    Action("Продолжить") { retry?.let { importBatch(it) } }
                    if (retry?.partial != null) TextButton(onClick = { pick(false, true) }) { Text("Выбрать исходник заново") }
                    TextButton(onClick = { dialog("discard") }) { Text("Отменить импорт", color = Scheme.error) }
                }
                "discard" -> {
                    Hint("Удалятся только незавершённые части. Готовые файлы останутся в хранилище.")
                    Action("Отменить импорт") { discard() }
                }
                "results" -> {
                    Hint(message)
                    if (retry != null) Action("Незавершённый импорт") { dialog("resume") }
                }
                "item" -> if (file != null) {
                    if (!file.folder) Hint(bytesText(file.size) + " · " + file.mime)
                    if (!readOnly) {
                        Option(ShapeIcon.File, "Переименовать") { dialog("rename", file) }
                        Option(ShapeIcon.Folder, "Переместить") { dialog("move", file) }
                    }
                    if (!file.folder) Option(ShapeIcon.Down, "Экспортировать") { dialog("export", file) }
                    if (!readOnly) TextButton({ dialog("delete", file) }, Modifier.fillMaxWidth()) {
                        Mark(ShapeIcon.Trash, Scheme.error)
                        Spacer(Modifier.width(8.dp))
                        Text("Удалить из хранилища", color = Scheme.error)
                    }
                }
                "mkdir", "rename" -> {
                    var name by remember(mode) { mutableStateOf(file?.name.orEmpty()) }
                    val trimmed = name.trim()
                    val conflict = items.any { it.id != file?.id && it.parent == (file?.parent ?: directory)
                        && it.name.equals(trimmed, true) }
                    OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text("Имя") },
                        shape = Round, singleLine = true, isError = conflict)
                    if (conflict) Text("Такое имя уже есть", color = Scheme.error)
                    if (name.isNotEmpty() && !validName(trimmed)) Hint("Введите имя до 255 символов без / и \\.")
                    Action("Сохранить", validName(trimmed) && !conflict) {
                        change {
                            if (file == null) mkdir(directory, trimmed) else edit(file.id, file.parent, trimmed)
                            ""
                        }
                    }
                }
                "move" -> if (file != null) {
                    var to by remember { mutableStateOf(ROOT) }
                    val parent = items.find { it.id == to }
                    val skip = v.descendants(file.id)
                    if (parent != null) Option(ShapeIcon.Back, parent.name, "На уровень выше") { to = parent.parent }
                    else Hint("Мои файлы")
                    items.filter { it.folder && it.parent == to && it.id !in skip }.sortedBy { it.name }.forEach {
                        Option(ShapeIcon.Folder, it.name) { to = it.id }
                    }
                    Action("Переместить сюда", to != file.parent) { change { edit(file.id, to, file.name); "Перемещено" } }
                }
                "delete" -> if (!readOnly && deleteIds.isNotEmpty()) {
                    val ids = deleteIds
                    val targets = remember(v, ids) { v.deletionTargets(ids) }
                    val folders = targets.count { it.folder }
                    val blocked = targets.any { it.id == retry?.folder }
                    Text(targets.asSequence().filter { it.id in ids }.joinToString("\n", limit = 4,
                        truncated = "…") { "«${it.name}»" }, maxLines = 6, overflow = TextOverflow.Ellipsis)
                    Text("Файлов: ${targets.size - folders} · Папок: $folders · ${bytesText(targets.sumOf { it.size })}")
                    if (blocked) {
                        Hint("В одну из папок идёт импорт. Сначала завершите его или отмените.")
                    } else {
                        if (folders > 0) Hint("Папки будут удалены со всем содержимым, включая вложенные файлы.")
                        Hint("Корзины нет. Оригиналы вне хранилища и резервные копии сохранятся.")
                        Button(onClick = { confirmDelete() },
                            colors = ButtonDefaults.buttonColors(containerColor = Scheme.error, contentColor = Ink),
                            modifier = Modifier.fillMaxWidth()) { Text("Удалить навсегда") }
                    }
                }
                "export" -> if (file != null) {
                    Hint("«${file.name}» будет доступен вне HiddenBox без пароля. Выберите папку для открытой копии, затем подтвердите вход.")
                    Action("Выбрать папку") { choose(Request.EXPORT, file.id) }
                }
                "backup", "recover" -> {
                    Hint(if (mode == "backup") "Выберите отдельную папку, лучше на другом носителе. Для копии потребуется тот же пароль. Исходные файлы сохранятся."
                    else "Создадим и проверим новое хранилище в отдельной папке. Действующая коллекция и резервная копия сохранятся.")
                    Hint("После выбора подтвердите вход ещё раз. Не сворачивайте приложение во время проверки.")
                    Action("Выбрать папку") { choose(if (mode == "backup") Request.BACKUP else Request.RECOVER) }
                }
                "capture" -> {
                    Hint("Другие приложения смогут записывать изображение экрана во время просмотра. В недавних приложениях содержимое останется скрыто.")
                    Action("Разрешить снимки и запись") { toggleShield(); back() }
                }
            }
            TextButton({ back() }, modifier = Modifier.fillMaxWidth()) {
                Text(when (mode) { "results" -> "Закрыть"; "delete" -> "Отмена"; else -> "Назад" })
            }
        }
    }
}

@Composable
private fun DocumentView(v: Vault, entry: Entry) {
    var page by remember { mutableLongStateOf(0L) }
    var error by remember { mutableStateOf(false) }
    val content by produceState<Any?>(null, page, entry.id) {
        value = null
        error = false
        try {
            value = withContext(Dispatchers.IO) {
                v.reader(entry).use { if (entry.photo) decodePhoto(it).asImageBitmap() else readPage(it, page) }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = true }
    }
    val current = content
    when {
        error -> Hint("Не удалось прочитать этот формат. Можно экспортировать файл.")
        current is ImageBitmap -> {
            var zoom by remember { mutableFloatStateOf(1f) }
            var position by remember { mutableStateOf(Offset.Zero) }
            Box(Modifier.fillMaxSize().clipToBounds().pointerInput(Unit) {
                detectTransformGestures { _, pan, scale, _ ->
                    zoom = (zoom * scale).coerceIn(1f, 5f)
                    val x = size.width * (zoom - 1) / 2
                    val y = size.height * (zoom - 1) / 2
                    position = Offset((position.x + pan.x).coerceIn(-x, x), (position.y + pan.y).coerceIn(-y, y))
                }
            }) {
                Image(current, entry.name, Modifier.fillMaxSize().graphicsLayer {
                    scaleX = zoom; scaleY = zoom; translationX = position.x; translationY = position.y
                })
            }
        }
        current is String -> Column(Modifier.fillMaxSize().padding(16.dp)) {
            val pages = maxOf(1L, (entry.size + PAGE_BYTES - 1) / PAGE_BYTES)
            key(page) {
                Text(current.ifEmpty { "Пустой файл" }, Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                    fontFamily = FontFamily.Monospace, fontSize = 15.sp, lineHeight = 23.sp)
            }
            if (pages > 1) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                TextButton({ page-- }, enabled = page > 0) { Text("Назад") }
                Hint("${page + 1} / $pages")
                TextButton({ page++ }, enabled = page + 1 < pages) { Text("Далее") }
            }
        }
        else -> CircularProgressIndicator()
    }
}

@UnstableApi
@Composable
private fun VaultActivity.Viewer() {
    val entry = now ?: return
    val v = vault ?: return
    val exo = player
    Column(Modifier.fillMaxSize()) {
        if (!fullscreen) Row(Modifier.fillMaxWidth().padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(ShapeIcon.Back, "Назад") { back() }
            Text(entry.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Tool(ShapeIcon.Down, "Экспорт") { exo?.pause(); dialog("export", entry) }
            if (!readOnly) Tool(ShapeIcon.Trash, "Удалить из хранилища", Scheme.error) {
                exo?.pause()
                dialog("delete", entry)
            }
            Tool(ShapeIcon.Lock, "Заблокировать") { home() }
        }
        if (!fullscreen) Note()
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (exo != null) AndroidView(
                factory = { context -> PlayerView(context).apply {
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setFullscreenButtonClickListener { full(!fullscreen) }
                    player = exo
                } },
                onRelease = { it.player = null }, modifier = Modifier.fillMaxSize().background(Color.Black)
            ) else if (!entry.video) DocumentView(v, entry)
            else TextButton({ dialog("export", entry) }) { Text("Экспортировать файл") }
        }
    }
}

@UnstableApi
@Composable
internal fun CollectionUI(activity: VaultActivity) = with(activity) {
    MaterialTheme(colorScheme = Scheme) {
        Surface(modifier = Modifier.fillMaxSize(), color = if (fullscreen) Color.Black else Ink) {
            Box(if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
                contentAlignment = Alignment.Center) {
                when (screen) {
                    Route.LIBRARY -> Library()
                    Route.VIEW -> Viewer()
                    Route.APPEARANCE -> AppearanceScreen()
                    else -> Column(
                        Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                            .padding(horizontal = 24.dp, vertical = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        when (screen) {
                            Route.LOADING -> LinearProgressIndicator(Modifier.fillMaxWidth())
                            Route.START -> Welcome()
                            Route.CREATE, Route.UNLOCK -> SignIn()
                            Route.SETTINGS -> Preferences()
                            Route.UPDATES -> Updates()
                            Route.PICKING -> {
                                Hint("Ожидаем выбор файлов…")
                                TextButton(onClick = { lock() }) { Text("Прервать и заблокировать") }
                            }
                            Route.BUSY -> {
                                Heading(progress.title)
                                val p = progress
                                if (p.total > 0) {
                                    LinearProgressIndicator(progress = { (p.done.toFloat() / p.total).coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth())
                                    Hint(bytesText(p.done) + " / " + bytesText(p.total))
                                } else {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                    if (p.done > 0) Hint(bytesText(p.done))
                                }
                                TextButton(onClick = { lock() }) { Text("Прервать и заблокировать") }
                            }
                            else -> Unit
                        }
                    }
                }
                Sheet()
            }
        }
    }
}

@Composable
private fun Mark(icon: ShapeIcon, color: Color = Mint, dp: Int = 22) {
    val path = remember(icon) { PathParser().parsePathString(icon.svg).toPath() }
    Canvas(Modifier.size(dp.dp)) {
        val factor = size.width / 24f
        drawContext.canvas.save()
        drawContext.canvas.scale(factor, factor)
        drawPath(path, color, style = Stroke(if (icon == ShapeIcon.More) 3f else 1.75f,
            cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawContext.canvas.restore()
    }
}

@Composable
private fun Tool(icon: ShapeIcon, label: String, color: Color = Mint, action: () -> Unit) {
    IconButton(action, Modifier.semantics { contentDescription = label }) { Mark(icon, color) }
}

@Composable
internal fun LauncherIcon(style: LauncherStyle, size: Int) {
    val resources = LocalResources.current
    val theme = LocalContext.current.theme
    val pixels = with(LocalDensity.current) { size.dp.roundToPx().coerceAtLeast(1) }
    val icon = remember(resources, theme, style, pixels) {
        checkNotNull(ResourcesCompat.getDrawable(resources, style.icon, theme)).toBitmap(pixels, pixels).asImageBitmap()
    }
    Image(icon, null, Modifier.size(size.dp))
}

@Composable
private fun VaultActivity.Brand(modifier: Modifier = Modifier) {
    val brand = if (appearance == LauncherStyle.CALCULATOR) LauncherStyle.BOX else appearance
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        LauncherIcon(brand, 35)
        Spacer(Modifier.width(10.dp))
        Text(stringResource(brand.title), fontSize = 20.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis, letterSpacing = (-0.45).sp)
    }
}

@Composable
private fun VaultActivity.AppearanceScreen() {
    var selected by remember(appearance) { mutableStateOf(appearance) }
    Column(Modifier.widthIn(max = 520.dp).fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(ShapeIcon.Back, "Назад без изменений") { back() }
            Text("Название и иконка", fontWeight = FontWeight.SemiBold, fontSize = 23.sp)
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Hint("Выберите, как приложение будет выглядеть в меню телефона. В системных настройках останется название HiddenBox.")
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                LauncherStyle.entries.forEach { style ->
                    val chosen = selected == style
                    Row(Modifier.fillMaxWidth().clip(Round)
                        .background(if (chosen) Color(0xFF16332F) else Panel)
                        .border(1.dp, if (chosen) Mint else Edge, Round)
                        .selectable(chosen, role = Role.RadioButton) { selected = style }
                        .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        LauncherIcon(style, 46)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(style.title), fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                            if (style == appearance) Text("Сейчас", color = Muted, fontSize = 13.sp)
                        }
                        RadioButton(chosen, onClick = null, colors = RadioButtonDefaults.colors(
                            selectedColor = Mint, unselectedColor = Muted))
                    }
                }
            }
            Hint("После смены значка ярлык на рабочем столе может потребоваться добавить заново.")
        }
        Spacer(Modifier.height(8.dp))
        Action(if (selected == LauncherStyle.CALCULATOR) "Настроить код" else "Применить",
            selected != appearance) { applyAppearance(selected) }
    }
}

@Composable
private fun Option(icon: ShapeIcon, text: String, sub: String? = null, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(Round).background(Panel).clickable(onClick = action)
        .padding(horizontal = 15.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Mark(icon)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(text, fontWeight = FontWeight.Medium, lineHeight = 21.sp)
            if (sub != null) Text(sub, fontSize = 13.sp, lineHeight = 18.sp, color = Muted)
        }
        Mark(ShapeIcon.Arrow, Muted, 17)
    }
}

@Composable
private fun VaultActivity.Note() {
    if (message.isNotEmpty()) Row(Modifier.fillMaxWidth().clip(Round).background(Color(0xff1d3439))
        .clickable { if (message.length > 120) dialog("results") else message = "" }
        .padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(message, Modifier.weight(1f), color = Color(0xffc0eee3), fontSize = 14.sp,
            lineHeight = 20.sp, maxLines = 4, overflow = TextOverflow.Ellipsis)
        Tool(ShapeIcon.Close, "Скрыть") { message = "" }
    }
}

@Composable
private fun VaultActivity.SignIn() {
    val creating = screen == Route.CREATE
    var password by remember(authVersion) { mutableStateOf("") }
    var confirm by remember(authVersion) { mutableStateOf("") }
    val title = when {
        creating -> "Новое хранилище"
        restoring -> "Проверка копии"
        manualLogin -> "Открыть папку вручную"
        connecting -> "Подключить хранилище"
        else -> "Вход в хранилище"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Brand(Modifier.weight(1f))
        if (!commonLogin) Tool(ShapeIcon.Close, "Отмена") { home() }
    }
    Spacer(Modifier.height(8.dp))
    Mark(ShapeIcon.Lock, Mint, 40)
    Heading(title)
    Note()
    if (creating) Hint("Будет создана отдельная папка HiddenBox-… Для входа без выбора папки задайте уникальный пароль. Без пароля и биометрии восстановить доступ нельзя.")
    else if (restoring) Hint("Введите пароль, с которым была создана копия. Для восстановления выберите отдельную папку.")
    else if (manualLogin) Hint("Введите пароль выбранной папки. Привязка для входа не изменится.")
    else if (connecting) Hint("Введите пароль этой папки. Если пароль уже используется, папка откроется вручную.")
    @Composable fun field(label: String, value: String, set: (String) -> Unit) {
        OutlinedTextField(value, set, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
            shape = Round, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    }
    field("Пароль", password) { password = it }
    if (creating) {
        field("Повторите пароль", confirm) { confirm = it }
        if (confirm.isNotEmpty() && confirm != password) Text("Пароли не совпадают", color = Scheme.error)
    }
    Action(if (creating) "Создать хранилище" else "Открыть",
        canSubmitPassword(password, if (creating) confirm else null)) {
        authenticate(password); password = ""; confirm = ""
    }
    if (commonLogin && biometric) Option(ShapeIcon.Lock, "Войти по биометрии") { biometrics() }
    if (commonLogin && unavailable) Option(ShapeIcon.Folder, "Открыть папку вручную") { choose(Request.MANUAL) }
    if (commonLogin) TextButton(onClick = { updatesScreen() }, modifier = Modifier.fillMaxWidth()) {
        Text("Обновления приложения")
    }
}

@Composable
private fun VaultActivity.Welcome() {
    Brand()
    Illustration()
    Heading("Личное хранилище")
    Hint("Файлы, фото и видео под одним паролем. Для создания хранилища выберите папку в «Документах». Место сохранения запомнится.")
    Note()
    if (linksFailed) Option(ShapeIcon.Folder, "Открыть папку вручную") { choose(Request.MANUAL) }
    else {
        Action("Создать хранилище") { choose(Request.CREATE) }
        Option(ShapeIcon.Folder, "Открыть хранилище", "Папка HiddenBox-…") { choose(Request.OPEN) }
        Option(ShapeIcon.Down, "Восстановить из копии", "Папка HB-Backup-…") { choose(Request.RESTORE) }
    }
    TextButton(onClick = { legacy() }, modifier = Modifier.fillMaxWidth()) { Text("Видео из старых папок HB-…") }
    TextButton(onClick = { updatesScreen() }, modifier = Modifier.fillMaxWidth()) { Text("Обновления приложения") }
}

@Composable
private fun VaultActivity.Preferences() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Tool(ShapeIcon.Back, "Назад") { back() }
        Heading("Настройки")
    }
    Note()
    Row(Modifier.fillMaxWidth().clip(Round).background(Panel).clickable { appearanceScreen() }
        .padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
        LauncherIcon(appearance, 42)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text("Название и иконка", fontWeight = FontWeight.Medium)
            Text(stringResource(appearance.title), color = Muted, fontSize = 14.sp)
        }
        Mark(ShapeIcon.Arrow, Muted, 17)
    }
    if (appearance == LauncherStyle.CALCULATOR) {
        Option(ShapeIcon.Lock, "Изменить код калькулятора", "На этом телефоне") {
            editCalculatorCode()
        }
    }
    Hint("Доступ и экран")
    if (Build.VERSION.SDK_INT >= 28 && linked && !readOnly) {
        Option(ShapeIcon.Lock, if (biometric) "Отключить биометрию" else "Вход по биометрии",
            if (biometric) "Для текущей папки" else "Назначить эту папку для входа по биометрии телефона") {
            if (biometric) disableQuick() else if (canEnroll) biometrics()
            else message = "Для подключения биометрии откройте хранилище по паролю."
        }
    } else if (Build.VERSION.SDK_INT < 28) Hint("Биометрия доступна с Android 9.")
    Option(ShapeIcon.Adjust, "Защита от снимков", if (protect) "Включена" else "Отключена") {
        if (protect) dialog("capture") else toggleShield()
    }
    Hint("Данные")
    if (!readOnly) Option(ShapeIcon.Down, "Создать резервную копию", "Все сохранённые файлы · с проверкой") {
        dialog("backup")
    }
    if (!linksFailed) {
        Option(ShapeIcon.Down, "Восстановить из копии", "В новую папку") { choose(Request.RESTORE) }
        Option(ShapeIcon.Add, "Создать хранилище", "Текущая коллекция будет закрыта") { choose(Request.CREATE) }
        Option(ShapeIcon.Folder, "Подключить хранилище", "Для входа по паролю") { choose(Request.OPEN) }
    }
    Option(ShapeIcon.Folder, "Открыть папку вручную", "Без изменения привязки") { choose(Request.MANUAL) }
    if (linked && !readOnly) Option(ShapeIcon.Close, "Отключить привязку", "Оставить файлы на диске") {
        dialog("forget")
    }
    TextButton(onClick = { legacy() }) { Text("Видео из старых папок HB-…") }
    Option(ShapeIcon.Lock, "Заблокировать") { home() }
    Hint("Приложение")
    Option(ShapeIcon.Down, "Обновления приложения", "HiddenBox ${BuildConfig.VERSION_NAME} · Хранилище закроется") {
        updatesScreen()
    }
}

@Composable
private fun VaultActivity.Updates() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Tool(ShapeIcon.Back, "Назад") { back() }
        Heading("Обновления")
    }
    Text("HiddenBox ${BuildConfig.VERSION_NAME}", fontWeight = FontWeight.Medium)
    Hint("Источник — vovainfo/HiddenBox на GitHub. Проверка и загрузка только по кнопке. Данные хранилища не отправляются.")
    val update = updater.release
    if (update != null) {
        Column(Modifier.fillMaxWidth().clip(Round).background(Panel).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Доступна ${update.tag} · ${bytesText(update.size)}", color = Mint, fontWeight = FontWeight.SemiBold)
            if (update.notes.isNotBlank()) {
                var expanded by remember(update) { mutableStateOf(false) }
                var overflow by remember(update) { mutableStateOf(false) }
                Text(update.notes, color = Muted, fontSize = 15.sp, lineHeight = 22.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
                    onTextLayout = { if (!expanded) overflow = it.hasVisualOverflow })
                if (overflow) TextButton({ expanded = !expanded }) {
                    Text(if (expanded) "Свернуть" else "Показать описание")
                }
            }
        }
    }
    if (updater.message.isNotEmpty()) Text(updater.message)
    when {
        updater.busy -> {
            if (update == null) {
                Hint("Проверяем релизы на GitHub…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Hint(if (updater.percent == 100) "Проверяем APK…" else "Загрузка · ${updater.percent}%")
                LinearProgressIndicator(progress = { updater.percent / 100f }, modifier = Modifier.fillMaxWidth())
            }
            TextButton(updater::cancel) { Text("Отменить") }
        }
        update == null -> Action("Проверить обновления", action = updater::check)
        else -> {
            when {
                !updater.ready -> Action("Скачать APK", action = updater::download)
                updater.canInstall -> {
                    Hint("APK проверен. Подтвердите обновление в системном окне Android.")
                    Action("Установить обновление", action = updater::install)
                }
                else -> {
                    Hint("APK проверен. Разрешите установку из этого источника в настройках Android. Затем вернитесь и нажмите «Установить обновление».")
                    Action("Открыть настройки Android", action = updater::install)
                }
            }
            TextButton(updater::check) { Text("Проверить снова") }
        }
    }
}

private fun bytesText(n: Long) = when {
    n < 1024 -> "$n Б"
    n < MIB -> "${n / 1024} КиБ"
    else -> amount(n)
}

private fun Entry.icon() = when {
    folder -> ShapeIcon.Folder
    video -> ShapeIcon.Film
    photo -> ShapeIcon.Image
    else -> ShapeIcon.File
}

@Composable
private fun Preview(v: Vault, entry: Entry, modifier: Modifier, small: Boolean) {
    val image by produceState<ImageBitmap?>(null, entry.id, v) {
        if (entry.preview.isNotEmpty()) value = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = v.thumbnail(entry)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
    }
    val tint = when {
        entry.folder -> Mint
        entry.video -> Color(0xffb3bcff)
        entry.photo -> Color(0xfffeb995)
        else -> Color(0xff96c9ee)
    }
    Box(modifier.clip(RoundedCornerShape(13.dp)).background(tint.copy(alpha = .09f)), contentAlignment = Alignment.Center) {
        val bitmap = image
        if (bitmap == null) Mark(entry.icon(), tint, if (small) 23 else 36)
        else {
            Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            if (entry.video) Box(Modifier.align(Alignment.BottomEnd).padding(5.dp)
                .background(Color.Black.copy(.72f), Round).padding(4.dp)) { Mark(ShapeIcon.Film, Color.White, 16) }
        }
    }
}

@Composable
private fun VaultActivity.FileItem(entry: Entry, details: String) {
    val v = vault ?: return
    val selecting = selection != null
    val marked = entry.id in selection.orEmpty()
    val mod = Modifier.fillMaxWidth().clip(Round)
        .background(if (marked) Color(0xFF16332F) else Panel)
        .then(if (marked) Modifier.border(1.dp, Mint, Round) else Modifier)
        .combinedClickable(
            onLongClickLabel = "Выбрать",
            onLongClick = if (readOnly) null else ({ toggleSelected(entry) }),
            onClick = { if (selecting) toggleSelected(entry) else open(entry) }
        )
    @Composable fun RowScope.label() {
        Column(Modifier.weight(1f)) {
            Text(entry.name, fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.Medium,
                maxLines = if (grid) 2 else 1, overflow = TextOverflow.Ellipsis)
            Text(details, fontSize = 12.sp, color = Muted, lineHeight = 18.sp)
        }
        if (selecting) Checkbox(marked, onCheckedChange = { toggleSelected(entry) },
            modifier = Modifier.semantics { contentDescription = "Выбрать · " + entry.name })
        else Tool(ShapeIcon.More, "Действия · " + entry.name, Muted) { dialog("item", entry) }
    }
    if (grid) Column(mod.padding(8.dp)) {
        Preview(v, entry, Modifier.fillMaxWidth().aspectRatio(1.55f), false)
        Row(Modifier.padding(start = 5.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) { label() }
    } else Row(mod.padding(start = 12.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Preview(v, entry, Modifier.size(48.dp), true)
        Spacer(Modifier.width(13.dp))
        label()
    }
}

@Composable
private fun VaultActivity.Library() {
    var query by remember(directory) { mutableStateOf("") }
    var searching by remember(directory) { mutableStateOf(false) }
    var newest by remember { mutableStateOf(false) }
    val parent = items.find { it.id == directory }
    val listing = remember(items, directory, query, newest) {
        val found = items.filter { if (query.isNotBlank()) it.name.contains(query, true) else it.parent == directory }
        val sort = compareByDescending<Entry> { it.folder }
        found.sortedWith(if (newest) sort.thenByDescending { it.modified } else sort.thenBy { it.name.lowercase() })
    }
    val counts = remember(items) { items.groupingBy { it.parent }.eachCount() }
    val marked = selection
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (marked != null) {
                Tool(ShapeIcon.Close, "Отменить выбор") { selection = null }
                Text("Выбрано: ${marked.size}", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton({ selection = if (marked.size == listing.size) emptySet()
                    else listing.mapTo(mutableSetOf()) { it.id } }) {
                    Text(if (marked.size == listing.size) "Снять все" else "Выбрать все")
                }
            } else {
                if (parent == null) Brand(Modifier.weight(1f)) else {
                    Tool(ShapeIcon.Back, "Выше") { back() }
                    Spacer(Modifier.weight(1f))
                }
                if (!readOnly && listing.isNotEmpty()) TextButton({ selection = emptySet() }) { Text("Выбрать") }
                Tool(ShapeIcon.Search, "Поиск") { searching = !searching; query = "" }
                Tool(ShapeIcon.Adjust, "Настройки") { preferencesScreen() }
            }
            Tool(ShapeIcon.Lock, "Заблокировать") { home() }
        }
        if (searching && marked == null) OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("Поиск во всех папках") }, shape = Round,
            trailingIcon = { Tool(ShapeIcon.Close, "Сбросить") { searching = false; query = "" } })
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(if (query.isNotBlank()) "Результаты" else parent?.name ?: if (readOnly) "Копия" else "Мои файлы",
                    fontSize = 27.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${listing.size} объектов  ·  " + bytesText(listing.sumOf { it.size }), color = Muted, fontSize = 13.sp)
            }
            TextButton(onClick = { newest = !newest }) { Text(if (newest) "По дате" else "По имени") }
            Tool(if (grid) ShapeIcon.List else ShapeIcon.Grid, "Изменить вид") { toggleGrid() }
        }
        Note()
        if (retry != null && marked == null) Option(ShapeIcon.Arrow, "Продолжить импорт", "Осталось файлов: " + retry!!.sources.size) { dialog("resume") }
        val v = vault
        if (listing.isEmpty()) Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Mark(if (searching) ShapeIcon.Search else ShapeIcon.Folder, Mint, 46)
            Spacer(Modifier.height(14.dp))
            Text(if (query.isNotBlank()) "Ничего не найдено" else "Здесь пока пусто", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            if (query.isBlank() && !readOnly) Hint("Добавьте файлы или создайте папку.")
        } else key(directory, grid, query) {
            LazyVerticalGrid(if (grid) GridCells.Adaptive(146.dp) else GridCells.Fixed(1),
                Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 4.dp)) {
                items(listing, key = { it.id }) { entry ->
                    FileItem(entry, if (entry.folder) "Объектов: " + (counts[entry.id] ?: 0) else bytesText(entry.size))
                }
            }
        }
        if (readOnly) {
            Action(if (v?.recovery == true) "Сохранить исправную версию" else "Восстановить в новую папку") { dialog("recover") }
        } else if (marked != null) {
            Button({ dialog("delete") }, enabled = marked.isNotEmpty(), shape = Round,
                colors = ButtonDefaults.buttonColors(containerColor = Scheme.error, contentColor = Ink),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Mark(ShapeIcon.Trash, LocalContentColor.current)
                Spacer(Modifier.width(8.dp))
                Text("Удалить выбранное")
            }
        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedIconButton({ dialog("mkdir") }, Modifier.size(56.dp), shape = Round) {
                Box(Modifier.semantics { contentDescription = "Новая папка" }) { Mark(ShapeIcon.NewFolder) }
            }
            Spacer(Modifier.width(12.dp))
            Box(Modifier.weight(1f)) { Action("Добавить файлы") { dialog(if (retry != null) "resume" else "add") } }
        }
        Spacer(Modifier.height(2.dp))
    }
}
