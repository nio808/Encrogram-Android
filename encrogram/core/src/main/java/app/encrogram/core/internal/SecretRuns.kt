package app.encrogram.core.internal

import app.encrogram.core.api.FormattedText
import app.encrogram.core.api.TextSpan
import app.encrogram.core.api.TextStyle

/**
 * D4: the runs of a text that SimpleX's markdown could read as a secret, for text whose formatting [FormattedTextParser]
 * couldn't read: they are hidden rather than shown in clear (fail closed). Pure, never logs: the text is user content.
 *
 * The core's rule (simplex-chat Markdown.hs:203-245, secretP and secret, applied to each line on its own,
 * parseMaybeMarkdownList :148-160): at a fragment start, `#`, any more `#`, then one or more characters up to the next
 * `#` that neither start nor end with a space (U+0020), then one or more `#`. The secret is everything after the first
 * `#` but the last one of the closing run.
 *
 * Here any `#` may open, not only one at a fragment start (after a space, at the start of a line, or after another
 * fragment), so every run the core would hide is covered, and some it wouldn't (`a#b#`): fail closed. Each range covers
 * its markers too. All the `#`s of one run open the same secret, so the run's first stands for them and the whole scan
 * is linear.
 */
internal object SecretRuns {

    /** [text] with every possible secret run as a [TextStyle.SECRET] span (markers kept), or null when it has none. */
    fun hidden(text: String): FormattedText? {
        val ranges = ranges(text)
        if (ranges.isEmpty()) return null
        return FormattedText(text, ranges.map { TextSpan(it.first, it.last + 1, TextStyle.SECRET) })
    }

    /** Every possible secret run of [text], markers included, as UTF-16 index ranges: merged, in order. */
    fun ranges(text: String): List<IntRange> {
        val out = ArrayList<IntRange>()
        var lineStart = 0
        while (lineStart <= text.length) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl < 0) text.length else nl
            line(text, lineStart, lineEnd, out)
            if (nl < 0) break
            lineStart = nl + 1
        }
        return out
    }

    /** The runs of one line ([start] until [end]) added to [out], merged with the one before when they touch or overlap. */
    private fun line(text: String, start: Int, end: Int, out: MutableList<IntRange>) {
        var open = text.indexOf('#', start).takeIf { it in start until end } ?: return
        while (true) {
            val body = runEnd(text, open, end)                   // after the opening run (secretP's `#` and its b)
            val close = text.indexOf('#', body).takeIf { it in body until end } ?: return
            if (close > body && text[body] != ' ' && text[close - 1] != ' ') {
                add(out, open until runEnd(text, close, end))  // through the closing run
            }
            open = close                                       // the closing run may open the next one
        }
    }

    /** The index after the run of `#` that starts at [i], within [end]. */
    private fun runEnd(text: String, i: Int, end: Int): Int {
        var j = i
        while (j < end && text[j] == '#') j++
        return j
    }

    private fun add(out: MutableList<IntRange>, r: IntRange) {
        val last = out.lastOrNull()
        if (last != null && r.first <= last.last + 1) out[out.size - 1] = last.first..maxOf(last.last, r.last) else out.add(r)
    }
}
