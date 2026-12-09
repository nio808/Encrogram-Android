package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.encrogram.core.api.ChatKind;
import app.encrogram.core.api.ChatSummary;
import app.encrogram.core.api.LockAnswer;
import app.encrogram.core.api.LockState;
import app.encrogram.core.api.LockStatus;
import app.encrogram.core.api.MemberRole;
import app.encrogram.core.api.SecuredEngineKt;
import app.encrogram.core.api.SecuredLock;
import app.encrogram.core.api.WipeState;
import app.encrogram.secured.SecuredLockState.Cover;
import app.encrogram.secured.SecuredLockState.Entry;
import app.encrogram.secured.SecuredLockState.NewCode;
import app.encrogram.secured.SecuredLockState.Row;

/**
 * Every row of the lock table: the cover (with a group's password to open), the field after a try, a refused Settings
 * call, the rows and the new-code rules.
 */
public class SecuredLockStateTest {

    private static final long NOW = 1_000_000L;

    private static LockStatus status(LockState s) {
        return new LockStatus(s);
    }

    // ---- cover ---------------------------------------------------------------------------------------------------

    @Test
    public void coverFollowsTheTable() {
        assertEquals(Cover.NONE, SecuredLockState.of(null, false));
        assertEquals(Cover.NONE, SecuredLockState.of(status(LockState.OFF), false));
        assertEquals(Cover.NONE, SecuredLockState.of(status(LockState.UNLOCKED), false));
        assertEquals(Cover.PASSCODE, SecuredLockState.of(status(LockState.LOCKED), false));
        assertEquals(Cover.BROKEN, SecuredLockState.of(status(LockState.BROKEN), false));
    }

    @Test
    public void aRunningWipeCoversEverything() {
        assertEquals(Cover.ERASING, SecuredLockState.of(null, true));
        for (LockState s : LockState.values()) {
            assertEquals(s.name(), Cover.ERASING, SecuredLockState.of(status(s), true));
        }
    }

    @Test
    public void theCoverMatchesTheEnginesContentLock() {
        // Whatever the engine refuses (LockStatus.contentLocked), the screens cover: never content behind a lock.
        for (LockState s : LockState.values()) {
            final LockStatus st = status(s);
            assertEquals(s.name(), st.getContentLocked(), SecuredLockState.of(st, false).covers());
        }
    }

    @Test
    public void coverFlags() {
        for (Cover c : Cover.values()) {
            assertEquals(c.name(), c != Cover.NONE, c.covers());
            assertEquals(c.name(), c == Cover.PASSCODE || c == Cover.GROUP_PASSWORD, c.hasField());
            // Only the group's lock keeps the header (the group's name and avatar); the passcode's covers blank it.
            assertEquals(c.name(), c == Cover.PASSCODE || c == Cover.BROKEN || c == Cover.ERASING || c == Cover.ERASING_LONG
                    || c == Cover.UNFINISHED, c.blanksHeader());
            assertEquals(c.name(), c == Cover.ERASING || c == Cover.ERASING_LONG, c.erasing());
        }
        // An unfinished wipe's page is no spinner and takes no code: one button.
        assertTrue(Cover.UNFINISHED.covers());
        assertFalse(Cover.UNFINISHED.erasing());
        assertFalse(Cover.UNFINISHED.hasField());
    }

    @Test
    public void everyCoverHidesItsParts() {
        for (Cover c : Cover.values()) {
            for (SecuredLockState.Part p : SecuredLockState.Part.values()) {
                // The content and the menus go under every cover; the header only where it is blanked (not the group's).
                final boolean expected = c != Cover.NONE && (p != SecuredLockState.Part.HEADER || c != Cover.GROUP_PASSWORD);
                assertEquals(c + " " + p, expected, SecuredLockState.hides(c, p));
            }
        }
        for (SecuredLockState.Part p : SecuredLockState.Part.values()) {
            assertFalse(p.name(), SecuredLockState.hides(null, p));
        }
    }

