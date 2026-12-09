package app.encrogram.core.lock

import app.encrogram.core.backup.Kdf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CodeCheckTest {

    private val salt = ByteArray(CodeCheck.SALT_BYTES) { (it + 7).toByte() }

    private fun make(code: String, iterations: Int = Lx.ITERATIONS): CodeCheck.Value =
        CodeCheck.make(code.toCharArray(), { salt.copyInto(it) }, iterations)

    @Test
    fun aValueMatchesItsCodeAndNoOther() {
        val v = make(Lx.PASS)
        assertTrue(v.matches(Lx.PASS.toCharArray()))
        assertTrue(CodeCheck.matches(Lx.PASS.toCharArray(), v))
        for (other in listOf("2469", "246", "24680", " 2468", "", Lx.DURESS)) assertFalse(other, v.matches(other.toCharArray()))
    }

    @Test
    fun theValueIsPbkdf2HmacSha512OverTheUtf8BytesWithTheStoredRounds() {
        val code = "pässwörd€😀"
        val v = make(code, 1_500)
        assertEquals(1_500, v.iterations)
        assertArrayEquals(salt, v.salt)
        assertArrayEquals(Kdf.pbkdf2HmacSha512(code.toByteArray(Charsets.UTF_8), salt, 1_500, 32), v.value)
        assertTrue(v.matches(code.toCharArray()))
    }

    @Test
    fun theDefaultRoundsAreTheOwaspFigureAndAStoredValueVerifiesWithItsOwn() {
        assertEquals(210_000, CodeCheck.ITERATIONS)
        val low = make(Lx.PASS, 500)
        val high = make(Lx.PASS, 2_000)
        assertNotEquals(low, high)
        assertTrue(low.matches(Lx.PASS.toCharArray()))
        assertTrue(high.matches(Lx.PASS.toCharArray()))
    }

    @Test
    fun eachValueHasAFreshSalt() {
        var fill = 0
        val random: (ByteArray) -> Unit = { b -> fill++; for (i in b.indices) b[i] = (i + fill).toByte() }
        val a = CodeCheck.make(Lx.PASS.toCharArray(), random, Lx.ITERATIONS)
        val b = CodeCheck.make(Lx.PASS.toCharArray(), random, Lx.ITERATIONS)
        assertFalse(a.salt.contentEquals(b.salt))
        assertFalse(a.value.contentEquals(b.value))
        assertTrue(a.matches(Lx.PASS.toCharArray()) && b.matches(Lx.PASS.toCharArray()))
    }

    @Test
    fun emptyAndBrokenTextAreNotUsableAndNeverMatch() {
        assertFalse(CodeCheck.usable(CharArray(0)))
        assertFalse("a lone surrogate", CodeCheck.usable(charArrayOf('a', 'b', 'c', '\uD800')))
        assertFalse("a lone low surrogate", CodeCheck.usable(charArrayOf('\uDE00', 'a')))
        assertTrue("a pair is one emoji", CodeCheck.usable(charArrayOf('\uD83D', '\uDE00')))
        assertNull(CodeCheck.utf8(charArrayOf('x', '\uD800')))
        try {
            CodeCheck.make(charArrayOf('a', '\uD800'), { }, Lx.ITERATIONS)
            fail("a lone surrogate made a value")
        } catch (expected: IllegalArgumentException) {
        }
        // Refused, never replaced: two codes that differ only in a broken character don't meet on '?'.
        val v = make("abc?")
        assertFalse(v.matches(charArrayOf('a', 'b', 'c', '\uD800')))
        assertFalse(v.matches(CharArray(0)))
    }

    @Test
    fun utf8IsTheStandardEncoding() {
        for (s in listOf("", "2468", "pässwörd", "€", "😀", "ä".repeat(64))) {
            assertArrayEquals(s, s.toByteArray(Charsets.UTF_8), CodeCheck.utf8(s.toCharArray()))
        }
    }

    @Test
    fun checkingOnlyReadsTheCode() {
        val v = make(Lx.PASS)
        val typed = Lx.PASS.toCharArray()
        assertTrue(v.matches(typed))
        assertArrayEquals(Lx.PASS.toCharArray(), typed)
        CodeCheck.usable(typed)
        assertArrayEquals(Lx.PASS.toCharArray(), typed)
    }

    /** Review rk1, finding 2: the decoy stands in for a duress code a phone doesn't have, at the same cost. */
    @Test
    fun theDecoyHasTheRoundsAskedForAndMatchesNoCode() {
        val decoy = CodeCheck.decoy(Lx.ITERATIONS)
        assertEquals(Lx.ITERATIONS, decoy.iterations)
        assertArrayEquals(ByteArray(CodeCheck.SALT_BYTES), decoy.salt)
        assertArrayEquals(ByteArray(CodeCheck.VALUE_BYTES), decoy.value)
        for (code in listOf(Lx.PASS, Lx.DURESS, "0000", "")) assertFalse(code, decoy.matches(code.toCharArray()))
    }

    @Test
    fun aValueRefusesWrongSizesAndRoundsAndPrintsNothing() {
        val value = ByteArray(CodeCheck.VALUE_BYTES)
        val bad = listOf(
            { CodeCheck.Value(ByteArray(15), Lx.ITERATIONS, value) },
            { CodeCheck.Value(salt, Lx.ITERATIONS, ByteArray(31)) },
            { CodeCheck.Value(salt, 0, value) },
            { CodeCheck.Value(salt, CodeCheck.MAX_ITERATIONS + 1, value) },
        )
        for ((i, build) in bad.withIndex()) {
            try {
                build()
                fail("case $i was accepted")
            } catch (expected: IllegalArgumentException) {
            }
        }
        val v = make(Lx.PASS)
        assertEquals("CodeCheck.Value", v.toString())
        assertEquals(v, CodeCheck.Value(v.salt, v.iterations, v.value))
        // The getters hand out copies.
        v.value.fill(0)
        assertTrue(v.matches(Lx.PASS.toCharArray()))
    }
}
