package app.encrogram.core.internal

import app.encrogram.core.api.TextStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * D4: the runs SimpleX's markdown could read as a secret (Markdown.hs secretP), hidden when the core's formatting can't
 * be read. Every secret the core would make must be covered; ordinary text with `#` must stay as it is.
 */
class SecretRunsTest {

    /** The hidden parts of [text], markers included. */
    private fun hidden(text: String): List<String> = SecretRuns.ranges(text).map { text.substring(it) }

    @Test
    fun theCoresSecretsAreCovered() {
        assertEquals(listOf("#secret#"), hidden("#secret#"))
        assertEquals(listOf("#pin 12 34#"), hidden("my #pin 12 34# ok"))
        assertEquals("extra markers on both sides", listOf("##s##"), hidden("##s##"))
        assertEquals("at the start of each line", listOf("#a#", "#b#"), hidden("#a#\n#b#"))
        // A fragment that ends without a space opens the next one in the core: after bold, after a phone number.
        assertEquals(listOf("#x#"), hidden("*b*#x#"))
        assertEquals(listOf("#x#"), hidden("1234567#x#"))
        // Two secrets in a row; and one whose closing run starts the next candidate (merged).
        assertEquals(listOf("#a#", "#b#"), hidden("#a# #b#"))
        assertEquals(listOf("#a#b#"), hidden("#a#b#"))
    }

    @Test
    fun ordinaryTextWithHashesStaysAsItIs() {
        for (text in listOf("C# and F#", "issue #12 and #13", "#a #b", "# x#", "#x #", "#", "##", "###", "a # b # c", "#tag", "")) {
            assertTrue(text, hidden(text).isEmpty())
            assertNull(text, SecretRuns.hidden(text))
        }
    }

    @Test
    fun aSecretNeverCrossesALine() {
        assertTrue(hidden("#a\nb#").isEmpty())
        assertTrue(hidden("#a\n#").isEmpty())
    }

    @Test
    fun anyHashMayOpenSoSomeTextTheCoreLeavesIsHiddenToo() {
        // The core reads "a#b#" as one word; hiding it is the safe side.
        assertEquals(listOf("#b#"), hidden("a#b#"))
    }

    @Test
    fun spansAreSecretUtf16RangesOfTheWholeText() {
        val text = "😀 #k😀y# z"
        val ft = SecretRuns.hidden(text)!!
        assertEquals(text, ft.text)
        val span = ft.spans.single()
        assertEquals(TextStyle.SECRET, span.style)
        assertEquals("#k😀y#", text.substring(span.start, span.end))
        assertEquals("😀 ▒▒▒▒▒▒ z", ft.textWithSecretsHidden())
    }

    @Test
    fun aLongRunOfHashesIsQuick() {
        val text = "#".repeat(50_000) + "x".repeat(50_000) + "#"
        val start = System.nanoTime()
        assertEquals(listOf(0 until text.length), SecretRuns.ranges(text))
        assertTrue("linear", System.nanoTime() - start < 2_000_000_000L)
    }
}
