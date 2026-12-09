package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.GroupProtection;
import app.encrogram.secured.SecuredGroupLockState.Action;
import app.encrogram.secured.SecuredGroupLockState.Busy;
import app.encrogram.secured.SecuredGroupLockState.Lock;
import app.encrogram.secured.SecuredGroupLockState.Row;

/** Every row of the group passwords table: which rows show, what a tap does, the switch's look, and the state after Ok. */
public class SecuredGroupLockStateTest {

    private static final boolean[] BOOLS = {false, true};

    /** No call, and each of the four calls (join on, join off, open on, open off). */
    private static List<Busy> busies() {
        final List<Busy> list = new ArrayList<>();
        list.add(null);
        for (Lock l : Lock.values()) {
            for (boolean on : BOOLS) list.add(new Busy(l, on));
        }
        return list;
    }

    private static GroupProtection p(boolean join, boolean open, boolean owner) {
        return new GroupProtection(join, open, owner);
    }

    // ---- rows -----------------------------------------------------------------------------------------------------

    @Test
    public void unknownProtectionShowsNothing() {
        assertEquals(Collections.emptyList(), SecuredGroupLockState.rows(null));
        for (Row r : Row.values()) {
            for (Busy b : busies()) {
                assertFalse(r.name(), SecuredGroupLockState.enabled(r, null, b));
                assertEquals(r.name(), Action.NOTHING, SecuredGroupLockState.tap(r, null, b));
            }
        }
    }

    @Test
    public void ownerRowsFollowTheTable() {
        assertEquals(Arrays.asList(Row.HEADER, Row.JOIN, Row.JOIN_HELP, Row.OPEN, Row.OPEN_HELP),
                SecuredGroupLockState.rows(p(false, false, true)));
        assertEquals(Arrays.asList(Row.HEADER, Row.JOIN, Row.JOIN_HELP, Row.JOIN_CHANGE, Row.OPEN, Row.OPEN_HELP),
                SecuredGroupLockState.rows(p(true, false, true)));
        assertEquals(Arrays.asList(Row.HEADER, Row.JOIN, Row.JOIN_HELP, Row.OPEN, Row.OPEN_HELP, Row.OPEN_CHANGE),
                SecuredGroupLockState.rows(p(false, true, true)));
        assertEquals(Arrays.asList(Row.HEADER, Row.JOIN, Row.JOIN_HELP, Row.JOIN_CHANGE, Row.OPEN, Row.OPEN_HELP, Row.OPEN_CHANGE),
                SecuredGroupLockState.rows(p(true, true, true)));
    }

    @Test
    public void membersSeeOneLinePerLockAndNoSwitch() {
        assertEquals(Collections.emptyList(), SecuredGroupLockState.rows(p(false, false, false)));
        assertEquals(Collections.singletonList(Row.JOIN_INFO), SecuredGroupLockState.rows(p(true, false, false)));
        assertEquals(Collections.singletonList(Row.OPEN_INFO), SecuredGroupLockState.rows(p(false, true, false)));
        assertEquals(Arrays.asList(Row.JOIN_INFO, Row.OPEN_INFO), SecuredGroupLockState.rows(p(true, true, false)));
        for (boolean join : BOOLS) {
            for (boolean open : BOOLS) {
                for (Row r : SecuredGroupLockState.rows(p(join, open, false))) {
                    assertFalse(r.name(), r.isSwitch() || r.isChange());
                }
            }
        }
    }

    // ---- taps -----------------------------------------------------------------------------------------------------

    @Test
    public void everyTapForEveryState() {
        for (boolean join : BOOLS) {
            for (boolean open : BOOLS) {
                for (boolean owner : BOOLS) {
                    final GroupProtection prot = p(join, open, owner);
                    for (Busy b : busies()) {
                        for (Row r : Row.values()) {
                            final boolean lockOn = r.lock == Lock.JOIN ? join : r.lock == Lock.OPEN && open;
                            final boolean live = owner && b == null && (r.isSwitch() || (r.isChange() && lockOn));
                            final Action expected = !live ? Action.NOTHING
                                    : r.isChange() ? Action.ASK_NEW
                                    : lockOn ? Action.CONFIRM_OFF : Action.ASK_NEW;
                            final String at = join + " " + open + " " + owner + " " + (b == null ? "idle" : b.lock + "/" + b.turnsOn) + " " + r;
                            assertEquals(at, live, SecuredGroupLockState.enabled(r, prot, b));
                            assertEquals(at, expected, SecuredGroupLockState.tap(r, prot, b));
                        }
                    }
                }
            }
        }
    }

