package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.EngineState;
import app.encrogram.core.api.PlanLimits;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredListener;

/**
 * The paid gate's one door for actions, next to {@link SecuredTermsSheet#ensureAccepted}: "is Secured locked now",
 * "does this plan include X", and "run this action once Secured is unlocked, else ask for a code".
 * <pre>
 * ensureUnlocked(action): unlocked --> action now
 *                         locked   --> code sheet --(code works)--> wait for the engine to run --> action
 *                                                 '-(Not now)------> nothing
 * </pre>
 * Reads {@link SecuredUi#planStatus} and the engine's state; changes nothing in either. No price, no link, nothing
 * tappable that leads to a purchase (Google Play's rule for an app whose plan is bought outside it).
 */
final class SecuredPlanGate {

    private SecuredPlanGate() {}

    /** True when the engine says NEEDS_PLAN or the plan says locked (the engine is about to follow). False with no gate. */
    static boolean isLocked(SecuredEngine engine) {
        if (!SecuredUi.planStatus().getUnlocked()) return true;
        return stateOf(engine) == EngineState.NEEDS_PLAN;
    }

    private static EngineState stateOf(SecuredEngine engine) {
        try {
            return engine != null ? engine.state() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** What the plan on this phone includes (everything, with no gate). The UI only reflects this; the engine enforces it. */
    static PlanLimits limits() {
        return SecuredUi.planStatus().getLimits();
    }

    static boolean allows(SecuredPlanLimits.Feature feature) {
        return SecuredPlanLimits.allows(limits(), feature);
    }

    /**
     * Runs [onUnlocked] at once when Secured is unlocked, else opens the code sheet and runs it after a code works and
     * the engine runs. Returns false only when nothing ran and no sheet showed (no activity, or a screen transition),
     * like {@link SecuredTermsSheet#ensureAccepted}, so a caller holding something to do can keep it.
     */
    static boolean ensureUnlocked(BaseFragment fragment, Runnable onUnlocked) {
        final Context c = fragment != null ? fragment.getParentActivity() : null;
        if (c == null) return false;
        if (!isLocked(SecuredUi.engine())) {
            onUnlocked.run();
            return true;
        }
        return showCodeSheet(fragment, onUnlocked);
    }

    /**
     * "Secured needs a plan" with the code field. [onUnlocked] (may be null) runs once the code worked and the engine
     * is RUNNING; it is dropped if the engine ends up in set-up or failed, and when the sheet is closed with "Not now".
     */
    static boolean showCodeSheet(BaseFragment fragment, Runnable onUnlocked) {
        final Context c = fragment != null ? fragment.getParentActivity() : null;
        if (c == null) return false;
        final LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(Kit.text(c, c.getString(R.string.secplan_lock_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        final TextView text = Kit.text(c, c.getString(R.string.secplan_lock_text), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        text.setLineSpacing(dp(2), 1f);
        box.addView(text, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        final BottomSheet.Builder builder = new BottomSheet.Builder(c, true, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();
        final SecuredPlanCodeEntry[] entry = new SecuredPlanCodeEntry[1];
        entry[0] = new SecuredPlanCodeEntry(c, status -> {
            sheet.dismiss();
            if (onUnlocked != null) afterUnlock(SecuredUi.engine(), onUnlocked);
        });
        box.addView(entry[0].view(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));
        final TextView notNow = Kit.button(c, c.getString(R.string.secplan_not_now), false);
        notNow.setOnClickListener(v -> sheet.dismiss());
        box.addView(notNow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        // The hide listener, not the dismiss listener: BaseFragment.showDialog replaces the dismiss listener, and
        // BottomSheet fires this one at the start of dismiss(). Closing the sheet (Not now, back, swipe) cancels a
        // running check, so a late success can no longer run the follow-up action.
        sheet.setOnHideListener(d -> entry[0].detach());
        if (Kit.show(fragment, sheet) == null) return false;
        entry[0].requestFocus();
        return true;
    }

    /**
     * The one rule for an engine error shown to the user: NEEDS_PLAN means "locked", so offer the code sheet instead of
     * a bare message. True when the sheet was offered (the caller shows nothing more), false for any other error.
     */
    static boolean offerCodeFor(BaseFragment fragment, SecuredError error) {
        if (error == null || error.getKind() != SecuredError.Kind.NEEDS_PLAN) return false;
        return showCodeSheet(fragment, null);
    }

    /**
     * Runs [action] when the engine is RUNNING: now, or on its next state change. Gives up (drops the action) when the
     * engine lands in set-up or failed. The engine replays its state on add, so a RUNNING engine runs it at once.
     */
    static void afterUnlock(SecuredEngine engine, Runnable action) {
        if (engine == null) return;
        final Waiter w = new Waiter(engine, action);
        try {
            engine.addListener(w);
        } catch (Throwable ignored) {
        }
    }

    private static final class Waiter implements SecuredListener {
        private final SecuredEngine engine;
        private final Runnable action;
        private boolean done;

        Waiter(SecuredEngine engine, Runnable action) {
            this.engine = engine;
            this.action = action;
        }

        @Override
        public void onStateChanged(EngineState state) {
            if (done) return;
            if (state == EngineState.RUNNING) {
                finish();
                action.run();
            } else if (state == EngineState.NEEDS_PROFILE || state == EngineState.FAILED) {
                finish();
            }
        }

        private void finish() {
            done = true;
            // Not inside the engine's own callback: it may be walking its listener list.
            AndroidUtilities.runOnUIThread(() -> {
                try {
                    engine.removeListener(this);
                } catch (Throwable ignored) {
                }
            });
        }
    }
}
