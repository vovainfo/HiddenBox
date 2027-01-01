package dev.hiddenbox

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PasswordTest {
    @Test fun acceptsShortAndLongPasswordsForCreationAndLogin() {
        for (value in listOf("1", "я", "🔑", "с пробелами ", "x".repeat(512))) {
            assertTrue(canSubmitPassword(value, value))
            assertTrue(canSubmitPassword(value, null))
        }
    }

    @Test fun rejectsEmptyPasswordOrMismatchedConfirmation() {
        assertFalse(canSubmitPassword("", ""))
        assertFalse(canSubmitPassword("", null))
        assertFalse(canSubmitPassword("a", ""))
        assertFalse(canSubmitPassword("a", "b"))
    }
}
