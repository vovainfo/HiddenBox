package dev.hiddenbox

import org.junit.Assert.*
import org.junit.Test

class CalculatorTest {
    private fun run(keys: String) = keys.fold(Calculator()) { calc, key -> calc.press(key.toString()) }

    @Test fun decimalMathAndOrderOfOperations() {
        assertEquals("0,3", run("0,1+0,2=").value)
        assertEquals("14", run("2+3×4=").value)
        assertEquals("6", run("18÷3=").value)
        assertEquals("−3", run("2−5=").value)
        assertEquals("5", run("2×+3=").value)
        assertEquals("−1,5", run("3±÷2=").value)
        assertEquals("0,125", run("1÷8=").value)
        assertEquals("4", run("1+1=×2=").value)
    }

    @Test fun percentAndInputEditing() {
        assertEquals("185", run("200−7,5%=").value)
        assertEquals("220", run("200+10%=").value)
        assertEquals("10", run("50×20%=").value)
        assertEquals("12,35", run("12,34⌫5=").value)
        assertEquals("0", run("123").press("AC").value)
        assertEquals("1,5", run("1,,5=").value)
    }

    @Test fun noCodeOnCalculatedValues() {
        assertEquals("4321", run("4320+1=").value)
        for (s in listOf("4320+1=", "4321+0", "4321=", "4321±±", "4321,", "4321+⌫", "432100%")) {
            assertNull(s, run(s).candidate)
        }
        assertEquals("4321", run("3×4=4321").candidate)
    }

    @Test fun codeRequiresIndividualDigitsAndKeepsLeadingZeros() {
        assertEquals("0009", run("0008⌫9").candidate)
        assertEquals("000000009876", run("000000009876").candidate)
        for (s in listOf("", "000", "0000000000001", " 0123", "１２３４", "0.23")) {
            assertFalse(validCalculatorCode(s))
        }
        assertNull(run("4321").press("AC").candidate)
    }

    @Test fun divisionByZeroRecoversAndCannotUnlock() {
        val invalid = run("7÷0=")
        assertTrue(invalid.error)
        assertNull(invalid.candidate)
        assertEquals("8", invalid.press("8").value)
        assertEquals("0", invalid.press("AC").value)
    }
}
