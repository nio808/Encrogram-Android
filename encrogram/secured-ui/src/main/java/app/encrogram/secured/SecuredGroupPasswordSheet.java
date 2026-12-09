package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import java.util.Arrays;

import app.encrogram.core.api.GroupProtection;

/**
 * The owner's sheet for a group's new password: turning "Password to join" or "Password to open" on, or "Change
 * password" (owner, 7 December 2026). It only collects the password; the caller runs the engine call and shows its
 * progress on the switch ({@link SecuredGroupInfoActivity}).
 * <pre>
 * FIRST  (field "Group password", "At least 8 characters", "Next") --typed--> SECOND
 * SECOND ("Enter it again"; for join first the line "The group gets a new invite link. The old link stops working.",
 *         "Done") --the same, long enough--> the sheet closes, then onPassword(the password)
 * SECOND --different or too short--> FIRST, "The two entries don't match" / "At least 8 characters"
 * closed any other way (Back, a tap outside, the passcode's cover, a wipe) --> the first entry is overwritten, no call
 * </pre>
 * The password stays a char[]: the first entry lives in one field until the second matches it, the second is only
 * compared and overwritten, and the one handed on is the caller's (the engine overwrites it). Reuse: Telegram's
 * BottomSheet through {@link Kit#show} (level 1); {@link SecuredCodeEntry} and {@link SecuredLockState#checkNew} (ours),
 * the two-step pattern of {@link SecuredPasscodeActivity} (level 3: a sheet, not a screen).
 */
final class SecuredGroupPasswordSheet {

    interface Listener {
        /** [password] is the listener's: hand it to the engine (which overwrites it) or overwrite it. */
        void onPassword(char[] password);
    }

    /** [join]: the password to join (its sheet says the link changes); else the password to open. */
    static void show(BaseFragment fragment, boolean join, Listener listener) {
        final Context context = fragment.getParentActivity();
        if (context == null) return;
        new SecuredGroupPasswordSheet(fragment, context, join, listener).open();
    }

    private static final int MIN = GroupProtection.MIN_PASSWORD_LENGTH;

    private final BaseFragment fragment;
    private final Context context;
    private final boolean join;
    private final Listener listener;
    private final LinearLayout box;
    private final TextView heading;
    private final FrameLayout holder;
    private BottomSheet sheet;
    private SecuredCodeEntry entry;
    private char[] first;      // the first entry, until the second matches it
    private boolean secondStep;
    private boolean finished;  // handed on or closed: a late tap does nothing

    private SecuredGroupPasswordSheet(BaseFragment fragment, Context context, boolean join, Listener listener) {
        this.fragment = fragment;
        this.context = context;
        this.join = join;
        this.listener = listener;
        box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(Kit.text(context, context.getString(join ? R.string.secgrouplock_join : R.string.secgrouplock_open), 20,
                Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        heading = Kit.text(context, "", 15, Kit.color(Theme.key_windowBackgroundWhiteBlackText), false);
        heading.setVisibility(View.GONE);
        box.addView(heading, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
        holder = new FrameLayout(context);
        box.addView(holder, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 4));
    }

    private void open() {
        final BottomSheet.Builder builder = new BottomSheet.Builder(context, true, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        sheet = builder.create();
        // Not the sheet's dismiss listener: BaseFragment.showDialog (through Kit.show) sets its own and replaces it. The
        // content leaving the window is every way out: Back, a tap outside, the cover's dismissAll, the screen closing.
        box.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {}

            @Override
            public void onViewDetachedFromWindow(View v) {
                forget();
            }
        });
        showStep(false, null);
        if (Kit.show(fragment, sheet) == null) {   // a screen transition, or covered: nothing typed, nothing kept
            forget();
            return;
        }
        final SecuredCodeEntry e = entry;
        AndroidUtilities.runOnUIThread(() -> {
            if (!finished && entry == e) e.showKeyboard();
        }, 200);
    }

    /** One step: [wrong] is the sentence from the step before (a mismatch or too short). */
    private void showStep(boolean second, CharSequence wrong) {
        dropEntry();
        secondStep = second;
        heading.setText(second ? context.getString(R.string.secgrouplock_again) : "");
        heading.setVisibility(second ? View.VISIBLE : View.GONE);
        final CharSequence about = second
                ? (join ? context.getString(R.string.secgrouplock_join_new_link) : null)   // the one line before confirming
                : context.getString(R.string.secgrouplock_too_short, MIN);
        entry = new SecuredCodeEntry(context, context.getString(R.string.secgrouplock_password),
                context.getString(second ? R.string.seclock_done : R.string.seclock_next), about, this::onCode);
        entry.setMinLength(MIN);
        holder.addView(entry.view(), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        if (wrong != null) entry.showWrong(wrong);
        entry.requestFocus();
    }

    private void onCode(char[] typed) {
        if (finished) {
            Arrays.fill(typed, '\0');
            return;
        }
        if (!secondStep) {
            zero(first);
            first = typed;
            showStep(true, null);
            return;
        }
        final SecuredLockState.NewCode check = SecuredLockState.checkNew(first, typed, MIN);
        Arrays.fill(typed, '\0');   // only compared; the first copy is the one handed on
        if (check != SecuredLockState.NewCode.OK) {
            zero(first);
            first = null;
            showStep(false, check == SecuredLockState.NewCode.MISMATCH
                    ? context.getString(R.string.secgrouplock_mismatch)
                    : context.getString(R.string.secgrouplock_too_short, MIN));
            return;
        }
        final char[] password = first;
        first = null;
        finished = true;
        dropEntry();
        if (sheet != null && sheet.isShowing()) sheet.dismiss();
        listener.onPassword(password);
    }

    /** Closed, or handed on: nothing half-typed stays. */
    private void forget() {
        finished = true;
        zero(first);
        first = null;
        dropEntry();
    }

    private void dropEntry() {
        if (entry != null) {
            entry.hideKeyboard();
            entry.detach();
            entry = null;
        }
        holder.removeAllViews();
    }

    private static void zero(char[] code) {
        if (code != null) Arrays.fill(code, '\0');
    }
}
