package app.encrogram.core.internal

import app.encrogram.core.api.FormattedText
import app.encrogram.core.api.TextSpan
import app.encrogram.core.api.TextStyle
import org.json.JSONArray
import org.json.JSONObject

/**
 * The core's own markdown reading of a message (chatItem.formattedText) -> our [FormattedText]. Pure, never throws,
 * never logs: the text is user content. Every place that shows a message's text, a quote's or an earlier version's
 * reads it through [parse], so null always means "show the raw text, it holds nothing hidden".
 *
 * Shape (simplex-chat Markdown.hs:51-68,135,530-535; Messages.hs:265,1510-1512; simplexmq Parsers.hs:110-133, the
 * non-iOS taggedObjectJSON): a list of `{"format"?: {"type": "<constructor, first letter lower-case>", ...fields},
 * "text": "..."}`, `format` absent for plain runs; the whole list is absent when the core found no formatting
 * (Markdown.hs:148-160).
 *
 * What a segment's `text` holds (Markdown.hs:203-347): the source without the markers for bold, italic, strike,
 * snippet, secret, colour and small (`*hi*` -> "hi"); the source as typed for everything else, including a titled
 * link, whose text is the whole `[title](address)` with the title in `showText` (Markdown.hs:275-287; SimpleX's own UI
 * shows `showText ?: text`, TextItemView.kt:99,293).
 *
 * The rules:
 *  - The display text is the run of segments as they show: a titled http(s) `hyperLink` shows its title, every other
 *    segment its own text. Spans are UTF-16 ranges of it, in order, never overlapping.
 *  - bold, italic, strikeThrough, snippet and secret style their run. `uri` is a link when its text is an http or https
 *    address, an untitled `simplexLink` when its text is an https one; `hyperLink` is a link to `linkUri` when that is
 *    an http or https address. Everything else
 *    (email, phone, colored, small, command, mention, simplexName, unknown, a titled simplexLink, a bare domain, any
 *    type we don't know, a missing or malformed format) shows its text plainly.
 *  - A link address is used exactly as the core gave it, and only when it has a host and no whitespace, control or
 *    invisible format characters, at most [MAX_URL] characters. The UI shows it before opening it.
 *  - The core read the item's own text, which for voice and reports is not the caption we show ("voice message 0:12; "
 *    and "report spam: " come first, Protocol.hs:781-796). So the display text must be [parse]'s plainText with
 *    characters removed (an in-order subsequence), or there is no formatted text at all.
 *  - null (show plainText as it is): no list (the core found no formatting, Markdown.hs:148-160: it parses every text,
 *    with no size limit), an empty one, or a reading with no spans that is exactly plainText.
 *  - D4, fail closed: a list that can't be read (oversized: [MAX_SEGMENTS] segments, [MAX_TEXT] UTF-16 units; a segment
 *    that is not an object or has no string text; an empty result; a result that isn't plainText with characters
 *    removed) may hold a secret. Then plainText shows as it is, but with every run SimpleX could read as a secret hidden
 *    ([SecretRuns]); null only when it has none.
 */
internal object FormattedTextParser {

    const val MAX_SEGMENTS = 2_000
    const val MAX_TEXT = 64 * 1024
    const val MAX_URL = 2_048

    /** How one segment shows: its text and, for a styled run, its style and (links only) address. */
    private class Piece(val shown: String, val style: TextStyle? = null, val url: String? = null)

    /** What reading the core's list gave (D4: "nothing to show" and "can't read it" are not the same). */
    private sealed class Reading {
        class Formatted(val text: FormattedText) : Reading()
        /** No formatting we show: plainText is exactly what shows. */
        object Plain : Reading()
        /** The list exists but can't be read: plainText may hold a secret. */
        object Unreadable : Reading()
    }

