package dev.hiddenbox

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
internal fun CalculatorSetup(changing: Boolean, cancel: (() -> Unit)?, save: suspend (String) -> Boolean) {
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    BackHandler(enabled = saving) { }
    MaterialTheme(colorScheme = Scheme) {
        Surface(color = Ink, modifier = Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.Center) {
                Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LauncherIcon(LauncherStyle.CALCULATOR, 56)
                    Heading(if (changing) "Новый код калькулятора" else "Код калькулятора")
                    Hint("Придумайте отдельный код из 4–12 цифр. Для входа нажмите AC, наберите код и нажмите «=». Затем потребуется пароль хранилища или биометрия.")
                    @Composable fun field(title: String, text: String, change: (String) -> Unit) {
                        OutlinedTextField(text, { input ->
                            if (input.length <= 12 && input.all { it in '0'..'9' }) {
                                failed = false
                                change(input)
                            }
                        }, Modifier.fillMaxWidth(), enabled = !saving, shape = Round, singleLine = true,
                            label = { Text(title) }, visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
                    }
                    field("Секретный код", code) { code = it }
                    field("Повторите код", repeat) { repeat = it }
                    if (repeat.isNotEmpty() && !code.startsWith(repeat)) Text("Коды не совпадают", color = Scheme.error)
                    if (failed) Text("Не удалось сохранить код. Повторите попытку.", color = Scheme.error)
                    Hint("Цифры будут видны на дисплее при вводе. Запомните код. Он действует только на этом телефоне.")
                    Action(if (changing) "Сохранить код" else "Включить калькулятор",
                        validCalculatorCode(code) && code == repeat && !saving) {
                        saving = true
                        scope.launch {
                            failed = !save(code)
                            saving = false
                            code = ""; repeat = ""
                        }
                    }
                    if (cancel != null) TextButton(cancel, Modifier.fillMaxWidth(), enabled = !saving) { Text("Отмена") }
                }
            }
        }
    }
}

private val rows = listOf(
    listOf("AC", "±", "%", "÷"),
    listOf("7", "8", "9", "×"),
    listOf("4", "5", "6", "−"),
    listOf("1", "2", "3", "+"),
    listOf(",", "0", "⌫", "=")
)
private val lavender = Color(0xFFC8C4FF)
private val sunlight = Color(0xFFFFC967)

@Composable
internal fun CalculatorScreen(gate: CalculatorGate) = key(gate.revision) {
    val scope = rememberCoroutineScope()
    var calc by remember { mutableStateOf(Calculator()) }
    var checking by remember { mutableStateOf(false) }

    fun input(key: String) {
        if (checking) return
        val code = if (key == "=") calc.candidate else null
        calc = calc.press(key)
        if (code != null) {
            checking = true
            scope.launch {
                gate.checkCode(code)
                checking = false
            }
        }
    }

    MaterialTheme(colorScheme = Scheme) {
        Surface(Modifier.fillMaxSize(), color = Color(0xff11111D)) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(14.dp),
                contentAlignment = Alignment.Center) {
                val split = maxWidth > maxHeight * 1.18f && maxWidth >= 480.dp
                val compact = maxHeight < 510.dp
                val shortDisplay = maxHeight < 210.dp
                if (split) {
                    Row(Modifier.widthIn(max = 920.dp).fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Display(calc, Modifier.weight(1f).fillMaxHeight(), shortDisplay)
                        Numpad(Modifier.weight(1.25f).fillMaxHeight(), compact, ::input)
                    }
                } else {
                    Column(Modifier.widthIn(max = 520.dp).heightIn(max = 860.dp).fillMaxSize(),
                        verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 20.dp)) {
                        Display(calc, Modifier.fillMaxWidth().weight(0.32f), compact)
                        Numpad(Modifier.fillMaxWidth().weight(0.68f), compact, ::input)
                    }
                }
            }
        }
    }
}

@Composable
private fun Display(state: Calculator, modifier: Modifier, compact: Boolean) {
    Column(modifier.padding(horizontal = 8.dp), horizontalAlignment = Alignment.End) {
        if (!compact) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                LauncherIcon(LauncherStyle.CALCULATOR, 30)
                Spacer(Modifier.width(10.dp))
                Text("Калькулятор", color = lavender, fontWeight = FontWeight.Medium, fontSize = 18.sp)
            }
        }
        Spacer(Modifier.weight(1f))
        val trail = state.trail
        if (trail.isNotEmpty()) {
            val scroll = rememberScrollState()
            LaunchedEffect(trail, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Text(trail, Modifier.horizontalScroll(scroll), color = Color(0xFFAFAEC9),
                fontSize = if (compact) 16.sp else 21.sp, maxLines = 1)
        }
        val result = state.value
        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            val font = minOf(if (compact) 44f else 74f, maxWidth.value * 1.55f / result.length,
                maxHeight.value * 0.7f).coerceAtLeast(18f)
            val scroll = rememberScrollState()
            LaunchedEffect(result, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Text(result, Modifier.horizontalScroll(scroll), maxLines = 1, fontWeight = FontWeight.Light,
                color = if (state.error) Color(0xFFFFAAA5) else Color.White, fontSize = font.sp, lineHeight = (font * 1.2f).sp)
        }
    }
}

@Composable
private fun Numpad(modifier: Modifier, compact: Boolean, input: (String) -> Unit) {
    val gap = if (compact) 6.dp else 10.dp
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        rows.forEachIndexed { r, keys ->
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                keys.forEachIndexed { c, label ->
                    val background = when {
                        label == "=" -> sunlight
                        c == 3 -> Color(0xFF5049B1)
                        r == 0 -> Color(0xFF353351)
                        else -> Color(0xFF232336)
                    }
                    val foreground = when {
                        label == "=" -> Color(0xFF392400)
                        label == "AC" -> Color(0xFFFFB6A6)
                        r == 0 && c != 3 || label == "⌫" -> lavender
                        else -> Color.White
                    }
                    Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(32))
                        .background(background).clickable(role = Role.Button) { input(label) },
                        contentAlignment = Alignment.Center) {
                        if (label == "⌫") Backspace(foreground)
                        else Text(label, color = foreground, fontSize = when {
                            compact -> 23.sp
                            label == "AC" -> 22.sp
                            c == 3 -> 34.sp
                            else -> 29.sp
                        }, fontWeight = if (c == 3) FontWeight.Medium else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

@Composable
private fun Backspace(tint: Color) {
    Canvas(Modifier.size(28.dp).semantics { contentDescription = "Удалить цифру" }) {
        val u = size.width / 24f
        val outline = Path().apply {
            moveTo(2*u,12*u); lineTo(8*u,5*u); lineTo(22*u,5*u)
            lineTo(22*u,19*u); lineTo(8*u,19*u); close()
        }
        drawPath(outline, tint, style = Stroke(1.7f*u, join = StrokeJoin.Round))
        drawLine(tint, Offset(12*u, 9.5f*u), Offset(17*u,14.5f*u), 1.7f*u, StrokeCap.Round)
        drawLine(tint, Offset(12*u,14.5f*u), Offset(17*u, 9.5f*u), 1.7f*u, StrokeCap.Round)
    }
}
