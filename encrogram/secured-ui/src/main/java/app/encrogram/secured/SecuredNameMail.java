package app.encrogram.secured;

import app.encrogram.core.api.SecuredNames;

/**
 * The two mail drafts of the @names screens: "ask for a name" and "ask to remove a name". Nothing is sent by the app:
 * the draft opens in the user's own mail app, who reads and sends it (like {@link SecuredAbuseReport}, which does the
 * address check and the percent-encoding). The label is in the subject; the full name and the user's personal link
 * (public by design) are in the body only. English on purpose: Encrogram reads the mail, whatever the app's language.
 * Pure Java, JVM-tested in {@code SecuredNameMailTest}. User content: never logged.
 */
final class SecuredNameMail {

    enum Kind { REQUEST, REMOVAL }

    private SecuredNameMail() {}

    static String subject(Kind kind, String label) {
        return (kind == Kind.REQUEST ? "@name request: " : "@name removal: ") + label;
    }

    static String body(Kind kind, String label, String suffix, String link) {
        final StringBuilder sb = new StringBuilder();
        sb.append("Name: ").append(SecuredNames.fullName(label, suffix));
        if (link != null && !link.trim().isEmpty()) sb.append("\n\nLink: ").append(link.trim());
        sb.append("\n\n");
        sb.append(kind == Kind.REQUEST
                ? "I ask for this name for my own link. I understand Encrogram checks requests by hand."
                : "I ask to remove this name from my link.");
        return sb.toString();
    }

    /** The {@code mailto:} for [address] (a {@link SecuredAbuseReport#validAddress} result). */
    static String mailto(String address, Kind kind, String label, String suffix, String link) {
        return SecuredAbuseReport.mailto(address, subject(kind, label), body(kind, label, suffix, link));
    }
}