    @Test
    public void noCoverLeavesContentReadable() {
        // Whatever the engine refuses, the view tree drops: a cover never leaves the content or a menu in place.
        for (LockState s : LockState.values()) {
            final Cover c = SecuredLockState.of(status(s), false);
            assertEquals(s.name(), c.covers(), SecuredLockState.hides(c, SecuredLockState.Part.CONTENT));
            assertEquals(s.name(), c.covers(), SecuredLockState.hides(c, SecuredLockState.Part.MENU));
        }
        assertTrue(SecuredLockState.hides(Cover.GROUP_PASSWORD, SecuredLockState.Part.CONTENT));
        assertFalse(SecuredLockState.hides(Cover.GROUP_PASSWORD, SecuredLockState.Part.HEADER));
    }

    // ---- this process's wipe ----------------------------------------------------------------------------------------

    @Test
    public void theWipePhaseFollowsTheTable() {
        final long since = 5_000;
        assertEquals(SecuredLockState.Wipe.NONE, SecuredLockState.wipeOf(WipeState.IDLE, 0, false, NOW));
        assertEquals(SecuredLockState.Wipe.AFTER, SecuredLockState.wipeOf(WipeState.IDLE, 0, true, NOW));
        assertEquals("no wipe object counts as IDLE", SecuredLockState.Wipe.NONE, SecuredLockState.wipeOf(null, 0, false, NOW));
        assertEquals(SecuredLockState.Wipe.AFTER, SecuredLockState.wipeOf(null, 0, true, NOW));
        // Running with no start heard (a dead process's wipe finished at this start): running, never slow.
        assertEquals(SecuredLockState.Wipe.RUNNING, SecuredLockState.wipeOf(WipeState.RUNNING, 0, false, NOW));
        assertEquals(SecuredLockState.Wipe.RUNNING, SecuredLockState.wipeOf(WipeState.RUNNING, 0, false, NOW + 10 * SecuredLockState.WIPE_SLOW_MS));
        assertEquals(SecuredLockState.Wipe.RUNNING, SecuredLockState.wipeOf(WipeState.RUNNING, since, false, since + SecuredLockState.WIPE_SLOW_MS - 1));
        assertEquals(SecuredLockState.Wipe.SLOW, SecuredLockState.wipeOf(WipeState.RUNNING, since, false, since + SecuredLockState.WIPE_SLOW_MS));
        // A second wipe in the same session counts from its own start.
        assertEquals(SecuredLockState.Wipe.RUNNING, SecuredLockState.wipeOf(WipeState.RUNNING, since, true, since + 1));
    }

    @Test
    public void anUnfinishedWipeIsUnfinishedWhateverTheClock() {
        final long since = 5_000;
        for (boolean before : new boolean[]{false, true}) {
            for (long s : new long[]{0, since}) {
                for (long now : new long[]{since, since + SecuredLockState.WIPE_SLOW_MS, since + 100 * SecuredLockState.WIPE_SLOW_MS}) {
                    assertEquals(before + " " + s + " " + now, SecuredLockState.Wipe.UNFINISHED,
                            SecuredLockState.wipeOf(WipeState.UNFINISHED, s, before, now));
                }
            }
        }
    }

    @Test
    public void anUnfinishedWipeCoversEveryScreenWhateverTheLockAndTheGroup() {
        for (boolean group : new boolean[]{false, true}) {
            assertEquals(Cover.UNFINISHED, SecuredLockState.of(null, SecuredLockState.Wipe.UNFINISHED, group));
            for (LockState s : LockState.values()) {
                // After RUNNING and SLOW, before the passcode, BROKEN and the group's lock.
                assertEquals(s.name() + " " + group, Cover.UNFINISHED, SecuredLockState.of(status(s), SecuredLockState.Wipe.UNFINISHED, group));
            }
        }
    }

