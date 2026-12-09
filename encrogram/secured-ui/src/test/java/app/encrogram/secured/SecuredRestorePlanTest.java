package app.encrogram.secured;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import app.encrogram.core.api.EngineState;
import app.encrogram.secured.SecuredRestorePlan.Notice;

/** Every row of the restore-step plan table. */
public class SecuredRestorePlanTest {

    @Test
    public void lockedBecomesUnlockedWhenTheEngineLeavesNeedsPlanForward() {
        assertEquals(Notice.UNLOCKED, SecuredRestorePlan.onEngine(Notice.LOCKED, EngineState.STARTING));
        assertEquals(Notice.UNLOCKED, SecuredRestorePlan.onEngine(Notice.LOCKED, EngineState.NEEDS_PROFILE));
        assertEquals(Notice.UNLOCKED, SecuredRestorePlan.onEngine(Notice.LOCKED, EngineState.RUNNING));
    }

    @Test
    public void lockedStaysLockedWhileTheEngineIsLocked() {
        assertEquals(Notice.LOCKED, SecuredRestorePlan.onEngine(Notice.LOCKED, EngineState.NEEDS_PLAN));
    }

    @Test
    public void lockedIsDroppedWhenTheEngineFailsOrResets() {
        assertEquals(Notice.NONE, SecuredRestorePlan.onEngine(Notice.LOCKED, EngineState.FAILED));
        assertEquals(Notice.NONE, SecuredRestorePlan.onEngine(Notice.LOCKED, EngineState.NOT_STARTED));
    }

    @Test
    public void unlockedGoesWhenTheEngineIsLockedAgainOrBroken() {
        assertEquals(Notice.NONE, SecuredRestorePlan.onEngine(Notice.UNLOCKED, EngineState.NEEDS_PLAN));
        assertEquals(Notice.NONE, SecuredRestorePlan.onEngine(Notice.UNLOCKED, EngineState.FAILED));
        assertEquals(Notice.NONE, SecuredRestorePlan.onEngine(Notice.UNLOCKED, EngineState.NOT_STARTED));
    }

    @Test
    public void unlockedStaysThroughTheForwardStates() {
        assertEquals(Notice.UNLOCKED, SecuredRestorePlan.onEngine(Notice.UNLOCKED, EngineState.STARTING));
        assertEquals(Notice.UNLOCKED, SecuredRestorePlan.onEngine(Notice.UNLOCKED, EngineState.NEEDS_PROFILE));
        assertEquals(Notice.UNLOCKED, SecuredRestorePlan.onEngine(Notice.UNLOCKED, EngineState.RUNNING));
    }

    @Test
    public void noneNeverBecomesAnythingFromTheEngineAlone() {
        for (EngineState s : EngineState.values()) {
            assertEquals(s.toString(), Notice.NONE, SecuredRestorePlan.onEngine(Notice.NONE, s));
        }
    }

    @Test
    public void restoreTapShowsLockedOnlyWhileLocked() {
        for (EngineState s : EngineState.values()) {
            assertEquals(s.toString(), s == EngineState.NEEDS_PLAN ? Notice.LOCKED : Notice.NONE, SecuredRestorePlan.onRestoreTapped(s));
        }
    }

    @Test
    public void editingTheWordsClearsTheNotice() {
        assertEquals(Notice.NONE, SecuredRestorePlan.onWordsEdited());
    }
}
