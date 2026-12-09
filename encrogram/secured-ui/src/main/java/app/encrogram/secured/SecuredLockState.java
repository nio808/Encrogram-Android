package app.encrogram.secured;

import java.util.List;

import app.encrogram.core.api.ChatSummary;
import app.encrogram.core.api.LockAnswer;
import app.encrogram.core.api.LockState;
import app.encrogram.core.api.LockStatus;
import app.encrogram.core.api.MemberRole;
import app.encrogram.core.api.SecuredLock;
import app.encrogram.core.api.WipeState;

/**
 * The Secured passcode's view-state decisions as pure functions (owner, 7 December 2026; research/locks-and-duress.md
 * section 3.5): what covers a Secured screen, what the code field shows after a try, and which Settings rows exist.
 * {@link SecuredLockCurtain}, {@link SecuredLockView}, the list page and Settings only draw what these return. Pure Java:
 * no Android, no Telegram; strings are chosen by the screens.
 * <pre>
 * Wipe ({@link #wipeOf}, the core's {@link WipeState} and when the screens heard the start):
 *                      UNFINISHED (whatever the clock) ......................................... UNFINISHED
 *                      RUNNING, for less than WIPE_SLOW_MS since the start was heard, or with no
 *                        start heard (a wipe a dead process left, finished at this start) ....... RUNNING
 *                      RUNNING, for WIPE_SLOW_MS or more since the start was heard ............ SLOW
 *                      IDLE, a wipe started in this process before ............................ AFTER
 *                      IDLE, none since start ................................................. NONE
 * Cover (first match): wipe RUNNING ...................... ERASING  (nothing of Secured shows)
 *                      wipe SLOW ......................... ERASING_LONG (the list page shows the first-run page a
 *                                                          finished wipe shows; other screens keep the spinner; the
 *                                                          wipe still ends by itself: IDLE, or UNFINISHED below)
 *                      wipe UNFINISHED ................... UNFINISHED (every screen, the list page too: no Secured
 *                                                          content, "Secured isn't ready", one sentence, "Try again",
 *                                                          the only thing that calls the wipe again; never a word
 *                                                          about erasing: it can follow a duress code)
 *                      LOCKED ............................ PASSCODE (field, "Unlock", "Forgot passcode?")
 *                      BROKEN, wipe NONE ................. BROKEN   (why, "Erase Secured on this phone")
 *                      BROKEN, wipe AFTER ................ as no lock: the lock couldn't reopen after this session's
 *                                                          wipe; "can't be read" would give the wipe away, so the page
 *                                                          follows the engine to the first-run page; the next start decides
 *                      this screen's group is locked ..... GROUP_PASSWORD (header stays; field, "Open", then the last
 *                                                          line ({@link #ownsGroup}): a member reads "Ask the group's
 *                                                          owner."; the owner, whose phone asks too, reads that they
 *                                                          set it and can change it in group info once it is open)
 *                      no lock in this build (null), OFF, UNLOCKED ... NONE
 * Parts ({@link #hides}; {@link SecuredCoverMask} makes them INVISIBLE, so no accessibility service of any kind reads
 * them; the cover itself and the back arrow always stay):
 *                      NONE .............................. nothing
 *                      GROUP_PASSWORD .................... CONTENT, MENU (the header names the group on purpose)
 *                      every other cover ................. CONTENT, MENU, HEADER
 * "This screen's group is locked" ({@link #groupLocked}): its ChatSummary says contentLocked AND openPassword. Only
 * contentLocked can still be the passcode's own for a moment after the passcode opened (the chat list is published
 * again a moment later), and a group with no password to open must never show the group's lock. Screens that show no
 * one group pass false: the list page never sees GROUP_PASSWORD.
 * Entry (after one try): OPENED .......................... OPEN
 *                        WIPED ........................... WIPED (the screens follow the wipe; nothing is said)
 *                        WRONG, its wait ends later ...... WRONG_THEN_WAIT(until)
 *                        WRONG ........................... WRONG
 *                        WAIT ............................ WAIT(until; at least MIN_WAIT_MS from now): not checked;
 *                                                          the countdown goes on (never shorter, {@link #longerWait}),
 *                                                          the field is empty, nothing is said (no "wrong")
 *                        no answer ....................... WRONG
 * Field ({@link SecuredCodeEntry}): BUSY (the lock is asked) ... field and button off, spinner
 *                        IDLE ............................ the button takes a tap once enough is typed
 *                        WAITING (a wait runs) ........... the countdown shows; the field and the button stay on, so
 *                                                          a code typed now still reaches the lock (it compares the
 *                                                          duress code before any wait); after each answer that leaves
 *                                                          a wait running the button is held MIN_WAIT_MS ({@link #buttonLive})
 * Enter key ({@link #enterKey}, a hardware Enter in the field; the keyboard's Done and the button are not keys):
 *                        not Enter ....................... PASS (the field's own handling)
 *                        down, also a held key's repeats . CONSUME (TextView never sees it: no focus moved downwards)
 *                        up, its down seen by this field . SUBMIT, posted after the key's dispatch (a new step's field
 *                                                          is focused on a settled layout), so once per press
 *                        up, canceled or its down unseen . CONSUME (the up of an Enter that ended the step before,
 *                                                          landing on the new field, moves nothing)
 * Mask check ({@link #maskListens}, {@link SecuredCoverMask}'s pre-draw check):
 *                        a cover on and its area attached  on the window's observer
 *                        off, or the area detached ....... on no observer (a detached area is neither drawn nor
 *                                                          walked; it is swept once when attached again)
 * Refusal (a Settings call said NOT_ALLOWED): a wait runs now: WRONG_THEN_WAIT(until), else WRONG (the lock's sentence)
 * Rows ("Lock" in Settings; none with no lock in this build):
 *   Passcode (On / Off) ................................... always; live while OFF or UNLOCKED
 *   Change, Turn off, Lock after, Duress code (On / Off) .. only with a passcode; live while UNLOCKED
 *   Lock now (the list's menu) ............................ only while UNLOCKED
 * </pre>
 * A lock that cannot answer counts as BROKEN ({@link SecuredUi#lockStatus}): covered, never OFF.
 */
