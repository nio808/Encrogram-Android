package app.encrogram.core.internal

import app.encrogram.core.api.FormattedText
import app.encrogram.core.api.TextSpan
import app.encrogram.core.api.TextStyle
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixtures follow the core's JSON for chatItem.formattedText (Markdown.hs:135,530-535, taggedObjectJSON with "type"). */
class FormattedTextParserTest {

    // ---- helpers ---------------------------------------------------------------------------------------------------

    private fun seg(text: String, format: JSONObject? = null): JSONObject =
        JSONObject().put("text", text).also { if (format != null) it.put("format", format) }

    private fun fmt(type: String, vararg fields: Pair<String, Any>): JSONObject =
        JSONObject().put("type", type).also { o -> fields.forEach { (k, v) -> o.put(k, v) } }

    private fun arr(vararg segments: Any): JSONArray = JSONArray().also { a -> segments.forEach { a.put(it) } }

    /** Parses and checks the contract's span rules on every non-null result. */
    private fun parse(segments: JSONArray?, plain: String): FormattedText? {
        val r = FormattedTextParser.parse(segments, plain) ?: return null
        var last = 0
        for (s in r.spans) {
            assertTrue("span in order and not overlapping: $s", s.start >= last && s.start < s.end && s.end <= r.text.length)
            assertEquals("url only on links", s.style == TextStyle.LINK, s.url != null)
            last = s.end
        }
        return r
    }

    private fun single(format: JSONObject, text: String, plain: String = text): FormattedText? =
        parse(arr(seg("a "), seg(text, format), seg(" z")), "a $plain z")

    // ---- one case per format type ----------------------------------------------------------------------------------

    @Test
    fun bold() {
        val r = parse(arr(seg("say "), seg("hi", fmt("bold")), seg(" now")), "say *hi* now")!!
        assertEquals("say hi now", r.text)
        assertEquals(listOf(TextSpan(4, 6, TextStyle.BOLD)), r.spans)
    }

    @Test
    fun italicStrikeSnippetSecret() {
        assertEquals(listOf(TextSpan(2, 4, TextStyle.ITALIC)), single(fmt("italic"), "it", "_it_")!!.spans)
        assertEquals(listOf(TextSpan(2, 4, TextStyle.STRIKE)), single(fmt("strikeThrough"), "st", "~st~")!!.spans)
        assertEquals(listOf(TextSpan(2, 6, TextStyle.CODE)), single(fmt("snippet"), "code", "`code`")!!.spans)
        val secret = single(fmt("secret"), "pin", "#pin#")!!
        assertEquals("a pin z", secret.text)
        assertEquals(listOf(TextSpan(2, 5, TextStyle.SECRET)), secret.spans)
    }

    @Test
    fun uriIsALinkForHttpAndHttpsOnly() {
        val https = single(fmt("uri"), "https://example.com/x?q=1")!!
        assertEquals(listOf(TextSpan(2, 27, TextStyle.LINK, "https://example.com/x?q=1")), https.spans)
        assertEquals("http://example.com", single(fmt("uri"), "http://example.com")!!.spans.single().url)
        // Scheme in any case; the address is kept exactly as the core gave it.
        assertEquals("HTTPS://Example.com", single(fmt("uri"), "HTTPS://Example.com")!!.spans.single().url)
        // A bare domain (Markdown.hs:323) stays plain: nothing to show differently.
        assertNull(single(fmt("uri"), "example.com"))
    }

    @Test
    fun titledLinkShowsItsTitleAndKeepsTheAddress() {
        val raw = "[docs](https://example.com/d)"
        val r = parse(
            arr(seg("see "), seg(raw, fmt("hyperLink", "showText" to "docs", "linkUri" to "https://example.com/d"))),
            "see $raw",
        )!!
        assertEquals("see docs", r.text)
        assertEquals(listOf(TextSpan(4, 8, TextStyle.LINK, "https://example.com/d")), r.spans)
    }

