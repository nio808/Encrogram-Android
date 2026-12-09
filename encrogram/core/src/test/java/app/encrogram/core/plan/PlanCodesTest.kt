package app.encrogram.core.plan

import app.encrogram.core.api.PlanCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Protocol §2: what a person may type, and the one exact form that is stored and sent. */
class PlanCodesTest {

    private val shape = Regex("^ENCRO(-[0-9A-HJKMNP-TV-Z]{5}){3}$")

    @Test
    fun theExactFormIsAnUnchangedCode() {
        assertEquals(Fx.CODE, PlanCodes.normalize(Fx.CODE))
        assertEquals(Fx.CODE2, PlanCodes.normalize(Fx.CODE2))
        assertTrue(shape.matches(Fx.CODE))
        assertTrue(shape.matches(Fx.CODE2))
    }

    @Test
    fun caseSpacesAndDashesAreIgnoredAndThePrefixMayBeLeftOut() {
        val typed = listOf(
            "encro-7k2m9-abcde-fghjk",
            "encro 7k2m9 abcde fghjk",
            "ENCRO7K2M9ABCDEFGHJK",
            "7K2M9-ABCDE-FGHJK",
            "7k2m9abcdefghjk",
            "  ENCRO - 7K2M9 - ABCDE - FGHJK  ",
            "ENCRO\t7K2M9\nABCDE FGHJK",
            "ENCRO–7K2M9–ABCDE—FGHJK",
            "7K 2M 9A BC DE FG HJ K",
        )
        for (t in typed) assertEquals(t, Fx.CODE, PlanCodes.normalize(t))
    }

    @Test
    fun theLettersPeopleConfuseAreReadAsTheirDigits() {
        assertEquals("ENCRO-11110-00000-00000", PlanCodes.normalize("ENCRO-ILilO-00000-00000"))
        assertEquals("ENCRO-01010-10101-01010", PlanCodes.normalize("ENCRO-OlOlO-lOlOl-0LO10"))
        assertEquals("ENCRO-11111-11111-11111", PlanCodes.normalize("iiiiilllllIIIII"))
        assertEquals("ENCRO-00000-00000-00000", PlanCodes.normalize("ooooo OOOOO 00000"))
    }

    @Test
    fun everyCharacterOfTheAlphabetIsAccepted() {
        for (c in "0123456789ABCDEFGHJKMNPQRSTVWXYZ") {
            val code = "ENCRO-${c}0000-00000-00000"
            assertEquals("$c", code, PlanCodes.normalize(code))
            assertEquals("$c lower", code, PlanCodes.normalize(code.lowercase()))
        }
    }

    @Test
    fun theLetterUAndAnythingOutsideTheAlphabetIsNotACode() {
        val bad = listOf(
            "ENCRO-7K2M9-ABCDE-FGHJU",
            "ENCRO-U0000-00000-00000",
            "ENCRO-7K2M9-ABCDE-FGHJ!",
            "ENCRO-7K2M9-ABCDE-FGH_K",
            "ENCRO-7K2M9-ABCDE-FGH.K",
            "ENCRO-7K2M9-ABCDE-FGH٣K",
            "ENCRO-7K2M9-ABCDE-ＦGHJK",
            "ENCRO-7K2M9-ABCDE-FGÄJK",
        )
        for (t in bad) assertNull(t, PlanCodes.normalize(t))
    }

    @Test
    fun aWrongLengthIsNotACodeWhateverTheGrouping() {
        val bad = listOf(
            "",
            "   ",
            "-----",
            "ENCRO",
            "ENCRO-",
            "hello",
            "ENCRO-7K2M9-ABCDE-FGHJ",
            "7K2M9-ABCDE-FGHJ",
            "ENCRO-7K2M9-ABCDE-FGHJKM",
            "7K2M9-ABCDE-FGHJKM",
            "ENCRO-ENCRO-7K2M9-ABCDE-FGHJK",
            "XENCRO-7K2M9-ABCDE-FGHJK",
        )
        for (t in bad) assertNull("[$t]", PlanCodes.normalize(t))
    }

    @Test
    fun nullIsNotACode() {
        assertNull(PlanCodes.normalize(null))
        assertFalse(PlanCodes.looksComplete(null))
    }

    @Test
    fun thePrefixWithOnlyTwoGroupsIsACodeStillBeingTypedNeverABody() {
        // 15 characters, the length of a body: read as one it would be sent as ENCRO-ENCR0-7K2M9-ABCDE.
        assertNull(PlanCodes.normalize("ENCRO-7K2M9-ABCDE"))
        assertNull(PlanCodes.normalize("encro 7k2m9 abcde"))
        assertNull(PlanCodes.normalize("ENCR0-7K2M9-ABCDE"))
        assertFalse(PlanCodes.looksComplete("ENCRO-7K2M9-ABCDE-"))
        // The last group makes it a code.
        assertEquals("ENCRO-7K2M9-ABCDE-FGHJK", PlanCodes.normalize("ENCRO-7K2M9-ABCDE-FGHJK"))
        // A body that really starts with those five characters still works with its prefix typed.
        assertEquals("ENCRO-ENCR0-AAAAA-AAAAA", PlanCodes.normalize("ENCRO-ENCRO-AAAAA-AAAAA"))
    }

    @Test
    fun aPrefixTypedWithAZeroIsStillThePrefix() {
        assertEquals("ENCRO-7K2M9-ABCDE-FGHJK", PlanCodes.normalize("ENCR0-7K2M9-ABCDE-FGHJK"))
        assertEquals("ENCRO-7K2M9-ABCDE-FGHJK", PlanCodes.normalize("encr0 7k2m9 abcde fghjk"))
    }

    @Test
    fun theResultIsAlwaysTheExactFormAndNormalisingItAgainChangesNothing() {
        val typed = listOf("encro 7k2m9 abcde fghjk", "7K2M9ABCDEFGHJK", "iiiiilllllIIIII", "ooooo OOOOO 00000", Fx.CODE2.lowercase())
        for (t in typed) {
            val once = PlanCodes.normalize(t)!!
            assertTrue(once, shape.matches(once))
            assertEquals(once, PlanCodes.normalize(once))
        }
    }

    @Test
    fun theInputFieldEnablesItsButtonOnExactlyWhatCanBeSent() {
        assertTrue(PlanCodes.looksComplete("encro 7k2m9 abcde fghjk"))
        assertTrue(PlanCodes.looksComplete(Fx.CODE))
        assertFalse(PlanCodes.looksComplete("encro 7k2m9 abcde fghj"))
        assertFalse(PlanCodes.looksComplete(""))
    }

    @Test
    fun theConstantsAreTheProtocolsShape() {
        assertEquals("ENCRO", PlanCodes.PREFIX)
        assertEquals(3, PlanCodes.GROUPS)
        assertEquals(5, PlanCodes.GROUP_LEN)
        assertEquals(PlanCodes.PREFIX.length + 3 * (1 + PlanCodes.GROUP_LEN), Fx.CODE.length)
    }
}
