package app.encrogram.secured;

import android.text.Spannable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;

import org.telegram.ui.Components.TextStyleSpan;
import org.telegram.ui.Components.URLSpanReplacement;

import java.util.ArrayList;
import java.util.List;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.TextSpan;
import app.encrogram.core.api.TextStyle;

/**
 * Writes what the Secured composer shows (Telegram's text spans) as SimpleX markdown, and reads the core's
 * {@link FormattedText} back into the same spans so that edit then send round-trips.
 *
 * <h3>What the core's parser does (reference/simplex-chat/src/Simplex/Chat/Markdown.hs)</h3>
 * <ul>
 * <li>Text is split into lines first ({@code T.lines}, :154, :163): a marker pair never spans a line break.</li>
 * <li>A line is read left to right as fragments (:205-224). A marker ({@code * _ ~ `} and {@code #}) only starts
 * formatting at the <b>start of a fragment</b>: after a space, at the start of the line, or straight after another
 * formatted fragment. Any other character starts a word that runs to the next space ({@code wordP}, :313), so
 * {@code (*x*)} or {@code a*x*} is plain text.</li>
 * <li>{@code formattedP} (:227-235): the text between two equal markers; no escape exists, so the text cannot contain its
 * own marker. Empty, or starting or ending with a space, is not formatted ({@code md}, :231-235).
 * Secret {@code #x#} follows the same edge rule (:236-241).</li>
 * <li>Nothing nests: {@code *_x_*} is bold with a literal underscore text (the span text is not parsed again).</li>
 * <li>Titled link {@code [title](url)} (:278-287): the title cannot contain {@code ]}, the url cannot contain
 * {@code )}, and a title with punctuation other than {@code - _} is refused unless it equals the url or
 * {@code https://title} equals the url (:281-283); the url must parse as a URI (:285).</li>
 * </ul>
 *
 * <h3>What the writer therefore does</h3>
 * <ol>
 * <li>One style per character, by priority link &gt; code &gt; secret &gt; bold &gt; italic &gt; strike
 * ({@link Style} order), because the core does not nest.</li>
 * <li>Runs are cut at line breaks; leading and trailing spaces move outside the markers.</li>
 * <li>A run that the core would not read as formatting (its own marker inside, no valid start of a fragment) is written
 * as plain text and counted in {@link Result#dropped}. A titled link that fails only the title rules is written as
 * {@code title url} (the address stays usable; the core links the bare address).</li>
 * <li>A link whose address is not http or https (or has spaces) is dropped before styles are resolved, its text keeps
 * whatever style lies under it.</li>
 * </ol>
 * Known limit, no escape exists: plain text the user typed that itself looks like markers at the start of a word
 * ({@code *hello*}) is formatted by the receiver too.
 *
 * <p>The pure part ({@link #write}) uses no Android class, so it runs in JVM unit tests.
 */
public final class SecuredMarkdownWriter {

    private SecuredMarkdownWriter() {}

    /** Declaration order is the priority, highest first. */
    public enum Style { LINK, CODE, SECRET, BOLD, ITALIC, STRIKE }

    /** A styled range of the text, UTF-16 offsets, end exclusive. {@code url} only for {@link Style#LINK}. */
    public static final class Range {
        public final int start;
        public final int end;
        public final Style style;
        public final String url;

        public Range(int start, int end, Style style, String url) {
            this.start = start;
            this.end = end;
            this.style = style;
            this.url = url;
        }

        public Range(int start, int end, Style style) {
            this(start, end, style, null);
        }
    }

    /** {@code markdown} is what to send; {@code dropped} counts styles or links that could not be kept. */
    public static final class Result {
        public final String markdown;
        public final int dropped;

        Result(String markdown, int dropped) {
            this.markdown = markdown;
            this.dropped = dropped;
        }
    }

    // ---- pure part ---------------------------------------------------------------------------------------------

    /** The address as it will be written (a ')' becomes %29), or null when it is not an http(s) address. */
    public static String normalizeUrl(String url) {
        if (url == null) return null;
        final String u = url.trim();
        final String lower = u.toLowerCase(java.util.Locale.ROOT);
        final int schemeLen = lower.startsWith("https://") ? 8 : lower.startsWith("http://") ? 7 : 0;
        if (schemeLen == 0 || u.length() == schemeLen) return null;
        for (int i = 0; i < u.length(); i++) {
            final char c = u.charAt(i);
            if (Character.isWhitespace(c) || Character.isISOControl(c) || c == '‮' || c == ' ') return null;
        }
        final char host = u.charAt(schemeLen);
        if (host == '/' || host == '?' || host == '#') return null;
        return u.replace(")", "%29");
    }

