package app.encrogram.secured;

import java.net.IDN;
import java.util.regex.Pattern;

/**
 * The one rule for a web address a Secured message may link to, and how "Open link?" shows it. Pure Java (only
 * {@link IDN}), so it is unit-tested on the JVM ({@code SecuredWebUrlTest}). Every way a link reaches the dialog checks
 * it here: the core's links ({@link SecuredTextEntities#plan}), Linkify's ({@code SecuredMessageMapper}), every link span
 * left in a bubble or caption ({@code SecuredMessageMapper.LinkSpans.allowed}, which also covers Telegram's own re-parse
 * of a pending bubble), and the dialog itself, on the address that would open.
 * <p>
 * A safe address (anything else stays plain, untappable text):
 * <ul>
 * <li>is http or https and has a host;</li>
 * <li>has no whitespace, control, format (bidi overrides and isolates, zero-width characters, byte-order mark),
 * unpaired surrogate or unassigned character anywhere: they could make the address read differently from what opens;</li>
 * <li>has no user info before the host ({@code user@host}, {@code user:pass@host}): "https://bank.example@evil.example"
 * opens evil.example. An {@code @} in the path or query is fine;</li>
 * <li>has no backslash before the path: browsers read it as "/", other parsers don't;</li>
 * <li>has a host whose ASCII form ({@link IDN#toASCII}) is letters, digits, '-', '_' and dots, or a bracketed IPv6
 * address, and at most a numeric port after it.</li>
 * </ul>
 * A host that is not plain ASCII shows in that ASCII form (punycode): "аpple.com" with a Cyrillic "а" reads
 * "xn--pple-43d.com", so a lookalike can't pass for the real site. The bubble keeps the text as it was written.
 */
final class SecuredWebUrl {

    private static final Pattern ASCII_HOST = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern IPV6_HOST = Pattern.compile("\\[[0-9A-Fa-f:.]+]");
    private static final Pattern PORT = Pattern.compile("(:[0-9]{0,5})?");

    private SecuredWebUrl() {
    }

    static boolean isSafe(String url) {
        return shown(url) != null;
    }

    /**
     * One of our own pages (the privacy policy link in Settings): an https address that {@link #shown} accepts as it is,
     * so its host is already plain ASCII. Surrounding spaces are ignored. Null for anything else, so the row stays hidden.
     */
    static String ownPage(String url) {
        if (url == null) return null;
        final String trimmed = url.trim();
        if (!trimmed.regionMatches(true, 0, "https://", 0, 8)) return null;
        return trimmed.equals(shown(trimmed)) ? trimmed : null;
    }

    /** The scheme alone: http or https, in any case. Not enough to open: see {@link #isSafe}. */
    static boolean hasWebScheme(String url) {
        return url != null && (url.regionMatches(true, 0, "https://", 0, 8) || url.regionMatches(true, 0, "http://", 0, 7));
    }

    /**
     * The address as "Open link?" shows, copies and opens it: {@code url} with its host in ASCII form, everything else as
     * given. Null when {@code url} is not a safe web address. Never throws.
     */
    static String shown(String url) {
        if (!hasWebScheme(url) || !plainCharacters(url)) return null;
        final int hostStart = url.indexOf("://") + 3;
        int authorityEnd = url.length();
        for (int i = hostStart; i < url.length(); i++) {
            final char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                authorityEnd = i;
                break;
            }
        }
        final String authority = url.substring(hostStart, authorityEnd);
        if (authority.isEmpty() || authority.indexOf('@') >= 0 || authority.indexOf('\\') >= 0) return null;
        final String host;
        final String port;
        if (authority.charAt(0) == '[') {
            final int close = authority.indexOf(']');
            if (close < 0) return null;
            host = authority.substring(0, close + 1);
            port = authority.substring(close + 1);
            if (!IPV6_HOST.matcher(host).matches()) return null;
        } else {
            final int colon = authority.indexOf(':');
            host = colon < 0 ? authority : authority.substring(0, colon);
            port = colon < 0 ? "" : authority.substring(colon);
        }
        if (host.isEmpty() || !PORT.matcher(port).matches()) return null;
        if (host.charAt(0) == '[') return url;
        final String ascii;
        try {
            ascii = IDN.toASCII(host);
        } catch (RuntimeException e) {
            return null;   // not a valid international name (empty or overlong label, prohibited character)
        }
        if (ascii.isEmpty() || !ASCII_HOST.matcher(ascii).matches()) return null;
        if (ascii.equals(host)) return url;
        return url.substring(0, hostStart) + ascii + url.substring(hostStart + host.length());
    }

    private static boolean plainCharacters(String url) {
        for (int i = 0; i < url.length(); ) {
            final int cp = url.codePointAt(i);
            if (Character.isWhitespace(cp) || Character.isISOControl(cp)) return false;
            switch (Character.getType(cp)) {
                case Character.FORMAT:
                case Character.SPACE_SEPARATOR:
                case Character.LINE_SEPARATOR:
                case Character.PARAGRAPH_SEPARATOR:
                case Character.SURROGATE:
                case Character.UNASSIGNED:
                    return false;
                default:
                    break;
            }
            i += Character.charCount(cp);
        }
        return true;
    }
}
