package app.encrogram.core.names

import app.encrogram.core.api.MyName
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.internal.EngineHarness
import app.encrogram.core.internal.FakeCore
import app.encrogram.core.internal.LinkChecker
import app.encrogram.core.internal.MyLinkSamples
import app.encrogram.core.names.NameRules.Check
import app.encrogram.core.names.NameRules.LabelChange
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

    /**
     * The record exactly as `infra/scripts/names.sh approve` writes it (`json.dumps(rec, indent=2)` plus a newline, ASCII
     * escapes, the core's short link with `?p=..&c=..`), through the client's reading and the rules: usable.
     */
    @Test
    fun theRecordNamesShWritesIsUsable() {
        val written = "{\n  \"name\": \"alice.$sfx\",\n  \"nickname\": \"Alic\\u00e9\",\n  \"website\": \"\",\n  \"location\": \"\",\n" +
            "  \"simplexContact\": [\n    \"${MyLinkSamples.SHORT_ADDRESS}\"\n  ],\n  \"simplexChannel\": [],\n  \"eth\": null,\n" +
            "  \"btc\": null,\n  \"xmr\": null,\n  \"dot\": null,\n  \"owner\": \"\",\n  \"resolver\": \"\"\n}\n"
        val found = NamesClient.answer(200, written.length.toLong(), written.byteInputStream()) as NamesClient.Result.Found
        val c = NameRules.check(found.record, "alice", sfx, checkLink) as Check.Usable
        assertEquals(MyLinkSamples.SHORT_ADDRESS, c.link)
        // infra/names/example.json as it is: read fine, but its example host is not our relay.
        val example = """{
  "name": "alice.names.example.com",
  "nickname": "",
  "website": "",
  "location": "",
  "simplexContact": ["https://chat.example.com/a#EXAMPLEKEYEXAMPLEKEYEXAMPLEKEYEXAMPLEKEYEXA?p=5223&c=EXAMPLEKEYHASH"],
  "simplexChannel": [],
  "eth": null,
  "btc": null,
  "xmr": null,
  "dot": null,
  "owner": "",
  "resolver": ""
}
"""
        val record = NamesClient.parse(example.toByteArray())!!
        assertEquals("alice.names.example.com", record.name)
        assertEquals(Refusal.FOREIGN_LINK, refusal(NameRules.check(record, "alice", sfx, checkLink)))
    }

    @Test
    fun myNameStepsBeforeTheRecord() {
        assertEquals(MyName.NoLink, (NameRules.beforeRecord(hasLink = false, label = "alice") as MyNameStep.Known).state)
        assertEquals(MyName.NoLink, (NameRules.beforeRecord(hasLink = false, label = null) as MyNameStep.Known).state)
        assertEquals(MyName.None, (NameRules.beforeRecord(hasLink = true, label = null) as MyNameStep.Known).state)
        assertEquals("alice", (NameRules.beforeRecord(hasLink = true, label = "alice") as MyNameStep.ReadRecord).label)
    }

    @Test
    fun myNameStepsAfterTheRecord_everyRow() {
        val mine = MyLinkSamples.SHORT_ADDRESS
        val other = "https://encrogram.nytmanager.com/a#y7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"
        val app = "simplex:/a#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com"
        val free = NameRules.Record.Free
        val refused = NameRules.Record.Refused
        fun points(link: String) = NameRules.Record.Points(link)
        // label, seen active before, my link, record -> state, what happens to the stored label
        val rows = listOf(
            Row(false, mine, points(MyLinkSamples.COMPACT_ADDRESS), MyName.Active("alice"), LabelChange.MARK_SEEN_ACTIVE),
            Row(false, mine, points(app), MyName.Active("alice"), LabelChange.MARK_SEEN_ACTIVE),
            Row(true, mine, points(MyLinkSamples.COMPACT_ADDRESS), MyName.Active("alice"), LabelChange.KEEP),
            Row(false, mine, free, MyName.Requested("alice"), LabelChange.KEEP),
            Row(false, null, free, MyName.Requested("alice"), LabelChange.KEEP),
            // Approved once, gone now: the owner removed it. Never "waiting for approval" again.
            Row(true, mine, free, MyName.None, LabelChange.FORGET),
            Row(true, null, free, MyName.None, LabelChange.FORGET),
            Row(false, mine, points(other), MyName.Elsewhere("alice"), LabelChange.KEEP),
            Row(true, mine, points(other), MyName.Elsewhere("alice"), LabelChange.KEEP),
            Row(false, null, points(other), MyName.Elsewhere("alice"), LabelChange.KEEP),
            Row(false, null, points(mine), MyName.Elsewhere("alice"), LabelChange.KEEP),
            // A record the rules refuse doesn't validly point at my link: Elsewhere, not an error.
            Row(false, mine, refused, MyName.Elsewhere("alice"), LabelChange.KEEP),
            Row(true, mine, refused, MyName.Elsewhere("alice"), LabelChange.KEEP),
        )
        for (r in rows) {
            assertEquals("$r", NameRules.AfterRecord(r.state, r.change), NameRules.afterRecord("alice", r.seen, r.myLink, r.record))
        }
    }

    private data class Row(val seen: Boolean, val myLink: String?, val record: NameRules.Record, val state: MyName, val change: LabelChange)

    @Test
    fun logWordsNeverCarryTheLabel() {
        val words = listOf(MyName.Off, MyName.NoLink, MyName.None, MyName.Requested("alice"), MyName.Active("alice"), MyName.Elsewhere("alice"))
            .map { NameRules.logWord(it) }
        assertEquals(6, words.toSet().size)
        assertFalse(words.any { it.contains("alice") })
    }
}