final class SecuredLockState {

    private SecuredLockState() {}

    // ---- the cover ---------------------------------------------------------------------------------------------

    enum Cover {
        NONE, PASSCODE, BROKEN, ERASING,
        /** One group's "password to open" (a chat, its info and sub-screens): the group's name stays in the header. */
        GROUP_PASSWORD,
        /**
         * A wipe has run {@link #WIPE_SLOW_MS} with no end. Other screens draw it as ERASING; the list page shows the
         * first-run page a finished wipe shows instead ({@link SecuredScreenState#of}).
         */
        ERASING_LONG,
        /**
         * A wipe ended with something left and nothing runs now ({@link WipeState#UNFINISHED}): every screen, the list
         * page too, shows "Secured isn't ready" and "Try again", which calls the wipe again. The screens never retry
         * by themselves.
         */
        UNFINISHED;

        /** Something of the lock is drawn over the screen: its content is hidden and refused. */
        boolean covers() {
            return this != NONE;
        }

        /** The cover takes a code (the passcode or the group's password), so the window resizes for the keyboard. */
        boolean hasField() {
            return this == PASSCODE || this == GROUP_PASSWORD;
        }

        /** A wipe runs: the plain spinner, no word about erasing. */
        boolean erasing() {
            return this == ERASING || this == ERASING_LONG;
        }

        /**
         * The header right of the back arrow is blanked too. Only the passcode's covers do it (they hide even which chat
         * this is); the group's lock keeps the group's name and avatar, so the user sees which password is asked.
         */
        boolean blanksHeader() {
            return this == PASSCODE || this == BROKEN || this == UNFINISHED || erasing();
        }
    }

