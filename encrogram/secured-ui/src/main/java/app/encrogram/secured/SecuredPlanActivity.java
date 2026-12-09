package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.GuestPass;
import app.encrogram.core.api.GuestPasses;
import app.encrogram.core.api.PlanListener;
import app.encrogram.core.api.PlanStatus;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredPlan;
import app.encrogram.core.api.SecuredResult;

/**
 * The Plan screen (Settings, "Plan"): what plan this phone has and until when, what it includes, a code field for another
 * code, "Check again", the guest passes of a bought plan, and "Remove plan from this phone". It also works while Secured is
 * locked (no plan, ended): then the code field is shown straight away.
 * <pre>
 * Screen:  one render() from the plan's status ({@link SecuredPlanState} decides every view) plus the async states below
 * Check:   idle -> checking -> idle (error line on failure)        Remove: idle -> removing -> idle (error line on failure)
 *          both start only while neither runs and no code is in flight ({@link SecuredPlanState#canCheckOrRemove})
 *          the check's reason stays in every plan state (also when the check removed the plan) until the next action:
 *          another check, a code sent, the plan removed, or the screen left
 * Passes:  {@link SecuredPlanState.Load} IDLE -> LOADING -> LOADED | FAILED;  making: idle -> making -> idle (error line)
 * </pre>
 * Plan changes (a renewal, grace, the end, a removal) arrive through {@link SecuredUi#addPlanListener}. Reuse: the backup
 * screen's frame (level 2), Telegram's cells and {@link SecuredPlanCodeEntry} (level 1 and 3).
 */
final class SecuredPlanActivity extends SecuredBackupScreen {

    private SecuredPlanCodeEntry entry;
    private boolean entering;            // "Enter another code" opened the inline field
    private boolean checking;
    private String checkError;
    private TextView checkErrorLine;     // the drawn reason, so sending a code can hide it without rebuilding the field
    private boolean removing;
    private String removeError;
    private TextSettingsCell checkRow;   // the drawn action rows, so a code in flight can grey them without a rebuild
    private TextSettingsCell removeRow;
    private SecuredPlanState.Load load = SecuredPlanState.Load.IDLE;
    private GuestPasses passes;
    private PlanStatus loadedFor;        // the plan the list was loaded for; another plan means the list is stale
    private int loadRun;                 // bumped on every load and reset: only the newest answer is used
    private boolean resumed;
    private String passesError;
    private boolean making;
    private String makeError;

    private final PlanListener planListener = status -> {
        if (destroyed) return;
        // Not a bought, working plan any more, or another plan (a renewal, another code): forget the list.
        if (!SecuredPlanState.offersPasses(status) || SecuredPlanState.listIsStale(loadedFor, status)) resetPasses();
        render();
    };

    @Override
    int titleRes() {
        return R.string.secplan_title;
    }

    @Override
    public boolean onFragmentCreate() {
        SecuredUi.addPlanListener(planListener);
        return super.onFragmentCreate();
    }