    @Test
    public void linesAndTheHeaderNeverAct() {
        final GroupProtection all = p(true, true, true);
        for (Row r : new Row[]{Row.HEADER, Row.JOIN_HELP, Row.OPEN_HELP, Row.JOIN_INFO, Row.OPEN_INFO}) {
            assertEquals(r.name(), Action.NOTHING, SecuredGroupLockState.tap(r, all, null));
            assertFalse(r.name(), SecuredGroupLockState.progress(r, new Busy(Lock.JOIN, true)));
        }
        assertEquals(Action.NOTHING, SecuredGroupLockState.tap(null, all, null));
    }

    // ---- the switch's look --------------------------------------------------------------------------------------

    @Test
    public void aSwitchShowsWhereItsOwnCallGoesAndProgress() {
        for (boolean join : BOOLS) {
            for (boolean open : BOOLS) {
                final GroupProtection prot = p(join, open, true);
                for (Busy b : busies()) {
                    for (Row r : new Row[]{Row.JOIN, Row.OPEN}) {
                        final boolean mine = b != null && b.lock == r.lock;
                        final boolean asIs = r == Row.JOIN ? join : open;
                        final String at = join + " " + open + " " + (b == null ? "idle" : b.lock + "/" + b.turnsOn) + " " + r;
                        assertEquals(at, mine ? b.turnsOn : asIs, SecuredGroupLockState.checked(r, prot, b));
                        assertEquals(at, mine, SecuredGroupLockState.progress(r, b));
                    }
                }
            }
        }
    }

    @Test
    public void anErrPutsTheSwitchBack() {
        // The call is over (busy null) and the protection was never changed: the switch shows the old state again.
        final GroupProtection off = p(false, false, true);
        assertTrue(SecuredGroupLockState.checked(Row.JOIN, off, new Busy(Lock.JOIN, true)));
        assertFalse(SecuredGroupLockState.checked(Row.JOIN, off, null));
    }

    // ---- after Ok -------------------------------------------------------------------------------------------------

    @Test
    public void appliedChangesOnlyTheCallsPassword() {
        for (boolean join : BOOLS) {
            for (boolean open : BOOLS) {
                for (boolean owner : BOOLS) {
                    final GroupProtection prot = p(join, open, owner);
                    for (boolean on : BOOLS) {
                        assertEquals(p(on, open, owner), SecuredGroupLockState.applied(prot, new Busy(Lock.JOIN, on)));
                        assertEquals(p(join, on, owner), SecuredGroupLockState.applied(prot, new Busy(Lock.OPEN, on)));
                    }
                    assertEquals(prot, SecuredGroupLockState.applied(prot, null));
                }
            }
        }
        assertNull(SecuredGroupLockState.applied(null, new Busy(Lock.JOIN, true)));
    }

    // ---- the new password's rule ----------------------------------------------------------------------------------

    @Test
    public void aGroupPasswordNeedsItsOwnMinimum() {
        final int min = GroupProtection.MIN_PASSWORD_LENGTH;
        final char[] shortOne = new char[min - 1];
        Arrays.fill(shortOne, 'a');
        final char[] enough = new char[min];
        Arrays.fill(enough, 'a');
        final char[] other = enough.clone();
        other[0] = 'b';
        assertEquals(SecuredLockState.NewCode.TOO_SHORT, SecuredLockState.checkNew(shortOne, shortOne.clone(), min));
        assertEquals(SecuredLockState.NewCode.OK, SecuredLockState.checkNew(enough, enough.clone(), min));
        assertEquals(SecuredLockState.NewCode.MISMATCH, SecuredLockState.checkNew(enough, other, min));
        assertEquals(SecuredLockState.NewCode.TOO_SHORT, SecuredLockState.checkNew(null, enough, min));
    }
}
