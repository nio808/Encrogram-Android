package app.encrogram.secured;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Every row of the live-screens count: a group closes only with its last screen. */
public class SecuredOpenGroupsTest {

    private static final long G = 1_000_000_001L;
    private static final long H = 1_000_000_002L;

    @Test
    public void oneScreenClosesTheGroupWhenItGoes() {
        final SecuredOpenGroups g = new SecuredOpenGroups();
        g.open(G);
        assertTrue(g.isOpen(G));
        assertTrue("the last screen", g.close(G));
        assertFalse(g.isOpen(G));
    }

    @Test
    public void anOldInstanceGoingAfterANewOneCameDoesNotCloseTheGroup() {
        final SecuredOpenGroups g = new SecuredOpenGroups();
        g.open(G);   // the old chat screen
        g.open(G);   // another way into the same group
        assertFalse("the new screen still holds the group", g.close(G));
        assertTrue(g.isOpen(G));
        assertTrue(g.close(G));
        assertFalse(g.isOpen(G));
    }

    @Test
    public void aPaneReLayoutOpensItAgainBeforeThePostedCloseRuns() {
        final SecuredOpenGroups g = new SecuredOpenGroups();
        g.open(G);
        assertTrue(g.close(G));   // onFragmentDestroy: the close is posted
        g.open(G);                // onFragmentCreate on the same instance, same turn
        assertTrue("the posted close checks again and does nothing", g.isOpen(G));
    }

    @Test
    public void closingWhatWasNeverOpenedClosesNothing() {
        final SecuredOpenGroups g = new SecuredOpenGroups();
        assertFalse(g.close(G));
        g.open(G);
        assertTrue(g.close(G));
        assertFalse("already closed", g.close(G));
        assertFalse(g.isOpen(G));
    }

    @Test
    public void groupsAreCountedApart() {
        final SecuredOpenGroups g = new SecuredOpenGroups();
        g.open(G);
        g.open(H);
        assertTrue(g.close(H));
        assertTrue(g.isOpen(G));
        assertFalse(g.isOpen(H));
    }
}