    /** What a cover takes off the screen (see the table). */
    enum Part {
        /** Everything of the screen under its action bar but the cover itself (the message field and its text too). */
        CONTENT,
        /** The action bar's menus: its items (search, ⋮) and a selection's action mode. */
        MENU,
        /** The rest of the action bar right of its back arrow: title, subtitle, avatar. */
        HEADER
    }

    static boolean hides(Cover cover, Part part) {
        if (cover == null) return false;
        return part == Part.HEADER ? cover.blanksHeader() : cover.covers();
    }

    // ---- this process's wipe ----------------------------------------------------------------------------------

    /**
     * A wipe that has run this long with no end: the list page shows the first-run page already. The wipe still ends by
     * itself, IDLE (the page was right) or UNFINISHED (its own cover).
     */
    static final long WIPE_SLOW_MS = 30_000;

    /** This process's wipe, for the covers (see the table). */
    enum Wipe { NONE, RUNNING, SLOW, UNFINISHED, AFTER }

    /**
     * @param state the core's {@link WipeState}; null counts as IDLE (no wipe object, or one that cannot answer).
     * @param sinceMs when the screens heard the running wipe start (a monotonic clock); 0 when they have not.
     * @param wipedBefore a wipe started in this process before.
     */
    static Wipe wipeOf(WipeState state, long sinceMs, boolean wipedBefore, long nowMs) {
        if (state == WipeState.UNFINISHED) return Wipe.UNFINISHED;
        if (state == WipeState.RUNNING) return sinceMs > 0 && nowMs - sinceMs >= WIPE_SLOW_MS ? Wipe.SLOW : Wipe.RUNNING;
        return wipedBefore ? Wipe.AFTER : Wipe.NONE;
    }

    /**
     * @param status the lock as known now; null when this build has no lock.
     * @param wiping a wipe runs (RUNNING), else no wipe in this session (NONE).
     */
    static Cover of(LockStatus status, boolean wiping) {
        return of(status, wiping, false);
    }

    /** The table for a screen of one group, with the wipe as running or not (RUNNING or NONE). */
    static Cover of(LockStatus status, boolean wiping, boolean groupLocked) {
        return of(status, wiping ? Wipe.RUNNING : Wipe.NONE, groupLocked);
    }

    /**
     * The table above.
     *
     * @param wipe {@link #wipeOf} now ({@link SecuredUi#wipePhase}).
     * @param groupLocked {@link #groupLocked} of that group's summary now; false for any screen of no one group.
     */
    static Cover of(LockStatus status, Wipe wipe, boolean groupLocked) {
        if (wipe == Wipe.RUNNING) return Cover.ERASING;
        if (wipe == Wipe.SLOW) return Cover.ERASING_LONG;
        if (wipe == Wipe.UNFINISHED) return Cover.UNFINISHED;
        if (status != null) {
            switch (status.getState()) {
                case LOCKED:
                    return Cover.PASSCODE;
                case BROKEN:
                    if (wipe != Wipe.AFTER) return Cover.BROKEN;
                    break;   // the lock couldn't reopen after this session's wipe: shown as new; the next start decides
                default:
                    break;   // OFF, UNLOCKED: the group's own lock decides
            }
        }
        return groupLocked ? Cover.GROUP_PASSWORD : Cover.NONE;
    }

    /** The group's "password to open" withholds it now (see the table); null (not found) is not locked. */
    static boolean groupLocked(ChatSummary summary) {
        return summary != null && summary.getContentLocked() && summary.getOpenPassword();
    }

    /**
     * This phone is the group's owner (the role stays in a covered row): the group's cover then never says "Ask the
     * group's owner." The owner's own phone is asked for the password to open like every member's, so the owner types
     * it there and reaches "Passwords" in group info after. Null (not found) is not the owner.
     */
    static boolean ownsGroup(ChatSummary summary) {
        return summary != null && summary.getMyRole() == MemberRole.OWNER;
    }

    // ---- the code field after one try -------------------------------------------------------------------------

    /** A wait whose end the phone cannot show still holds the button this long, so repeated taps cannot spin. */
    static final long MIN_WAIT_MS = 1000;

