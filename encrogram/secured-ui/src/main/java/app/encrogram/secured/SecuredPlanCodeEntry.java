package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.PlanStatus;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredPlan;
import app.encrogram.core.api.SecuredResult;

/**
 * The code field, its Paste button, a red error line and the filled button, as one small view: the lock screen, the
 * code sheet and the Plan screen all use it. It calls {@link SecuredPlan#activate} and shows the engine's readable
 * message on failure. On success it clears the field (the code is never kept in a view), tells the host, and stays on
 * "Unlocking" until the host calls {@link #reset} or {@link #RESET_AFTER_MS} pass: the page follows the engine's
 * next state by itself.
 * <pre>
 * IDLE --(tap, code complete)--> ACTIVATING --Ok--> UNLOCKING --(reset or timeout)--> IDLE
 *                                     '--Err--> IDLE (error line shown)
 * Busy ({@link #isBusy}): every phase but IDLE; the host is told when that flips.
 * Any Ok after "Paste" was used, also one this view no longer waits for: the code is taken off the clipboard if it is still there.
 * </pre>
 * Reuse level 3: the field's look is the profile name field's. The code is never logged and never put in a message.
 */
final class SecuredPlanCodeEntry {

    interface Listener {
        void onActivated(PlanStatus status);
    }

    private enum Phase { IDLE, ACTIVATING, UNLOCKING }

    /** If the engine has not left "locked" by then (it should within a second or two), the button comes back. */
    static final long RESET_AFTER_MS = 10_000;

    private final Context context;
    private final Listener listener;
    private final LinearLayout view;
    private final EditText input;
    private final TextView error;
    private final TextView button;
    private Phase phase = Phase.IDLE;
    private int run;            // bumped on reset and detach: a late answer of an older run is ignored
    private boolean detached;
    private Runnable onSubmit;  // a host with an older message of its own drops it when a code is sent
    private Runnable onBusyChange;  // a host with actions that must wait for the answer greys them
    private boolean pasted;     // "Paste" was used here: only then is the clipboard looked at again after the code worked

    private final Runnable backToIdle = this::reset;

    SecuredPlanCodeEntry(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        view = new LinearLayout(context);
        view.setOrientation(LinearLayout.VERTICAL);

        input = new EditText(context);
        input.setHint(R.string.secplan_code_hint);
        input.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        input.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSingleLine(true);
        input.setMaxLines(1);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);   // the keyboard does not learn codes
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        input.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 12));
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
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
        view.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 0));

        final TextView paste = Kit.button(context, context.getString(R.string.sec_paste), false);
        paste.setOnClickListener(v -> paste());
        view.addView(paste, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END, 0, 8, 0, 0));

        error = Kit.text(context, "", 14, Kit.color(Theme.key_text_RedBold), false);
        error.setVisibility(View.GONE);
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        button = Kit.button(context, context.getString(R.string.secplan_activate), true);
        button.setOnClickListener(v -> submit());
        view.addView(button, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
        draw();
    }

    View view() {
        return view;
    }

    /** [onSubmit] runs each time a complete code is submitted, before the answer. */
    void setOnSubmit(Runnable onSubmit) {
        this.onSubmit = onSubmit;
    }

    /** [onBusyChange] runs each time {@link #isBusy} flips. */
    void setOnBusyChange(Runnable onBusyChange) {
        this.onBusyChange = onBusyChange;
    }

    /** A code is being checked, or was just accepted and the field has not been reset yet. */
    boolean isBusy() {
        return phase != Phase.IDLE;
    }

    private void setPhase(Phase next) {
        final boolean was = isBusy();
        phase = next;
        if (was != isBusy() && onBusyChange != null) onBusyChange.run();
    }

    void requestFocus() {
        input.requestFocus();
    }

    EditText input() {
        return input;
    }

    /** Back to an empty, ready field. */
    void reset() {
        run++;
        AndroidUtilities.cancelRunOnUIThread(backToIdle);
        setPhase(Phase.IDLE);
        setError(null);
        pasted = false;      // the next code may be typed: only a paste into this entry makes us read the clipboard again
        input.setText("");   // a refused code does not stay typed after the lock screen is left
        draw();
    }

    /** The screen is gone: a late answer is dropped. */
    void detach() {
        detached = true;
        run++;
        AndroidUtilities.cancelRunOnUIThread(backToIdle);
    }

    private void paste() {
        if (isBusy()) return;
        final CharSequence text = clipText(clipboard());
        if (text != null) {
            pasted = true;
            input.setText(text.toString().trim());
            input.setSelection(input.getText().length());
        }
    }

    private ClipboardManager clipboard() {
        return (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
    }

    private static CharSequence clipText(ClipboardManager cm) {
        final ClipData clip = cm != null ? cm.getPrimaryClip() : null;
        return clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).getText() : null;
    }

    /** A code works like a password: once it has worked, it should not stay on the clipboard for others to read. */
    private void forgetOnClipboard(String code) {
        try {
            final ClipboardManager cm = clipboard();
            if (SecuredPlanState.isSameCode(clipText(cm), code)) SecuredSheets.clearClipboard(cm);
        } catch (Throwable ignored) {
            // clipboard not accessible: nothing more to do
        }
    }

    private void submit() {
        final String typed = input.getText().toString();
        if (!SecuredPlanState.canSubmit(typed, isBusy())) return;
        if (onSubmit != null) onSubmit.run();
        final SecuredPlan plan = SecuredUi.plan();
        if (plan == null) {
            setError(context.getString(R.string.secplan_err_unavailable));
            return;
        }
        setError(null);
        setPhase(Phase.ACTIVATING);
        draw();
        final int mine = ++run;
        try {
            plan.activate(typed, result -> AndroidUtilities.runOnUIThread(() -> {
                // Before the stale check: the lock screen may have reset the field already, as the plan opened it.
                // Only after "Paste": reading the clipboard shows Android's "pasted from your clipboard" notice, which a
                // typed code must not cause.
                if (result instanceof SecuredResult.Ok && pasted) forgetOnClipboard(typed);
                if (detached || mine != run) return;
                if (result instanceof SecuredResult.Ok) {
                    setPhase(Phase.UNLOCKING);
                    input.setText("");   // the code is not kept anywhere on screen
                    AndroidUtilities.hideKeyboard(input);
                    draw();
                    AndroidUtilities.runOnUIThread(backToIdle, RESET_AFTER_MS);
                    listener.onActivated(((SecuredResult.Ok<PlanStatus>) result).getValue());
                } else {
                    setPhase(Phase.IDLE);
                    final SecuredError e = ((SecuredResult.Err) result).getError();
                    final String m = e.getMessage();
                    setError(m == null || m.isEmpty() ? context.getString(R.string.secplan_err_unknown) : m);
                    draw();
                }
            }));
        } catch (Throwable t) {
            setPhase(Phase.IDLE);
            setError(context.getString(R.string.secplan_err_unknown));
            draw();
        }
    }

    private void setError(String message) {
        error.setText(message == null ? "" : message);
        error.setVisibility(message == null ? View.GONE : View.VISIBLE);
    }

    /** Button label and look from the phase and the typed text (the one place that does it). */
    private void draw() {
        final boolean live = SecuredPlanState.canSubmit(input.getText().toString(), isBusy());
        button.setEnabled(live);
        button.setAlpha(live || isBusy() ? 1f : 0.5f);
        button.setText(phase == Phase.ACTIVATING ? R.string.secplan_activating
                : phase == Phase.UNLOCKING ? R.string.secplan_unlocking : R.string.secplan_activate);
        input.setEnabled(!isBusy());
    }
}
