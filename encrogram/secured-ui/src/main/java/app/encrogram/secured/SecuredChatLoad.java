package app.encrogram.secured;

import app.encrogram.core.api.EngineState;
import app.encrogram.core.api.SecuredError;

/**
 * What a failed first load of a chat's messages means, as one small table, so the chat screen never keeps this in two
 * booleans: {@link #of} names the failure from the engine's error, {@link #tapAction} says what a tap on the notice
 * does, {@link #reloadOn} says when the screen loads again by itself. Pure Java: no Android, no Telegram.
 * <pre>
 * error kind NEEDS_PLAN (the core's "locked" read) .... LOCKED:  only the sentence; a tap opens the code sheet
 * error kind LOCKED (passcode or group lock) .......... COVERED: no notice at all; the lock's cover is the answer,
 *                                                       and the cover going away loads again ({@link SecuredLockCurtain})
 * any other error ..................................... RETRY:   sentence and "Tap to retry"; a tap loads again
 * When the lock's cover goes away ({@link #onUncover}), first match:
 *   the chat opened under the cover ..................... FIRST_LOAD: the chat loads as a fresh open does (the
 *                                                         unread count now, members, the saved draft, the first window
 *                                                         and its unread divider)
 *   a live event was dropped, a window is loaded .......... REOPEN: the stale window is dropped (no merge: a message
 *                                                         removed meanwhile must not come back), then the same load as
 *                                                         FIRST_LOAD, so what arrived under the cover gets the unread
 *                                                         divider and the reading position of a fresh open
 * Either way the chat is marked read as at a fresh open: after the unread count was read and the first page asked for.
 *   the last load was refused (COVERED) .................. LOAD: that load again (with no window yet, also after a
 *                                                         dropped event: the first load's own work, read fresh)
 *   otherwise ............................................ BLOCKS: only a block made meanwhile is caught up
 * </pre>
 * While the plan is locked the chat list is shown but a chat's messages are not served; they open again after a code
 * is entered. While the passcode is locked nothing is shown at all, and live events for the covered chat are dropped
 * rather than applied under the cover.
 */
final class SecuredChatLoad {

    enum Failure { NONE, RETRY, LOCKED, COVERED }

    enum Tap { NOTHING, RELOAD, CODE_SHEET }

    enum Uncover { FIRST_LOAD, REOPEN, LOAD, BLOCKS }

    /**
     * @param firstLoadWaits the chat opened under the cover and has read nothing yet.
     * @param eventsMissed a live message event for this chat arrived while covered and was dropped.
     * @param windowLoaded the first load finished (the chat shows a window of messages that can be replaced).
     * @param failure the last load's failure.
     */
    static Uncover onUncover(boolean firstLoadWaits, boolean eventsMissed, boolean windowLoaded, Failure failure) {
        if (firstLoadWaits) return Uncover.FIRST_LOAD;
        if (eventsMissed && windowLoaded) return Uncover.REOPEN;
        if (failure == Failure.COVERED) return Uncover.LOAD;
        return Uncover.BLOCKS;
    }

    /**
     * A view kept through onFragmentDestroy and onFragmentCreate (a tablet's pane re-layout) gets a new curtain. Covered
     * now: the cover's end will load as usual. Uncovered: what an earlier cover left undone ([pending], {@link #onUncover}
     * now) is done at once, unless that is only a block to catch up (the window is current; onResume catches blocks up).
     */
    static boolean catchUpOnRevive(boolean coveredNow, Uncover pending) {
        return !coveredNow && pending != Uncover.BLOCKS;
    }

    private SecuredChatLoad() {}

    /** The one place that decides "failed because locked": the engine's error kind. A null kind (no engine error) is a plain failure. */
    static Failure of(SecuredError.Kind kind) {
        if (kind == SecuredError.Kind.NEEDS_PLAN) return Failure.LOCKED;
        if (kind == SecuredError.Kind.LOCKED) return Failure.COVERED;
        return Failure.RETRY;
    }

    static Tap tapAction(Failure failure) {
        switch (failure) {
            case LOCKED:
                return Tap.CODE_SHEET;
            case RETRY:
                return Tap.RELOAD;
            default:
                return Tap.NOTHING;   // NONE, COVERED (no notice to tap)
        }
    }

    /** "Tap to retry" is only offered where retrying can work. */
    static boolean offersRetry(Failure failure) {
        return failure == Failure.RETRY;
    }

    /** A notice is drawn in the chat: never for COVERED (the cover says it, and nothing of the chat may show). */
    static boolean showsNotice(Failure failure) {
        return failure == Failure.RETRY || failure == Failure.LOCKED;
    }

    /**
     * Load again by itself when the engine reports RUNNING and the last load failed. The reload clears the failure, so
     * a real failure shows again once and waits for the next state change: one reload per change into RUNNING. COVERED
     * waits for the cover to go instead (the engine runs all along while the passcode is locked).
     */
    static boolean reloadOn(EngineState state, Failure failure) {
        return state == EngineState.RUNNING && (failure == Failure.RETRY || failure == Failure.LOCKED);
    }
}
