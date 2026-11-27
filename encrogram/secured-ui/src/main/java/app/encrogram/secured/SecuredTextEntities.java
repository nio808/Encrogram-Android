package app.encrogram.secured;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.TextSpan;

/**
 * Which formatting a Secured message's bubble shows, for the one strict text mapper (P9). Pure Java, no Android or
 * Telegram classes, so the rules are unit-tested on the JVM ({@code SecuredTextEntitiesTest}); the mapper turns each
 * {@link Run} into the matching Telegram entity on its text-only {@code TL_message}.
 * <p>
 * Input is the core's own markdown parse ({@link FormattedText}: display text without markers, plus style ranges).
 * The rules, all fail-closed (a span that breaks one is dropped and its text shows plain):
 * <ul>
 * <li>a span must lie inside the display text, be non-empty and not overlap an earlier span (the contract promises
 * this; a broken engine must not be able to make Telegram's layout misbehave);</li>
 * <li>a link needs a plain web address ({@link #isSafeWebUrl}): http or https, with no spaces, control, bidi or
 * zero-width characters that could make the "Open link?" dialog show something other than what opens;</li>
 * <li>a link whose shown text is exactly its address becomes {@link Kind#URL} (Telegram derives the address from the
 * shown text); any other link is a titled link, {@link Kind#TEXT_URL}, which keeps the real address. Telegram's
 * URLSpanReplacement then carries it, and the chat screen shows that address before opening.</li>
 * </ul>
 */
final class SecuredTextEntities {

    private SecuredTextEntities() {
    }

    /** What the mapper emits for a run: bold, italic, strike, inline code (never a code block), spoiler, or a link. */
    enum Kind { BOLD, ITALIC, STRIKE, CODE, SECRET, URL, TEXT_URL }

    /** One formatted range of the message body, {@code [start, end)} in UTF-16 units. {@link #url} is set for TEXT_URL only. */
    static final class Run {
        final int start;
        final int end;
        final Kind kind;
        final String url;

        Run(int start, int end, Kind kind, String url) {
            this.start = start;
            this.end = end;
            this.kind = kind;
            this.url = url;
        }

        boolean overlaps(int s, int e) {
            return s < end && start < e;
        }

        /** Ranges and kinds only: user content (the address) never reaches a log. */
        @Override
        public String toString() {
            return "Run(" + start + "-" + end + ", " + kind + ")";
        }
    }

    /**
     * The runs for {@code formatted}, shifted by {@code shift} (the length of our own label lines in front of the text).
     * Spans are read in start order; anything out of range, empty, overlapping an earlier span, or a link without a
     * plain web address is left out. Never throws.
     */
    static List<Run> plan(FormattedText formatted, int shift) {
        if (formatted == null || formatted.getSpans().isEmpty()) return Collections.emptyList();
        final String text = formatted.getText();
        final ArrayList<TextSpan> spans = new ArrayList<>();
        for (TextSpan s : formatted.getSpans()) {
            if (s != null && s.getStyle() != null) spans.add(s);
        }
        Collections.sort(spans, (a, b) -> Integer.compare(a.getStart(), b.getStart()));
        final ArrayList<Run> out = new ArrayList<>(spans.size());
        int lastEnd = 0;
        for (TextSpan s : spans) {
            final int start = s.getStart();
            final int end = s.getEnd();
            if (start < 0 || end > text.length() || start >= end || start < lastEnd) continue;
            final Kind kind;
            String url = null;
            switch (s.getStyle()) {
                case BOLD:
                    kind = Kind.BOLD;
                    break;
                case ITALIC:
                    kind = Kind.ITALIC;
                    break;
                case STRIKE:
                    kind = Kind.STRIKE;
                    break;
                case CODE:
                    kind = Kind.CODE;
                    break;
                case SECRET:
                    kind = Kind.SECRET;
                    break;
                case LINK:
                    kind = linkKind(text.substring(start, end), s.getUrl());
                    if (kind == Kind.TEXT_URL) url = s.getUrl();
                    break;
                default:
                    kind = null;
                    break;
            }
            if (kind == null) continue;
            out.add(new Run(start + shift, end + shift, kind, url));
            lastEnd = end;
        }
        return out;
    }

    /** URL when the shown text is the address itself, TEXT_URL for a titled link, null when the address is not a plain web one. */
    static Kind linkKind(String shown, String url) {
        if (!isSafeWebUrl(url)) return null;
        return url.equals(shown) ? Kind.URL : Kind.TEXT_URL;
    }

    /**
     * http or https (the same scheme rule as the span allowlist) followed by an address with no whitespace, separator,
     * control or format character. Format characters (Unicode Cf) are the bidi overrides and isolates, zero-width
     * joiners and the byte-order mark: they could make the address in "Open link?" read differently from what opens.
     */
    static boolean isSafeWebUrl(String url) {
        if (!SecuredMessageMapper.LinkSpans.isWebUrl(url)) return false;
        final int schemeEnd = url.indexOf("://") + 3;
        if (url.length() <= schemeEnd) return false;
        for (int i = 0; i < url.length(); ) {
            final int cp = url.codePointAt(i);
            if (Character.isWhitespace(cp) || Character.isISOControl(cp)) return false;
            switch (Character.getType(cp)) {
                case Character.FORMAT:
                case Character.SPACE_SEPARATOR:
                case Character.LINE_SEPARATOR:
                case Character.PARAGRAPH_SEPARATOR:
                case Character.UNASSIGNED:
                    return false;
                default:
                    break;
            }
            i += Character.charCount(cp);
        }
        return true;
    }

    /** Whether {@code [start, end)} overlaps any run: Linkify and mentions never go inside a formatted range. */
    static boolean covered(int start, int end, List<Run> runs) {
        for (int i = 0; i < runs.size(); i++) {
            if (runs.get(i).overlaps(start, end)) return true;
        }
        return false;
    }
}
