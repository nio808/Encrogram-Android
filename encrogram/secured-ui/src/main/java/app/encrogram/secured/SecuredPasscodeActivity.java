package app.encrogram.secured;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;

import app.encrogram.core.api.LockStatus;
import app.encrogram.core.api.SecuredCallback;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredLock;
import app.encrogram.core.api.SecuredResult;

/**
 * Settings' "Passcode" and "Duress code" screens (owner, 7 December 2026): set, change and turn off the passcode; set,
 * change and remove the duress code. One small state machine, so the half-typed codes live in exactly two fields:
 * <pre>
 * Goal           steps                                   then
 * SET            NEW_FIRST, NEW_SECOND                   setPasscode(null, new)
 * CHANGE         CURRENT, NEW_FIRST, NEW_SECOND          setPasscode(current, new)
 * TURN_OFF       CURRENT                                 removePasscode(current)
 * SET_DURESS     CURRENT (passcode), NEW_FIRST, NEW_SECOND   setDuressCode(passcode, duress)
 * REMOVE_DURESS  CURRENT (passcode)                      removeDuressCode(passcode)
 * MENU: the choices (passcode on: Change / Turn off; duress: the plain list of what it erases, Set / Remove)
 * NEW_SECOND differs from NEW_FIRST --> NEW_FIRST, "The two entries don't match"
 * the lock refuses (wrong current code, a wait, a rule) --> the goal's first step, the lock's sentence, a running wait
 * a wait that runs when a goal starts (CURRENT) shows at once; the field stays live during it (SecuredCodeEntry)
 * Ok --> back to Settings;   a duress code typed anywhere --> the wipe closes this screen with every other
 * Back to MENU, or the cover: [run] moves on, so a late answer of the step that was left is dropped
 * </pre>
 * The lock answers Settings calls with a status or NOT_ALLOWED (never a LockAnswer), and checks the current code only
 * in the final call, so a wrong current code shows after the new one was typed (no separate check exists while the
 * session is unlocked). Codes are char[]s: each is handed to the lock, which overwrites it, or overwritten here on every
 * way out (cover, back, destroy, a new step). Reuse level 2: the backup screens' frame and helpers, {@link SecuredCodeEntry}.
 */
final class SecuredPasscodeActivity extends SecuredBackupScreen {

    enum Mode { PASSCODE, DURESS }

    private enum Goal { SET, CHANGE, TURN_OFF, SET_DURESS, REMOVE_DURESS }

    private enum Step { MENU, CURRENT, NEW_FIRST, NEW_SECOND }

    private final Mode mode;
    private Goal goal;
    private Step step = Step.MENU;
    private char[] current;   // the passcode typed in CURRENT, until the final call takes it
    private char[] first;     // the new code typed in NEW_FIRST, until NEW_SECOND matches it
    private SecuredCodeEntry entry;
    private int run;          // bumped on every new step: a late answer of an older call is dropped

    SecuredPasscodeActivity(Mode mode) {
        this.mode = mode;
    }

    @Override
    int titleRes() {
        return mode == Mode.DURESS ? R.string.seclock_duress : R.string.seclock_passcode;
    }

    @Override
    void onBuild(Context context) {
        start();
    }

    /** The cover appeared: nothing half-typed survives it, a late answer is dropped, and the flow starts over after unlock. */
    @Override
    void onCovered() {
        run++;
        forgetCodes();
        if (entry != null) entry.reset();
    }