    @Test
    public void everyWipeStateHasACover() {
        // The core's state as the screens read it, start heard just now: no state leaves a screen with content.
        assertEquals(Cover.ERASING, SecuredLockState.of(null, SecuredLockState.wipeOf(WipeState.RUNNING, NOW, true, NOW), false));
        assertEquals(Cover.ERASING_LONG, SecuredLockState.of(null, SecuredLockState.wipeOf(WipeState.RUNNING, NOW, true, NOW + SecuredLockState.WIPE_SLOW_MS), false));
        assertEquals(Cover.UNFINISHED, SecuredLockState.of(null, SecuredLockState.wipeOf(WipeState.UNFINISHED, 0, true, NOW), false));
        assertEquals(Cover.NONE, SecuredLockState.of(null, SecuredLockState.wipeOf(WipeState.IDLE, 0, true, NOW), false));
    }

    @Test
    public void aWipeCoversThenTurnsIntoTheFirstRunPage() {
        for (LockState s : LockState.values()) {
            assertEquals(s.name(), Cover.ERASING, SecuredLockState.of(status(s), SecuredLockState.Wipe.RUNNING, true));
            assertEquals(s.name(), Cover.ERASING_LONG, SecuredLockState.of(status(s), SecuredLockState.Wipe.SLOW, true));
        }
        assertEquals(Cover.ERASING_LONG, SecuredLockState.of(null, SecuredLockState.Wipe.SLOW, false));
        assertTrue(Cover.ERASING_LONG.covers());
        assertFalse(Cover.ERASING_LONG.hasField());
    }

    @Test
    public void afterAWipeALockThatCannotBeReadIsNotShownInTheSameSession() {
        assertEquals(Cover.NONE, SecuredLockState.of(status(LockState.BROKEN), SecuredLockState.Wipe.AFTER, false));
        assertEquals(Cover.GROUP_PASSWORD, SecuredLockState.of(status(LockState.BROKEN), SecuredLockState.Wipe.AFTER, true));
        // A passcode set after the wipe still locks; with no wipe BROKEN is BROKEN.
        assertEquals(Cover.PASSCODE, SecuredLockState.of(status(LockState.LOCKED), SecuredLockState.Wipe.AFTER, false));
        assertEquals(Cover.BROKEN, SecuredLockState.of(status(LockState.BROKEN), SecuredLockState.Wipe.NONE, false));
        for (LockState s : new LockState[]{LockState.OFF, LockState.UNLOCKED}) {
            assertEquals(s.name(), Cover.NONE, SecuredLockState.of(status(s), SecuredLockState.Wipe.AFTER, false));
        }
    }

    @Test
    public void theBooleanTableIsTheWipeTableWithRunningOrNone() {
        for (LockState s : LockState.values()) {
            for (boolean group : new boolean[]{false, true}) {
                assertEquals(SecuredLockState.of(status(s), SecuredLockState.Wipe.RUNNING, group), SecuredLockState.of(status(s), true, group));
                assertEquals(SecuredLockState.of(status(s), SecuredLockState.Wipe.NONE, group), SecuredLockState.of(status(s), false, group));
            }
        }
    }

    // ---- the group's "password to open" ----------------------------------------------------------------------------

    private static ChatSummary group(boolean openPassword, boolean contentLocked) {
        return group(openPassword, contentLocked, MemberRole.MEMBER);
    }

    private static ChatSummary group(boolean openPassword, boolean contentLocked, MemberRole role) {
        return new ChatSummary(SecuredEngineKt.GROUP_CHAT_ID_BASE + 1, "Team", null, 1000L, 0, false, true, false, null,
                false, false, false, null, ChatKind.GROUP, 3, role, true, null, false, null, false, null, false,
                null, false, openPassword, contentLocked);
    }

