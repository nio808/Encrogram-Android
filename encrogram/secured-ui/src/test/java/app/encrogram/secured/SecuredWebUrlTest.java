package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Review, 28 Nov 2026: the one rule for a web address a Secured link may open, and how "Open link?" shows it. Plain JVM
 * (junit and java.net.IDN only). Run: {@code ./gradlew :encrogram-secured-ui:testDebugUnitTest --tests '*SecuredWebUrlTest'}.
 */
public class SecuredWebUrlTest {

    private static boolean safe(String url) {
        return SecuredWebUrl.isSafe(url);
    }

    /** "https://bank.example@evil.example" opens evil.example: user info before the host is refused, with or without a password. */
    @Test
    public void userInfoIsRefused() {
        assertFalse(safe("https://bank.example@evil.example/"));
        assertFalse(safe("https://user:pass@example.com/"));
        assertFalse(safe("http://@example.com"));
        assertFalse(safe("https://example.com:443@evil.example"));
        assertNull(SecuredWebUrl.shown("https://bank.example@evil.example/"));
        // An @ after the host, in the path, query or fragment, is an ordinary character.
        assertTrue(safe("https://example.com/@someone"));
        assertTrue(safe("https://example.com/?to=a@b.example"));
        assertTrue(safe("https://example.com/#a@b"));
    }

    /** Browsers read a backslash before the path as "/", other parsers don't: never guess which host opens. */
    @Test
    public void backslashBeforeThePathIsRefused() {
        assertFalse(safe("https://evil.example\\@bank.example/"));
        assertFalse(safe("https://bank.example\\.evil.example/"));
        assertTrue("after the path it is just a character", safe("https://example.com/a\\b"));
    }

    /** A host that isn't plain ASCII shows in its punycode form; everything else stays as written. */
    @Test
    public void internationalHostsShowInPunycode() {
        assertEquals("https://xn--pple-43d.com/login", SecuredWebUrl.shown("https://аpple.com/login"));   // Cyrillic а
        assertEquals("https://xn--e1afmkfd.xn--p1ai/", SecuredWebUrl.shown("https://пример.рф/"));
        assertEquals("http://xn--pple-43d.com:8080/путь?q=1", SecuredWebUrl.shown("http://аpple.com:8080/путь?q=1"));
        assertEquals("https://xn--pple-43d.com", SecuredWebUrl.shown("https://аpple.com"));
        // Full-width letters and the ideographic full stop are the plain name a browser opens: show that.
        assertEquals("https://apple.com/", SecuredWebUrl.shown("https://ａpple。com/"));
    }

    @Test
    public void plainAddressesShowAsTheyAre() {
        for (String url : new String[]{"https://example.com/path?q=1#frag", "HTTP://EXAMPLE.COM", "https://example.com:8443/x",
                "http://192.168.0.1/", "https://[2001:db8::1]:443/x", "https://my_site.example/", "https://xn--pple-43d.com/",
                "https://example.com.", "https://example.com:/x"}) {
            assertEquals(url, url, SecuredWebUrl.shown(url));
        }
    }

    @Test
    public void malformedHostsAreRefused() {
        assertFalse("scheme only", safe("https://"));
        assertFalse("no host", safe("https:///path"));
        assertFalse("no host before the query", safe("https://?q=1"));
        assertFalse("empty label", safe("https://a..example/"));
        assertFalse("label over 63 characters", safe("https://" + new String(new char[64]).replace('\0', 'x') + ".example/"));
        assertFalse("percent in the host", safe("https://exa%6dple.com/"));
        assertFalse("port is not a number", safe("https://example.com:http/"));
        assertFalse("port too long", safe("https://example.com:123456/"));
        assertFalse("unclosed IPv6", safe("https://[2001:db8::1/"));
        assertFalse("not an IPv6 address", safe("https://[example.com]/"));
    }

    /** Characters that could make the address in "Open link?" read differently from what opens. */
    @Test
    public void spoofingCharactersAreRefused() {
        assertFalse(safe("https://example.com/‮gpj.exe"));   // right-to-left override
        assertFalse(safe("https://example.com/⁦x⁩"));   // bidi isolate
        assertFalse(safe("https://exa​mple.com"));           // zero-width space
        assertFalse(safe("https://example.com﻿"));           // byte-order mark
        assertFalse(safe("https://example.com/a b"));
        assertFalse(safe("https://example.com/ "));          // no-break space
        assertFalse(safe("https://example.com/\n"));
        assertFalse(safe("https://example.com/\ud800"));          // unpaired surrogate
    }

    @Test
    public void onlyHttpAndHttps() {
        assertFalse(safe(null));
        assertFalse(safe(""));
        assertFalse(safe("javascript:alert(1)"));
        assertFalse(safe("ftp://example.com/"));
        assertFalse(safe("tg://resolve?domain=x"));
        assertFalse(safe("example.com"));
        assertFalse(safe(" https://example.com"));
    }

    /** The privacy policy row: only a plain https address of our own opens; anything else hides the row. */
    @Test
    public void ownPageIsPlainHttpsOnly() {
        assertEquals("https://encrogram.co.uk/privacy.html", SecuredWebUrl.ownPage("https://encrogram.co.uk/privacy.html"));
        assertEquals("https://encrogram.co.uk/privacy.html", SecuredWebUrl.ownPage("  https://encrogram.co.uk/privacy.html \n"));
        assertNull("not https", SecuredWebUrl.ownPage("http://encrogram.co.uk/privacy.html"));
        assertNull("empty: no row", SecuredWebUrl.ownPage(""));
        assertNull(SecuredWebUrl.ownPage(null));
        assertNull("user info before the host", SecuredWebUrl.ownPage("https://encrogram.co.uk@evil.example/"));
        assertNull("a host that only shows in punycode", SecuredWebUrl.ownPage("https://\u0430pple.com/"));
        assertNull("no host", SecuredWebUrl.ownPage("https:///privacy.html"));
    }
}
