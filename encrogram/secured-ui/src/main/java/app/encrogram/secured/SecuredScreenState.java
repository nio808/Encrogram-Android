package app.encrogram.secured;

import app.encrogram.core.api.EngineState;
import app.encrogram.core.api.PlanState;
import app.encrogram.core.api.PlanStatus;
import app.encrogram.core.api.SecuredError;

/**
 * Which screen the Secured page shows now, as one table: (engine usable, engine state, failure kind, plan, has a
 * profile, the passcode's cover) -> {@link Screen}. {@link SecuredDialogsActivity#updateMode} calls {@link #of} and
 * nothing else decides.
 * <pre>
 * a wipe ended with something left (cover UNFINISHED) .. PASSCODE (that cover's page: "Secured isn't ready", "Try
 *                                                        again"), whatever the engine says: it makes and restores no
 *                                                        profile until the wipe is done, so set-up would only fail
 * a wipe has run 30 s with no end (cover ERASING_LONG) ... the first-run page a finished wipe shows ({@link #firstRun}):
 *                                                        PROFILE, or LOCKED in a build with the paid gate, whatever
 *                                                        the engine says (it may be stopped); the wipe still ends by
 *                                                        itself, IDLE, or UNFINISHED (the row above)
 * engine missing or threw ............................. FAILED
 * NOT_STARTED, STARTING ............................... STARTING
 * FAILED + failure KEY_LOST ........................... KEY_LOST;  any other FAILED ... FAILED
 * NEEDS_PROFILE ....................................... PROFILE
 * NEEDS_PLAN (never FAILED) ........................... has a profile ? LOCKED_WITH_CHATS : LOCKED
 * RUNNING, plan unlocked or no gate ................... LIST
 * RUNNING, plan says locked ........................... as NEEDS_PLAN (the engine is about to follow)
 * then: LIST, LOCKED_WITH_CHATS or PROFILE while the passcode or a wipe covers Secured ... PASSCODE
 * </pre>
 * The one cell that looks odd: engine NEEDS_PLAN while the plan already says unlocked (the moment after a code
 * worked, before the engine restarts). The engine decides, so it stays locked until the engine leaves NEEDS_PLAN; the
 * code field shows "Unlocking" meanwhile.
 * <p>
 * The passcode (owner, 7 December 2026): nothing of Secured shows before it, so its cover wins over the list, the
 * locked list and set-up. It never wins over STARTING, FAILED or KEY_LOST (no content, and they must stay reachable),
 * nor over the plan's own lock screen with no profile (LOCKED: no content either); only an unfinished wipe's cover
 * does (its button is the one way on). A waiting link or notification tap
 * is kept through PASSCODE ({@link #pendingLinkReady}, {@link #pendingChatReady}). Pure Java: no Android, no Telegram.
 */
final class SecuredScreenState {

    enum Screen {
        STARTING, FAILED, KEY_LOST, PROFILE, LOCKED, LOCKED_WITH_CHATS, LIST,
        /**
         * The passcode's (or a running or unfinished wipe's) cover, {@link SecuredLockView}. Not the plan's lock:
         * {@link #isLocked} is false.
         */
        PASSCODE;

        /** The chat list is drawn (while locked it is only the list: a chat's messages open after a code is entered). */
        boolean showsList() {
            return this == LIST || this == LOCKED_WITH_CHATS;
        }

        /**
         * The new-chat button shows: only on the unlocked list (read-only while the plan locks it). The button floats
         * above its siblings (translationZ), so on PASSCODE (the passcode, a lock that can't be read, a wipe) it must be
         * gone, never merely under the cover.
         */
        boolean showsNewChat() {
            return this == LIST;
        }

        boolean isLocked() {
            return this == LOCKED || this == LOCKED_WITH_CHATS;
        }

        /** The empty-list hint ("Invite someone..., or connect with a link") is allowed: only on the unlocked list. */
        boolean showsEmptyHint() {
            return this == LIST;
        }

        boolean isFailure() {
            return this == FAILED || this == KEY_LOST;
        }

        /**
         * The Settings door (⋮ menu) is offered: the list and the locked list. Not the lock screen with no profile:
         * Settings would show Name, Photo, Backup and Delete for a profile that does not exist.
         */
        boolean hasMenu() {
            return this == LIST || this == LOCKED_WITH_CHATS;
        }

        /** A text field is on screen, so the window resizes for the keyboard (PASSCODE: the passcode field). */
        boolean hasField() {
            return this == PROFILE || this == LOCKED || this == PASSCODE;
        }
    }

    private SecuredScreenState() {}

    /**
     * Whether a tapped invite link that is waiting may open now. The list: yes. The locked list (a profile exists): yes,
     * the code sheet is the right thing and the link goes on after it. The plain lock screen (no profile): no, it
     * already has a code field, and after the code the phone still needs a profile, so the link keeps waiting through
     * PROFILE until the list. Every other screen: no.
     */
    static boolean pendingLinkReady(Screen screen) {
        return screen == Screen.LIST || screen == Screen.LOCKED_WITH_CHATS;
    }

