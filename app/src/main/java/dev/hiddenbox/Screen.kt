package dev.hiddenbox

import android.widget.FrameLayout
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import java.util.Locale

internal val Ink = Color(0xFF0B1016)
internal val Panel = Color(0xFF151E27)
internal val Mint = Color(0xFFA2ECCA)
internal val Muted = Color(0xFFA4B6C3)
internal val Edge = Color(0xFF303D49)
internal val Round = RoundedCornerShape(18.dp)
internal val Scheme = darkColorScheme(
    primary = Mint, onPrimary = Color(0xFF0B2D24), background = Ink,
    surface = Ink, onSurface = Color(0xFFF3F7F9), outline = Edge
)

internal fun amount(size: Long): String = if (size >= 1024L * MIB)
    String.format(Locale.getDefault(), "%.2f ГиБ", size.toDouble() / (1024 * MIB))
else String.format(Locale.getDefault(), "%.1f МиБ", size.toDouble() / MIB)

@Composable
internal fun Heading(text: String) {
    Text(text, fontWeight = FontWeight.SemiBold, fontSize = 28.sp, lineHeight = 33.sp, letterSpacing = (-0.6).sp)
}

@Composable
internal fun Hint(text: String) {
    Text(text, color = Muted, fontSize = 15.sp, lineHeight = 22.sp)
}