    /** What the code field shows after a try. */
    static final class Entry {
        enum Kind { OPEN, WRONG, WRONG_THEN_WAIT, WAIT, WIPED }

        final Kind kind;
        /** WRONG_THEN_WAIT and WAIT: the wall-clock time the button comes back; 0 otherwise. */
        final long untilMs;

        Entry(Kind kind, long untilMs) {
            this.kind = kind;
            this.untilMs = untilMs;
        }

        /** The field says "wrong" (and keeps focus, cleared). */
        boolean wrong() {
            return kind == Kind.WRONG || kind == Kind.WRONG_THEN_WAIT;
        }

        /** The button waits until {@link #untilMs}. */
        boolean waits() {
            return kind == Kind.WRONG_THEN_WAIT || kind == Kind.WAIT;
        }
    }

    static Entry entryOf(LockAnswer answer, long nowMs) {
        if (answer == null) return new Entry(Entry.Kind.WRONG, 0);
        final Long until = answer.getWaitUntilMs();
        switch (answer.getResult()) {
            case OPENED:
                return new Entry(Entry.Kind.OPEN, 0);
            case WIPED:
                return new Entry(Entry.Kind.WIPED, 0);
            case WAIT:
                return new Entry(Entry.Kind.WAIT, until != null && until > nowMs ? until : nowMs + MIN_WAIT_MS);
            default:   // WRONG
                return until != null && until > nowMs ? new Entry(Entry.Kind.WRONG_THEN_WAIT, until) : new Entry(Entry.Kind.WRONG, 0);
        }
    }

    /**
     * A Settings call (set, change, turn off, duress) answered NOT_ALLOWED: wrong current code, a wait, or a rule. Its
     * sentence is shown as it is; the wait comes from the lock's status after the call.
     */
    static Entry refusal(LockStatus after, long nowMs) {
        final long until = waitFrom(after, nowMs);
        return until > 0 ? new Entry(Entry.Kind.WRONG_THEN_WAIT, until) : new Entry(Entry.Kind.WRONG, 0);
    }

    /** A wait that is running now, from the status alone (the field is shown again): its end, or 0 when none. */
    static long waitFrom(LockStatus status, long nowMs) {
        final Long until = status != null ? status.getWaitUntilMs() : null;
        return until != null && until > nowMs ? until : 0;
    }

    // ---- the code field ({@link SecuredCodeEntry}) --------------------------------------------------------------

    /** The field's phases (see the table). */
    enum Field { IDLE, BUSY, WAITING }

    /**
     * The button (and the keyboard's Done) takes a tap now: not while the lock is asked, enough typed, and not held
     * after the last answer. WAITING takes taps: the lock compares the duress code before any wait.
     *
     * @param nowMs and [heldUntilMs] on the same monotonic clock; [heldUntilMs] 0 when nothing holds it.
     */
    static boolean buttonLive(Field field, int typedLength, int minLength, long nowMs, long heldUntilMs) {
        return field != Field.BUSY && typedLength >= Math.max(1, minLength) && nowMs >= heldUntilMs;
    }

    /** Where the field goes when the lock has answered: WAITING while a wait runs ([waitUntilMs], wall clock), else IDLE. */
    static Field afterBusy(long waitUntilMs, long nowMs) {
        return waitUntilMs > nowMs ? Field.WAITING : Field.IDLE;
    }

    /**
     * The countdown after an answer: the later of the one that runs and the answer's, so a WAIT with no end the phone
     * can show (now + MIN_WAIT_MS) never cuts a longer wait short. 0 when neither is in the future.
     */
    static long longerWait(long runningUntilMs, long answerUntilMs, long nowMs) {
        final long running = runningUntilMs > nowMs ? runningUntilMs : 0;
        final long answer = answerUntilMs > nowMs ? answerUntilMs : 0;
        return Math.max(running, answer);
    }

    /** What the field does with one key event (see the table). */
    enum EnterKey { PASS, CONSUME, SUBMIT }