    public static boolean isHttpUrl(String url) {
        return normalizeUrl(url) != null;
    }

    private static char marker(Style s) {
        switch (s) {
            case CODE: return '`';
            case SECRET: return '#';
            case BOLD: return '*';
            case ITALIC: return '_';
            default: return '~';
        }
    }

    private static boolean hasPunctuation(String t) {
        for (int i = 0; i < t.length(); i++) {
            final char c = t.charAt(i);
            if (c == '-' || c == '_') continue;
            switch (Character.getType(c)) {
                case Character.CONNECTOR_PUNCTUATION:
                case Character.DASH_PUNCTUATION:
                case Character.START_PUNCTUATION:
                case Character.END_PUNCTUATION:
                case Character.INITIAL_QUOTE_PUNCTUATION:
                case Character.FINAL_QUOTE_PUNCTUATION:
                case Character.OTHER_PUNCTUATION:
                    return true;
                default:
            }
        }
        return false;
    }

    private static final class Key {
        final Style style;
        final String url;

        Key(Style style, String url) {
            this.style = style;
            this.url = url;
        }

        boolean same(Key o) {
            if (o == null) return false;
            return style == o.style && (url == null ? o.url == null : url.equals(o.url));
        }
    }

    public static Result write(String text, List<Range> ranges) {
        final int n = text.length();
        int dropped = 0;
        // 1. One range per character by priority. Links with a bad address are removed first.
        final Key[] owner = new Key[n];
        final int[] rank = new int[n];
        java.util.Arrays.fill(rank, Integer.MAX_VALUE);
        for (Range r : ranges) {
            int a = Math.max(0, r.start);
            int b = Math.min(n, r.end);
            if (a >= b) continue;
            if (a > 0 && Character.isLowSurrogate(text.charAt(a)) && Character.isHighSurrogate(text.charAt(a - 1))) a--;
            if (b < n && Character.isLowSurrogate(text.charAt(b)) && Character.isHighSurrogate(text.charAt(b - 1))) b++;
            Key key;
            if (r.style == Style.LINK) {
                final String url = normalizeUrl(r.url);
                if (url == null) {
                    dropped++;
                    continue;
                }
                key = new Key(Style.LINK, url);
            } else {
                key = new Key(r.style, null);
            }
            final int pr = r.style.ordinal();
            for (int i = a; i < b; i++) {
                if (pr < rank[i]) {
                    rank[i] = pr;
                    owner[i] = key;
                }
            }
        }
        // Line breaks are never inside a run (the core parses line by line).
        for (int i = 0; i < n; i++) if (text.charAt(i) == '\n') owner[i] = null;

        // 2. Walk the runs.
        final StringBuilder out = new StringBuilder(n + 16);
        boolean afterFormatted = false;
        int i = 0;
        while (i < n) {
            final Key k = owner[i];
            int j = i + 1;
            while (j < n && sameKey(owner[j], k)) j++;
            if (k == null) {
                out.append(text, i, j);
                afterFormatted = false;
                i = j;
                continue;
            }
            int a = i;
            int b = j;
            while (a < b && text.charAt(a) == ' ') a++;
            while (b > a && text.charAt(b - 1) == ' ') b--;
            if (a > i) {
                out.append(text, i, a);
                afterFormatted = false;
            }
            if (a == b) { // spaces only
                i = j;
                continue;
            }
            final String core = text.substring(a, b);
            final boolean atBoundary = out.length() == 0 || out.charAt(out.length() - 1) == ' '
                    || out.charAt(out.length() - 1) == '\n' || afterFormatted;
            boolean formatted = false;
            if (k.style == Style.LINK) {
                final boolean sameAsUrl = core.equals(k.url) || ("https://" + core).equals(k.url);
                final boolean titleOk = core.indexOf(']') < 0 && (sameAsUrl || !hasPunctuation(core));
                if (titleOk && atBoundary) {
                    out.append('[').append(core).append("](").append(k.url).append(')');
                    formatted = true;
                } else if (core.equals(k.url)) {
                    out.append(core);
                } else {
                    out.append(core).append(' ').append(k.url);
                    if (b == j && j < n && text.charAt(j) != ' ' && text.charAt(j) != '\n') out.append(' ');
                }
            } else {
                final char m = marker(k.style);
                if (atBoundary && core.indexOf(m) < 0) {
                    out.append(m).append(core).append(m);
                    formatted = true;
                } else {
                    out.append(core);
                    dropped++;
                }
            }
            afterFormatted = formatted;
            if (b < j) {
                out.append(text, b, j);
                afterFormatted = false;
            }
            i = j;
        }
        return new Result(out.toString(), dropped);
    }