    @Override
    void onBuild(Context context) {
        content.setPadding(0, 0, 0, 0);
        entry = new SecuredPlanCodeEntry(context, status -> {
            entering = false;
            entry.reset();   // we leave the field: no "Unlocking" waiting here
            resetPasses();   // a new code: the old list and allowance are not this plan's
            checkError = null;
            render();
        });
        entry.setOnSubmit(() -> {   // the next action: the last check's reason goes
            checkError = null;
            if (checkErrorLine != null) checkErrorLine.setVisibility(View.GONE);
        });
        // Not a render(): the field resets itself in the middle of the success handling above.
        entry.setOnBusyChange(this::drawActions);
        render();
    }

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        syncResize();
    }

    /** The window resizes for the keyboard exactly while the code field is on screen (Activate must not sit under it). */
    private void syncResize() {
        if (!resumed) return;
        if (SecuredPlanState.showsCodeField(SecuredUi.planStatus(), entering)) {
            AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
        } else {
            AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        resumed = false;
        AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
    }

    @Override
    public void onFragmentDestroy() {
        SecuredUi.removePlanListener(planListener);
        if (entry != null) entry.detach();
        super.onFragmentDestroy();
    }

    /** A pane re-layout: the listener is back (onFragmentCreate); the code field was detached, so it is built again. */
    @Override
    void onRevived() {
        if (content != null) onBuild(content.getContext());
    }

    // ---- views ---------------------------------------------------------------------------------------------

    private void render() {
        if (destroyed || fragmentView == null || content == null) return;
        final Context c = fragmentView.getContext();
        final Theme.ResourcesProvider rp = SecuredResourcesProvider.get();
        final PlanStatus status = SecuredUi.planStatus();
        final SecuredPlanState.Headline headline = SecuredPlanState.headline(status);
        final boolean typing = entry.input().hasFocus();   // an answer may arrive while the user types a code
        content.removeAllViews();
        checkErrorLine = null;
        checkRow = null;
        removeRow = null;

        content.addView(header(c, rp, c.getString(R.string.secplan_header_plan)));
        renderStatus(c, rp, status, headline);
        // The check removed the plan: its sentence says why, bare ("Could not check" would be untrue: the server answered).
        if (SecuredPlanState.checkReason(status, checkError) == SecuredPlanState.CheckReason.BARE) addCheckError(c, checkError);
        if (SecuredPlanState.showsIncludes(status)) renderIncludes(c, rp, status);
        renderCode(c, rp);
        if (SecuredPlanState.hasCode(status)) renderCheck(c, rp, status);
        renderPasses(c, rp, status);
        if (SecuredPlanState.hasCode(status)) renderRemove(c, rp);
        drawActions();
        if (typing && entry.view().getParent() != null) entry.requestFocus();   // removing the field took its focus

        syncResize();
        if (SecuredPlanState.shouldLoad(status, load)) loadPasses();
    }

    /** Forgets the guest-pass list and any answer still on its way; the next render asks again. */
    private void resetPasses() {
        loadRun++;
        load = SecuredPlanState.Load.IDLE;
        passes = null;
        passesError = null;
        makeError = null;
        loadedFor = null;
        making = false;   // a make for the old plan may still answer; its answer is ignored (loadRun)
    }

    private void renderStatus(Context c, Theme.ResourcesProvider rp, PlanStatus status, SecuredPlanState.Headline headline) {
        final SecuredPlanState.Name name = SecuredPlanState.nameOf(status);
        if (name != SecuredPlanState.Name.NONE) {
            final String shown;
            switch (name) {
                case BASIC:
                    shown = c.getString(R.string.secplan_name_basic);
                    break;
                case PLUS:
                    shown = c.getString(R.string.secplan_name_plus);
                    break;
                case GUEST:
                    shown = c.getString(R.string.secplan_name_guest);
                    break;
                default:
                    shown = status.getPlanId();   // an id the app does not know is shown as it is
            }
            content.addView(line(c, shown, 17, true, Kit.color(Theme.key_windowBackgroundWhiteBlackText)));
        }
        final Long ends = status.getEndsAtMs();
        final Long graceEnds = status.getGraceEndsAtMs();
        final String text;
        switch (headline) {
            case ACTIVE:
                text = ends != null ? c.getString(R.string.secplan_status_active, when(c, ends)) : c.getString(R.string.secplan_row_active);
                break;
            case GRACE:
                text = ends != null && graceEnds != null
                        ? c.getString(R.string.secplan_status_grace, when(c, ends), when(c, graceEnds)) : c.getString(R.string.secplan_status_ended);
                break;
            case ENDED:
                text = c.getString(R.string.secplan_status_ended);
                break;
            default:
                text = c.getString(R.string.secplan_status_none);
        }
        content.addView(line(c, text, 15, false, Kit.color(Theme.key_windowBackgroundWhiteBlackText)));

        final String info;
        switch (headline) {
            case GRACE:
                info = graceEnds != null ? c.getString(R.string.secplan_grace_text, when(c, graceEnds)) : null;
                break;
            case ENDED:
                info = c.getString(R.string.secplan_ended_text);
                break;
            case NONE:
                info = c.getString(R.string.secplan_none_text);
                break;
            default:
                info = null;
        }
        if (info != null) content.addView(info(c, rp, info));
    }

    private void renderIncludes(Context c, Theme.ResourcesProvider rp, PlanStatus status) {
        content.addView(header(c, rp, c.getString(R.string.secplan_header_includes)));
        for (SecuredPlanState.Line l : SecuredPlanState.includes(status.getLimits(), namesOn())) {
            final String s;
            switch (l.kind) {
                case FILES:
                    s = c.getString(R.string.secplan_inc_files, AndroidUtilities.formatFileSize(l.arg));
                    break;
                case NO_FILES:
                    s = c.getString(R.string.secplan_inc_no_files);
                    break;
                case GROUPS:
                    s = c.getString(R.string.secplan_inc_groups);
                    break;
                case GROUPS_UP_TO:
                    s = c.getResources().getQuantityString(R.plurals.secplan_inc_groups_up_to, (int) l.arg, (int) l.arg);
                    break;
                case NO_GROUPS:
                    s = c.getString(R.string.secplan_inc_no_groups);
                    break;
                case NAME:
                    s = c.getString(R.string.secplan_inc_name);
                    break;
                case NO_NAME:
                    s = c.getString(R.string.secplan_inc_no_name);
                    break;
                default:
                    s = c.getResources().getQuantityString(R.plurals.secplan_inc_passes, (int) l.arg, (int) l.arg);
            }
            content.addView(line(c, s, 15, false, Kit.color(Theme.key_windowBackgroundWhiteBlackText)));
        }
    }

    /** "Enter another code" opens the field; with no plan or an ended one the field is simply there. */
    private void renderCode(Context c, Theme.ResourcesProvider rp) {
        if (SecuredPlanState.showsCodeField(SecuredUi.planStatus(), entering)) {
            if (entry.view().getParent() != null) ((android.view.ViewGroup) entry.view().getParent()).removeView(entry.view());
            content.addView(entry.view(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 21, 16, 21, 8));
        } else {
            final TextSettingsCell another = new TextSettingsCell(c, rp);
            another.setText(c.getString(R.string.secplan_enter_another), false);
            another.setOnClickListener(v -> {
                entering = true;
                render();
                entry.requestFocus();
            });
            content.addView(another);
        }
    }

    private boolean namesOn() {
        return SecuredNameSection.suffixOf(engine) != null;
    }

    private void renderCheck(Context c, Theme.ResourcesProvider rp, PlanStatus status) {
        final TextSettingsCell check = new TextSettingsCell(c, rp);
        check.setText(c.getString(checking ? R.string.secplan_checking : R.string.secplan_check_again), false);
        check.setOnClickListener(v -> checkAgain());
        content.addView(check);
        checkRow = check;
        if (SecuredPlanState.checkReason(status, checkError) == SecuredPlanState.CheckReason.PREFIXED) {
            addCheckError(c, c.getString(R.string.secplan_check_failed, checkError));
        }
        content.addView(info(c, rp, c.getString(status.getUnlocked() ? R.string.secplan_check_info : R.string.secplan_check_info_ended)));
    }

    private void addCheckError(Context c, String text) {
        checkErrorLine = errorLine(c, text);
        content.addView(checkErrorLine);
    }

    private void renderPasses(Context c, Theme.ResourcesProvider rp, PlanStatus status) {
        final SecuredPlanState.Passes view = SecuredPlanState.passes(status, load, passes);
        if (view == SecuredPlanState.Passes.NOT_OFFERED) return;
        content.addView(header(c, rp, c.getString(R.string.secplan_header_passes)));
        switch (view) {
            case LOADING:
                content.addView(info(c, rp, c.getString(R.string.secplan_passes_loading)));
                return;
            case FAILED: {
                content.addView(errorLine(c, c.getString(R.string.secplan_passes_failed, passesError)));
                final TextSettingsCell retry = new TextSettingsCell(c, rp);
                retry.setText(c.getString(R.string.secplan_passes_retry), false);
                retry.setOnClickListener(v -> {
                    if (load == SecuredPlanState.Load.FAILED) loadPasses();
                });
                content.addView(retry);
                return;
            }
            default:
                break;
        }
        // EMPTY or LISTED: the allowance, a row per pass, the make button.
        if (passes == null) return;   // never with LOADED, which always carries the answer
        content.addView(line(c, c.getResources().getQuantityString(R.plurals.secplan_passes_left, passes.getPerPeriod(), passes.getLeft(), passes.getPerPeriod()), 15, false,
                Kit.color(Theme.key_windowBackgroundWhiteBlackText)));
        if (view == SecuredPlanState.Passes.EMPTY) {
            content.addView(info(c, rp, c.getString(R.string.secplan_passes_empty)));
        } else {
            for (GuestPass p : passes.getPasses()) renderPass(c, rp, p);
        }
        final SecuredPlanState.MakePass rule = SecuredPlanState.makePass(status, view, passes, making);
        final boolean canMake = rule == SecuredPlanState.MakePass.READY;
        final TextSettingsCell make = new TextSettingsCell(c, rp);
        make.setText(c.getString(making ? R.string.secplan_passes_making : R.string.secplan_passes_make), false);
        make.setEnabled(canMake);   // said to a screen reader too, not only faded
        make.setAlpha(canMake || making ? 1f : 0.5f);
        if (canMake) make.setOnClickListener(v -> confirmMake(c));
        content.addView(make);
        if (rule == SecuredPlanState.MakePass.NONE_LEFT) {
            content.addView(info(c, rp, c.getString(R.string.secplan_passes_none_left)));
        } else if (rule == SecuredPlanState.MakePass.PLAN_NOT_ACTIVE) {
            content.addView(info(c, rp, c.getString(R.string.secplan_passes_not_active)));
        }
        if (makeError != null) content.addView(errorLine(c, c.getString(R.string.secplan_make_failed, makeError)));
    }

    private void renderPass(Context c, Theme.ResourcesProvider rp, GuestPass p) {
        switch (p.getState()) {
            case UNUSED: {
                final String code = p.getCode();
                if (code == null) return;   // the contract gives the code while unused; never draw a blank row
                final TextSettingsCell row = new TextSettingsCell(c, rp);   // not selectable: Copy is the one way out
                row.setTextAndValue(code, c.getString(R.string.secplan_pass_copy), false);
                row.setOnClickListener(v -> {
                    SecuredSheets.copyToClipboard(c, code, true);
                    Toast.makeText(c, R.string.secplan_pass_copied, Toast.LENGTH_SHORT).show();
                });
                content.addView(row);
                content.addView(info(c, rp, c.getString(R.string.secplan_pass_use_by, when(c, p.getEndsAtMs()))));
                break;
            }
            case USED:
                content.addView(line(c, c.getString(R.string.secplan_pass_used, when(c, p.getEndsAtMs())), 15, false,
                        Kit.color(Theme.key_windowBackgroundWhiteGrayText)));
                break;
            default:
                content.addView(line(c, c.getString(R.string.secplan_pass_ended), 15, false, Kit.color(Theme.key_windowBackgroundWhiteGrayText)));
        }
    }

    private void renderRemove(Context c, Theme.ResourcesProvider rp) {
        final TextSettingsCell remove = new TextSettingsCell(c, rp);
        remove.setText(c.getString(removing ? R.string.secplan_removing : R.string.secplan_remove), false);
        remove.setTextColor(Kit.color(Theme.key_text_RedBold));
        remove.setOnClickListener(v -> confirmRemove(c));
        content.addView(remove);
        removeRow = remove;
        if (removeError != null) content.addView(errorLine(c, c.getString(R.string.secplan_remove_failed, removeError)));
    }

    private boolean canCheckOrRemove() {
        return SecuredPlanState.canCheckOrRemove(checking, removing, entry.isBusy());
    }

    /** "Check again" and "Remove plan": enabled by the one rule; the row whose own call runs is not faded. */
    private void drawActions() {
        final boolean can = canCheckOrRemove();
        if (checkRow != null) {
            checkRow.setEnabled(can);   // said to a screen reader too, not only faded
            checkRow.setAlpha(can || checking ? 1f : 0.5f);
        }
        if (removeRow != null) {
            removeRow.setEnabled(can);
            removeRow.setAlpha(can || removing ? 1f : 0.5f);
        }
    }

    private static HeaderCell header(Context c, Theme.ResourcesProvider rp, String text) {
        final HeaderCell h = new HeaderCell(c, rp);
        h.setText(text);
        return h;
    }

    private static TextInfoPrivacyCell info(Context c, Theme.ResourcesProvider rp, String text) {
        final TextInfoPrivacyCell cell = new TextInfoPrivacyCell(c, rp);
        cell.setText(text);
        return cell;
    }

    private static TextView line(Context c, String text, float sp, boolean bold, int color) {
        final TextView t = Kit.text(c, text, sp, color, bold);
        t.setPadding(dp(21), dp(8), dp(21), dp(8));
        return t;
    }

    private static TextView errorLine(Context c, String text) {
        final TextView t = Kit.text(c, text, 14, Kit.color(Theme.key_text_RedBold), false);
        t.setPadding(dp(21), dp(8), dp(21), dp(8));
        t.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return t;
    }

    // ---- actions -------------------------------------------------------------------------------------------

    private String reason(SecuredError e) {
        final String m = e.getMessage();
        return m == null || m.isEmpty() ? fragmentView.getContext().getString(R.string.secplan_err_generic) : m;
    }

    private void checkAgain() {
        final SecuredPlan plan = SecuredUi.plan();
        if (plan == null || !canCheckOrRemove()) return;
        checking = true;
        checkError = null;
        render();
        try {
            plan.refresh(result -> ui(() -> {
                if (destroyed) return;
                checking = false;
                if (result instanceof SecuredResult.Err) checkError = reason(((SecuredResult.Err) result).getError());
                else resetPasses();   // a renewal may have come: the allowance and codes are asked for again
                render();
            }));
        } catch (Throwable t) {
            checking = false;
            checkError = fragmentView.getContext().getString(R.string.secplan_err_generic);
            render();
        }
    }

    private void loadPasses() {
        final SecuredPlan plan = SecuredUi.plan();
        if (plan == null) return;
        load = SecuredPlanState.Load.LOADING;
        passesError = null;
        final int mine = ++loadRun;
        final PlanStatus forPlan = SecuredUi.planStatus();
        render();
        try {
            plan.guestPasses(result -> ui(() -> {
                if (destroyed || mine != loadRun) return;   // an older answer never overwrites a newer one
                if (SecuredPlanState.listIsStale(forPlan, SecuredUi.planStatus())) {   // the plan changed while this was on its way
                    resetPasses();
                    render();
                    return;
                }
                if (result instanceof SecuredResult.Ok) {
                    passes = ((SecuredResult.Ok<GuestPasses>) result).getValue();
                    loadedFor = forPlan;
                    load = SecuredPlanState.Load.LOADED;
                } else {
                    passesError = reason(((SecuredResult.Err) result).getError());
                    load = SecuredPlanState.Load.FAILED;
                }
                render();
            }));
        } catch (Throwable t) {
            passesError = fragmentView.getContext().getString(R.string.secplan_err_generic);
            load = SecuredPlanState.Load.FAILED;
            render();
        }
    }

    private void confirmMake(Context c) {
        if (making || passes == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secplan_make_title));
        b.setMessage(c.getString(namesOn() ? R.string.secplan_make_text : R.string.secplan_make_text_no_names, passes.getGuestDays()));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.secplan_make_confirm), (d, w) -> makePass());
        Kit.show(this, b.create());
    }

    private void makePass() {
        final SecuredPlan plan = SecuredUi.plan();
        if (plan == null || making) return;
        making = true;
        makeError = null;
        final int mine = ++loadRun;   // this answer replaces the list, and any load still on its way is now older
        final PlanStatus forPlan = SecuredUi.planStatus();
        render();
        try {
            plan.createGuestPass(result -> ui(() -> {
                if (destroyed || mine != loadRun) return;   // the plan changed meanwhile: resetPasses() already cleared the state
                making = false;
                if (result instanceof SecuredResult.Ok) {
                    passes = ((SecuredResult.Ok<GuestPasses>) result).getValue();
                    loadedFor = forPlan;
                    load = SecuredPlanState.Load.LOADED;
                } else {
                    makeError = reason(((SecuredResult.Err) result).getError());
                }
                render();
            }));
        } catch (Throwable t) {
            making = false;
            makeError = fragmentView.getContext().getString(R.string.secplan_err_generic);
            render();
        }
    }

    private void confirmRemove(Context c) {
        if (!canCheckOrRemove()) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secplan_remove_title));
        b.setMessage(c.getString(SecuredUi.planStatus().getUnlocked() ? R.string.secplan_remove_text : R.string.secplan_remove_text_ended));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.secplan_remove_confirm), (d, w) -> remove());
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    private void remove() {
        final SecuredPlan plan = SecuredUi.plan();
        if (plan == null || !canCheckOrRemove()) return;
        removing = true;
        removeError = null;
        render();
        try {
            plan.removeFromThisPhone(result -> ui(() -> {
                if (destroyed) return;
                removing = false;
                if (result instanceof SecuredResult.Err) {
                    removeError = reason(((SecuredResult.Err) result).getError());
                } else {
                    entering = false;
                    checkError = null;
                    resetPasses();
                }
                render();   // the plan listener has already moved the screen to "no plan"
            }));
        } catch (Throwable t) {
            removing = false;
            removeError = fragmentView.getContext().getString(R.string.secplan_err_generic);
            render();
        }
    }
}