@Composable
internal fun Action(title: String, enabled: Boolean = true, action: () -> Unit) {
    Button(onClick = action, enabled = enabled, shape = Round,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
        Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun Illustration() {
    Canvas(Modifier.fillMaxWidth().height(186.dp).clip(Round)
        .background(Brush.linearGradient(listOf(Color(0xFF1B3536), Panel)))
        .border(1.dp, Color(0xFF264341), Round)) {
        val u = size.minDimension / 100
        val c = center
        fun at(x: Int, y: Int) = c + Offset(x * u, y * u)
        for (i in 1..7) {
            drawCircle(Mint.copy(alpha = .07f), (21 + i * 10) * u, c,
                style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
        }
        for (i in -7..7) {
            val h = (6 + (i * i * 7 + 11) % 16) * u
            val x = (c.x - 68 * u) * i / 7
            for (side in listOf(-1, 1)) {
                val p = Offset(c.x + side * (40 * u + kotlin.math.abs(x)), c.y)
                drawLine(Mint.copy(alpha = .2f), p - Offset(0f, h/2), p + Offset(0f,h/2),
                    1.3.dp.toPx(), StrokeCap.Round)
            }
        }
        fun face(color: Color, points: List<Offset>) {
            val path = Path().apply {
                moveTo(points[0].x, points[0].y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
                close()
            }
            drawPath(path, color)
        }
        face(Mint, listOf(at(0,-32), at(29,-17), at(0,-2), at(-29,-17)))
        face(Color(0xFF72D0B4), listOf(at(-29,-14), at(-2,0), at(-2,32), at(-29,17)))
        face(Color(0xFF388B7D), listOf(at(2,0), at(29,-14), at(29,17), at(2,32)))
        face(Ink, listOf(at(-20,-2), at(-9,12), at(-20,15)))
    }
}

internal fun canSubmitPassword(password: String, confirmation: String?): Boolean =
    password.isNotEmpty() && (confirmation == null || password == confirmation)

@Composable
private fun Credentials(form: Page.Password, changeFolder: () -> Unit, submit: (String, Int) -> Unit) {
    var password by remember(form) { mutableStateOf("") }
    var repeat by remember(form) { mutableStateOf("") }
    var step by remember(form) { mutableIntStateOf(64) }
    val create = form.creating
    Heading(if (create) "Защитите видео" else "Хранилище закрыто")
    form.destination?.let { folder ->
        Column(Modifier.fillMaxWidth().background(Panel, Round).padding(16.dp)) {
            Hint("Папка для копий")
            Text(folder.label, fontWeight = FontWeight.SemiBold)
            if (!folder.remembered) Hint("Доступ временный. В следующий раз Android может запросить папку снова.")
            TextButton(onClick = changeFolder) { Text("Сменить папку") }
        }
    }
    Hint(if (create) "Один ролик — одна папка HB-… в выбранном месте. Сохраните пароль. Восстановить его нельзя."
        else "Введите пароль от папки с зашифрованным видео.")
    @Composable fun field(label: String, text: String, change: (String) -> Unit) {
        OutlinedTextField(text, change, Modifier.fillMaxWidth(), shape = Round,
            label = { Text(label) }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
    }
    field("Пароль", password) { password = it }
    if (create) {
        field("Повторите пароль", repeat) { repeat = it }
        if (repeat.isNotEmpty() && repeat != password) Text("Пароли не совпадают", color = Scheme.error)
        Text("Размер зашифрованной части", fontWeight = FontWeight.Medium)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(16, 64, 128).forEach { value ->
                FilterChip(selected = step == value, onClick = { step = value },
                    label = { Text("$value МиБ") }, shape = RoundedCornerShape(12.dp))
            }
        }
    }
    form.error?.let { Text(it, color = Scheme.error) }
    val valid = canSubmitPassword(password, if (create) repeat else null)
    Action(if (create) "Зашифровать и смотреть" else "Открыть видео", valid) {
        submit(password, step)
        password = ""
        repeat = ""
    }
}

@Composable
private fun Progress(info: Page.Working) {
    Heading(info.phase)
    if (info.total > 0) {
        val ratio = (info.done.toFloat() / info.total).coerceIn(0f, 1f)
        LinearProgressIndicator(progress = { ratio }, modifier = Modifier.fillMaxWidth())
        Text(amount(info.done) + " из " + amount(info.total))
    } else {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        if (info.done > 0) Text(amount(info.done))
    }
    Hint("Оставьте приложение открытым до завершения проверки. При сворачивании импорт прервётся. Оригинал сохранится.")
}

@UnstableApi
@Composable
internal fun HiddenBoxScreen(
    page: Page, full: Boolean, metric: String,
    onDestination: () -> Unit, onOpen: () -> Unit,
    onSubmit: (String, Int) -> Unit, onBack: () -> Unit, onLock: () -> Unit, onFull: () -> Unit
) {
    MaterialTheme(colorScheme = Scheme) {
        Surface(color = if (full) Color.Black else Ink, modifier = Modifier.fillMaxSize()) {
            val compact = page is Page.Viewing && full
            val outer = if (compact) Modifier.fillMaxSize() else
                Modifier.fillMaxSize().safeDrawingPadding().imePadding()
            Box(outer, contentAlignment = Alignment.Center) {
                if (page is Page.Viewing) {
                    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (!compact) Row(Modifier.fillMaxWidth().padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = onBack) { Text("Назад") }
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = onLock) { Text("Заблокировать") }
                        }
                        AndroidView(
                            factory = { PlayerView(it).apply {
                                layoutParams = FrameLayout.LayoutParams(-1, -1)
                                setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                                setFullscreenButtonClickListener { onFull() }
                                player = page.player
                            } },
                            onRelease = { it.player = null },
                            modifier = Modifier.fillMaxWidth().weight(1f).background(Color.Black)
                        )
                        if (!compact) Column(Modifier.fillMaxWidth().padding(22.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(page.name, fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                            Hint(amount(page.size) + "   ·   Части по " + page.step + " МиБ")
                            Text(metric, color = Mint, fontSize = 14.sp)
                        }
                    }
                } else Column(
                    Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(painterResource(R.drawable.ic_box), null,
                            Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)), tint = Color.Unspecified)
                        Spacer(Modifier.width(10.dp))
                        Text("HiddenBox", fontSize = 21.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.weight(1f))
                        Text("Офлайн", color = Mint, fontSize = 13.sp,
                            modifier = Modifier.background(Color(0xFF15322D), Round).padding(12.dp, 5.dp))
                    }
                    Spacer(Modifier.height(3.dp))
                    when (page) {
                        Page.Home -> {
                            Illustration()
                            Heading("Видео старых версий")
                            Hint("Выберите папку HB-… с файлом video.hbp и введите пароль от этого видео. Исходная папка останется без изменений.")
                            Action("Открыть папку HB-…", action = onOpen)
                            TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text("К хранилищам") }
                        }
                        Page.CheckingFolder -> {
                            Hint("Проверяем доступ к папке…")
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                        is Page.Destination -> {
                            Text("Видео выбрано", color = Mint, fontWeight = FontWeight.SemiBold)
                            Heading("Куда сохранить копию?")
                            page.error?.let { Text(it, color = Scheme.error) }
                            Hint("В следующем окне откройте «Документы» и создайте там папку HiddenBox. Если она уже есть, откройте её.")
                            Hint("Нажмите «Использовать эту папку». Внутри появится новая папка HB-… с зашифрованным видео.")
                            Text("Если выбор папки заблокирован", fontWeight = FontWeight.Medium)
                            Hint("Перейдите во вложенную папку. Android ограничивает выбор корня памяти и самой папки «Загрузки». Доступ ко всей галерее не нужен.")
                            Hint("HiddenBox запомнит эту папку для следующих видео. Её можно сменить перед шифрованием.")
                            Action("Выбрать папку для копии", action = onDestination)
                        }
                        is Page.Password -> Credentials(page, onDestination, onSubmit)
                        is Page.Working -> Progress(page)
                        is Page.Notice -> { Heading("HiddenBox"); Hint(page.text) }
                        else -> Unit
                    }
                    if (page != Page.Home) TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                        Text(if (page is Page.Working) "Прервать импорт или открытие" else "На главную")
                    }
                }
            }
        }
    }
}
