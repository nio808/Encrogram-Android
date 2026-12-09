package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;

import app.encrogram.core.api.SecuredLock;
import app.encrogram.secured.SecuredLockState.Field;

/**
 * The masked field every Secured prompt for a secret uses: the passcode cover, a group's "password to open" cover, the
 * locked group link in the connect sheet, a group's new password and the Settings steps. It knows no wording of its own
 * beyond "Try again in …": the hint, the button and an optional "what is this" line are passed in, and so is the
 * sentence for a wrong code.
 * <pre>
 * IDLE --(Done or the button, enough typed)--> the listener gets the characters --> host: setBusy(true)
 * IDLE --(a hardware Enter: its up, posted after the key's dispatch; {@link SecuredLockState#enterKey})--> the same
 * BUSY (field and button off, spinner) --host: setBusy(false)--> WAITING while a wait runs, else IDLE; then
 *     showWrong (line in red, field cleared, focus kept) | showWait(until) (WAITING, "Try again in 0:30")
 * WAITING: the countdown runs and the field and the button stay ON: a code typed now still goes to the lock, which
 *     compares the duress code before any wait. The lock answers WAIT (the countdown goes on, never shorter; the field
 *     is empty; nothing is said, no "wrong") or WIPED. After each answer that leaves a wait running (showWait) the
 *     button is held {@link SecuredLockState#MIN_WAIT_MS}, so taps cannot spin.
 * WAITING --(the clock reaches until)--> IDLE;   reset() --> IDLE, empty;   detach() --> ticker stopped, field emptied
 * </pre>
 * The phases and the button's rule are {@link SecuredLockState}'s (Field, buttonLive, afterBusy, longerWait). The typed
 * characters leave the field as a char[] read with Editable.getChars (never a String); the field's own characters are
 * then overwritten and cleared ({@link #scrub}). The listener owns the array and must overwrite it (or hand it to the
 * lock, which does).
 * Reuse level 2: the field is the backup screens' word field ({@link SecuredBackupScreen#wordInput}) switched to a
 * masked password field; the error line, the live region and the button are the plan code entry's pattern.
 */
final class SecuredCodeEntry {

    interface Listener {
        /** [typed] is the listener's: overwrite it when done (or pass it to the lock, which overwrites it). */
        void onCode(char[] typed);
    }

    private final Context context;
    private final Listener listener;
    private final LinearLayout view;
    private final EditText input;
    private final TextView error;
    private final TextView waitLine;
    private final TextView button;
    private final RadialProgressView spinner;
    private final CharSequence buttonText;
    private Field phase = Field.IDLE;
    /** Wall clock (the lock's display time): no code is checked before it. */
    private long waitUntilMs;
    /** Uptime: the button takes no tap before it (after an answer that left a wait running); 0 for none. */
    private long heldUntilMs;
    private int minLength = 1;
    private boolean detached;
    /** This field took the down of the Enter being pressed. */
    private boolean enterDown;

