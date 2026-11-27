package app.encrogram.secured;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.TextSpan;
import app.encrogram.core.api.TextStyle;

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
 * <li>a link needs a safe web address ({@link SecuredWebUrl}): http or https, with no spaces, control, bidi or
 * zero-width characters and no user info before the host, so the "Open link?" dialog can't show something other than
 * what opens;</li>
 * <li>a link whose shown text is exactly its address becomes {@link Kind#URL} (Telegram derives the address from the
 * shown text); any other link is a titled link, {@link Kind#TEXT_URL}, which keeps the real address. Telegram's
 * URLSpanReplacement then carries it, and the chat screen shows that address before opening.</li>
 * </ul>
 * It also holds the secret budget ({@link #secretsOverBudget}): past it, secrets are masked in the text itself.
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

    /** URL when the shown text is the address itself, TEXT_URL for a titled link, null when the address is not a safe web one. */
    static Kind linkKind(String shown, String url) {
        if (!SecuredWebUrl.isSafe(url)) return null;
        return url.equals(shown) ? Kind.URL : Kind.TEXT_URL;
    }

    /**
     * How many entities one message or caption may carry while every secret in it is sure to be drawn as Telegram's
     * spoiler. Telegram hides spoilers only among the first 100 {@code TextStyleSpan}s of a layout
     * ({@code SpoilerEffect.MAX_SPOILERS_COUNT}, in {@code getSpans} order, which we don't rely on) and drops style runs
     * past 1000 ({@code MediaDataController.MAX_STYLE_RUNS_COUNT}); a secret past either would show in clear.
     * <p>
     * Why counting our entities is enough: every {@code TextStyleSpan} in a Secured bubble comes from one of them (bold,
     * italic, strike, spoiler, inline code once {@code LinkSpans.restyleCode} swaps it, our italic labels and bold
     * mentions; links become {@code URLSpan}s, counted anyway), one span each, as they never overlap. A layout is the
     * whole text (a caption in {@code SecuredMediaCell}, the viewer's {@code SpoilersTextView}) or a slice of it (each
     * text block of a bubble, {@code MessageObject.generateLayout}), and a slice carries at most the spans of the whole.
     * So at most 80 entities means at most 80 style spans in any layout: under 100, with room for a span an upstream
     * change might add.
     */
    static final int MAX_ENTITIES_WITH_SECRETS = 80;

    /** True when {@code runs} hold a secret and the message's {@code entityCount} (all of its entities) is over the budget. */
    static boolean secretsOverBudget(List<Run> runs, int entityCount) {
        if (entityCount <= MAX_ENTITIES_WITH_SECRETS) return false;
        for (int i = 0; i < runs.size(); i++) {
            if (runs.get(i).kind == Kind.SECRET) return true;
        }
        return false;
    }

    /**
     * {@code text} with the characters of every SECRET run drawn as "▒", whitespace kept: the contract's own rule
     * ({@link FormattedText#textWithSecretsHidden}) on exactly the runs the bubble would have hidden. One character for
     * one UTF-16 unit, so every other run's offsets stay valid. Fail-closed use: {@link #secretsOverBudget}.
     */
    static String maskSecrets(String text, List<Run> runs) {
        final ArrayList<TextSpan> secrets = new ArrayList<>();
        for (int i = 0; i < runs.size(); i++) {
            final Run r = runs.get(i);
            if (r.kind == Kind.SECRET) secrets.add(new TextSpan(r.start, r.end, TextStyle.SECRET));
        }
        return secrets.isEmpty() ? text : new FormattedText(text, secrets).textWithSecretsHidden();
    }

    /** Whether {@code [start, end)} overlaps any run: Linkify and mentions never go inside a formatted range. */
    static boolean covered(int start, int end, List<Run> runs) {
        for (int i = 0; i < runs.size(); i++) {
            if (runs.get(i).overlaps(start, end)) return true;
        }
        return false;
    }
}