    /**
     * Whether a tapped Secured notification may open its chat now. Not while the passcode (or a wipe) covers Secured: the
     * chat id waits in memory and opens once the cover goes, as it would have from the list. Decided from the cover alone
     * (not the page's screen), so the tabs host can ask before the Secured page has a view.
     */
    static boolean pendingChatReady(SecuredLockState.Cover cover) {
        return cover == null || !cover.covers();
    }

    /** No passcode in the picture: the table as it was before the lock. */
    static Screen of(boolean engineUsable, EngineState state, SecuredError.Kind failureKind, PlanStatus plan, boolean hasProfile) {
        return of(engineUsable, state, failureKind, plan, hasProfile, SecuredLockState.Cover.NONE);
    }

    /**
     * @param engineUsable false when no engine could be made or a call on it threw (the page shows FAILED, never lets it reach Telegram).
     * @param state the engine's state (ignored when [engineUsable] is false).
     * @param failureKind the engine's failure kind while [state] is FAILED, else null.
     * @param plan the plan as known now; null means no gate.
     * @param hasProfile whether a Secured profile exists (the engine answers this while locked).
     * @param cover the passcode's cover now ({@link SecuredLockState#of}); null counts as NONE.
     */
    static Screen of(boolean engineUsable, EngineState state, SecuredError.Kind failureKind, PlanStatus plan, boolean hasProfile,
                     SecuredLockState.Cover cover) {
        if (cover == SecuredLockState.Cover.UNFINISHED) return Screen.PASSCODE;
        if (cover == SecuredLockState.Cover.ERASING_LONG) return firstRun(plan);
        if (!engineUsable) return Screen.FAILED;
        if (state == null) return Screen.STARTING;
        final Screen settled;
        switch (state) {
            case NEEDS_PLAN:
                settled = locked(hasProfile);
                break;
            case NEEDS_PROFILE:
                settled = Screen.PROFILE;
                break;
            case RUNNING:
                settled = plan != null && !plan.getUnlocked() ? locked(hasProfile) : Screen.LIST;
                break;
            case FAILED:
                return failureKind == SecuredError.Kind.KEY_LOST ? Screen.KEY_LOST : Screen.FAILED;
            default:
                return Screen.STARTING;
        }
        final boolean showsSecured = settled == Screen.LIST || settled == Screen.LOCKED_WITH_CHATS || settled == Screen.PROFILE;
        return showsSecured && cover != null && cover.covers() ? Screen.PASSCODE : settled;
    }

    /**
     * After Delete or Reset: true when this phone holds no Secured profile any more. An unlocked engine then waits in
     * NEEDS_PROFILE; a locked one stays in NEEDS_PLAN, where only the missing profile tells a finished run from a stopped one.
     */
    static boolean wiped(EngineState state, boolean hasProfile) {
        return state == EngineState.NEEDS_PROFILE || (state == EngineState.NEEDS_PLAN && !hasProfile);
    }

    private static Screen locked(boolean hasProfile) {
        return hasProfile ? Screen.LOCKED_WITH_CHATS : Screen.LOCKED;
    }

    /**
     * The page of a phone with no Secured profile, as after a first install: set-up, or the plan's lock page in a build
     * with the paid gate (such a build never reports NOT_REQUIRED). Null: no gate.
     */
    static Screen firstRun(PlanStatus plan) {
        return plan == null || plan.getState() == PlanState.NOT_REQUIRED ? Screen.PROFILE : Screen.LOCKED;
    }

    /** The one notice row on top of the list (and the same sentence on the chat's bottom bar). */
    enum Banner { NONE, GRACE, ENDED, NEEDS_PLAN, UNLOCKING }

    /**
     * What a locked screen says, from the plan alone: ended, needs a plan, or "Unlocking" while the plan already says
     * unlocked and the engine is catching up (the moment after a code worked). The list and the chat both call this.
     */
    static Banner lockedNotice(PlanStatus plan) {
        if (plan == null || plan.getUnlocked()) return Banner.UNLOCKING;
        return plan.getState() == PlanState.EXPIRED ? Banner.ENDED : Banner.NEEDS_PLAN;
    }

    /**
     * GRACE: the plan has ended but still works (list shown, dismissible for the session). ENDED and NEEDS_PLAN: the
     * list is locked (not dismissible). UNLOCKING: the plan is unlocked, the engine is catching up.
     */
    static Banner bannerOf(Screen screen, PlanStatus plan, boolean graceDismissed) {
        if (screen == Screen.LOCKED_WITH_CHATS) {
            return plan == null ? Banner.NONE : lockedNotice(plan);
        }
        if (screen == Screen.LIST && plan != null && plan.getState() == PlanState.GRACE && !graceDismissed) return Banner.GRACE;
        return Banner.NONE;
    }
}
