package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;

import java.util.Arrays;

import app.encrogram.core.api.LockAnswer;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredLock;
import app.encrogram.core.api.SecuredResult;
import app.encrogram.core.api.SecuredWipe;

/**
 * The one lock view, opaque, in Secured's theme ({@link SecuredResourcesProvider} through {@link Kit}): the list page
 * shows it as its PASSCODE screen, every other Secured screen through {@link SecuredLockCurtain}. What it draws is
 * {@link SecuredLockState.Cover}:
 * <pre>
 * PASSCODE:       lock, "Enter passcode", the masked field, "Unlock", "Forgot passcode?"
 * BROKEN:         lock, why, "Erase Secured on this phone"
 * ERASING (and ERASING_LONG): a plain spinner and nothing else (after a duress code the app simply looks new: no word
 *                 about erasing)
 * UNFINISHED:     BROKEN's page with its own words: "Secured isn't ready", one sentence, "Try again" (busy while the
 *                 wipe runs again; no word about erasing either: it can follow a duress code)
 * GROUP_PASSWORD: lock, "This group asks for a password", the masked field, "Open", "Ask the group's owner." (the
 *                 owner reads instead that they set it and can change it in group info once the group is open)
 * </pre>
 * "Forgot passcode?" never offers a reset: it says the passcode can't be recovered and that erasing is the only way on,
 * then asks once more, then calls {@link SecuredWipe#wipe}. The screens follow the wipe through its listener. The
 * group's lock has no such way: only the group's owner knows its password. Both fields take the duress code too (the
 * lock compares it first, also during a wait: the field stays live then), so neither asks for a minimum length.
 * Reuse: Kit's badge, texts and buttons, Telegram's AlertDialog through {@link Kit#showAlways} (level 1), and
 * {@link SecuredCodeEntry} (ours).
 */
@SuppressLint("ViewConstructor")
final class SecuredLockView extends FrameLayout {

    private final BaseFragment host;
    /** The group whose password to open GROUP_PASSWORD asks for; {@link SecuredLockCurtain#NO_GROUP} for none. */
    private final long groupChatId;
    /** Told when the group's password opened it, so the curtain decides again at once (the chat list follows). */
    private final Runnable onGroupOpened;
    private final ScrollView scroll;
    private final LinearLayout column;
    private SecuredCodeEntry entry;
    private SecuredLockState.Cover shown = SecuredLockState.Cover.NONE;
    private int run;   // bumped on every new cover and on detach: a late answer of an older try is dropped

    SecuredLockView(Context context, BaseFragment host) {
        this(context, host, SecuredLockCurtain.NO_GROUP, null);
    }

