package app.encrogram.core.names

import app.encrogram.core.api.MyName
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.internal.EngineHarness
import app.encrogram.core.internal.FakeCore
import app.encrogram.core.internal.LinkChecker
import app.encrogram.core.internal.MyLinkSamples
import app.encrogram.core.names.NameRules.Check
import app.encrogram.core.names.NameRules.MyNameStep
import app.encrogram.core.names.NameRules.Refusal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** When names are on, which records may be used, and the [MyName] steps (route A). */
class NameRulesTest {

    private val sfx = "names.example.com"
    private val base = "https://encrogram.nytmanager.com/names/"
    private val cfg = EngineHarness.CONFIG

    /** The engine's own link check ([app.encrogram.core.internal.SimplexSecuredEngine.checkLink]). */
    private val checkLink = { link: String -> LinkChecker.check(LinkChecker.expand(link, cfg.smpServers), cfg.allowedHosts, cfg.smpServers) }

    private fun config(base: String?, suffix: String?) = RelayConfig(cfg.smpServers, cfg.xftpServers, cfg.allowedHosts, null, base, suffix)

    private fun check(name: String, contact: String) = NameRules.check(NamesClient.Record(name, contact), "alice", sfx, checkLink)

    private fun refusal(c: Check) = (c as Check.Refused).why

    @Test
    fun namesAreOnOnlyWithAUsableAddressAndSuffix() {
        assertEquals(sfx, NameRules.suffixOf(config(base, sfx)))
        assertEquals("the config normalizes the suffix", sfx, NameRules.suffixOf(config(base, " Names.Example.COM. ")))
        assertNull(NameRules.suffixOf(config(null, sfx)))
        assertNull(NameRules.suffixOf(config(base, null)))
        assertNull(NameRules.suffixOf(config("", sfx)))
        assertNull(NameRules.suffixOf(config(base, "")))
        assertNull(NameRules.suffixOf(config("http://encrogram.nytmanager.com/names/", sfx)))
        assertNull(NameRules.suffixOf(config("https://encrogram.nytmanager.com/names", sfx)))
        assertNull(NameRules.suffixOf(config(base, "na_mes.com")))
        assertNull(NameRules.suffixOf(config(base, "a..b")))
        assertNull(NameRules.suffixOf(config(base, "a/b")))
    }

    @Test
    fun aContactLinkOnOurRelayUnderExactlyThatNameIsUsable() {
        for (link in listOf(
            MyLinkSamples.COMPACT_ADDRESS,
            MyLinkSamples.SHORT_ADDRESS,
            " ${MyLinkSamples.COMPACT_ADDRESS} ",
            "simplex:/a#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com",
        )) {
            val c = check("alice.$sfx", link)
            assertTrue(link, c is Check.Usable)
            assertEquals(link.trim(), (c as Check.Usable).link)
        }
    }

    @Test
    fun theRecordMustCarryExactlyThatName() {
        for (name in listOf("bob.$sfx", "alice", "Alice.$sfx", "alice.$sfx.", "alice.other.com", "@alice.$sfx", " alice.$sfx")) {
            assertEquals(name, Refusal.WRONG_NAME, refusal(check(name, MyLinkSamples.COMPACT_ADDRESS)))
        }
    }

    @Test
    fun onlyAPersonalLinkOnOurRelayWithAWholeKey() {
        val group = "https://encrogram.nytmanager.com/g#${MyLinkSamples.KEY}"
        for (link in listOf(FakeCore.SHORT_INVITE, FakeCore.FULL_INVITE, group, "simplex:/g#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com",
            MyLinkSamples.FULL_ADDRESS, "not a link", "")) {
            assertEquals(link, Refusal.NOT_A_CONTACT_LINK, refusal(check("alice.$sfx", link)))
        }
        for (link in listOf(MyLinkSamples.FOREIGN_SHORT_ADDRESS, "simplex:/a#${MyLinkSamples.KEY}?h=smp.simplex.im",
            "simplex:/a#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com,smp.simplex.im",
            "https://encrogram.nytmanager.com/a#${MyLinkSamples.KEY}?p=443")) {
            assertEquals(link, Refusal.FOREIGN_LINK, refusal(check("alice.$sfx", link)))
        }
        assertEquals(Refusal.DAMAGED_LINK, refusal(check("alice.$sfx", "https://encrogram.nytmanager.com/a#${MyLinkSamples.KEY.dropLast(5)}")))
    }

    @Test
    fun myNameStepsBeforeTheRecord() {
        assertEquals(MyName.NoLink, (NameRules.beforeRecord(hasLink = false, label = "alice") as MyNameStep.Known).state)
        assertEquals(MyName.NoLink, (NameRules.beforeRecord(hasLink = false, label = null) as MyNameStep.Known).state)
        assertEquals(MyName.None, (NameRules.beforeRecord(hasLink = true, label = null) as MyNameStep.Known).state)
        assertEquals("alice", (NameRules.beforeRecord(hasLink = true, label = "alice") as MyNameStep.ReadRecord).label)
    }

    @Test
    fun myNameStepsAfterTheRecord() {
        val mine = MyLinkSamples.SHORT_ADDRESS
        assertEquals(MyName.Requested("alice"), NameRules.afterRecord("alice", mine, null))
        assertEquals(MyName.Requested("alice"), NameRules.afterRecord("alice", null, null))
        assertEquals(MyName.Active("alice"), NameRules.afterRecord("alice", mine, MyLinkSamples.COMPACT_ADDRESS))
        assertEquals(MyName.Active("alice"), NameRules.afterRecord("alice", mine, "simplex:/a#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com"))
        val other = "https://encrogram.nytmanager.com/a#y7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"
        assertEquals(MyName.Elsewhere("alice"), NameRules.afterRecord("alice", mine, other))
        assertEquals("no short link of ours: nothing matches", MyName.Elsewhere("alice"), NameRules.afterRecord("alice", null, other))
    }

    @Test
    fun logWordsNeverCarryTheLabel() {
        val words = listOf(MyName.Off, MyName.NoLink, MyName.None, MyName.Requested("alice"), MyName.Active("alice"), MyName.Elsewhere("alice"))
            .map { NameRules.logWord(it) }
        assertEquals(6, words.toSet().size)
        assertFalse(words.any { it.contains("alice") })
    }
}
