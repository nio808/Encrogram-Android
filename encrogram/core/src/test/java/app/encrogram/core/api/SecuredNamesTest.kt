package app.encrogram.core.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What counts as a name, for the engine and the UI alike (route A, research/names.md section 3). */
class SecuredNamesTest {

    private val sfx = "names.example.com"

    @Test
    fun readsTheShownAndTheFullForms() {
        assertEquals("alice", SecuredNames.label("@alice", sfx))
        assertEquals("alice", SecuredNames.label("  @Alice ", sfx))
        assertEquals("alice", SecuredNames.label("alice", sfx))
        assertEquals("alice", SecuredNames.label("alice.names.example.com", sfx))
        assertEquals("alice", SecuredNames.label("@ALICE.Names.Example.Com.", "Names.Example.Com."))
        assertEquals("a-1b", SecuredNames.label("a-1b", sfx))
    }

    @Test
    fun refusesWhatIsNotAName() {
        listOf(null, "", "@", "ab", "@ab", "a--b", "-abc", "abc-", "al ice", "alïce", "ali_ce", "a.b.c", "alice.other.com",
            "https://encrogram.nytmanager.com/a#key", "simplex:/a#key?h=x", "a".repeat(64))
            .forEach { assertNull("$it", SecuredNames.label(it, sfx)) }
        assertEquals(63, SecuredNames.label("a".repeat(63), sfx)!!.length)
        // With no suffix, a dotted name is never read.
        assertNull(SecuredNames.label("alice.names.example.com", null))
        assertEquals("alice", SecuredNames.label("@alice", ""))
    }

    @Test
    fun picksTheNamePathOnlyForNameShapedInput() {
        assertTrue(SecuredNames.looksLikeName("@alice"))
        assertTrue(SecuredNames.looksLikeName("alice"))
        assertTrue(SecuredNames.looksLikeName("@a:b"))
        assertFalse(SecuredNames.looksLikeName("https://encrogram.nytmanager.com/a#key"))
        assertFalse(SecuredNames.looksLikeName("simplex:/a#key"))
        assertFalse(SecuredNames.looksLikeName("   "))
        assertFalse(SecuredNames.looksLikeName(null))
    }

    @Test
    fun showsAndSpellsNames() {
        assertEquals("@alice", SecuredNames.display("alice"))
        assertEquals("alice.names.example.com", SecuredNames.fullName("alice", " Names.Example.Com. "))
    }

    @Test
    fun theConfigKeepsNamesOffUntilBothPartsAreSet() {
        val base = RelayConfig(emptyList(), emptyList(), emptyList(), null, " https://h/names/ ", " Names.Example.Com. ")
        assertEquals("https://h/names/", base.namesBaseUrl)
        assertEquals("names.example.com", base.namesSuffix)
        assertNull(RelayConfig(emptyList(), emptyList(), emptyList(), null, "", "x.com").namesBaseUrl)
        assertTrue(base.toString().contains("names=true"))
        assertFalse(base.toString().contains("https://"))
    }
}