    fun parse(formattedText: JSONArray?, plainText: String): FormattedText? {
        val reading = try {
            read(formattedText, plainText)
        } catch (e: Exception) {
            Reading.Unreadable
        }
        return when (reading) {
            is Reading.Formatted -> reading.text
            Reading.Plain -> null
            Reading.Unreadable -> SecretRuns.hidden(plainText)
        }
    }

    private fun read(segments: JSONArray?, plainText: String): Reading {
        if (segments == null || segments.length() == 0) return Reading.Plain
        if (segments.length() > MAX_SEGMENTS) return Reading.Unreadable
        val shown = StringBuilder()
        val spans = ArrayList<TextSpan>()
        var total = 0
        for (i in 0 until segments.length()) {
            val segment = segments.opt(i) as? JSONObject ?: return Reading.Unreadable
            val text = segment.opt("text") as? String ?: return Reading.Unreadable
            if (text.isEmpty()) continue
            total += text.length
            if (total > MAX_TEXT) return Reading.Unreadable
            val piece = pieceOf(segment.opt("format") as? JSONObject, text)
            val start = shown.length
            shown.append(piece.shown)
            piece.style?.let { spans.add(TextSpan(start, shown.length, it, piece.url)) }
        }
        val display = shown.toString()
        if (display.isEmpty() || !isCharactersRemovedFrom(display, plainText)) return Reading.Unreadable
        if (spans.isEmpty() && display == plainText) return Reading.Plain
        return Reading.Formatted(FormattedText(display, spans))
    }

    private fun pieceOf(format: JSONObject?, text: String): Piece = when (format?.opt("type") as? String) {
        "bold" -> Piece(text, TextStyle.BOLD)
        "italic" -> Piece(text, TextStyle.ITALIC)
        "strikeThrough" -> Piece(text, TextStyle.STRIKE)
        "snippet" -> Piece(text, TextStyle.CODE)
        "secret" -> Piece(text, TextStyle.SECRET)
        "uri" -> link(text, text)
        "hyperLink" -> {
            val title = (format?.opt("showText") as? String)?.takeIf { it.isNotEmpty() }
            val url = webUrl(format?.opt("linkUri") as? String)
            if (url == null) Piece(text) else Piece(title ?: text, TextStyle.LINK, url)
        }
        // https only. A titled one's text is "[title](address)": it fails this check and shows as typed.
        "simplexLink" -> if (text.regionMatches(0, "https://", 0, 8, ignoreCase = true)) link(text, text) else Piece(text)
        else -> Piece(text)
    }

    private fun link(shown: String, address: String): Piece =
        webUrl(address)?.let { Piece(shown, TextStyle.LINK, it) } ?: Piece(shown)

    /** [candidate] when it is a usable http or https address (scheme in any case), else null. */
    private fun webUrl(candidate: String?): String? {
        if (candidate == null || candidate.length > MAX_URL) return null
        val schemeLength = when {
            candidate.regionMatches(0, "https://", 0, 8, ignoreCase = true) -> 8
            candidate.regionMatches(0, "http://", 0, 7, ignoreCase = true) -> 7
            else -> return null
        }
        if (candidate.length == schemeLength || candidate[schemeLength] in "/?#") return null
        var i = 0
        while (i < candidate.length) {
            val cp = candidate.codePointAt(i)
            if (!allowedInUrl(cp)) return null
            i += Character.charCount(cp)
        }
        return candidate
    }

    private fun allowedInUrl(cp: Int): Boolean {
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || Character.isISOControl(cp)) return false
        val type = Character.getType(cp)
        // FORMAT: bidi overrides and zero-width characters that hide what an address really says; SURROGATE: unpaired.
        return type != Character.FORMAT.toInt() && type != Character.SURROGATE.toInt()
    }

    /** [shown] is [source] with zero or more characters removed, keeping their order. */
    private fun isCharactersRemovedFrom(shown: String, source: String): Boolean {
        if (shown.length > source.length) return false
        var j = 0
        for (c in shown) {
            while (j < source.length && source[j] != c) j++
            if (j == source.length) return false
            j++
        }
        return true
    }
}
