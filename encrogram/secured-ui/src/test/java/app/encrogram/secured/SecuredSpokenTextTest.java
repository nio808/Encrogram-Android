package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

import org.junit.Test;

/**
 * D1: the spoken line of a text bubble never carries a secret run. Plain JVM; the cell itself (a ChatMessageCell
 * subclass) is device-checked with TalkBack. Run: {@code ./gradlew :encrogram-secured-ui:testDebugUnitTest --tests '*SecuredSpokenTextTest'}.
 */
public class SecuredSpokenTextTest {

    private static final String M = "▒";

    @Test
    public void noSecretLeavesTheLineAlone() {
        final String spoken = "Sam, hello there, 9:16 AM";
        assertSame(spoken, SecuredSpokenText.hide(spoken, "hello there", "hello there"));
    }

    @Test
    public void secretRunIsBlankedInPlace() {
        final String out = SecuredSpokenText.hide("Sam, see secret now, 9:16 AM", "see secret now", "see " + M + M + M + M + M + M + " now");
        assertEquals("Sam, see " + M + M + M + M + M + M + " now, 9:16 AM", out);
        assertFalse(out.contains("secret"));
    }

    @Test
    public void everyOccurrenceIsBlanked() {
        // The sender's name can equal the text; both places must not speak the secret.
        final String out = SecuredSpokenText.hide("pin, pin, 9:00", "pin", M + M + M);
        assertEquals(M + M + M + ", " + M + M + M + ", 9:00", out);
    }

    @Test
    public void aLabelInsideTheBodyFallsBackToEachSecretWord() {
        // Telegram inserts "Code block. " before a code span, so the whole body is no longer found as one piece.
        final String original = "run code then hunter2";
        final String masked = "run code then " + M + M + M + M + M + M + M;
        final String spoken = "Sam, run Code block. code then hunter2, 9:16 AM";
        final String out = SecuredSpokenText.hide(spoken, original, masked);
        assertEquals("Sam, run Code block. code then " + M + M + M + M + M + M + M + ", 9:16 AM", out);
    }

    @Test
    public void aSecretThatCannotBeLocatedFailsClosed() {
        assertNull(SecuredSpokenText.hide("something else entirely", "see secret", "see " + M + M + M + M + M + M));
        assertNull(SecuredSpokenText.hide("x", "ab", M));   // lengths differ: refuse
    }
}
