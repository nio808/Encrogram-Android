package app.encrogram.secured;

/**
 * D1: what a screen reader may say of a text bubble. Telegram's {@code ChatMessageCell} builds its spoken text from the
 * message ("Name, text, time, status"), so a secret (hidden) run would be read aloud in clear while the bubble shows a
 * spoiler. {@link SecuredMessageCell} asks this helper to blank the secret runs in that spoken text. Pure Java, so the
 * rule is unit-tested on the JVM ({@code SecuredSpokenTextTest}). The text is user content: never logged.
 */
final class SecuredSpokenText {

    private SecuredSpokenText() {}

    /**
     * {@code spoken} with every secret run of the message drawn as block characters.
     * <p>
     * {@code original} is the message text as the bubble holds it and {@code masked} the same text with each secret
     * character already replaced one for one ({@link SecuredMediaCell#maskSecrets}). The body is found in the spoken
     * text wherever it appears (every occurrence). Telegram may add a label inside the body (a code block), which stops
     * the whole body from matching; then each secret word is found and blanked by itself. Returns the spoken text
     * unchanged when the message has no secret, and {@code null} when it has one that could not be located: the caller
     * then says only that there is hidden text (fail closed).
     */
    static String hide(String spoken, String original, String masked) {
        if (spoken == null || original == null || masked == null) return spoken;
        if (original.equals(masked)) return spoken;
        if (original.length() != masked.length() || original.isEmpty()) return null;
        final String whole = replaceAll(spoken, original, masked);
        if (whole != null) return whole;
        // Fallback: blank each secret word on its own (a run is a maximal stretch of characters that changed).
        String out = spoken;
        boolean any = false;
        int i = 0;
        while (i < original.length()) {
            if (original.charAt(i) == masked.charAt(i)) {
                i++;
                continue;
            }
            int j = i;
            while (j < original.length() && original.charAt(j) != masked.charAt(j)) j++;
            final String hit = replaceAll(out, original.substring(i, j), masked.substring(i, j));
            if (hit != null) {
                out = hit;
                any = true;
            }
            i = j;
        }
        return any ? out : null;
    }

    /** {@code text} with every occurrence of {@code from} replaced by {@code to} (same length), or null when there is none. */
    private static String replaceAll(String text, String from, String to) {
        int at = text.indexOf(from);
        if (at < 0) return null;
        final StringBuilder sb = new StringBuilder(text);
        while (at >= 0) {
            sb.replace(at, at + from.length(), to);
            at = text.indexOf(from, at + from.length());
        }
        return sb.toString();
    }
}
