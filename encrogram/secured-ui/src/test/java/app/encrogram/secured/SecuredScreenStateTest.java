package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import app.encrogram.core.api.EngineState;
import app.encrogram.core.api.PlanState;
import app.encrogram.core.api.PlanStatus;
import app.encrogram.core.api.SecuredError;
import app.encrogram.secured.SecuredScreenState.Banner;
import app.encrogram.secured.SecuredScreenState.Screen;

/** The page's screen table: every input combination, the rules that must hold, and the old states unchanged. */
public class SecuredScreenStateTest {

    private static final SecuredError.Kind[] KINDS = {null, SecuredError.Kind.KEY_LOST, SecuredError.Kind.ENGINE};

    private static PlanStatus[] plans() {
        return new PlanStatus[]{null, PlanStatus.NOT_REQUIRED, PlanStatus.NO_PLAN,
                new PlanStatus(PlanState.ACTIVE), new PlanStatus(PlanState.GRACE), new PlanStatus(PlanState.EXPIRED)};
    }

    private static boolean unlocked(PlanStatus p) {
        return p == null || p.getUnlocked();
    }

    @Test
    public void everyCombinationFollowsTheTable() {
        for (boolean usable : new boolean[]{false, true}) {
            for (EngineState s : EngineState.values()) {
                for (SecuredError.Kind k : KINDS) {
                    for (PlanStatus p : plans()) {
                        for (boolean profile : new boolean[]{false, true}) {
                            final Screen got = SecuredScreenState.of(usable, s, k, p, profile);
                            final String at = usable + " " + s + " " + k + " " + (p == null ? "null" : p.getState()) + " " + profile;
                            assertEquals(at, expected(usable, s, k, p, profile), got);
                        }
                    }
                }
            }
        }
    }

    /** Written out independently of the implementation's switch. */
    private static Screen expected(boolean usable, EngineState s, SecuredError.Kind k, PlanStatus p, boolean profile) {
        if (!usable) return Screen.FAILED;
        if (s == EngineState.NEEDS_PLAN || (s == EngineState.RUNNING && !unlocked(p))) {
            return profile ? Screen.LOCKED_WITH_CHATS : Screen.LOCKED;
        }
        if (s == EngineState.RUNNING) return Screen.LIST;
        if (s == EngineState.NEEDS_PROFILE) return Screen.PROFILE;
        if (s == EngineState.FAILED) return k == SecuredError.Kind.KEY_LOST ? Screen.KEY_LOST : Screen.FAILED;
        return Screen.STARTING;   // NOT_STARTED, STARTING
    }

    @Test
    public void needsPlanIsNeverAFailure() {
        for (SecuredError.Kind k : KINDS) {
            for (PlanStatus p : plans()) {
                assertEquals(Screen.LOCKED, SecuredScreenState.of(true, EngineState.NEEDS_PLAN, k, p, false));
                assertEquals(Screen.LOCKED_WITH_CHATS, SecuredScreenState.of(true, EngineState.NEEDS_PLAN, k, p, true));
            }
        }
    }

    @Test
    public void theMomentAfterACodeWorksStaysLockedUntilTheEngineMoves() {
        final PlanStatus active = new PlanStatus(PlanState.ACTIVE);
        assertEquals(Screen.LOCKED, SecuredScreenState.of(true, EngineState.NEEDS_PLAN, null, active, false));
        assertEquals(Screen.LOCKED_WITH_CHATS, SecuredScreenState.of(true, EngineState.NEEDS_PLAN, null, active, true));
        // and the engine has moved on: back to the old screens
        assertEquals(Screen.PROFILE, SecuredScreenState.of(true, EngineState.NEEDS_PROFILE, null, active, false));
        assertEquals(Screen.LIST, SecuredScreenState.of(true, EngineState.RUNNING, null, active, true));
    }

