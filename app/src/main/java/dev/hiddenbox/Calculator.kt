package dev.hiddenbox

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

internal fun validCalculatorCode(value: String) = value.length in 4..12 && value.all { it in '0'..'9' }

private val precision = MathContext(16, RoundingMode.HALF_UP)
private fun BigDecimal.pretty(): String {
    val n = round(precision).stripTrailingZeros()
    if (n.scale() !in -99..115) throw ArithmeticException()
    return if (n.toPlainString().length > 20) n.toEngineeringString() else n.toPlainString()
}

internal data class Term(val value: BigDecimal, val sign: String)

// Keep the digits as entered until the user requests a calculation. Only a fresh,
// standalone integer followed by '=' may be submitted to the local code verifier.
internal data class Calculator(
    val entry: String = "",
    val terms: List<Term> = emptyList(),
    val previous: String = "",
    val complete: Boolean = false,
    val error: Boolean = false,
    val typed: Boolean = true
) {
    val candidate: String? get() = entry.takeIf {
        typed && !complete && !error && terms.isEmpty() && validCalculatorCode(it)
    }
    val value: String get() = if (error) "Ошибка" else entry.ifEmpty {
        terms.lastOrNull()?.value?.pretty() ?: "0"
    }.replace('.', ',').replace('-', '−')
    val trail: String get() = (if (complete) previous else chain()).replace('.', ',').replace('-', '−')

    private fun chain() = terms.joinToString(" ") { it.value.pretty() + " " + it.sign }

    private fun total(last: BigDecimal): BigDecimal {
        var sum = BigDecimal.ZERO
        var product = if (terms.isEmpty()) last else terms.first().value
        for ((i, t) in terms.withIndex()) {
            val next = terms.getOrNull(i + 1)?.value ?: last
            when (t.sign) {
                "×" -> product = product.multiply(next, precision)
                "÷" -> product = product.divide(next, precision)
                "+", "−" -> {
                    sum = sum.add(product, precision)
                    product = if (t.sign == "+") next else next.negate()
                }
            }
        }
        return sum.add(product, precision)
    }

    private fun number() = entry.toBigDecimalOrNull() ?: BigDecimal.ZERO

    fun press(key: String): Calculator {
        val digit = key.length == 1 && key[0] in '0'..'9'
        if (key == "AC") return Calculator()
        if ((complete || error) && (digit || key == ",")) return Calculator().press(key)
        if (error) return if (key == "⌫") Calculator() else this
        return try {
            when {
                digit -> if (entry.count { it.isDigit() } >= 16) this else copy(entry = entry + key)
                key == "," -> if ('.' in entry || 'E' in entry) this else copy(
                    entry = (when (entry) { "" -> "0"; "-" -> "-0"; else -> entry }) + ".", typed = false)
                key == "⌫" -> when {
                    complete -> Calculator()
                    'E' in entry -> copy(entry = "", typed = false)
                    entry.length == 1 && terms.isEmpty() -> Calculator()
                    entry.isNotEmpty() -> copy(entry = entry.dropLast(1))
                    terms.isNotEmpty() -> copy(entry = terms.last().value.pretty(), terms = terms.dropLast(1), typed = false)
                    else -> Calculator()
                }
                key == "±" -> copy(entry = if (entry.startsWith('-')) entry.drop(1) else "-$entry",
                    typed = false, previous = "")
                key == "%" -> {
                    val percent = number().movePointLeft(2)
                    val n = if (terms.lastOrNull()?.sign in listOf("+", "−"))
                        total(BigDecimal.ZERO).multiply(percent, precision) else percent
                    copy(entry = n.pretty(), typed = false, previous = "")
                }
                key in listOf("+", "−", "×", "÷") -> when {
                    entry.isEmpty() && terms.isNotEmpty() ->
                        copy(terms = terms.dropLast(1) + terms.last().copy(sign = key))
                    terms.size >= 32 -> this
                    else -> Calculator(terms = terms + Term(number(), key), typed = false)
                }
                key == "=" && !complete -> {
                    val n = if (entry.isEmpty() && terms.isNotEmpty()) terms.last().value else number()
                    val expression = if (terms.isEmpty()) "" else chain() + " " + n.pretty() + " ="
                    Calculator(entry = total(n).pretty(), previous = expression, complete = true, typed = false)
                }
                else -> this
            }
        } catch (_: ArithmeticException) { Calculator(error = true, typed = false) }
    }
}