    @Test
    fun hyperLinkWithoutTitleShowsItsText() {
        val r = single(fmt("hyperLink", "linkUri" to "https://e.com"), "https://e.com")!!
        assertEquals("a https://e.com z", r.text)
        assertEquals("https://e.com", r.spans.single().url)
        // An empty title counts as none.
        assertEquals("a https://e.com z", single(fmt("hyperLink", "showText" to "", "linkUri" to "https://e.com"), "https://e.com")!!.text)
    }

    @Test
    fun nonWebHyperLinkShowsAsTypedWithNoLink() {
        val raw = "[files](ftp://example.com/f)"
        assertNull(parse(arr(seg(raw, fmt("hyperLink", "showText" to "files", "linkUri" to "ftp://example.com/f"))), raw))
        // In a message with other formatting, the raw text stays: the title alone would hide where it pointed.
        val r = parse(
            arr(seg("b", fmt("bold")), seg(" "), seg(raw, fmt("hyperLink", "showText" to "files", "linkUri" to "ftp://example.com/f"))),
            "*b* $raw",
        )!!
        assertEquals("b $raw", r.text)
        assertEquals(listOf(TextSpan(0, 1, TextStyle.BOLD)), r.spans)
    }

    @Test
    fun scriptAndIntentSchemesAreNeverLinks() {
        for (address in listOf("javascript:alert(1)", "JavaScript://x", "intent://scan/#Intent;scheme=zxing;end", "file:///sdcard/a", "tg://resolve")) {
            val raw = "[x]($address)"
            assertNull(address, parse(arr(seg(raw, fmt("hyperLink", "showText" to "x", "linkUri" to address))), raw))
            assertNull(address, parse(arr(seg(address, fmt("uri"))), address))
            assertNull(address, parse(arr(seg(address, fmt("simplexLink", "simplexUri" to address))), address))
        }
    }

    @Test
    fun simplexLinkIsALinkOnlyAsAnHttpsAddress() {
        val https = "https://smp.example.com/g#abcDEF123"
        assertEquals(https, single(fmt("simplexLink", "linkType" to "group", "simplexUri" to "simplex:/g#abcDEF123", "smpHosts" to JSONArray()), https)!!.spans.single().url)
        assertNull(single(fmt("simplexLink", "simplexUri" to "simplex:/g#abc"), "simplex:/g#abc"))
        assertNull(single(fmt("simplexLink", "simplexUri" to "simplex:/g#abc"), "http://smp.example.com/g#abc"))
        // Titled: its text is "[title](address)", which is not an address, so it shows as typed.
        val titled = "[join](https://smp.example.com/g#abc)"
        assertNull(parse(arr(seg(titled, fmt("simplexLink", "showText" to "join", "simplexUri" to "simplex:/g#abc"))), titled))
    }

    @Test
    fun formatsWeShowPlainHaveNoSpan() {
        val plainTypes = listOf(
            fmt("email") to "a@b.co",
            fmt("phone") to "+1 555 123 4567",
            fmt("command", "commandStr" to "help") to "/help",
            fmt("mention", "memberName" to "ann") to "@ann",
            fmt("simplexName", "nameInfo" to JSONObject()) to "#team.example",
            fmt("unknown", "json" to JSONObject()) to "odd",
            fmt("somethingNewer") to "new",
        )
        for ((f, text) in plainTypes) assertNull(f.toString(), single(f, text))
    }

    @Test
    fun colouredAndSmallLoseTheirMarkersButGetNoSpan() {
        val r = parse(arr(seg("red", fmt("colored", "color" to "red")), seg(" and "), seg("tiny", fmt("small"))), "!1 red! and !- tiny!")!!
        assertEquals("red and tiny", r.text)
        assertTrue(r.spans.isEmpty())
    }

