package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import static app.encrogram.secured.SecuredMarkdownWriter.Style.BOLD;
import static app.encrogram.secured.SecuredMarkdownWriter.Style.CODE;
import static app.encrogram.secured.SecuredMarkdownWriter.Style.ITALIC;
import static app.encrogram.secured.SecuredMarkdownWriter.Style.LINK;
import static app.encrogram.secured.SecuredMarkdownWriter.Style.SECRET;
import static app.encrogram.secured.SecuredMarkdownWriter.Style.STRIKE;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import app.encrogram.secured.SecuredMarkdownWriter.Range;
import app.encrogram.secured.SecuredMarkdownWriter.Result;

/**
 * The pure part of the Secured markdown writer (plain JVM). {@link CoreRules} is our reading of the SimpleX core's parser
 * (Markdown.hs markdownP, :205-290), used to check that what we write comes back as the styles we meant.
 * Run: {@code ./gradlew :encrogram-secured-ui:testDebugUnitTest --tests '*SecuredMarkdownWriterTest'}.
 */
public class SecuredMarkdownWriterTest {

    private static String md(String text, Range... r) {
        return SecuredMarkdownWriter.write(text, Arrays.asList(r)).markdown;
    }

    private static Range r(int a, int b, SecuredMarkdownWriter.Style s) {
        return new Range(a, b, s);
    }

    private static Range link(int a, int b, String url) {
        return new Range(a, b, LINK, url);
    }

    @Test
    public void everyStyle() {
        assertEquals("a *b* c", md("a b c", r(2, 3, BOLD)));
        assertEquals("a _b_ c", md("a b c", r(2, 3, ITALIC)));
        assertEquals("a ~b~ c", md("a b c", r(2, 3, STRIKE)));
        assertEquals("a `b` c", md("a b c", r(2, 3, CODE)));
        assertEquals("a #b# c", md("a b c", r(2, 3, SECRET)));
    }

    @Test
    public void plainTextIsUntouched() {
        assertEquals("hello *world* 2*3", md("hello *world* 2*3"));
        assertEquals("", md(""));
    }

    @Test
    public void titledLink() {
        assertEquals("see [docs](https://example.com/a) now", md("see docs now", link(4, 8, "https://example.com/a")));
        assertEquals("[docs](http://example.com)", md("docs", link(0, 4, " http://example.com ")));
    }

    @Test
    public void nonHttpLinkIsDroppedAndTextKept() {
        Result res = SecuredMarkdownWriter.write("open me", Arrays.asList(link(0, 4, "javascript:alert(1)")));
        assertEquals("open me", res.markdown);
        assertEquals(1, res.dropped);
        assertEquals("open me", md("open me", link(0, 4, "tg://resolve?domain=x")));
        assertEquals("open me", md("open me", link(0, 4, "https://exa mple.com")));
        assertEquals("open me", md("open me", link(0, 4, "https://")));
        assertEquals("open me", md("open me", link(0, 4, "")));
        assertEquals("open me", md("open me", link(0, 4, null)));
    }

    @Test
    public void droppedLinkLetsStyleUnderneathShow() {
        assertEquals("*open* me", md("open me", r(0, 4, BOLD), link(0, 4, "ftp://x.y")));
    }

    @Test
    public void spacesAtSpanEdgesMoveOutside() {
        assertEquals("a  *b*  c", md("a  b  c", r(2, 5, BOLD)));
        assertEquals("x *b* y", md("x b y", r(1, 4, BOLD)));
        assertEquals("  ", md("  ", r(0, 2, BOLD)));
    }

    @Test
    public void emptyAndOutOfRangeSpansAreIgnored() {
        assertEquals("abc", md("abc", r(1, 1, BOLD), r(2, 1, ITALIC), r(5, 9, CODE), r(-4, 0, STRIKE)));
    }

    @Test
    public void overlapsUseOnePerCharacterByPriority() {
        // bold 0-6, italic 3-9: italic loses where bold covers, so bold then italic on the rest
        assertEquals("*abc def* _ghi_", md("abc def ghi", r(0, 7, BOLD), r(3, 11, ITALIC)));
        // code beats bold
        assertEquals("a `b` c", md("a b c", r(2, 3, BOLD), r(2, 3, CODE)));
        // secret beats bold, bold beats italic, italic beats strike
        assertEquals("#b#", md("b", r(0, 1, STRIKE), r(0, 1, ITALIC), r(0, 1, BOLD), r(0, 1, SECRET)));
        assertEquals("*b*", md("b", r(0, 1, STRIKE), r(0, 1, ITALIC), r(0, 1, BOLD)));
        assertEquals("_b_", md("b", r(0, 1, STRIKE), r(0, 1, ITALIC)));
        // link beats code
        assertEquals("[b](https://x.io)", md("b", r(0, 1, CODE), link(0, 1, "https://x.io")));
    }

    @Test
    public void adjacentRunsOfOneStyleMerge() {
        assertEquals("*abcdef*", md("abcdef", r(0, 3, BOLD), r(3, 6, BOLD)));
    }