    SecuredLockView(Context context, BaseFragment host, long groupChatId, Runnable onGroupOpened) {
        super(context);
        this.host = host;
        this.groupChatId = groupChatId;
        this.onGroupOpened = onGroupOpened;
        setBackgroundColor(Kit.color(Theme.key_windowBackgroundWhite));   // opaque: nothing beneath shows through
        setClickable(true);    // every touch stops here
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        column.setPadding(dp(28), dp(32), dp(28), dp(24));
        scroll.addView(column, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        addView(scroll, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        super.onTouchEvent(event);
        return true;
    }

    SecuredLockState.Cover cover() {
        return shown;
    }

    /** Draws [cover]; the same cover again keeps the field as it is (a running wait, a half-typed code). */
    void show(SecuredLockState.Cover cover) {
        if (cover == shown) return;
        dropEntry();
        shown = cover;
        run++;
        dropNotice();
        column.removeAllViews();
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        final Context c = getContext();
        switch (cover) {
            case PASSCODE:
                buildPasscode(c);
                break;
            case BROKEN:
                buildBroken(c);
                break;
            case UNFINISHED:
                buildUnfinished(c);
                break;
            case ERASING:
            case ERASING_LONG:   // the list page shows the first-run page instead; any other screen keeps the spinner
                buildErasing(c);
                break;
            case GROUP_PASSWORD:
                buildGroup(c);
                break;
            default:
                break;
        }
        scroll.scrollTo(0, 0);
    }

    /** The cover went away (or the screen is closing): nothing typed stays, a late answer is dropped. */
    void reset() {
        run++;
        dropEntry();
        dropNotice();
        shown = SecuredLockState.Cover.NONE;
        column.removeAllViews();
    }

    private void dropNotice() {
        noticeButton = null;
        noticeSpinner = null;
        noticeLabel = null;
    }

    void focusField() {
        if (entry != null) entry.requestFocus();
    }

    void hideKeyboard() {
        if (entry != null) entry.hideKeyboard();
    }

    private void dropEntry() {
        if (entry != null) {
            entry.hideKeyboard();
            entry.detach();
            entry = null;
        }
    }

    // ---- covers ----------------------------------------------------------------------------------------------

    private void addBadgeAndTitle(Context c, CharSequence title) {
        column.addView(new Kit.LockBadge(c), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        if (title != null) {
            final TextView t = Kit.text(c, title, 22, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true);
            t.setGravity(Gravity.CENTER);
            column.addView(t, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 16, 0, 0));
        }
    }

    private void buildPasscode(Context c) {
        addBadgeAndTitle(c, c.getString(R.string.seclock_enter));
        entry = new SecuredCodeEntry(c, c.getString(R.string.seclock_passcode), c.getString(R.string.seclock_unlock), null, this::unlock);
        column.addView(entry.view(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 24, 0, 0));
        final long wait = SecuredLockState.waitFrom(SecuredUi.lockStatus(), System.currentTimeMillis());
        if (wait > 0) entry.showWait(wait);   // a wait from earlier tries survives a restart: show it at once
        final TextView forgot = Kit.button(c, c.getString(R.string.seclock_forgot), false);
        forgot.setOnClickListener(v -> confirmForgot());
        column.addView(forgot, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
    }

    private void buildBroken(Context c) {
        buildNotice(c, null, c.getString(R.string.seclock_broken_text), c.getString(R.string.seclock_erase), v -> confirmErase());
    }

    /**
     * A wipe ended with something left: the same page as BROKEN with its own words, which never say "erase" (it can
     * follow a duress code). Its button is the only thing that calls the wipe again.
     */
    private void buildUnfinished(Context c) {
        buildNotice(c, c.getString(R.string.seclock_unfinished_title), c.getString(R.string.seclock_unfinished_text),
                c.getString(R.string.seclock_unfinished_retry), v -> retryWipe());
    }

    /** The button of the page on screen and its spinner (BROKEN, UNFINISHED); null on any other cover. */
    private TextView noticeButton;
    private RadialProgressView noticeSpinner;
    private CharSequence noticeLabel;

    /** The badge, an optional title, one sentence and one filled button (BROKEN and UNFINISHED). */
    private void buildNotice(Context c, CharSequence title, CharSequence text, CharSequence label, View.OnClickListener onClick) {
        addBadgeAndTitle(c, title);
        final TextView why = SecuredBackupScreen.para(c, text);
        why.setGravity(Gravity.CENTER);
        column.addView(why, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));
        // The button and its spinner, as SecuredCodeEntry draws a busy button.
        final FrameLayout box = new FrameLayout(c);
        noticeLabel = label;
        noticeButton = Kit.button(c, label, true);
        noticeButton.setOnClickListener(onClick);
        box.addView(noticeButton, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        noticeSpinner = new RadialProgressView(c, SecuredResourcesProvider.get());
        noticeSpinner.setSize(dp(22));
        noticeSpinner.setProgressColor(0xFFFFFFFF);
        noticeSpinner.setVisibility(View.GONE);
        box.addView(noticeSpinner, LayoutHelper.createFrame(28, 28, Gravity.CENTER));
        column.addView(box, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 24, 0, 0));
    }

    private void setNoticeBusy(boolean busy) {
        if (noticeButton == null || noticeSpinner == null) return;
        noticeButton.setEnabled(!busy);
        noticeButton.setText(busy ? "" : noticeLabel);   // the label gives way to the spinner, as in SecuredCodeEntry
        noticeSpinner.setVisibility(busy ? View.VISIBLE : View.GONE);
    }

    private boolean noticeBusy() {
        return noticeSpinner != null && noticeSpinner.getVisibility() == View.VISIBLE;
    }

    /**
     * "Try again": the wipe once more (a call while one runs joins it). Its start covers every screen as ERASING (this
     * page is drawn again after, never busy); an end that is still UNFINISHED leaves this page, and the answer only
     * takes the spinner away. The screens never call this by themselves.
     */
    private void retryWipe() {
        final SecuredWipe wipe = SecuredUi.wipe();
        if (wipe == null || noticeBusy()) return;
        setNoticeBusy(true);
        final int mine = run;
        try {
            wipe.wipe(result -> {
                if (mine == run) setNoticeBusy(false);   // else another cover was drawn meanwhile: its own button
            });
        } catch (Throwable t) {
            setNoticeBusy(false);
        }
    }

    /**
     * The group's own lock: the header above names the group; no "Forgot" (the owner holds the password). The owner's
     * phone is asked too, so the owner is never told to ask the owner ({@link SecuredLockState#ownsGroup}).
     */
    private void buildGroup(Context c) {
        addBadgeAndTitle(c, c.getString(R.string.secgrouplock_open_title));
        entry = new SecuredCodeEntry(c, c.getString(R.string.secgrouplock_password), c.getString(R.string.secgrouplock_open_button), null, this::openGroup);
        column.addView(entry.view(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 24, 0, 0));
        final boolean owner = SecuredLockState.ownsGroup(SecuredLockCurtain.summaryNow(groupChatId));
        final TextView ask = SecuredBackupScreen.para(c, c.getString(owner ? R.string.secgrouplock_owner_hint : R.string.secgrouplock_ask_owner));
        ask.setGravity(Gravity.CENTER);
        column.addView(ask, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));
    }

    /** The app's ordinary "starting" look: no word about erasing. */
    private void buildErasing(Context c) {
        final RadialProgressView p = new RadialProgressView(c, SecuredResourcesProvider.get());
        p.setSize(dp(36));
        p.setProgressColor(SecuredResourcesProvider.accentFill());
        column.setGravity(Gravity.CENTER);
        column.addView(p, LayoutHelper.createLinear(40, 40, Gravity.CENTER_HORIZONTAL, 0, 96, 0, 0));
    }

    // ---- unlock ----------------------------------------------------------------------------------------------

    /** [typed] goes to the lock, which overwrites it; if the lock is never reached it is overwritten here. */
    private void unlock(char[] typed) {
        final SecuredLock lock = SecuredUi.lock();
        final SecuredCodeEntry e = entry;
        if (lock == null || e == null) {
            Arrays.fill(typed, '\0');
            return;
        }
        e.setBusy(true);
        final int mine = run;
        try {
            lock.unlock(typed, result -> answered(e, mine, result, R.string.seclock_wrong, null));
        } catch (Throwable t) {
            Arrays.fill(typed, '\0');
            e.setBusy(false);
            e.showWrong(getContext().getString(R.string.seclock_failed));
        }
    }

    /** The group's password to open: [typed] goes to the engine, which hands it to the lock (duress code first) and overwrites it. */
    private void openGroup(char[] typed) {
        final SecuredCodeEntry e = entry;
        SecuredEngine engine = null;
        try {
            engine = SecuredUi.engine();
        } catch (Throwable ignored) {
        }
        if (engine == null || e == null || groupChatId == SecuredLockCurtain.NO_GROUP) {
            Arrays.fill(typed, '\0');
            return;
        }
        e.setBusy(true);
        final int mine = run;
        try {
            engine.openGroup(groupChatId, typed, result -> {
                Arrays.fill(typed, '\0');   // the engine overwrites it; an engine without the call never touched it
                answered(e, mine, result, R.string.secgrouplock_wrong, onGroupOpened);
            });
        } catch (Throwable t) {
            Arrays.fill(typed, '\0');   // the call threw before the engine took it
            e.setBusy(false);
            e.showWrong(getContext().getString(R.string.seclock_failed));
        }
    }

    /**
     * One answer for either field, through the same table ({@link SecuredLockState#entryOf}): OPEN resets the field (the
     * lock's listener, or for a group [onOpened] and the chat list, takes the cover away); WIPED says nothing (the wipe's
     * listener covers and closes); wrong and wait show on the field (a WAIT answer, to a code typed during a wait, only
     * keeps the countdown: nothing was checked, so nothing is "wrong"). An Err is not "wrong": the try could not be
     * counted (or checked), and its sentence shows as it is.
     */
    private void answered(SecuredCodeEntry e, int mine, SecuredResult<? extends LockAnswer> result, int wrongRes, Runnable onOpened) {
        if (mine != run || entry != e) return;   // another cover, or reset: the field is gone
        e.setBusy(false);
        if (result instanceof SecuredResult.Err) {
            final SecuredError err = ((SecuredResult.Err) result).getError();
            final String m = err.getMessage();
            e.showWrong(m == null || m.isEmpty() ? getContext().getString(R.string.seclock_failed) : m);
            return;
        }
        final LockAnswer answer = ((SecuredResult.Ok<LockAnswer>) result).getValue();
        final SecuredLockState.Entry next = SecuredLockState.entryOf(answer, System.currentTimeMillis());
        switch (next.kind) {
            case OPEN:
                e.hideKeyboard();
                e.reset();
                if (onOpened != null) onOpened.run();
                break;
            case WIPED:
                e.hideKeyboard();
                break;
            default:
                if (next.wrong()) e.showWrong(getContext().getString(wrongRes));
                if (next.waits()) e.showWait(next.untilMs);
                break;
        }
    }

    // ---- forgot / erase --------------------------------------------------------------------------------------

    private void confirmForgot() {
        final Context c = host.getParentActivity();
        if (c == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.seclock_forgot));
        b.setMessage(c.getString(R.string.seclock_forgot_text));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.seclock_erase), (d, w) -> confirmErase());
        final AlertDialog dialog = b.create();
        if (Kit.showAlways(host, dialog) != null) dialog.redPositive();
    }

    /**
     * The second, last question: what goes, that it can't be undone, that Telegram is not touched, and that a saved
     * recovery phrase brings the profile back. Its own text, never the duress page's (no word of it on the lock prompt).
     * Then the wipe; every screen follows it through the wipe's listener.
     */
    private void confirmErase() {
        final Context c = host.getParentActivity();
        if (c == null || SecuredUi.wipe() == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.seclock_erase_title));
        b.setMessage(c.getString(R.string.seclock_erase_text));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.seclock_erase_confirm), (d, w) -> erase());
        final AlertDialog dialog = b.create();
        if (Kit.showAlways(host, dialog) != null) dialog.redPositive();
    }

    static void erase() {
        final SecuredWipe wipe = SecuredUi.wipe();
        if (wipe == null) return;
        try {
            // The answer changes nothing here: Ok or not, the keys are gone and the screens follow the wipe's listener;
            // what could not be deleted is tried again at the next start.
            wipe.wipe(result -> {});
        } catch (Throwable ignored) {
        }
    }
}
