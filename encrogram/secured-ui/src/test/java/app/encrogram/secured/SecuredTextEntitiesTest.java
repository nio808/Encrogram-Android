package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.TextSpan;
import app.encrogram.core.api.TextStyle;

/**
 * P9: which formatting the strict text mapper puts on a Secured bubble. Plain JVM (junit only, no Android or Telegram
 * classes). The full mapped-message check, through Telegram's own span parse, is SecuredMessageMapper.selfCheck on a device.
 * Run: {@code ./gradlew :encrogram-secured-ui:testDebugUnitTest --tests '*SecuredTextEntitiesTest'}.
 */
public class SecuredTextEntitiesTest {

    private static List<SecuredTextEntities.Run> plan(String text, int shift, TextSpan... spans) {
        return SecuredTextEntities.plan(new FormattedText(text, Arrays.asList(spans)), shift);
    }

    private static void assertRun(SecuredTextEntities.Run r, int start, int end, SecuredTextEntities.Kind kind, String url) {
        assertEquals(start, r.start);
        assertEquals(end, r.end);
        assertSame(kind, r.kind);
        assertEquals(url, r.url);
    }

    @Test
    public void stylesMapOneToOne() {
        final List<SecuredTextEntities.Run> r = plan("b i s c x", 0,
                new TextSpan(0, 1, TextStyle.BOLD), new TextSpan(2, 3, TextStyle.ITALIC), new TextSpan(4, 5, TextStyle.STRIKE),
                new TextSpan(6, 7, TextStyle.CODE), new TextSpan(8, 9, TextStyle.SECRET));
        assertEquals(5, r.size());
        assertRun(r.get(0), 0, 1, SecuredTextEntities.Kind.BOLD, null);
        assertRun(r.get(1), 2, 3, SecuredTextEntities.Kind.ITALIC, null);
        assertRun(r.get(2), 4, 5, SecuredTextEntities.Kind.STRIKE, null);
        assertRun(r.get(3), 6, 7, SecuredTextEntities.Kind.CODE, null);
        assertRun(r.get(4), 8, 9, SecuredTextEntities.Kind.SECRET, null);
    }

    /** A titled link keeps its real address; a link whose text is the address is Telegram's plain URL entity. */
    @Test
    public void titledLinkKeepsItsAddress() {
        final List<SecuredTextEntities.Run> r = plan("docs https://example.com", 0,
                new TextSpan(0, 4, TextStyle.LINK, "https://evil.example/x"),
                new TextSpan(5, 24, TextStyle.LINK, "https://example.com"));
        assertEquals(2, r.size());
        assertRun(r.get(0), 0, 4, SecuredTextEntities.Kind.TEXT_URL, "https://evil.example/x");
        assertRun(r.get(1), 5, 24, SecuredTextEntities.Kind.URL, null);
    }

    /** Shown text that looks like another address is still a titled link: "Open link?" shows the real one. */
    @Test
    public void lookalikeTitleIsATitledLink() {
        final List<SecuredTextEntities.Run> r = plan("https://bank.example", 0,
                new TextSpan(0, 20, TextStyle.LINK, "https://evil.example"));
        assertRun(r.get(0), 0, 20, SecuredTextEntities.Kind.TEXT_URL, "https://evil.example");
    }

    @Test
    public void nonWebLinksStayPlainText() {
        assertTrue(plan("click", 0, new TextSpan(0, 5, TextStyle.LINK, "javascript:alert(1)")).isEmpty());
        assertTrue(plan("mail", 0, new TextSpan(0, 4, TextStyle.LINK, "mailto:a@b.example")).isEmpty());
        assertTrue(plan("tg", 0, new TextSpan(0, 2, TextStyle.LINK, "tg://resolve?domain=x")).isEmpty());
        assertTrue(plan("simplex", 0, new TextSpan(0, 7, TextStyle.LINK, "simplex:/invitation#x")).isEmpty());
        assertTrue("no address", plan("x", 0, new TextSpan(0, 1, TextStyle.LINK)).isEmpty());
        assertTrue("bare domain: Linkify's job, not a span link", plan("example.com", 0,
                new TextSpan(0, 11, TextStyle.LINK, "example.com")).isEmpty());
        assertTrue("scheme only", plan("x", 0, new TextSpan(0, 1, TextStyle.LINK, "https://")).isEmpty());
    }