    @Test
    public void theOwnerIsNeverToldToAskTheOwner() {
        // The owner's phone is asked for the password to open like every member's: the cover's last line differs.
        assertTrue(SecuredLockState.ownsGroup(group(true, true, MemberRole.OWNER)));
        assertTrue(SecuredLockState.groupLocked(group(true, true, MemberRole.OWNER)));
        for (MemberRole r : MemberRole.values()) {
            assertEquals(r.name(), r == MemberRole.OWNER, SecuredLockState.ownsGroup(group(true, true, r)));
        }
        assertFalse("not found", SecuredLockState.ownsGroup(null));
        assertFalse("no role (an invitation)", SecuredLockState.ownsGroup(group(true, true, null)));
    }

    @Test
    public void theGroupCoverFollowsTheTable() {
        // No passcode (or none in this build), no wipe: the group's own lock decides.
        for (LockStatus s : new LockStatus[]{null, status(LockState.OFF), status(LockState.UNLOCKED)}) {
            final String at = s == null ? "null" : s.getState().name();
            assertEquals(at, Cover.GROUP_PASSWORD, SecuredLockState.of(s, false, true));
            assertEquals(at, Cover.NONE, SecuredLockState.of(s, false, false));
        }
    }

    @Test
    public void thePasscodeAndAWipeWinOverTheGroup() {
        assertEquals(Cover.PASSCODE, SecuredLockState.of(status(LockState.LOCKED), false, true));
        assertEquals(Cover.BROKEN, SecuredLockState.of(status(LockState.BROKEN), false, true));
        assertEquals(Cover.ERASING, SecuredLockState.of(null, true, true));
        for (LockState s : LockState.values()) {
            assertEquals(s.name(), Cover.ERASING, SecuredLockState.of(status(s), true, true));
        }
    }

    @Test
    public void theTwoArgumentTableIsTheTableWithNoGroup() {
        for (LockState s : LockState.values()) {
            for (boolean wiping : new boolean[]{false, true}) {
                assertEquals(SecuredLockState.of(status(s), wiping), SecuredLockState.of(status(s), wiping, false));
            }
        }
        assertEquals(SecuredLockState.of(null, false), SecuredLockState.of(null, false, false));
    }

    @Test
    public void aGroupIsLockedOnlyWithItsPasswordToOpenWithheld() {
        assertFalse("not found", SecuredLockState.groupLocked(null));
        assertFalse("no password to open", SecuredLockState.groupLocked(group(false, false)));
        assertFalse("opened in this session", SecuredLockState.groupLocked(group(true, false)));
        assertTrue(SecuredLockState.groupLocked(group(true, true)));
        // contentLocked alone is the passcode's (not yet republished after it opened): never the group's lock.
        assertFalse(SecuredLockState.groupLocked(group(false, true)));
    }

    // ---- entry after a try ----------------------------------------------------------------------------------------

    @Test
    public void openedOpensAndWipedFollowsTheWipe() {
        assertEquals(Entry.Kind.OPEN, SecuredLockState.entryOf(LockAnswer.OPENED, NOW).kind);
        assertEquals(Entry.Kind.WIPED, SecuredLockState.entryOf(LockAnswer.WIPED, NOW).kind);
        assertFalse(SecuredLockState.entryOf(LockAnswer.WIPED, NOW).wrong());
        assertFalse(SecuredLockState.entryOf(LockAnswer.WIPED, NOW).waits());
    }