    @Test
    public void aRunningEngineLocksAsSoonAsThePlanSaysLocked() {
        assertEquals(Screen.LOCKED_WITH_CHATS, SecuredScreenState.of(true, EngineState.RUNNING, null, PlanStatus.NO_PLAN, true));
        assertEquals(Screen.LOCKED_WITH_CHATS, SecuredScreenState.of(true, EngineState.RUNNING, null, new PlanStatus(PlanState.EXPIRED), true));
        assertEquals(Screen.LIST, SecuredScreenState.of(true, EngineState.RUNNING, null, new PlanStatus(PlanState.GRACE), true));
    }

    @Test
    public void builds_with_no_gate_behave_as_before() {
        for (PlanStatus p : new PlanStatus[]{null, PlanStatus.NOT_REQUIRED}) {
            assertEquals(Screen.STARTING, SecuredScreenState.of(true, EngineState.NOT_STARTED, null, p, false));
            assertEquals(Screen.STARTING, SecuredScreenState.of(true, EngineState.STARTING, null, p, false));
            assertEquals(Screen.PROFILE, SecuredScreenState.of(true, EngineState.NEEDS_PROFILE, null, p, false));
            assertEquals(Screen.LIST, SecuredScreenState.of(true, EngineState.RUNNING, null, p, true));
            assertEquals(Screen.FAILED, SecuredScreenState.of(true, EngineState.FAILED, SecuredError.Kind.ENGINE, p, false));
            assertEquals(Screen.KEY_LOST, SecuredScreenState.of(true, EngineState.FAILED, SecuredError.Kind.KEY_LOST, p, false));
            assertEquals(Screen.FAILED, SecuredScreenState.of(false, EngineState.RUNNING, null, p, true));
        }
    }

    @Test
    public void screenFlags() {
        assertTrue(Screen.LIST.showsList());
        assertTrue(Screen.LOCKED_WITH_CHATS.showsList());
        assertFalse(Screen.LOCKED.showsList());
        assertTrue(Screen.LIST.hasMenu());
        assertFalse("no profile: Settings would show a profile that does not exist", Screen.LOCKED.hasMenu());
        assertTrue(Screen.LOCKED_WITH_CHATS.hasMenu());
        assertFalse(Screen.STARTING.hasMenu());
        assertFalse(Screen.KEY_LOST.hasMenu());
        assertFalse(Screen.PROFILE.hasMenu());
        assertFalse(Screen.FAILED.hasMenu());
        for (Screen s : Screen.values()) assertEquals(s.name(), s == Screen.LIST, s.showsEmptyHint());
        for (Screen s : Screen.values()) assertEquals(s.name(), s == Screen.LOCKED || s == Screen.LOCKED_WITH_CHATS, s.isLocked());
        assertFalse(Screen.LOCKED_WITH_CHATS.hasField());
        assertTrue(Screen.LOCKED.hasField());
        assertTrue(Screen.PROFILE.hasField());
        assertFalse(Screen.LIST.hasField());
        for (Screen s : Screen.values()) assertFalse(s.name(), s.isLocked() && s.isFailure());
    }