    /** Addresses that could read differently in "Open link?" than what opens. */
    @Test
    public void spoofableAddressesAreRefused() {
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://example.com/‮gpj.exe"));   // right-to-left override
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://example.com/⁦x⁩"));   // bidi isolate
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://exa​mple.com"));           // zero-width space
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://example.com﻿"));           // byte-order mark
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://example.com/a b"));
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://example.com/ "));          // no-break space
        assertFalse(SecuredTextEntities.isSafeWebUrl("https://example.com/\n"));
        assertFalse(SecuredTextEntities.isSafeWebUrl(null));
        assertTrue(SecuredTextEntities.isSafeWebUrl("https://example.com/path?q=1#frag"));
        assertTrue(SecuredTextEntities.isSafeWebUrl("HTTP://EXAMPLE.COM"));
        assertTrue("international domain", SecuredTextEntities.isSafeWebUrl("https://пример.рф/"));
    }

    @Test
    public void brokenSpansAreDropped() {
        final List<SecuredTextEntities.Run> r = plan("abcdef", 0,
                new TextSpan(-1, 2, TextStyle.BOLD),     // before the text
                new TextSpan(4, 9, TextStyle.BOLD),      // past the end
                new TextSpan(3, 3, TextStyle.ITALIC),    // empty
                new TextSpan(2, 1, TextStyle.ITALIC),    // reversed
                new TextSpan(0, 3, TextStyle.STRIKE),
                new TextSpan(2, 4, TextStyle.CODE));     // overlaps the strike
        assertEquals(1, r.size());
        assertRun(r.get(0), 0, 3, SecuredTextEntities.Kind.STRIKE, null);
    }

    @Test
    public void spansNeverExceedTheText() {
        final String text = "short";
        for (SecuredTextEntities.Run run : plan(text, 7, new TextSpan(0, 5, TextStyle.BOLD), new TextSpan(3, 99, TextStyle.ITALIC))) {
            assertTrue(run.start >= 7 && run.end <= 7 + text.length() && run.start < run.end);
        }
    }

    /** Offsets move past our label lines ("Forwarded", "Reported: …"); input order does not matter. */
    @Test
    public void shiftAndOrder() {
        final List<SecuredTextEntities.Run> r = plan("ab cd", 10,
                new TextSpan(3, 5, TextStyle.ITALIC), new TextSpan(0, 2, TextStyle.BOLD));
        assertEquals(2, r.size());
        assertRun(r.get(0), 10, 12, SecuredTextEntities.Kind.BOLD, null);
        assertRun(r.get(1), 13, 15, SecuredTextEntities.Kind.ITALIC, null);
    }

    @Test
    public void noFormattingNoRuns() {
        assertTrue(SecuredTextEntities.plan(null, 0).isEmpty());
        assertTrue(SecuredTextEntities.plan(new FormattedText("plain", Collections.emptyList()), 0).isEmpty());
    }

    @Test
    public void coveredFindsOverlapsOnly() {
        final List<SecuredTextEntities.Run> r = plan("aa bb", 0, new TextSpan(3, 5, TextStyle.CODE));
        assertTrue(SecuredTextEntities.covered(4, 6, r));
        assertTrue(SecuredTextEntities.covered(0, 4, r));
        assertFalse(SecuredTextEntities.covered(0, 3, r));
        assertFalse(SecuredTextEntities.covered(5, 7, r));
        assertFalse(SecuredTextEntities.covered(0, 9, Collections.emptyList()));
    }

    @Test
    public void linkKind() {
        assertSame(SecuredTextEntities.Kind.URL, SecuredTextEntities.linkKind("https://a.example", "https://a.example"));
        assertSame(SecuredTextEntities.Kind.TEXT_URL, SecuredTextEntities.linkKind("a.example", "https://a.example"));
        assertNull(SecuredTextEntities.linkKind("x", "ftp://a.example"));
    }
}