    @Override
    void onUnlocked() {
        start();
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (step != Step.MENU && goal != Goal.SET && hasMenu()) {
            if (invoked) start();   // back from a step to the choices
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void onFragmentDestroy() {
        forgetCodes();
        if (entry != null) entry.detach();
        super.onFragmentDestroy();
    }

    /** A pane re-layout: the codes went and the field was detached in onFragmentDestroy, so the flow starts over. */
    @Override
    void onRevived() {
        run++;
        if (!covered()) start();   // covered: onUnlocked starts it
    }

    // ---- steps -----------------------------------------------------------------------------------------------

    /** The screen's first step from the lock as it is now. */
    private void start() {
        forgetCodes();
        if (fragmentView == null || destroyed) return;
        final LockStatus s = SecuredUi.lockStatus();
        if (mode == Mode.PASSCODE && !SecuredLockState.passcodeOn(s)) {
            begin(Goal.SET);   // no passcode yet: straight to typing one
        } else {
            showMenu(s);
        }
    }

    private boolean hasMenu() {
        return mode == Mode.DURESS || SecuredLockState.passcodeOn(SecuredUi.lockStatus());
    }

    private void showMenu(LockStatus s) {
        step = Step.MENU;
        goal = null;
        run++;   // back to the choices: an answer still on its way belongs to the step that was left
        dropEntry();
        final Context c = fragmentView.getContext();
        final ArrayList<View> views = new ArrayList<>();
        if (mode == Mode.DURESS) {
            views.add(para(c, c.getString(R.string.seclock_duress_about)));
            views.add(withTop(point(c, c.getString(R.string.seclock_duress_erases)), 16));
            views.add(withTop(point(c, c.getString(R.string.seclock_duress_cant_reach)), 10));
            views.add(withTop(point(c, c.getString(R.string.seclock_duress_offline)), 10));
            views.add(withTop(point(c, c.getString(R.string.seclock_duress_plan)), 10));
            views.add(withTop(button(c, R.string.seclock_duress_set, true, () -> begin(Goal.SET_DURESS)), 24));
            if (SecuredLockState.duressOn(s)) {
                views.add(withTop(button(c, R.string.seclock_duress_remove, false, () -> begin(Goal.REMOVE_DURESS)), 10));
            }
        } else {
            views.add(para(c, c.getString(R.string.seclock_is_on)));
            views.add(withTop(para(c, c.getString(R.string.seclock_passcode_about)), 8));
            views.add(withTop(button(c, R.string.seclock_change, true, () -> begin(Goal.CHANGE)), 24));
            views.add(withTop(button(c, R.string.seclock_turn_off, false, () -> begin(Goal.TURN_OFF)), 10));
        }
        showStep(views.toArray(new View[0]));
    }

    /** A goal's first step; one that asks for the passcode shows a wait that runs at once (it survives a restart). */
    private void begin(Goal g) {
        forgetCodes();
        goal = g;
        if (g == Goal.SET) {
            showEntry(Step.NEW_FIRST, null, 0);
        } else {
            showEntry(Step.CURRENT, null, SecuredLockState.waitFrom(SecuredUi.lockStatus(), System.currentTimeMillis()));
        }
    }

    /**
     * Draws one step: its heading, a plain line, the masked field. [wrong] and [waitUntil] come from the step before
     * (a mismatch, or the lock's refusal).
     */
    private void showEntry(Step next, CharSequence wrong, long waitUntil) {
        step = next;
        run++;
        dropEntry();
        final Context c = fragmentView.getContext();
        final boolean duress = goal == Goal.SET_DURESS && next != Step.CURRENT;
        final int heading;
        CharSequence about = null;
        switch (next) {
            case CURRENT:
                heading = R.string.seclock_step_current;
                break;
            case NEW_FIRST:
                heading = duress ? R.string.seclock_step_duress : R.string.seclock_step_new;
                about = duress
                        ? c.getString(R.string.seclock_duress_differs) + "\n" + c.getString(R.string.seclock_too_short)
                        : c.getString(R.string.seclock_too_short);
                break;
            default:
                heading = R.string.seclock_step_again;
                break;
        }
        final boolean last = next == Step.NEW_SECOND || (next == Step.CURRENT && (goal == Goal.TURN_OFF || goal == Goal.REMOVE_DURESS));
        entry = new SecuredCodeEntry(c, c.getString(duress ? R.string.seclock_duress : R.string.seclock_passcode),
                c.getString(last ? R.string.seclock_done : R.string.seclock_next), about, this::onCode);
        if (next != Step.CURRENT) entry.setMinLength(SecuredLock.MIN_PASSCODE_LENGTH);
        final TextView title = heading(c, c.getString(heading));
        final View field = entry.view();
        showStep(title, withTop(field, 20));
        if (wrong != null) entry.showWrong(wrong);
        if (waitUntil > 0) entry.showWait(waitUntil);
        entry.showKeyboard();
    }

    /** One typed code; [typed] is ours until it is handed to the lock. */
    private void onCode(char[] typed) {
        if (destroyed || covered() || goal == null) {
            Arrays.fill(typed, '\0');
            return;
        }
        final Context c = fragmentView.getContext();
        switch (step) {
            case CURRENT:
                current = typed;
                if (goal == Goal.TURN_OFF) {
                    final char[] code = takeCurrent();
                    call(code, null, (lock, cb) -> lock.removePasscode(code, cb));
                } else if (goal == Goal.REMOVE_DURESS) {
                    final char[] code = takeCurrent();
                    call(code, null, (lock, cb) -> lock.removeDuressCode(code, cb));
                } else {
                    showEntry(Step.NEW_FIRST, null, 0);
                }
                break;
            case NEW_FIRST:
                zero(first);
                first = typed;
                showEntry(Step.NEW_SECOND, null, 0);
                break;
            case NEW_SECOND: {
                final SecuredLockState.NewCode check = SecuredLockState.checkNew(first, typed);
                Arrays.fill(typed, '\0');   // only compared; the first copy is the one handed on
                if (check != SecuredLockState.NewCode.OK) {
                    zero(first);
                    first = null;
                    showEntry(Step.NEW_FIRST, c.getString(check == SecuredLockState.NewCode.MISMATCH
                            ? R.string.seclock_mismatch : R.string.seclock_too_short), 0);
                    return;
                }
                final char[] newCode = first;
                first = null;
                final char[] code = takeCurrent();
                if (goal == Goal.SET_DURESS) {
                    call(code, newCode, (lock, cb) -> lock.setDuressCode(code, newCode, cb));
                } else {
                    call(code, newCode, (lock, cb) -> lock.setPasscode(code, newCode, cb));   // SET: code is null (no passcode yet)
                }
                break;
            }
            default:
                Arrays.fill(typed, '\0');
                break;
        }
    }

    private interface Call {
        void run(SecuredLock lock, SecuredCallback<LockStatus> callback);
    }

    /**
     * The final call of a goal, with the codes it hands to the lock ([a], [b]; either may be null). The lock overwrites
     * them; if it is never reached they are overwritten here. Ok: back to Settings. A refusal: the goal's first step with
     * the lock's sentence.
     */
    private void call(char[] a, char[] b, Call call) {
        final SecuredCodeEntry e = entry;
        final SecuredLock lock = SecuredUi.lock();
        if (lock == null) {
            zero(a);
            zero(b);
            start();
            return;
        }
        if (e != null) e.setBusy(true);
        final int mine = run;
        try {
            call.run(lock, result -> {
                if (destroyed || mine != run || SecuredUi.wiping()) return;   // a duress code: the wipe closes this screen
                if (e != null) e.setBusy(false);
                if (result instanceof SecuredResult.Ok) {
                    if (e != null) e.hideKeyboard();
                    finishFragment();   // Settings below shows the new state (its lock listener)
                    return;
                }
                final SecuredError err = ((SecuredResult.Err) result).getError();
                final String m = err.getMessage();
                final SecuredLockState.Entry next = SecuredLockState.refusal(SecuredUi.lockStatus(), System.currentTimeMillis());
                showEntry(goal == Goal.SET ? Step.NEW_FIRST : Step.CURRENT,
                        m == null || m.isEmpty() ? fragmentView.getContext().getString(R.string.seclock_failed) : m,
                        next.waits() ? next.untilMs : 0);
            });
        } catch (Throwable t) {
            zero(a);   // the call threw before the lock took them
            zero(b);
            if (e != null) e.setBusy(false);
            showEntry(goal == Goal.SET ? Step.NEW_FIRST : Step.CURRENT, fragmentView.getContext().getString(R.string.seclock_failed), 0);
        }
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    private char[] takeCurrent() {
        final char[] c = current;
        current = null;
        return c;
    }

    private void forgetCodes() {
        zero(current);
        zero(first);
        current = null;
        first = null;
    }

    private static void zero(char[] code) {
        if (code != null) Arrays.fill(code, '\0');
    }

    private void dropEntry() {
        if (entry != null) {
            entry.hideKeyboard();
            entry.detach();
            entry = null;
        }
    }

    private static TextView button(Context c, int label, boolean filled, Runnable onTap) {
        final TextView b = Kit.button(c, c.getString(label), filled);
        b.setOnClickListener(v -> onTap.run());
        return b;
    }

    private static View withTop(View v, int topDp) {
        v.setLayoutParams(wide(topDp));
        return v;
    }
}
