package app.encrogram.secured;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import app.encrogram.core.api.MyName;
import app.encrogram.secured.SecuredNameInput.Path;
import app.encrogram.secured.SecuredNameState.View;

/** Which way Connect takes the input, and how the engine's MyName becomes a view state. */
public class SecuredNameInputTest {

    private static final String SFX = "enc.example";

    @Test
    public void namesOffIsAlwaysTheLinkPath() {
        assertEquals(Path.LINK, SecuredNameInput.pathOf(false, "@alice", SFX));
        assertEquals(Path.LINK, SecuredNameInput.pathOf(false, "alice", null));
        assertEquals(Path.LINK, SecuredNameInput.pathOf(false, "", null));
    }

    @Test
    public void linksStayLinks() {
        assertEquals(Path.LINK, SecuredNameInput.pathOf(true, "https://encrogram.nytmanager.com/contact#/?v=2", SFX));
        assertEquals(Path.LINK, SecuredNameInput.pathOf(true, "simplex:/contact#/?v=2", SFX));
        assertEquals(Path.LINK, SecuredNameInput.pathOf(true, "", SFX));            // empty: the link path says "malformed", as before
        assertEquals(Path.LINK, SecuredNameInput.pathOf(true, null, SFX));
    }

    @Test
    public void namesTakeTheNamePath() {
        assertEquals(Path.NAME, SecuredNameInput.pathOf(true, "@alice", SFX));
        assertEquals(Path.NAME, SecuredNameInput.pathOf(true, " Alice ", SFX));
        assertEquals(Path.NAME, SecuredNameInput.pathOf(true, "alice.enc.example", SFX));
    }

    @Test
    public void badNamesAreCaughtBeforeAnyNetwork() {
        assertEquals(Path.BAD_NAME, SecuredNameInput.pathOf(true, "@al", SFX));          // too short
        assertEquals(Path.BAD_NAME, SecuredNameInput.pathOf(true, "@al ice", SFX));
        assertEquals(Path.BAD_NAME, SecuredNameInput.pathOf(true, "alice.other.org", SFX));
        assertEquals(Path.BAD_NAME, SecuredNameInput.pathOf(true, "@-alice", SFX));
    }

    @Test
    public void stateFromEngineAnswer() {
        assertEquals(View.NONE, SecuredNameState.of(MyName.None.INSTANCE).view);
        assertEquals(View.HIDDEN, SecuredNameState.of(MyName.Off.INSTANCE).view);
        assertEquals(View.HIDDEN, SecuredNameState.of(MyName.NoLink.INSTANCE).view);
        assertEquals(View.HIDDEN, SecuredNameState.of(null).view);
        final SecuredNameState requested = SecuredNameState.of(new MyName.Requested("alice"));
        assertEquals(View.REQUESTED, requested.view);
        assertEquals("alice", requested.label);
        assertEquals(View.ACTIVE, SecuredNameState.of(new MyName.Active("alice")).view);
        assertEquals(View.ELSEWHERE, SecuredNameState.of(new MyName.Elsewhere("alice")).view);
        assertEquals(null, SecuredNameState.LOADING.label);
    }
}