    @Test
    fun mixOfFormats() {
        val plain = "Hi *bold*, _it_ and ~gone~ see https://x.io/p and `c`"
        val r = parse(
            arr(
                seg("Hi "), seg("bold", fmt("bold")), seg(", "), seg("it", fmt("italic")), seg(" and "),
                seg("gone", fmt("strikeThrough")), seg(" see "), seg("https://x.io/p", fmt("uri")), seg(" and "),
                seg("c", fmt("snippet")),
            ),
            plain,
        )!!
        assertEquals("Hi bold, it and gone see https://x.io/p and c", r.text)
        assertEquals(
            listOf(
                TextSpan(3, 7, TextStyle.BOLD),
                TextSpan(9, 11, TextStyle.ITALIC),
                TextSpan(16, 20, TextStyle.STRIKE),
                TextSpan(25, 39, TextStyle.LINK, "https://x.io/p"),
                TextSpan(44, 45, TextStyle.CODE),
            ),
            r.spans,
        )
        assertEquals("bold", r.text.substring(3, 7))
        assertEquals("https://x.io/p", r.text.substring(25, 39))
    }

    @Test
    fun multiLineMessage() {
        val r = parse(arr(seg("one", fmt("bold")), seg("\n"), seg("two")), "*one*\ntwo")!!
        assertEquals("one\ntwo", r.text)
        assertEquals(listOf(TextSpan(0, 3, TextStyle.BOLD)), r.spans)
    }

    // ---- offsets ---------------------------------------------------------------------------------------------------

    @Test
    fun offsetsCountUtf16UnitsAfterEmoji() {
        val r = parse(arr(seg("😀👍🏽 "), seg("b", fmt("bold")), seg(" "), seg("https://e.com", fmt("uri"))), "😀👍🏽 *b* https://e.com")!!
        // 😀 is 2 units, 👍🏽 is 4 (base + skin tone), then a space.
        assertEquals(listOf(TextSpan(7, 8, TextStyle.BOLD), TextSpan(9, 22, TextStyle.LINK, "https://e.com")), r.spans)
        assertEquals("b", r.text.substring(7, 8))
        // A styled run that is itself emoji.
        val e = parse(arr(seg("x "), seg("🔥🔥", fmt("bold"))), "x *🔥🔥*")!!
        assertEquals(listOf(TextSpan(2, 6, TextStyle.BOLD)), e.spans)
    }

    // ---- null rules ------------------------------------------------------------------------------------------------

    @Test
    fun nothingToShowDifferentlyIsNull() {
        assertNull(parse(null, "hi"))
        assertNull(parse(JSONArray(), "hi"))
        assertNull(parse(arr(seg("hello "), seg("world")), "hello world"))
        assertNull(parse(arr(seg("+1 555 123 4567", fmt("phone"))), "+1 555 123 4567"))
    }

    @Test
    fun markersRemovedWithNoSpanIsStillReturned() {
        val r = parse(arr(seg("red", fmt("colored", "color" to "red"))), "!1 red!")!!
        assertEquals("red", r.text)
        assertTrue(r.spans.isEmpty())
    }

    @Test
    fun emptySegmentsAreDroppedAndAnEmptyResultIsNull() {
        val r = parse(arr(seg(""), seg("b", fmt("bold")), seg("", fmt("italic")), seg("!")), "*b*!")!!
        assertEquals("b!", r.text)
        assertEquals(listOf(TextSpan(0, 1, TextStyle.BOLD)), r.spans)
        assertNull(parse(arr(seg(""), seg("", fmt("bold"))), "**"))
        assertNull(parse(arr(seg(""), seg("", fmt("bold"))), ""))
    }

    @Test
    fun voiceAndReportPrefixesNeverReachTheCaption() {
        // The core parses meta.itemText (Protocol.hs:787-795); the caption we show is msgContent.text alone.
        assertNull(parse(arr(seg("voice message 0:12; "), seg("hi", fmt("bold"))), "*hi*"))
        assertNull(parse(arr(seg("report spam: "), seg("look", fmt("italic"))), "_look_"))
        // A title that isn't in the source text is refused the same way.
        assertNull(parse(arr(seg("[x](https://e.com)", fmt("hyperLink", "showText" to "other", "linkUri" to "https://e.com"))), "[x](https://e.com)"))
    }