    /**
     * @param enter the key is Enter or the number pad's Enter.
     * @param down ACTION_DOWN (a repeat too); false for ACTION_UP.
     * @param canceled the up carries FLAG_CANCELED.
     * @param downSeen this field took this key's down.
     */
    static EnterKey enterKey(boolean enter, boolean down, boolean canceled, boolean downSeen) {
        if (!enter) return EnterKey.PASS;
        if (down) return EnterKey.CONSUME;
        return downSeen && !canceled ? EnterKey.SUBMIT : EnterKey.CONSUME;
    }

    // ---- the cover mask ({@link SecuredCoverMask}) ---------------------------------------------------------------

    /**
     * The mask's pre-draw check is on the tree only while a cover is on AND its area is attached: an observer taken
     * from a detached view is a temporary one that the mask could not reach again (see the table).
     */
    static boolean maskListens(boolean on, boolean attached) {
        return on && attached;
    }

    // ---- Settings rows and the list's "Lock now" --------------------------------------------------------------

    enum Row { PASSCODE, CHANGE, TURN_OFF, LOCK_AFTER, DURESS, LOCK_NOW }

    static boolean shows(Row row, LockStatus s) {
        if (s == null) return false;
        switch (row) {
            case PASSCODE:
                return true;
            case LOCK_NOW:
                return s.getState() == LockState.UNLOCKED;
            default:
                return passcodeOn(s);
        }
    }

    /** Shown and usable now. While LOCKED or BROKEN the rows are behind the cover anyway; they are never live there. */
    static boolean enabled(Row row, LockStatus s) {
        if (!shows(row, s)) return false;
        final LockState state = s.getState();
        if (row == Row.PASSCODE) return state == LockState.OFF || state == LockState.UNLOCKED;
        return state == LockState.UNLOCKED;
    }

    /** "Passcode: On" (also while LOCKED or BROKEN: a passcode is there). */
    static boolean passcodeOn(LockStatus s) {
        return s != null && s.getState() != LockState.OFF;
    }

    /** "Duress code: On": only with a passcode (it goes when the passcode goes). */
    static boolean duressOn(LockStatus s) {
        return passcodeOn(s) && s.getHasDuressCode();
    }

    /** The index of [seconds] in {@link SecuredLock#LOCK_AFTER_CHOICES}, or -1 for a value the screen does not offer. */
    static int lockAfterChoice(int seconds) {
        final List<Integer> choices = SecuredLock.LOCK_AFTER_CHOICES;
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i) == seconds) return i;
        }
        return -1;
    }

    /**
     * "Lock after" as whole minutes for its label, from the value itself (no index of the choices): 0 is "At once", a
     * part of a minute rounds up. A value the screen does not offer shows as {@link SecuredLock#LOCK_AFTER_DEFAULT}.
     */
    static int lockAfterMinutes(int seconds) {
        final int shown = lockAfterChoice(seconds) >= 0 ? seconds : SecuredLock.LOCK_AFTER_DEFAULT;
        return (Math.max(0, shown) + 59) / 60;
    }

    // ---- set and change: the local rules before the lock is asked ---------------------------------------------

    enum NewCode { OK, TOO_SHORT, MISMATCH }

    /**
     * A new passcode or duress code typed twice: at least {@link SecuredLock#MIN_PASSCODE_LENGTH} characters and the
     * same both times. Compares lengths and characters only; never builds a String.
     */
    static NewCode checkNew(char[] first, char[] second) {
        return checkNew(first, second, SecuredLock.MIN_PASSCODE_LENGTH);
    }

    /** The same rule with another minimum (a group's password: {@code GroupProtection.MIN_PASSWORD_LENGTH}). */
    static NewCode checkNew(char[] first, char[] second, int minLength) {
        if (first == null || first.length < minLength) return NewCode.TOO_SHORT;
        return java.util.Arrays.equals(first, second) ? NewCode.OK : NewCode.MISMATCH;
    }
}