    private static boolean sameKey(Key a, Key b) {
        return a == null ? b == null : a.same(b);
    }

    // ---- Android adapters ----------------------------------------------------------------------------------------

    private static final int SPOILER = TextStyleSpan.FLAG_STYLE_SPOILER | TextStyleSpan.FLAG_STYLE_SPOILER_REVEALED;
    private static final int MONO = TextStyleSpan.FLAG_STYLE_MONO | TextStyleSpan.FLAG_STYLE_CODE;

    private static void addFlags(List<Range> out, int flags, int start, int end) {
        if ((flags & TextStyleSpan.FLAG_STYLE_BOLD) != 0) out.add(new Range(start, end, Style.BOLD));
        if ((flags & TextStyleSpan.FLAG_STYLE_ITALIC) != 0) out.add(new Range(start, end, Style.ITALIC));
        if ((flags & TextStyleSpan.FLAG_STYLE_STRIKE) != 0) out.add(new Range(start, end, Style.STRIKE));
        if ((flags & MONO) != 0) out.add(new Range(start, end, Style.CODE));
        if ((flags & SPOILER) != 0) out.add(new Range(start, end, Style.SECRET));
        // Underline, quote, date, sub and superscript: not offered by the Secured menu and not sent.
    }

    /** Reads the spans the Secured menu makes: {@link TextStyleSpan} flags and {@link URLSpanReplacement}. */
    public static Result toMarkdownResult(CharSequence text) {
        final String plain = text.toString();
        final List<Range> ranges = new ArrayList<>();
        if (text instanceof Spanned) {
            final Spanned sp = (Spanned) text;
            for (Object o : sp.getSpans(0, sp.length(), Object.class)) {
                final int s = sp.getSpanStart(o);
                final int e = sp.getSpanEnd(o);
                if (o instanceof TextStyleSpan) {
                    addFlags(ranges, ((TextStyleSpan) o).getStyleFlags(), s, e);
                } else if (o instanceof URLSpanReplacement) {
                    final URLSpanReplacement u = (URLSpanReplacement) o;
                    ranges.add(new Range(s, e, Style.LINK, u.getURL()));
                    if (u.getTextStyleRun() != null) addFlags(ranges, u.getTextStyleRun().flags, s, e);
                }
            }
        }
        return write(plain, ranges);
    }

    public static String toMarkdown(CharSequence text) {
        return toMarkdownResult(text).markdown;
    }

    /** The composer text for a message being edited: the same spans the menu makes. */
    public static Spannable toSpannable(FormattedText ft) {
        final SpannableStringBuilder b = new SpannableStringBuilder(ft.getText());
        for (TextSpan s : ft.getSpans()) {
            final int st = Math.max(0, s.getStart());
            final int en = Math.min(b.length(), s.getEnd());
            if (st >= en) continue;
            final TextStyle style = s.getStyle();
            if (style == TextStyle.LINK) {
                // A bare address the core linked by itself stays plain text: it is linked again on send, and writing it
                // back as [url](url) would change the message (and percent-encode a ")" into a second address).
                if (b.subSequence(st, en).toString().equals(s.getUrl())) continue;
                final String url = normalizeUrl(s.getUrl());
                if (url != null) b.setSpan(new URLSpanReplacement(url), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                continue;
            }
            final TextStyleSpan.TextStyleRun run = new TextStyleSpan.TextStyleRun();
            switch (style) {
                case BOLD: run.flags = TextStyleSpan.FLAG_STYLE_BOLD; break;
                case ITALIC: run.flags = TextStyleSpan.FLAG_STYLE_ITALIC; break;
                case STRIKE: run.flags = TextStyleSpan.FLAG_STYLE_STRIKE; break;
                case CODE: run.flags = TextStyleSpan.FLAG_STYLE_MONO; break;
                case SECRET: run.flags = TextStyleSpan.FLAG_STYLE_SPOILER; break;
                default: continue;
            }
            b.setSpan(new TextStyleSpan(run), st, en, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return b;
    }
}