    /** A hardware Enter's submit, after the key's dispatch: the host may replace this field in onCode. */
    private final Runnable submitAfterKey = this::submit;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (detached || phase != Field.WAITING) return;
            final long left = waitUntilMs - System.currentTimeMillis();
            if (left <= 0) {
                waitLine.setVisibility(View.GONE);
                setPhase(Field.IDLE);
                return;
            }
            waitLine.setText(waitText(left));
            AndroidUtilities.runOnUIThread(this, 1000 - (left % 1000) + 10);
        }
    };

    /** The hold after an answer ended: the button is drawn again (the tick may have stopped already). */
    private final Runnable releaseHold = () -> {
        if (!detached) draw();
    };

    /**
     * @param hint the field's hint ("Passcode").
     * @param buttonText the button ("Unlock").
     * @param about an optional plain line above the field, or null.
     */
    SecuredCodeEntry(Context context, CharSequence hint, CharSequence buttonText, CharSequence about, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.buttonText = buttonText;
        view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);

        if (about != null) {
            final TextView aboutLine = SecuredBackupScreen.para(context, about);
            view.addView(aboutLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 12));
        }

        input = SecuredBackupScreen.wordInput(context, EditorInfo.IME_ACTION_DONE);
        // Letters and digits, masked; the keyboard neither suggests nor learns (wordInput's IME flag), and nothing
        // offers to save it.
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(SecuredLock.MAX_CODE_LENGTH)});
        input.setHint(hint);
        input.setMinHeight(dp(48));
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (s.length() > 0 && phase != Field.BUSY) setError(null);   // typing again: the old "wrong" goes
                draw();
            }
        });
        input.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit();
                return true;
            }
            return false;
        });
        // A hardware Enter is taken here, before TextView: left to it, the key's up moves focus downwards (to the
        // button) or hides the keyboard, also on the next step's field when the down already ended this step.
        input.setOnKeyListener((v, keyCode, event) -> {
            final int action = event.getAction();
            if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
            final boolean down = action == KeyEvent.ACTION_DOWN;
            final SecuredLockState.EnterKey what = SecuredLockState.enterKey(
                    keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER, down, event.isCanceled(), enterDown);
            if (what == SecuredLockState.EnterKey.PASS) return false;
            enterDown = down;
            if (what == SecuredLockState.EnterKey.SUBMIT) {
                AndroidUtilities.cancelRunOnUIThread(submitAfterKey);
                AndroidUtilities.runOnUIThread(submitAfterKey);
            }
            return true;
        });
        view.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        error = Kit.text(context, "", 14, Kit.color(Theme.key_text_RedBold), false);
        error.setVisibility(View.GONE);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);   // TalkBack reads "Wrong passcode"
        view.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        // Not a live region: it changes every second. The first line of a wait is announced once (showWait).
        waitLine = Kit.text(context, "", 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        waitLine.setVisibility(View.GONE);
        view.addView(waitLine, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));

        final FrameLayout buttonBox = new FrameLayout(context);
        button = Kit.button(context, buttonText, true);
        button.setOnClickListener(v -> submit());
        buttonBox.addView(button, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        spinner = new RadialProgressView(context, SecuredResourcesProvider.get());
        spinner.setSize(dp(22));
        spinner.setProgressColor(0xFFFFFFFF);
        spinner.setVisibility(View.GONE);
        buttonBox.addView(spinner, LayoutHelper.createFrame(28, 28, Gravity.CENTER));
        view.addView(buttonBox, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));

        // A detached view stops its countdown (the screen closed or the cover went away).
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                if (phase == Field.WAITING) {
                    AndroidUtilities.cancelRunOnUIThread(tick);
                    AndroidUtilities.runOnUIThread(tick);
                }
                final long held = heldUntilMs - SystemClock.uptimeMillis();
                if (held > 0) AndroidUtilities.runOnUIThread(releaseHold, held);
                draw();
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                AndroidUtilities.cancelRunOnUIThread(tick);
                AndroidUtilities.cancelRunOnUIThread(releaseHold);
                AndroidUtilities.cancelRunOnUIThread(submitAfterKey);   // the field left the window before its Enter ran
                enterDown = false;
            }
        });
        draw();
    }

    View view() {
        return view;
    }

    /** The button stays off until this many characters are typed (a new passcode: {@link SecuredLock#MIN_PASSCODE_LENGTH}). */
    void setMinLength(int min) {
        minLength = Math.max(1, min);
        draw();
    }

    void requestFocus() {
        input.requestFocus();
    }

    void showKeyboard() {
        input.requestFocus();
        AndroidUtilities.showKeyboard(input);
    }

    void hideKeyboard() {
        AndroidUtilities.hideKeyboard(input);
    }

    /** The host is asking the lock: field and button off, spinner on. False: back to IDLE, or to the wait that runs. */
    void setBusy(boolean busy) {
        if (busy) {
            setPhase(Field.BUSY);
        } else if (phase == Field.BUSY) {
            setPhase(SecuredLockState.afterBusy(waitUntilMs, System.currentTimeMillis()));
            if (phase == Field.WAITING) {
                AndroidUtilities.cancelRunOnUIThread(tick);   // one ticker: the countdown may have been asked from WAITING
                AndroidUtilities.runOnUIThread(tick);
            }
        }
    }

    /** A wrong code (or a refused one): the sentence in red, read by TalkBack; the field stays empty and focused. */
    void showWrong(CharSequence message) {
        clearField();
        setError(message);
        if (phase == Field.BUSY) setPhase(SecuredLockState.afterBusy(waitUntilMs, System.currentTimeMillis()));
        AndroidUtilities.shakeViewSpring(input);
        input.requestFocus();
    }

    /**
     * No code is checked before [untilMs] (wall clock, for display): the countdown runs (a running one is never made
     * shorter), and the button is held {@link SecuredLockState#MIN_WAIT_MS} so repeated taps cannot spin.
     */
    void showWait(long untilMs) {
        final long now = System.currentTimeMillis();
        final long until = SecuredLockState.longerWait(waitUntilMs, untilMs, now);
        if (until <= 0) return;
        waitUntilMs = until;
        heldUntilMs = SystemClock.uptimeMillis() + SecuredLockState.MIN_WAIT_MS;
        setPhase(Field.WAITING);
        final String first = waitText(until - now);
        waitLine.setText(first);
        waitLine.setVisibility(View.VISIBLE);
        waitLine.announceForAccessibility(first);
        AndroidUtilities.cancelRunOnUIThread(tick);
        AndroidUtilities.runOnUIThread(tick);
        AndroidUtilities.cancelRunOnUIThread(releaseHold);
        AndroidUtilities.runOnUIThread(releaseHold, SecuredLockState.MIN_WAIT_MS);
    }

    /** Back to an empty, ready field (the cover went away, or a step of a flow starts again). */
    void reset() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        AndroidUtilities.cancelRunOnUIThread(releaseHold);
        AndroidUtilities.cancelRunOnUIThread(submitAfterKey);
        enterDown = false;
        waitUntilMs = 0;
        heldUntilMs = 0;
        waitLine.setVisibility(View.GONE);
        setError(null);
        clearField();
        setPhase(Field.IDLE);
    }

    /** The screen or the cover is gone: the countdown stops and nothing typed stays in the field. */
    void detach() {
        detached = true;
        AndroidUtilities.cancelRunOnUIThread(tick);
        AndroidUtilities.cancelRunOnUIThread(releaseHold);
        AndroidUtilities.cancelRunOnUIThread(submitAfterKey);
        clearField();
    }

    /**
     * Overwrites a field's characters, then empties it: Editable.clear alone leaves them in the field's buffer. Best
     * effort: the keyboard may keep its own copy.
     */
    private static void scrub(Editable e) {
        if (e == null) return;
        final int n = e.length();
        if (n > 0) e.replace(0, n, new String(new char[n]));   // n times '\0', in place
        e.clear();
    }

    private void submit() {
        if (detached) return;
        final Editable e = input.getText();
        final int n = e != null ? e.length() : 0;
        if (!SecuredLockState.buttonLive(phase, n, minLength, SystemClock.uptimeMillis(), heldUntilMs)) return;
        final char[] typed = new char[n];
        e.getChars(0, n, typed, 0);
        scrub(e);           // the code does not stay in the view
        setError(null);     // a new try: the last sentence goes (a WAIT answer says nothing of its own)
        listener.onCode(typed);
    }

    private void clearField() {
        scrub(input.getText());
    }

    private String waitText(long leftMs) {
        final long seconds = Math.max(1, (leftMs + 999) / 1000);
        return context.getString(R.string.seclock_try_again_in, DateUtils.formatElapsedTime(seconds));
    }

    private void setError(CharSequence message) {
        error.setText(message == null ? "" : message);
        error.setVisibility(message == null ? View.GONE : View.VISIBLE);
    }

    private void setPhase(Field next) {
        phase = next;
        // IDLE means no wait runs: its line goes, also when the wait ran out while the lock was asked (BUSY stops the tick).
        if (next == Field.IDLE) waitLine.setVisibility(View.GONE);
        draw();
    }

    /** Field, button and spinner from the phase, the typed length and the hold (the one place that does it). */
    private void draw() {
        final boolean busy = phase == Field.BUSY;
        final Editable e = input.getText();
        final boolean live = SecuredLockState.buttonLive(phase, e != null ? e.length() : 0, minLength, SystemClock.uptimeMillis(), heldUntilMs);
        input.setEnabled(!busy);
        button.setEnabled(live);
        button.setAlpha(live || busy ? 1f : 0.5f);
        button.setText(busy ? "" : buttonText);
        spinner.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

}
