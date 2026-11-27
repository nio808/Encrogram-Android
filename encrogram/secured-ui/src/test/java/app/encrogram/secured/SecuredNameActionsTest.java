package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.encrogram.secured.SecuredNameActions.Action;
import app.encrogram.secured.SecuredNameState.View;

/** Every state that holds a label offers a way to forget it, and a late answer never wins. */
public class SecuredNameActionsTest {

    @Test
    public void everyLabelHoldingStateCanForget() {
        for (View v : View.values()) {
            final boolean forgets = SecuredNameActions.of(v).contains(Action.FORGET);
            assertEquals(v.name(), SecuredNameActions.needsForget(v), forgets);
        }
        assertTrue(SecuredNameActions.of(View.REQUESTED).contains(Action.FORGET));
        assertTrue(SecuredNameActions.of(View.ELSEWHERE).contains(Action.FORGET));
        assertTrue(SecuredNameActions.of(View.CHECK_FAILED).contains(Action.FORGET));
    }

    @Test
    public void forgetIsDrawnEvenWithNoMailAddress() {
        // draw() leaves out actions that need mail when no address is set; forgetting must never be one of them.
        assertFalse(SecuredNameActions.needsMail(Action.FORGET));
        assertFalse(SecuredNameActions.needsMail(Action.TRY_AGAIN));
        assertFalse(SecuredNameActions.needsMail(Action.COPY));
        for (Action a : new Action[]{Action.GET, Action.SEND_AGAIN, Action.ASK_AGAIN, Action.ASK_REMOVE}) {
            assertTrue(a.name(), SecuredNameActions.needsMail(a));
        }
    }

    @Test
    public void perStateOffers() {
        assertTrue(SecuredNameActions.of(View.ELSEWHERE).contains(Action.ASK_AGAIN));
        assertTrue(SecuredNameActions.of(View.CHECK_FAILED).contains(Action.TRY_AGAIN));
        assertTrue(SecuredNameActions.of(View.ACTIVE).contains(Action.COPY));
        assertTrue(SecuredNameActions.of(View.ACTIVE).contains(Action.ASK_REMOVE));
        assertFalse(SecuredNameActions.of(View.ACTIVE).contains(Action.FORGET));
        assertTrue(SecuredNameActions.of(View.LOADING).isEmpty());
        assertTrue(SecuredNameActions.of(View.HIDDEN).isEmpty());
    }

    @Test
    public void onlyTheNewestGenerationCounts() {
        final SecuredGeneration g = new SecuredGeneration();
        final int first = g.next();
        assertTrue(g.isCurrent(first));
        final int second = g.next();   // a new request, a link change or a reset
        assertFalse(g.isCurrent(first));
        assertTrue(g.isCurrent(second));
    }
}