    // ---- malformed shapes ------------------------------------------------------------------------------------------

    @Test
    fun brokenSegmentsMakeTheWholeResultNull() {
        val bold = seg("b", fmt("bold"))
        assertNull("missing text", parse(arr(bold, JSONObject().put("format", fmt("italic"))), "*b*x"))
        assertNull("number text", parse(arr(bold, JSONObject().put("text", 5)), "*b*5"))
        assertNull("null text", parse(arr(bold, JSONObject().put("text", JSONObject.NULL)), "*b*"))
        assertNull("object text", parse(arr(bold, JSONObject().put("text", JSONObject())), "*b*"))
        assertNull("string element", parse(arr(bold, "x"), "*b*x"))
        assertNull("number element", parse(arr(bold, 3), "*b*3"))
        assertNull("null element", parse(arr(bold, JSONObject.NULL), "*b*"))
        assertNull("nested array", parse(arr(bold, JSONArray().put(seg("x"))), "*b*x"))
    }

    @Test
    fun brokenFormatsShowPlain() {
        val plain = "*b* x"
        fun withFormat(format: Any): FormattedText? =
            parse(arr(seg("b", fmt("bold")), seg(" "), JSONObject().put("text", "x").put("format", format)), plain)
        for (format in listOf<Any>("bold", 7, JSONObject.NULL, JSONArray(), JSONObject(), JSONObject().put("type", 1), JSONObject().put("type", JSONObject.NULL))) {
            val r = withFormat(format)
            assertNotNull(format.toString(), r)
            assertEquals("b x", r!!.text)
            assertEquals(listOf(TextSpan(0, 1, TextStyle.BOLD)), r.spans)
        }
        // A hyperLink with a missing or non-string address shows its text plainly.
        val raw = "[t](https://e.com)"
        assertNull(parse(arr(seg(raw, fmt("hyperLink", "showText" to "t"))), raw))
        assertNull(parse(arr(seg(raw, fmt("hyperLink", "showText" to "t", "linkUri" to 42))), raw))
        // A non-string title falls back to the segment text.
        val r = parse(arr(seg(raw, fmt("hyperLink", "showText" to 9, "linkUri" to "https://e.com"))), raw)!!
        assertEquals(raw, r.text)
        assertEquals("https://e.com", r.spans.single().url)
    }

    // ---- caps and address checks -----------------------------------------------------------------------------------

    @Test
    fun segmentCap() {
        fun many(n: Int): Pair<JSONArray, String> {
            val a = JSONArray()
            val plain = StringBuilder()
            repeat(n) { i ->
                if (i % 2 == 0) { a.put(seg("b", fmt("bold"))); plain.append("*b*") } else { a.put(seg(" ")); plain.append(' ') }
            }
            return a to plain.toString()
        }
        val (ok, okPlain) = many(FormattedTextParser.MAX_SEGMENTS)
        assertEquals(FormattedTextParser.MAX_SEGMENTS / 2, parse(ok, okPlain)!!.spans.size)
        val (over, overPlain) = many(FormattedTextParser.MAX_SEGMENTS + 1)
        assertNull(parse(over, overPlain))
    }

    @Test
    fun textCap() {
        val atCap = "x".repeat(FormattedTextParser.MAX_TEXT - 1)
        assertNotNull(parse(arr(seg("b", fmt("bold")), seg(atCap)), "*b*$atCap"))
        val over = "x".repeat(FormattedTextParser.MAX_TEXT)
        assertNull(parse(arr(seg("b", fmt("bold")), seg(over)), "*b*$over"))
    }

