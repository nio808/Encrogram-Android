package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.encrogram.secured.SecuredNameMail.Kind;

/** The @name mail drafts: label in the subject, full name and link in the body only, percent-encoded, nothing sent by the app. */
public class SecuredNameMailTest {

    private static final String LINK = "https://encrogram.nytmanager.com/contact#/?v=2&smp=abc%40host";

    @Test
    public void subjects() {
        assertEquals("@name request: alice", SecuredNameMail.subject(Kind.REQUEST, "alice"));
        assertEquals("@name removal: alice", SecuredNameMail.subject(Kind.REMOVAL, "alice"));
    }

    @Test
    public void requestBodyHasFullNameLinkAndTheHonestLine() {
        final String body = SecuredNameMail.body(Kind.REQUEST, "alice", "Enc.Example", LINK);
        assertTrue(body.startsWith("Name: alice.enc.example\n\nLink: " + LINK));
        assertTrue(body.contains("I ask for this name for my own link."));
        assertTrue(body.contains("checks requests by hand"));
    }

    @Test
    public void removalBodyAsksForRemoval() {
        final String body = SecuredNameMail.body(Kind.REMOVAL, "alice", "enc.example", LINK);
        assertTrue(body.contains("Name: alice.enc.example"));
        assertTrue(body.contains("I ask to remove this name from my link."));
        assertFalse(body.contains("checks requests by hand"));
    }

    @Test
    public void noLinkMeansNoLinkLine() {
        assertFalse(SecuredNameMail.body(Kind.REQUEST, "alice", "enc.example", null).contains("Link:"));
        assertFalse(SecuredNameMail.body(Kind.REQUEST, "alice", "enc.example", "  ").contains("Link:"));
    }

    @Test
    public void mailtoEncodesAndKeepsTheLinkOutOfTheSubject() {
        final String m = SecuredNameMail.mailto("hello@encrogram.app", Kind.REQUEST, "alice", "enc.example", LINK);
        assertTrue(m.startsWith("mailto:hello@encrogram.app?subject=%40name%20request%3A%20alice&body=Name%3A%20alice.enc.example%0D%0A%0D%0ALink%3A%20"));
        final String subject = m.substring(m.indexOf("subject=") + 8, m.indexOf("&body="));
        assertFalse(subject.contains("https"));
        assertFalse(subject.contains("enc.example"));
        assertFalse(m.contains(" ") || m.contains("\n"));
        assertTrue(m.contains("https%3A%2F%2Fencrogram.nytmanager.com"));   // the link is in the body, encoded
    }
}
