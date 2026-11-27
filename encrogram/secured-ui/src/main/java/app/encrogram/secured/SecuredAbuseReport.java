package app.encrogram.secured;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.ReportReason;

/**
 * What "Report to Encrogram" and "Send feedback" put into the user's mail app (Play's user-content rule: in-app
 * reporting the developer can act on). Pure Java, no Android or Telegram classes, so every rule is unit-tested on the
 * JVM ({@code SecuredAbuseReportTest}).
 * <p>
 * Nothing is sent by the app: {@link #mailto} builds a {@code mailto:} address that the user's own mail app opens, and
 * the user reads and sends it (or doesn't). The body holds only what the user chose: the reason, their comment, the
 * message text if they ticked it (secret runs hidden, media never), and a name if they ticked that. The text is user
 * content: it is built here and never logged.
 */
final class SecuredAbuseReport {

    /** What is being reported (or {@link #FEEDBACK}: no reason, only free text). */
    enum Kind { MESSAGE, CONTACT, GROUP, FEEDBACK }

    static final int MAX_COMMENT = 1024;
    /** Long {@code mailto:} links fail in some mail apps, so a quoted message is cut well short of one. */
    static final int MAX_MESSAGE_TEXT = 1000;
    static final int MAX_NAME = 100;
    private static final int MAX_ADDRESS = 254;

    private static final char MASK = '▒';
    /** SimpleX's secret syntax {@code #text#}: no space just inside either mark. */
    private static final Pattern RAW_SECRET = Pattern.compile("#(?=\\S)[^#\\n]*?(?<=\\S)#");
    /** One plain address: no list, no query, no escapes, so a bad config value can't add a cc, a bcc or a header. */
    private static final Pattern ADDRESS = Pattern.compile("[A-Za-z0-9._+-]+@[A-Za-z0-9-]+(\\.[A-Za-z0-9-]+)+");

    private SecuredAbuseReport() {}

    /** The address when it is a single plain email address, else null (every entry stays hidden while this is null). */
    static String validAddress(String raw) {
        if (raw == null) return null;
        final String a = raw.trim();
        return a.length() <= MAX_ADDRESS && ADDRESS.matcher(a).matches() ? a : null;
    }

    /** English on purpose: the developer reads the mail, whatever language the user's app is in. */
    static String reasonName(ReportReason reason) {
        switch (reason) {
            case SPAM:
                return "Spam";
            case ILLEGAL_CONTENT:
                return "Illegal content";
            case COMMUNITY_RULES:
                return "Breaks the rules";
            case PROFILE:
                return "Inappropriate profile";
            default:
                return "Other";
        }
    }

    static String subject(Kind kind, ReportReason reason) {
        if (kind == Kind.FEEDBACK || reason == null) return "Encrogram feedback";
        return "Encrogram report: " + reasonName(reason);
    }

    /**
     * The mail body. Each argument is null or blank when the user left it out, and then nothing about it appears:
     * {@code messageText} only when the box was ticked, {@code name} only when the second box was ticked.
     */
    static String body(Kind kind, ReportReason reason, String comment, String messageText, String name) {
        final StringBuilder sb = new StringBuilder();
        if (kind != Kind.FEEDBACK && reason != null) line(sb, "Reason", reasonName(reason));
        line(sb, kind == Kind.FEEDBACK ? "Feedback" : "Comment", clip(comment, MAX_COMMENT));
        line(sb, "Message", clip(messageText, MAX_MESSAGE_TEXT));
        line(sb, kind == Kind.GROUP ? "Group" : "Name", clip(name, MAX_NAME));
        return sb.toString();
    }

    private static void line(StringBuilder sb, String label, String value) {
        if (value == null || value.trim().isEmpty()) return;
        if (sb.length() > 0) sb.append("\n\n");
        sb.append(label).append(": ").append(value.trim());
    }

    /**
     * The reported message's text as it may go into a mail: secret runs drawn as block characters, cut to
     * {@link #MAX_MESSAGE_TEXT}. When the core gave no parse ({@code formatted == null}) the raw text is scanned for
     * {@code #secret#} marks instead, so a message the parser gave up on never lets a secret through.
     */
    static String shareableMessageText(FormattedText formatted, String rawText) {
        final String text;
        if (formatted != null) {
            text = formatted.textWithSecretsHidden();
        } else {
            text = maskRawSecrets(rawText == null ? "" : rawText);
        }
        return clip(text, MAX_MESSAGE_TEXT);
    }

    /** Every {@code #...#} run becomes block characters (marks included), whitespace kept. */
    static String maskRawSecrets(String raw) {
        final Matcher m = RAW_SECRET.matcher(raw);
        final StringBuilder out = new StringBuilder(raw.length());
        int from = 0;
        while (m.find()) {
            out.append(raw, from, m.start());
            for (int i = m.start(); i < m.end(); i++) out.append(Character.isWhitespace(raw.charAt(i)) ? raw.charAt(i) : MASK);
            from = m.end();
        }
        out.append(raw, from, raw.length());
        return out.toString();
    }

    /** At most {@code max} UTF-16 units, never ending inside a surrogate pair. */
    static String clip(String s, int max) {
        if (s == null || s.length() <= max) return s;
        int end = max;
        if (Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return s.substring(0, end);
    }

    /** {@code mailto:<address>?subject=..&body=..}, percent-encoded as RFC 6068 asks (spaces are %20, line breaks %0D%0A). */
    static String mailto(String address, String subject, String body) {
        return "mailto:" + address + "?subject=" + encode(subject) + "&body=" + encode(body);
    }

    static String encode(String s) {
        final StringBuilder sb = new StringBuilder();
        final byte[] bytes = (s == null ? "" : s.replace("\r\n", "\n").replace('\r', '\n')).getBytes(StandardCharsets.UTF_8);
        for (byte raw : bytes) {
            final int b = raw & 0xFF;
            if (b == '\n') {
                sb.append("%0D%0A");
            } else if ((b >= 'A' && b <= 'Z') || (b >= 'a' && b <= 'z') || (b >= '0' && b <= '9') || b == '-' || b == '.' || b == '_' || b == '~') {
                sb.append((char) b);
            } else {
                sb.append('%').append(Character.toUpperCase(Character.forDigit(b >> 4, 16))).append(Character.toUpperCase(Character.forDigit(b & 0xF, 16)));
            }
        }
        return sb.toString();
    }
}
