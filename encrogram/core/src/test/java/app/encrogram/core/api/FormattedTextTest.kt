package app.encrogram.core.api

import org.junit.Assert.assertEquals
import org.junit.Test

class FormattedTextTest {

    @Test
    fun noSecretKeepsTextAsItIs() {
        val ft = FormattedText("hi bold", listOf(TextSpan(3, 7, TextStyle.BOLD)))
        assertEquals("hi bold", ft.textWithSecretsHidden())
    }

    @Test
    fun secretRunIsMaskedAndWhitespaceKept() {
        val ft = FormattedText("pin is 12 34 ok", listOf(TextSpan(7, 12, TextStyle.SECRET)))
        assertEquals("pin is ▒▒ ▒▒ ok", ft.textWithSecretsHidden())
    }

    @Test
    fun emojiInSecretLeavesNoHalfSurrogate() {
        val ft = FormattedText("a 😀 b", listOf(TextSpan(2, 4, TextStyle.SECRET)))
        val out = ft.textWithSecretsHidden()
        assertEquals("a ▒▒ b", out)
        assertEquals(false, out.any { Character.isSurrogate(it) })
    }

    @Test
    fun outOfRangeSpanIsClamped() {
        val ft = FormattedText("abc", listOf(TextSpan(-2, 10, TextStyle.SECRET)))
        assertEquals("▒▒▒", ft.textWithSecretsHidden())
    }
}