    @Test
    fun badAddressesShowPlain() {
        val base = "https://e.com/"
        val long = base + "a".repeat(FormattedTextParser.MAX_URL - base.length)
        assertEquals(long, single(fmt("uri"), long)!!.spans.single().url)
        val tooLong = long + "a"
        val bad = listOf(
            tooLong,
            "https://e.com/a b",
            "https://e.com/a\tb",
            "https://e.com/a\nb",
            "https://e.com/a\u0000",
            "https://e.com/\u007F",
            "https://e.com/ x",
            "https://e.com/‮gpj.exe",
            "https://e​.com",
            "https://e.com/\uD800",
            "https://",
            "https:///path",
            "https://?q",
            "https://#f",
            "http:/e.com",
        )
        for (address in bad) {
            assertNull(address.take(40), single(fmt("uri"), address))
            val raw = "[t]($address)"
            assertNull(address.take(40), parse(arr(seg(raw, fmt("hyperLink", "showText" to "t", "linkUri" to address))), raw))
        }
        // Non-ASCII that is visible is fine (the UI shows the address before opening it).
        assertEquals("https://пример.рф/путь", single(fmt("uri"), "https://пример.рф/путь")!!.spans.single().url)
    }

    // ---- D4: a list that can't be read fails closed -----------------------------------------------------------------

    @Test
    fun anUnreadableListHidesEverySecretRunInsteadOfShowingIt() {
        val plain = "pin #12 34# and *bold*"
        val unreadable = listOf(
            arr(seg("pin "), 3),                                                    // a segment that isn't an object
            arr(seg("pin "), JSONObject().put("format", fmt("secret"))),            // no text
            arr(seg("x".repeat(FormattedTextParser.MAX_TEXT + 1))),                 // over the text cap
            arr(seg("voice message 0:12; "), seg("12 34", fmt("secret"))),          // not the text we show
            JSONArray().also { a -> repeat(FormattedTextParser.MAX_SEGMENTS + 1) { a.put(seg("p")) } },
        )
        for (list in unreadable) {
            val r = parse(list, plain)!!
            assertEquals("the raw text, as it was", plain, r.text)
            assertEquals(listOf(TextSpan(4, 11, TextStyle.SECRET)), r.spans)
            assertEquals("pin ▒▒▒ ▒▒▒ and *bold*", r.textWithSecretsHidden())
        }
        val hostile = object : JSONArray() {
            override fun length() = 3
            override fun opt(index: Int): Any? = throw IllegalStateException("boom")
        }
        assertEquals(listOf(TextSpan(4, 11, TextStyle.SECRET)), FormattedTextParser.parse(hostile, plain)!!.spans)
    }

    @Test
    fun anUnreadableListWithNoPossibleSecretShowsTheRawText() {
        assertNull(parse(arr(seg("a"), 3), "C# and F# *bold*"))
    }

    @Test
    fun noListIsTheCoreFindingNoFormattingSoNothingIsHidden() {
        // The core parses every text (no size limit): no list means no secret, so "a#b#" stays as typed.
        assertNull(parse(null, "a#b# and #x #"))
        assertNull(parse(JSONArray(), "a#b#"))
    }

    // ---- safety ----------------------------------------------------------------------------------------------------

    @Test
    fun toStringNeverShowsText() {
        val r = parse(
            arr(seg("canary-secret-7", fmt("bold")), seg(" "), seg("[canary-title](https://canary.example)", fmt("hyperLink", "showText" to "canary-title", "linkUri" to "https://canary.example"))),
            "*canary-secret-7* [canary-title](https://canary.example)",
        )!!
        val printed = r.toString() + r.spans.joinToString()
        assertFalse(printed, printed.contains("canary"))
    }

    @Test
    fun neverThrows() {
        // An array whose element access throws mid-way.
        val hostile = object : JSONArray() {
            override fun length() = 3
            override fun opt(index: Int): Any? = if (index == 1) throw IllegalStateException("boom") else seg("b", fmt("bold"))
        }
        assertNull(FormattedTextParser.parse(hostile, "bbb"))
    }
}