    @Test
    public void bannerRules() {
        final PlanStatus grace = new PlanStatus(PlanState.GRACE);
        assertEquals(Banner.GRACE, SecuredScreenState.bannerOf(Screen.LIST, grace, false));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.LIST, grace, true));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.LIST, new PlanStatus(PlanState.ACTIVE), false));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.LIST, null, false));
        assertEquals(Banner.ENDED, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, new PlanStatus(PlanState.EXPIRED), false));
        assertEquals(Banner.ENDED, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, new PlanStatus(PlanState.EXPIRED), true));   // never dismissible
        assertEquals(Banner.NEEDS_PLAN, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, PlanStatus.NO_PLAN, false));
        // the engine is catching up after a code worked: the list says so (the chat's bar asks the same function)
        assertEquals(Banner.UNLOCKING, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, new PlanStatus(PlanState.ACTIVE), false));
        assertEquals(Banner.UNLOCKING, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, new PlanStatus(PlanState.GRACE), true));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, null, false));
        assertEquals(Banner.UNLOCKING, SecuredScreenState.bannerOf(Screen.LOCKED_WITH_CHATS, PlanStatus.NOT_REQUIRED, false));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.LIST, new PlanStatus(PlanState.EXPIRED), false));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.LIST, PlanStatus.NO_PLAN, false));
        for (Screen s : new Screen[]{Screen.STARTING, Screen.FAILED, Screen.KEY_LOST, Screen.PROFILE, Screen.LOCKED}) {
            assertEquals(s.name(), Banner.NONE, SecuredScreenState.bannerOf(s, grace, false));
        }
    }

    @Test
    public void wipedMeansNoProfileLeftWhetherOrNotSecuredIsLocked() {
        assertTrue(SecuredScreenState.wiped(EngineState.NEEDS_PROFILE, false));
        assertTrue(SecuredScreenState.wiped(EngineState.NEEDS_PLAN, false));
        assertFalse("locked with the profile still there: the delete stopped", SecuredScreenState.wiped(EngineState.NEEDS_PLAN, true));
        assertFalse(SecuredScreenState.wiped(EngineState.RUNNING, true));
        assertFalse(SecuredScreenState.wiped(EngineState.FAILED, false));
        assertFalse(SecuredScreenState.wiped(EngineState.NOT_STARTED, false));
        assertFalse(SecuredScreenState.wiped(EngineState.STARTING, false));
    }

    @Test
    public void lockedNoticeIsOneDecisionForTheListAndTheChat() {
        assertEquals(Banner.ENDED, SecuredScreenState.lockedNotice(new PlanStatus(PlanState.EXPIRED)));
        assertEquals(Banner.NEEDS_PLAN, SecuredScreenState.lockedNotice(PlanStatus.NO_PLAN));
        assertEquals(Banner.UNLOCKING, SecuredScreenState.lockedNotice(new PlanStatus(PlanState.ACTIVE)));
        assertEquals(Banner.UNLOCKING, SecuredScreenState.lockedNotice(PlanStatus.NOT_REQUIRED));
        assertEquals(Banner.UNLOCKING, SecuredScreenState.lockedNotice(null));
    }

    // ---- the passcode (owner, 7 December 2026) ---------------------------------------------------------------------

    private static final SecuredLockState.Cover[] COVERS = SecuredLockState.Cover.values();

    @Test
    public void everyCombinationWithTheLockFollowsTheTable() {
        for (boolean usable : new boolean[]{false, true}) {
            for (EngineState s : EngineState.values()) {
                for (SecuredError.Kind k : KINDS) {
                    for (PlanStatus p : plans()) {
                        for (boolean profile : new boolean[]{false, true}) {
                            final Screen without = expected(usable, s, k, p, profile);
                            for (SecuredLockState.Cover c : COVERS) {
                                final boolean covered = c.covers() && (without == Screen.LIST
                                        || without == Screen.LOCKED_WITH_CHATS || without == Screen.PROFILE);
                                final String at = usable + " " + s + " " + k + " " + (p == null ? "null" : p.getState()) + " " + profile + " " + c;
                                final Screen expected = c == SecuredLockState.Cover.UNFINISHED ? Screen.PASSCODE
                                        : c == SecuredLockState.Cover.ERASING_LONG ? firstRunOf(p)
                                        : covered ? Screen.PASSCODE : without;
                                assertEquals(at, expected, SecuredScreenState.of(usable, s, k, p, profile, c));
                            }
                            assertEquals("null cover is no cover", without, SecuredScreenState.of(usable, s, k, p, profile, null));
                        }
                    }
                }
            }
        }
    }

    @Test
    public void nothingOfSecuredShowsBeforeThePasscode() {
        for (SecuredLockState.Cover c : new SecuredLockState.Cover[]{SecuredLockState.Cover.PASSCODE, SecuredLockState.Cover.BROKEN, SecuredLockState.Cover.ERASING}) {
            assertEquals(c.name(), Screen.PASSCODE, SecuredScreenState.of(true, EngineState.RUNNING, null, null, true, c));
            assertEquals(c.name(), Screen.PASSCODE, SecuredScreenState.of(true, EngineState.NEEDS_PLAN, null, PlanStatus.NO_PLAN, true, c));
            assertEquals(c.name(), Screen.PASSCODE, SecuredScreenState.of(true, EngineState.NEEDS_PROFILE, null, null, false, c));
        }
    }

    /** Written out independently: no gate (null or NOT_REQUIRED) is set-up, any gated plan is the plan's lock page. */
    private static Screen firstRunOf(PlanStatus p) {
        return p == null || p.getState() == PlanState.NOT_REQUIRED ? Screen.PROFILE : Screen.LOCKED;
    }

    @Test
    public void aWipeThatRunsLongShowsTheFirstRunPageWhateverTheEngineSays() {
        for (boolean usable : new boolean[]{false, true}) {
            for (EngineState s : EngineState.values()) {
                for (PlanStatus p : plans()) {
                    for (boolean profile : new boolean[]{false, true}) {
                        final Screen got = SecuredScreenState.of(usable, s, SecuredError.Kind.ENGINE, p, profile, SecuredLockState.Cover.ERASING_LONG);
                        assertEquals(usable + " " + s + " " + p + " " + profile, firstRunOf(p), got);
                    }
                }
            }
        }
        assertEquals(Screen.PROFILE, SecuredScreenState.firstRun(null));
        assertEquals(Screen.PROFILE, SecuredScreenState.firstRun(PlanStatus.NOT_REQUIRED));
        assertEquals(Screen.LOCKED, SecuredScreenState.firstRun(PlanStatus.NO_PLAN));
        // A plan still held in memory while the wipe is stuck: the gated build's first-run page all the same.
        assertEquals(Screen.LOCKED, SecuredScreenState.firstRun(new PlanStatus(PlanState.ACTIVE)));
    }

    @Test
    public void anUnfinishedWipeShowsItsPageWhateverTheEngineSays() {
        // Set-up would only fail (no profile is made while the wipe is owed), and STARTING or FAILED would offer no way on.
        for (boolean usable : new boolean[]{false, true}) {
            for (EngineState s : EngineState.values()) {
                for (SecuredError.Kind k : KINDS) {
                    for (PlanStatus p : plans()) {
                        for (boolean profile : new boolean[]{false, true}) {
                            final Screen got = SecuredScreenState.of(usable, s, k, p, profile, SecuredLockState.Cover.UNFINISHED);
                            assertEquals(usable + " " + s + " " + k + " " + p + " " + profile, Screen.PASSCODE, got);
                        }
                    }
                }
            }
        }
        assertFalse(Screen.PASSCODE.showsNewChat());
        assertFalse("no Settings door", Screen.PASSCODE.hasMenu());
    }

    @Test
    public void theNewChatButtonShowsOnlyOnTheUnlockedList() {
        for (Screen s : Screen.values()) assertEquals(s.name(), s == Screen.LIST, s.showsNewChat());
        // PASSCODE, BROKEN and ERASING all take the list's place, and none of them shows the button (it floats above the cover).
        for (SecuredLockState.Cover c : new SecuredLockState.Cover[]{SecuredLockState.Cover.PASSCODE, SecuredLockState.Cover.BROKEN, SecuredLockState.Cover.ERASING}) {
            final Screen s = SecuredScreenState.of(true, EngineState.RUNNING, null, null, true, c);
            assertEquals(c.name(), Screen.PASSCODE, s);
            assertFalse(c.name(), s.showsNewChat());
        }
        assertFalse(SecuredScreenState.of(true, EngineState.RUNNING, null, null, true, SecuredLockState.Cover.ERASING_LONG).showsNewChat());
        assertTrue(SecuredScreenState.of(true, EngineState.RUNNING, null, null, true, SecuredLockState.Cover.NONE).showsNewChat());
    }

    @Test
    public void startingFailedAndKeyLostStayReachableUnderTheLock() {
        for (SecuredLockState.Cover c : COVERS) {
            if (c == SecuredLockState.Cover.ERASING_LONG) continue;   // an overdue wipe shows the first-run page (above)
            if (c == SecuredLockState.Cover.UNFINISHED) continue;     // an unfinished wipe's page wins everywhere (below)
            assertEquals(Screen.STARTING, SecuredScreenState.of(true, EngineState.NOT_STARTED, null, null, true, c));
            assertEquals(Screen.STARTING, SecuredScreenState.of(true, EngineState.STARTING, null, null, true, c));
            assertEquals(Screen.FAILED, SecuredScreenState.of(true, EngineState.FAILED, SecuredError.Kind.ENGINE, null, true, c));
            assertEquals(Screen.KEY_LOST, SecuredScreenState.of(true, EngineState.FAILED, SecuredError.Kind.KEY_LOST, null, true, c));
            assertEquals(Screen.FAILED, SecuredScreenState.of(false, EngineState.RUNNING, null, null, true, c));
            // The plan's own lock screen with no profile shows no content either: the passcode does not take its place.
            assertEquals(Screen.LOCKED, SecuredScreenState.of(true, EngineState.NEEDS_PLAN, null, PlanStatus.NO_PLAN, false, c));
        }
    }

    @Test
    public void theOldTableIsTheTableWithNoCover() {
        for (EngineState s : EngineState.values()) {
            for (PlanStatus p : plans()) {
                for (boolean profile : new boolean[]{false, true}) {
                    assertEquals(SecuredScreenState.of(true, s, null, p, profile),
                            SecuredScreenState.of(true, s, null, p, profile, SecuredLockState.Cover.NONE));
                }
            }
        }
    }

    @Test
    public void passcodeScreenFlags() {
        assertFalse(Screen.PASSCODE.showsList());
        assertFalse("not the plan's lock", Screen.PASSCODE.isLocked());
        assertFalse(Screen.PASSCODE.showsEmptyHint());
        assertFalse(Screen.PASSCODE.isFailure());
        assertFalse("no Settings door behind the passcode", Screen.PASSCODE.hasMenu());
        assertTrue(Screen.PASSCODE.hasField());
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.PASSCODE, new PlanStatus(PlanState.GRACE), false));
        assertEquals(Banner.NONE, SecuredScreenState.bannerOf(Screen.PASSCODE, PlanStatus.NO_PLAN, false));
    }

    @Test
    public void aWaitingLinkAndChatAreKeptThroughThePasscode() {
        assertFalse(SecuredScreenState.pendingLinkReady(Screen.PASSCODE));
        // after unlock the page is the list again, and the link opens exactly as before
        assertTrue(SecuredScreenState.pendingLinkReady(SecuredScreenState.of(true, EngineState.RUNNING, null, null, true, SecuredLockState.Cover.NONE)));
        for (SecuredLockState.Cover c : COVERS) {
            assertEquals(c.name(), !c.covers(), SecuredScreenState.pendingChatReady(c));
        }
        assertTrue("no lock in this build", SecuredScreenState.pendingChatReady(null));
    }

    /** A tapped invite link waits through set-up; only a list (locked or not) may open it. */
    @Test
    public void pendingLinkIsReadyOnlyOnTheListOrTheLockedList() {
        for (Screen s : Screen.values()) {
            final boolean expected = s == Screen.LIST || s == Screen.LOCKED_WITH_CHATS;
            assertEquals(s.name(), expected, SecuredScreenState.pendingLinkReady(s));
        }
        assertFalse("no profile: the code field is right there and the link must survive profile creation",
                SecuredScreenState.pendingLinkReady(Screen.LOCKED));
        assertFalse(SecuredScreenState.pendingLinkReady(Screen.PROFILE));
    }
}
