package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.ReportReason;
import app.encrogram.core.api.TextSpan;
import app.encrogram.core.api.TextStyle;
import app.encrogram.secured.SecuredAbuseReport.Kind;

/**
 * "Report to Encrogram" and "Send feedback": the mailto the user's mail app opens. Plain JVM: encoding, nothing included
 * unless chosen, secrets masked, and a report address that can't smuggle a cc or a header.
 * Run: {@code ./gradlew :encrogram-secured-ui:testDebugUnitTest --tests '*SecuredAbuseReportTest'}.
 */
public class SecuredAbuseReportTest {

    @Test
    public void addressMustBeOnePlainAddress() {
        assertEquals("abuse@encrogram.app", SecuredAbuseReport.validAddress("  abuse@encrogram.app "));
        assertEquals("a.b+c@mail.example.org", SecuredAbuseReport.validAddress("a.b+c@mail.example.org"));
        assertNull(SecuredAbuseReport.validAddress(null));
        assertNull(SecuredAbuseReport.validAddress(""));
        assertNull(SecuredAbuseReport.validAddress("   "));
        assertNull(SecuredAbuseReport.validAddress("no-at-sign"));
        assertNull(SecuredAbuseReport.validAddress("a@b"));                              // no dot in the host
        assertNull(SecuredAbuseReport.validAddress("a@b.com,c@d.com"));                  // a list
        assertNull(SecuredAbuseReport.validAddress("a@b.com?cc=x@y.com"));               // a query
        assertNull(SecuredAbuseReport.validAddress("a@b.com&bcc=x@y.com"));
        assertNull(SecuredAbuseReport.validAddress("a%40b.com"));                        // escapes
        assertNull(SecuredAbuseReport.validAddress("a b@c.com"));                        // space
        assertNull(SecuredAbuseReport.validAddress("a@b.com\nbcc: x@y.com"));            // header injection
    }

    @Test
    public void subjects() {
        assertEquals("Encrogram report: Spam", SecuredAbuseReport.subject(Kind.MESSAGE, ReportReason.SPAM));
        assertEquals("Encrogram report: Illegal content", SecuredAbuseReport.subject(Kind.GROUP, ReportReason.ILLEGAL_CONTENT));
        assertEquals("Encrogram feedback", SecuredAbuseReport.subject(Kind.FEEDBACK, null));
    }

    @Test
    public void bodyHoldsOnlyWhatWasChosen() {
        // Reason and comment only: no message text, no name.
        final String reasonOnly = SecuredAbuseReport.body(Kind.MESSAGE, ReportReason.SPAM, "", null, null);
        assertEquals("Reason: Spam", reasonOnly);

        final String withComment = SecuredAbuseReport.body(Kind.CONTACT, ReportReason.OTHER, "  rude  ", null, null);
        assertEquals("Reason: Other\n\nComment: rude", withComment);
        assertFalse(withComment.contains("Name"));

        // The text only when the caller passes it (the box was ticked), the name only when the second box was ticked.
        final String all = SecuredAbuseReport.body(Kind.MESSAGE, ReportReason.PROFILE, "c", "the text", "Sam");
        assertEquals("Reason: Inappropriate profile\n\nComment: c\n\nMessage: the text\n\nName: Sam", all);
        assertTrue(SecuredAbuseReport.body(Kind.GROUP, ReportReason.SPAM, "", null, "Club").contains("Group: Club"));
    }

    @Test
    public void feedbackIsOnlyFreeText() {
        final String body = SecuredAbuseReport.body(Kind.FEEDBACK, null, "love it", null, null);
        assertEquals("Feedback: love it", body);
        assertFalse(body.contains("Reason"));
    }

    @Test
    public void commentAndTextAreCut() {
        final StringBuilder big = new StringBuilder();
        for (int i = 0; i < 3000; i++) big.append('x');
        final String body = SecuredAbuseReport.body(Kind.MESSAGE, ReportReason.SPAM, big.toString(), big.toString(), null);
        assertTrue(body.length() < 2200);
        // never ends inside a surrogate pair
        final String emoji = "ab😀";
        assertEquals("ab", SecuredAbuseReport.clip(emoji, 3));
        assertEquals(emoji, SecuredAbuseReport.clip(emoji, 4));
    }

    @Test
    public void secretRunsNeverGo() {
        final FormattedText f = new FormattedText("see secret now", Collections.singletonList(new TextSpan(4, 10, TextStyle.SECRET)));
        final String shown = SecuredAbuseReport.shareableMessageText(f, "see #secret# now");
        assertEquals("see ▒▒▒▒▒▒ now", shown);
        assertFalse(shown.contains("secret"));
    }

    @Test
    public void unparsedTextIsScannedForRawSecrets() {
        // The parser gave up (formatted == null): the raw #secret# marks are masked, marks included.
        assertEquals("a ▒▒▒▒▒▒▒▒ b", SecuredAbuseReport.shareableMessageText(null, "a #secret# b"));
        assertEquals("x ▒▒▒ ▒▒▒ y", SecuredAbuseReport.shareableMessageText(null, "x #a# #b# y"));
        // Not a secret: a space just inside a mark, or a single hashtag.
        assertEquals("#a #b", SecuredAbuseReport.shareableMessageText(null, "#a #b"));
        assertEquals("tag #fun here", SecuredAbuseReport.shareableMessageText(null, "tag #fun here"));
        assertEquals("plain", SecuredAbuseReport.shareableMessageText(new FormattedText("plain", Collections.<TextSpan>emptyList()), "plain"));
    }

    @Test
    public void mailtoIsPercentEncoded() {
        final String uri = SecuredAbuseReport.mailto("abuse@encrogram.app", "Encrogram report: Spam", "Reason: Spam\n\nComment: a&b=c, d?");
        assertEquals("mailto:abuse@encrogram.app?subject=Encrogram%20report%3A%20Spam&body=Reason%3A%20Spam%0D%0A%0D%0AComment%3A%20a%26b%3Dc%2C%20d%3F", uri);
        // exactly one query separator and two parameters, whatever the text holds
        assertEquals(1, uri.chars().filter(ch -> ch == '?').count());
        assertEquals(1, uri.chars().filter(ch -> ch == '&').count());
        assertFalse(uri.contains(" "));
        assertFalse(uri.contains("+"));
    }

    @Test
    public void mailtoEncodesUtf8() {
        assertEquals("%C3%A9", SecuredAbuseReport.encode("é"));
        assertEquals("%F0%9F%98%80", SecuredAbuseReport.encode("😀"));
        assertEquals("%0D%0A", SecuredAbuseReport.encode("\r\n"));
        assertEquals("%0D%0A", SecuredAbuseReport.encode("\r"));
        assertEquals("a-b.c_d~e", SecuredAbuseReport.encode("a-b.c_d~e"));
        assertEquals("%2B%25%23", SecuredAbuseReport.encode("+%#"));
        assertEquals("", SecuredAbuseReport.encode(null));
    }

    @Test
    public void reasonNamesAreEnglishAndCoverEveryReason() {
        for (ReportReason r : ReportReason.values()) assertFalse(SecuredAbuseReport.reasonName(r).isEmpty());
        assertEquals(5, ReportReason.values().length);
        assertTrue(Arrays.asList(ReportReason.values()).contains(ReportReason.COMMUNITY_RULES));
    }
}