    @Test
    public void adjacentDifferentStylesAreBothKept() {
        assertEquals("*ab*_cd_", md("abcd", r(0, 2, BOLD), r(2, 4, ITALIC)));
    }

    @Test
    public void markerInsideItsOwnSpanIsNotFormatted() {
        Result res = SecuredMarkdownWriter.write("snake_case", Arrays.asList(r(0, 10, ITALIC)));
        assertEquals("snake_case", res.markdown);
        assertEquals(1, res.dropped);
        assertEquals("a*b", md("a*b", r(0, 3, BOLD)));
        // another style's marker is fine: the core does not parse inside
        assertEquals("*a_b*", md("a_b", r(0, 3, BOLD)));
    }

    @Test
    public void spanMustStartAFragment() {
        // after a non-space character the core reads one word, so we write plain text rather than a marker it ignores
        Result res = SecuredMarkdownWriter.write("(bold)", Arrays.asList(r(1, 5, BOLD)));
        assertEquals("(bold)", res.markdown);
        assertEquals(1, res.dropped);
    }

    @Test
    public void midWordSpanIsPlain() {
        assertEquals("abc", md("abc", r(1, 2, BOLD)));
    }

    @Test
    public void startOfLineAndAfterNewlineAreBoundaries() {
        assertEquals("*a*\n*b*", md("a\nb", r(0, 1, BOLD), r(2, 3, BOLD)));
    }

    @Test
    public void aSpanAcrossLinesIsCutPerLine() {
        assertEquals("*one*\n*two*", md("one\ntwo", r(0, 7, BOLD)));
        assertEquals("*one*\n\n*two*", md("one\n\ntwo", r(0, 8, BOLD)));
    }

    @Test
    public void emojiAroundAndInsideSpans() {
        assertEquals("😀 *b* 😀", md("😀 b 😀", r(3, 4, BOLD)));
        assertEquals("*😀*", md("😀", r(0, 2, BOLD)));
        // a range cutting a surrogate pair in half is widened, never producing a broken string
        assertEquals("*😀*", md("😀", r(0, 1, BOLD)));
        assertEquals("a *😀*", md("a 😀", r(3, 4, BOLD)));
    }

    @Test
    public void linkTitleRules() {
        // punctuation in the title: the core would not read a hyperlink, so write the title and the bare address
        assertEquals("Google's https://g.co", md("Google's", link(0, 8, "https://g.co")));
        assertEquals("Hi, https://g.co x", md("Hi, x", link(0, 3, "https://g.co")));
        // title equal to the address is fine
        assertEquals("[https://g.co](https://g.co)", md("https://g.co", link(0, 12, "https://g.co")));
        assertEquals("[g.co](https://g.co)", md("g.co", link(0, 4, "https://g.co")));
        // a closing bracket in the title
        assertEquals("a]b https://g.co", md("a]b", link(0, 3, "https://g.co")));
        // a bracket in the address is written encoded
        assertEquals("[x](https://g.co/a%29b)", md("x", link(0, 1, "https://g.co/a)b")));
        // a link that cannot start a fragment keeps title and address
        // (a space follows the address, or the core would take the ")" as part of it)
        assertEquals("(x https://g.co )", md("(x)", link(1, 2, "https://g.co")));
    }

    @Test
    public void urlValidation() {
        assertTrue(SecuredMarkdownWriter.isHttpUrl("HTTPS://Example.com"));
        assertTrue(SecuredMarkdownWriter.isHttpUrl("http://a.b/c?d=e#f"));
        assertFalse(SecuredMarkdownWriter.isHttpUrl("mailto:a@b.c"));
        assertFalse(SecuredMarkdownWriter.isHttpUrl("https:///x"));
        assertFalse(SecuredMarkdownWriter.isHttpUrl("https://a.b/‮c"));
        assertNull(SecuredMarkdownWriter.normalizeUrl("example.com"));
    }

    // ---- round trip through our reading of the core's parser ---------------------------------------------------------

    private static String show(List<CoreRules.Seg> segs) {
        StringBuilder b = new StringBuilder();
        for (CoreRules.Seg s : segs) b.append(s);
        return b.toString();
    }

    private static void roundTrips(String text, String expected, Range... ranges) {
        Result res = SecuredMarkdownWriter.write(text, Arrays.asList(ranges));
        assertEquals("shown text", text, CoreRules.plainText(CoreRules.parse(res.markdown)));
        assertEquals(expected, show(CoreRules.parse(res.markdown)));
    }

    @Test
    public void roundTripEveryStyle() {
        roundTrips("a b c", "a [BOLD:b] c", r(2, 3, BOLD));
    }

    @Test
    public void roundTripMixed() {
        String t = "bold italic strike code secret link";
        roundTrips(t, "[BOLD:bold] [ITALIC:italic] [STRIKE:strike] [CODE:code] [SECRET:secret] [LINK:link=https://x.io]",
                r(0, 4, BOLD), r(5, 11, ITALIC), r(12, 18, STRIKE), r(19, 23, CODE), r(24, 30, SECRET),
                link(31, 35, "https://x.io"));
    }