    @Test
    public void wrongWithAndWithoutAWait() {
        final Entry plain = SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WRONG), NOW);
        assertEquals(Entry.Kind.WRONG, plain.kind);
        assertTrue(plain.wrong());
        assertFalse(plain.waits());

        final Entry waiting = SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WRONG, NOW + 30_000), NOW);
        assertEquals(Entry.Kind.WRONG_THEN_WAIT, waiting.kind);
        assertEquals(NOW + 30_000, waiting.untilMs);
        assertTrue(waiting.wrong());
        assertTrue(waiting.waits());

        // A wait that already ended (the lock's clock and the phone's differ) is just wrong.
        assertEquals(Entry.Kind.WRONG, SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WRONG, NOW), NOW).kind);
        assertEquals(Entry.Kind.WRONG, SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WRONG, NOW - 5), NOW).kind);
    }

    @Test
    public void waitAlwaysHoldsTheButton() {
        final Entry known = SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WAIT, NOW + 60_000), NOW);
        assertEquals(Entry.Kind.WAIT, known.kind);
        assertEquals(NOW + 60_000, known.untilMs);
        assertFalse(known.wrong());
        assertTrue(known.waits());
        // No end the phone can show: at least a second, never zero (a tap loop cannot spin).
        assertEquals(NOW + SecuredLockState.MIN_WAIT_MS, SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WAIT), NOW).untilMs);
        assertEquals(NOW + SecuredLockState.MIN_WAIT_MS, SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WAIT, NOW - 1), NOW).untilMs);
    }

    @Test
    public void noAnswerIsWrongNeverOpen() {
        assertEquals(Entry.Kind.WRONG, SecuredLockState.entryOf(null, NOW).kind);
    }

    @Test
    public void everyResultHasARow() {
        for (LockAnswer.Result r : LockAnswer.Result.values()) {
            final Entry e = SecuredLockState.entryOf(new LockAnswer(r), NOW);
            final Entry.Kind expected = r == LockAnswer.Result.OPENED ? Entry.Kind.OPEN
                    : r == LockAnswer.Result.WIPED ? Entry.Kind.WIPED
                    : r == LockAnswer.Result.WAIT ? Entry.Kind.WAIT : Entry.Kind.WRONG;
            assertEquals(r.name(), expected, e.kind);
        }
    }

    // ---- refusal and the running wait -----------------------------------------------------------------------------

    @Test
    public void aRefusalWaitsOnlyWhileTheStatusSaysSo() {
        assertEquals(Entry.Kind.WRONG, SecuredLockState.refusal(null, NOW).kind);
        assertEquals(Entry.Kind.WRONG, SecuredLockState.refusal(status(LockState.UNLOCKED), NOW).kind);
        final LockStatus waiting = new LockStatus(LockState.UNLOCKED, false, 60, NOW + 5_000);
        final Entry e = SecuredLockState.refusal(waiting, NOW);
        assertEquals(Entry.Kind.WRONG_THEN_WAIT, e.kind);
        assertEquals(NOW + 5_000, e.untilMs);
        assertEquals(Entry.Kind.WRONG, SecuredLockState.refusal(new LockStatus(LockState.UNLOCKED, false, 60, NOW), NOW).kind);
    }

    @Test
    public void waitFromTheStatus() {
        assertEquals(0, SecuredLockState.waitFrom(null, NOW));
        assertEquals(0, SecuredLockState.waitFrom(status(LockState.LOCKED), NOW));
        assertEquals(NOW + 1, SecuredLockState.waitFrom(new LockStatus(LockState.LOCKED, false, 60, NOW + 1), NOW));
        assertEquals(0, SecuredLockState.waitFrom(new LockStatus(LockState.LOCKED, false, 60, NOW), NOW));
    }

    // ---- rows -----------------------------------------------------------------------------------------------------

    @Test
    public void noLockInThisBuildShowsNoRow() {
        for (Row r : Row.values()) {
            assertFalse(r.name(), SecuredLockState.shows(r, null));
            assertFalse(r.name(), SecuredLockState.enabled(r, null));
        }
        assertFalse(SecuredLockState.passcodeOn(null));
        assertFalse(SecuredLockState.duressOn(null));
    }

    @Test
    public void everyRowForEveryState() {
        for (LockState state : LockState.values()) {
            for (boolean duress : new boolean[]{false, true}) {
                final LockStatus s = new LockStatus(state, duress);
                final boolean on = state != LockState.OFF;
                for (Row r : Row.values()) {
                    final boolean shown = r == Row.PASSCODE || (r == Row.LOCK_NOW ? state == LockState.UNLOCKED : on);
                    final boolean live = shown && (r == Row.PASSCODE
                            ? state == LockState.OFF || state == LockState.UNLOCKED
                            : state == LockState.UNLOCKED);
                    final String at = state + " " + duress + " " + r;
                    assertEquals(at, shown, SecuredLockState.shows(r, s));
                    assertEquals(at, live, SecuredLockState.enabled(r, s));
                }
                assertEquals(state.name(), on, SecuredLockState.passcodeOn(s));
                assertEquals(state + " " + duress, on && duress, SecuredLockState.duressOn(s));
            }
        }
    }

    @Test
    public void aDuressCodeNeedsAPasscode() {
        // A stale flag with the passcode off never shows "Duress code: On" or the row.
        final LockStatus off = new LockStatus(LockState.OFF, true);
        assertFalse(SecuredLockState.duressOn(off));
        assertFalse(SecuredLockState.shows(Row.DURESS, off));
    }

    @Test
    public void lockAfterChoices() {
        for (int i = 0; i < SecuredLock.LOCK_AFTER_CHOICES.size(); i++) {
            assertEquals(i, SecuredLockState.lockAfterChoice(SecuredLock.LOCK_AFTER_CHOICES.get(i)));
        }
        assertEquals(-1, SecuredLockState.lockAfterChoice(17));
        assertTrue(SecuredLockState.lockAfterChoice(SecuredLock.LOCK_AFTER_DEFAULT) >= 0);
    }

    @Test
    public void lockAfterLabelsComeFromTheValueNotItsIndex() {
        for (int seconds : SecuredLock.LOCK_AFTER_CHOICES) {
            assertEquals(seconds + "s", (seconds + 59) / 60, SecuredLockState.lockAfterMinutes(seconds));
        }
        assertEquals("at once", 0, SecuredLockState.lockAfterMinutes(0));
        assertEquals(1, SecuredLockState.lockAfterMinutes(60));
        assertEquals(5, SecuredLockState.lockAfterMinutes(300));
        // A value the screen does not offer shows as the default.
        assertEquals(SecuredLockState.lockAfterMinutes(SecuredLock.LOCK_AFTER_DEFAULT), SecuredLockState.lockAfterMinutes(17));
    }

    // ---- the code field -------------------------------------------------------------------------------------------

    @Test
    public void theButtonTakesATapDuringAWaitSoTheDuressCodeStillWorks() {
        final SecuredLockState.Field waiting = SecuredLockState.Field.WAITING;
        assertTrue(SecuredLockState.buttonLive(waiting, 4, 1, NOW, 0));
        assertTrue(SecuredLockState.buttonLive(SecuredLockState.Field.IDLE, 4, 1, NOW, 0));
        assertFalse("the lock is asked", SecuredLockState.buttonLive(SecuredLockState.Field.BUSY, 4, 1, NOW, 0));
        assertFalse("nothing typed", SecuredLockState.buttonLive(waiting, 0, 1, NOW, 0));
        assertFalse("too short", SecuredLockState.buttonLive(SecuredLockState.Field.IDLE, 3, 4, NOW, 0));
        assertFalse("a zero minimum still needs a character", SecuredLockState.buttonLive(SecuredLockState.Field.IDLE, 0, 0, NOW, 0));
    }

    @Test
    public void afterEachAnswerTheButtonIsHeldSoTapsCannotSpin() {
        final long held = NOW + SecuredLockState.MIN_WAIT_MS;
        for (SecuredLockState.Field f : new SecuredLockState.Field[]{SecuredLockState.Field.IDLE, SecuredLockState.Field.WAITING}) {
            assertFalse(f.name(), SecuredLockState.buttonLive(f, 4, 1, NOW, held));
            assertFalse(f.name(), SecuredLockState.buttonLive(f, 4, 1, held - 1, held));
            assertTrue(f.name(), SecuredLockState.buttonLive(f, 4, 1, held, held));
        }
    }

    @Test
    public void afterAnAnswerTheFieldWaitsOnlyWhileAWaitRuns() {
        assertEquals(SecuredLockState.Field.WAITING, SecuredLockState.afterBusy(NOW + 1, NOW));
        assertEquals(SecuredLockState.Field.IDLE, SecuredLockState.afterBusy(NOW, NOW));
        assertEquals(SecuredLockState.Field.IDLE, SecuredLockState.afterBusy(0, NOW));
    }

    @Test
    public void aWaitAnswerNeverShortensTheCountdown() {
        // A WAIT with no end the phone can show is now + MIN_WAIT_MS: the 5 minutes that run stay.
        final Entry shortWait = SecuredLockState.entryOf(new LockAnswer(LockAnswer.Result.WAIT), NOW);
        assertEquals(NOW + 300_000, SecuredLockState.longerWait(NOW + 300_000, shortWait.untilMs, NOW));
        assertEquals(NOW + 60_000, SecuredLockState.longerWait(NOW + 30_000, NOW + 60_000, NOW));
        assertEquals("nothing runs", NOW + 30_000, SecuredLockState.longerWait(0, NOW + 30_000, NOW));
        assertEquals("an ended wait is no wait", NOW + 30_000, SecuredLockState.longerWait(NOW - 1, NOW + 30_000, NOW));
        assertEquals(0, SecuredLockState.longerWait(NOW, NOW - 5, NOW));
        // A WAIT is never "wrong": the field says nothing of its own.
        assertFalse(shortWait.wrong());
    }

    @Test
    public void aHardwareEnterSubmitsOnceOnItsUp() {
        final SecuredLockState.EnterKey pass = SecuredLockState.EnterKey.PASS;
        final SecuredLockState.EnterKey consume = SecuredLockState.EnterKey.CONSUME;
        final SecuredLockState.EnterKey submit = SecuredLockState.EnterKey.SUBMIT;
        assertEquals("other keys are the field's", pass, SecuredLockState.enterKey(false, true, false, false));
        assertEquals(pass, SecuredLockState.enterKey(false, false, false, true));
        // A press: the down (and every repeat of a held key) is only taken, the up submits.
        assertEquals(consume, SecuredLockState.enterKey(true, true, false, false));
        assertEquals("a repeat", consume, SecuredLockState.enterKey(true, true, false, true));
        assertEquals(submit, SecuredLockState.enterKey(true, false, false, true));
        // The up of an Enter whose down ended the step before lands on the new field: taken, nothing moves.
        assertEquals(consume, SecuredLockState.enterKey(true, false, false, false));
        assertEquals("canceled", consume, SecuredLockState.enterKey(true, false, true, true));
    }

    // ---- the cover mask -------------------------------------------------------------------------------------------

    @Test
    public void theMaskListensOnlyWhileOnAndAttached() {
        assertTrue(SecuredLockState.maskListens(true, true));
        assertFalse("detached: a temporary observer it could not reach again", SecuredLockState.maskListens(true, false));
        assertFalse(SecuredLockState.maskListens(false, true));
        assertFalse(SecuredLockState.maskListens(false, false));
    }

    // ---- new codes ------------------------------------------------------------------------------------------------

    @Test
    public void newCodeRules() {
        assertEquals(NewCode.TOO_SHORT, SecuredLockState.checkNew(null, null));
        assertEquals(NewCode.TOO_SHORT, SecuredLockState.checkNew("abc".toCharArray(), "abc".toCharArray()));
        assertEquals(NewCode.OK, SecuredLockState.checkNew("abcd".toCharArray(), "abcd".toCharArray()));
        assertEquals(NewCode.MISMATCH, SecuredLockState.checkNew("abcd".toCharArray(), "abce".toCharArray()));
        assertEquals(NewCode.MISMATCH, SecuredLockState.checkNew("abcd".toCharArray(), null));
        assertEquals(NewCode.OK, SecuredLockState.checkNew("Ab1 d".toCharArray(), "Ab1 d".toCharArray()));
    }
}
