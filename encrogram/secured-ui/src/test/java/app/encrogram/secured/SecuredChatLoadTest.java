package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.encrogram.core.api.EngineState;
import app.encrogram.core.api.SecuredError;
import app.encrogram.secured.SecuredChatLoad.Failure;
import app.encrogram.secured.SecuredChatLoad.Tap;

/** Every row of the chat load-failure table. */
public class SecuredChatLoadTest {

    @Test
    public void needsPlanIsLockedLockedIsCoveredAndEveryOtherKindIsRetry() {
        for (SecuredError.Kind k : SecuredError.Kind.values()) {
            final Failure expected = k == SecuredError.Kind.NEEDS_PLAN ? Failure.LOCKED
                    : k == SecuredError.Kind.LOCKED ? Failure.COVERED : Failure.RETRY;
            assertEquals(k.toString(), expected, SecuredChatLoad.of(k));
        }
        assertEquals(Failure.RETRY, SecuredChatLoad.of(null));
    }

    @Test
    public void tapDoesWhatCanWork() {
        assertEquals(Tap.CODE_SHEET, SecuredChatLoad.tapAction(Failure.LOCKED));
        assertEquals(Tap.RELOAD, SecuredChatLoad.tapAction(Failure.RETRY));
        assertEquals(Tap.NOTHING, SecuredChatLoad.tapAction(Failure.NONE));
        assertEquals("the cover is the answer", Tap.NOTHING, SecuredChatLoad.tapAction(Failure.COVERED));
    }

    @Test
    public void retryIsOfferedOnlyForARetryableFailure() {
        for (Failure f : Failure.values()) {
            assertEquals(f.name(), f == Failure.RETRY, SecuredChatLoad.offersRetry(f));
        }
    }

    @Test
    public void aCoveredChatShowsNoNotice() {
        assertTrue(SecuredChatLoad.showsNotice(Failure.RETRY));
        assertTrue(SecuredChatLoad.showsNotice(Failure.LOCKED));
        assertFalse(SecuredChatLoad.showsNotice(Failure.COVERED));
        assertFalse(SecuredChatLoad.showsNotice(Failure.NONE));
    }

    @Test
    public void reloadsOnlyIntoRunningAfterAPlanOrPlainFailure() {
        for (EngineState s : EngineState.values()) {
            for (Failure f : Failure.values()) {
                final boolean expected = s == EngineState.RUNNING && (f == Failure.RETRY || f == Failure.LOCKED);
                assertEquals(s + " " + f, expected, SecuredChatLoad.reloadOn(s, f));
            }
        }
        assertFalse(SecuredChatLoad.reloadOn(null, Failure.LOCKED));
        assertFalse("the cover going away reloads, not the engine", SecuredChatLoad.reloadOn(EngineState.RUNNING, Failure.COVERED));
    }

    @Test
    public void theCoverGoingAwayLoadsWhatItHid() {
        for (Failure f : Failure.values()) {
            for (boolean missed : new boolean[]{false, true}) {
                for (boolean window : new boolean[]{false, true}) {
                    final String at = f + " " + missed + " " + window;
                    // Opened under the cover: nothing was read, the first load runs whatever else happened.
                    assertEquals(at, SecuredChatLoad.Uncover.FIRST_LOAD, SecuredChatLoad.onUncover(true, missed, window, f));
                    final SecuredChatLoad.Uncover expected = missed && window ? SecuredChatLoad.Uncover.REOPEN
                            : f == Failure.COVERED ? SecuredChatLoad.Uncover.LOAD : SecuredChatLoad.Uncover.BLOCKS;
                    assertEquals(at, expected, SecuredChatLoad.onUncover(false, missed, window, f));
                }
            }
        }
        // The first load was refused under the cover and an event was dropped: the first load's own path, not REOPEN.
        assertEquals(SecuredChatLoad.Uncover.LOAD, SecuredChatLoad.onUncover(false, true, false, Failure.COVERED));
    }

    @Test
    public void aRevivedViewCatchesUpOnlyWhenUncoveredAndSomethingWaits() {
        for (SecuredChatLoad.Uncover u : SecuredChatLoad.Uncover.values()) {
            assertFalse("covered: the cover's end loads, " + u, SecuredChatLoad.catchUpOnRevive(true, u));
            assertEquals(u.name(), u != SecuredChatLoad.Uncover.BLOCKS, SecuredChatLoad.catchUpOnRevive(false, u));
        }
        // A chat that showed its window with nothing dropped: the re-layout loads nothing again.
        assertFalse(SecuredChatLoad.catchUpOnRevive(false, SecuredChatLoad.onUncover(false, false, true, Failure.NONE)));
        // Opened under a cover that is gone by now: the first load runs.
        assertTrue(SecuredChatLoad.catchUpOnRevive(false, SecuredChatLoad.onUncover(true, false, false, Failure.NONE)));
    }

    @Test
    public void messagesThatArrivedUnderTheCoverLoadAsAFreshOpenNotTheNewestPage() {
        // A window is shown and live events were dropped: the chat reopens (unread divider, reading position), never
        // jumps to the newest page; also after a refused load (the reopen reads fresh).
        for (Failure f : Failure.values()) {
            assertEquals(f.name(), SecuredChatLoad.Uncover.REOPEN, SecuredChatLoad.onUncover(false, true, true, f));
        }
        // Nothing was dropped: the window is current, only a block made meanwhile is caught up.
        assertEquals(SecuredChatLoad.Uncover.BLOCKS, SecuredChatLoad.onUncover(false, false, true, Failure.NONE));
    }
}