    @Test
    public void roundTripSpacesAndOverlap() {
        roundTrips("a  b c  d", "a  [BOLD:b c]  d", r(2, 7, BOLD));
        roundTrips("abc def ghi", "[BOLD:abc def] [ITALIC:ghi]", r(0, 7, BOLD), r(3, 11, ITALIC));
        roundTrips("one\ntwo", "[BOLD:one]\n[BOLD:two]", r(0, 7, BOLD));
        roundTrips("x 😀 y", "x [BOLD:😀] y", r(2, 4, BOLD));
    }

    @Test
    public void roundTripFallbacksStayPlain() {
        roundTrips("(bold)", "(bold)", r(1, 5, BOLD));
        roundTrips("snake_case", "snake_case", r(0, 10, ITALIC));
        roundTrips("open me", "open me", link(0, 4, "javascript:x"));
    }

    /** No escape exists in SimpleX markdown: markers the user typed themselves are read by the receiver too. */
    @Test
    public void markersTypedAsPlainTextAreStillFormattedByTheReceiver() {
        Result res = SecuredMarkdownWriter.write("*typed* x", Collections.<Range>emptyList());
        assertEquals("*typed* x", res.markdown);
        assertEquals("BOLD", CoreRules.parse(res.markdown).get(0).style);
    }

    /** Our reading of Simplex.Chat.Markdown.markdownP: enough to check what the writer emits. */
    static final class CoreRules {
        static final class Seg {
            final String style;
            final String text;
            final String url;

            Seg(String style, String text, String url) {
                this.style = style;
                this.text = text;
                this.url = url;
            }

            @Override
            public String toString() {
                if (style == null) return text;
                return "[" + style + ":" + text + (url == null ? "" : "=" + url) + "]";
            }
        }

        static String plainText(List<Seg> segs) {
            StringBuilder b = new StringBuilder();
            for (Seg s : segs) b.append(s.text);
            return b.toString();
        }

        static List<Seg> parse(String md) {
            List<Seg> out = new ArrayList<>();
            String[] lines = md.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                if (i > 0) add(out, null, "\n", null);
                line(out, lines[i]);
            }
            return out;
        }

        private static void add(List<Seg> out, String style, String text, String url) {
            if (text.isEmpty()) return;
            if (!out.isEmpty() && style == null && out.get(out.size() - 1).style == null) {
                Seg l = out.remove(out.size() - 1);
                out.add(new Seg(null, l.text + text, null));
            } else {
                out.add(new Seg(style, text, url));
            }
        }

        private static boolean hasPunct(String t) {
            for (char c : t.toCharArray()) {
                if (c == '-' || c == '_') continue;
                int ty = Character.getType(c);
                if (ty == Character.CONNECTOR_PUNCTUATION || ty == Character.DASH_PUNCTUATION
                        || ty == Character.START_PUNCTUATION || ty == Character.END_PUNCTUATION
                        || ty == Character.INITIAL_QUOTE_PUNCTUATION || ty == Character.FINAL_QUOTE_PUNCTUATION
                        || ty == Character.OTHER_PUNCTUATION) return true;
            }
            return false;
        }

        private static void line(List<Seg> out, String s) {
            int i = 0;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (c == ' ') {
                    int j = i;
                    while (j < s.length() && s.charAt(j) == ' ') j++;
                    add(out, null, s.substring(i, j), null);
                    i = j;
                } else if (c == '*' || c == '_' || c == '~' || c == '`' || c == '#') {
                    int j = s.indexOf(c, i + 1);
                    if (j < 0) { // noFormat: the marker and the rest of the line
                        add(out, null, s.substring(i), null);
                        i = s.length();
                        continue;
                    }
                    String in = s.substring(i + 1, j);
                    if (in.isEmpty() || in.charAt(0) == ' ' || in.charAt(in.length() - 1) == ' ') {
                        add(out, null, s.substring(i, j + 1), null);
                    } else {
                        String st = c == '*' ? "BOLD" : c == '_' ? "ITALIC" : c == '~' ? "STRIKE" : c == '`' ? "CODE" : "SECRET";
                        add(out, st, in, null);
                    }
                    i = j + 1;
                } else if (c == '[') {
                    int tEnd = s.indexOf(']', i + 1);
                    if (tEnd > i + 1 && tEnd + 1 < s.length() && s.charAt(tEnd + 1) == '(') {
                        int uEnd = s.indexOf(')', tEnd + 2);
                        if (uEnd > tEnd + 2) {
                            String t = s.substring(i + 1, tEnd);
                            String u = s.substring(tEnd + 2, uEnd);
                            boolean same = t.equals(u) || ("https://" + t).equals(u);
                            boolean uri = u.startsWith("http://") || u.startsWith("https://");
                            if (uri && !(hasPunct(t) && !same)) {
                                add(out, "LINK", t, u);
                                i = uEnd + 1;
                                continue;
                            }
                        }
                    }
                    int j = s.indexOf(' ', i);
                    j = j < 0 ? s.length() : j;
                    add(out, null, s.substring(i, j), null);
                    i = j;
                } else {
                    int j = s.indexOf(' ', i);
                    j = j < 0 ? s.length() : j;
                    add(out, null, s.substring(i, j), null);
                    i = j;
                }
            }
        }
    }
}
