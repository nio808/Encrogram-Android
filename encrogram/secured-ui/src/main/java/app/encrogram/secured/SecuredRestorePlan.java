package app.encrogram.secured;

import app.encrogram.core.api.EngineState;

/**
 * What the restore step says about the plan, as one small table, so the screen never keeps showing a state the engine
 * has left. {@link #onEngine} decides the next value from the current one and the engine's new state;
 * {@link #onRestoreTapped} sets it when Restore is tapped; the screen only renders {@link Notice}. Pure Java: no Android.
 * <pre>
 * Restore tapped while NEEDS_PLAN ......... LOCKED   the locked sentence shows, the code sheet opens
 * Restore tapped in any other state ....... NONE
 * LOCKED, engine STARTING/NEEDS_PROFILE/RUNNING ... UNLOCKED  "Code accepted. Tap Restore to continue."
 * LOCKED, engine NEEDS_PLAN/FAILED/NOT_STARTED .... unchanged for NEEDS_PLAN (still locked), NONE otherwise
 * UNLOCKED, engine NEEDS_PLAN/FAILED/NOT_STARTED .. NONE     the accepted line would no longer be true
 * anything else ........................... unchanged
 * </pre>
 * The words are never part of this: they stay typed through every transition.
 */
final class SecuredRestorePlan {

    enum Notice { NONE, LOCKED, UNLOCKED }

    private SecuredRestorePlan() {}

    static Notice onEngine(Notice current, EngineState state) {
        switch (current) {
            case LOCKED:
                switch (state) {
                    case STARTING:
                    case NEEDS_PROFILE:
                    case RUNNING:
                        return Notice.UNLOCKED;
                    case NEEDS_PLAN:
                        return Notice.LOCKED;
                    default:
                        return Notice.NONE;
                }
            case UNLOCKED:
                switch (state) {
                    case NEEDS_PLAN:
                    case FAILED:
                    case NOT_STARTED:
                        return Notice.NONE;
                    default:
                        return Notice.UNLOCKED;
                }
            default:
                return current;
        }
    }

    /** Restore was tapped: any earlier notice goes; the locked one comes back only if the engine is locked right now. */
    static Notice onRestoreTapped(EngineState state) {
        return state == EngineState.NEEDS_PLAN ? Notice.LOCKED : Notice.NONE;
    }

    /** Editing the words clears the notice. */
    static Notice onWordsEdited() {
        return Notice.NONE;
    }
}
