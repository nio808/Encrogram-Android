package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import app.encrogram.core.api.MyName;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredNames;
import app.encrogram.core.api.SecuredResult;

/**
 * The "Your @name" section of My link (route A). It owns one {@link SecuredNameState} (LOADING, NONE, REQUESTED, ACTIVE,
 * ELSEWHERE, CHECK_FAILED, HIDDEN) drawn from {@code engine.myName}, and the actions of each state. The host screen
 * calls {@link #draw} while it shows its link, {@link #reset} when the link is gone, and re-renders on {@code rerender}.
 * Nothing is sent by the app: asking for or removing a name opens a mail draft ({@link SecuredNameMail}) that the user
 * sends. Reuse level 1: Telegram's cells, {@link SecuredAbuseSheet#launchMail}, {@link SecuredSheets#copyToClipboard}.
 * Labels and links are never logged.
 */
final class SecuredNameSection {

    private final BaseFragment fragment;
    private final SecuredEngine engine;
    private final Supplier<String> link;
    private final BooleanSupplier alive;
    private final Runnable rerender;

    private SecuredNameState state;   // null until first drawn (then LOADING), and again after reset()
    private String error;
    private final SecuredGeneration generation = new SecuredGeneration();

    SecuredNameSection(BaseFragment fragment, SecuredEngine engine, Supplier<String> link, BooleanSupplier alive, Runnable rerender) {
        this.fragment = fragment;
        this.engine = engine;
        this.link = link;
        this.alive = alive;
        this.rerender = rerender;
    }

    /** The suffix when this build has @names, else null (the section is hidden). Never contacts a server. */
    private String suffix() {
        return suffixOf(engine);
    }

    /** The same answer for screens that only mention @names (the Plan screen). */
    static String suffixOf(SecuredEngine engine) {
        try {
            return engine != null && engine.namesEnabled() ? engine.namesSuffix() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The label that would stop working if the link were deleted now, or null. */
    String activeLabel() {
        return state != null && state.view == SecuredNameState.View.ACTIVE ? state.label : null;
    }

    /** The link is gone or replaced: forget what was shown; the next draw asks again. */
    void reset() {
        generation.next();   // an answer still on its way is stale now
        state = null;
        error = null;
    }

    void draw(LinearLayout content, Context c, Theme.ResourcesProvider rp) {
        if (suffix() == null) return;
        if (state == null) load();
        if (state.view == SecuredNameState.View.HIDDEN) return;
        final boolean claimAllowed = SecuredPlanGate.allows(SecuredPlanLimits.Feature.CLAIM_NAME);

        final HeaderCell header = new HeaderCell(c, rp);
        header.setText(c.getString(R.string.secname_header));
        content.addView(header);

        final String label = state.label;
        final String shown = label != null ? SecuredNames.display(label) : null;
        // The status line of each state.
        switch (state.view) {
            case LOADING:
                content.addView(info(c, rp, c.getString(R.string.secname_loading)));
                break;
            case NONE:
                // A plan without an @name (a guest pass) says so instead of offering "Get".
                content.addView(info(c, rp, c.getString(claimAllowed ? R.string.secname_none_text : R.string.secplan_name_not_included)));
                break;
            case REQUESTED:
                content.addView(status(c, c.getString(R.string.secname_requested, shown)));
                break;
            case ACTIVE:
                content.addView(status(c, c.getString(R.string.secname_active, shown)));
                break;
            case ELSEWHERE:
                content.addView(status(c, c.getString(R.string.secname_elsewhere, shown)));
                break;
            case CHECK_FAILED:
                content.addView(status(c, c.getString(R.string.secname_check_failed)));
                break;
            default:
                break;
        }
        // The actions come from the one tested table, in its order; a mail action needs an address to mail to.
        final List<SecuredNameActions.Action> actions = new ArrayList<>();
        for (SecuredNameActions.Action action : SecuredNameActions.of(state.view)) {
            if (action == SecuredNameActions.Action.GET && !claimAllowed) continue;   // the plan's limits (one helper)
            if (!SecuredNameActions.needsMail(action) || SecuredAbuseSheet.available()) actions.add(action);
        }
        for (int i = 0; i < actions.size(); i++) {
            content.addView(actionRow(c, rp, actions.get(i), label, shown, i < actions.size() - 1));
        }
        if (state.view == SecuredNameState.View.REQUESTED) {
            content.addView(info(c, rp, c.getString(R.string.secname_forget_note)));
        }
        if (error != null) {
            final TextView e = Kit.text(c, error, 14, Kit.color(Theme.key_text_RedBold), false);
            e.setPadding(dp(21), dp(12), dp(21), dp(12));
            content.addView(e, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
    }

    // ---- actions ---------------------------------------------------------------------------------------------

    private void load() {
        error = null;
        state = SecuredNameState.LOADING;
        final int g = generation.next();
        try {
            engine.myName(result -> AndroidUtilities.runOnUIThread(() -> {
                if (!alive.getAsBoolean() || !generation.isCurrent(g) || state == null || state.view != SecuredNameState.View.LOADING) return;
                state = result instanceof SecuredResult.Ok
                        ? SecuredNameState.of(((SecuredResult.Ok<MyName>) result).getValue())
                        : SecuredNameState.CHECK_FAILED;
                rerender.run();
            }));
        } catch (Throwable t) {
            state = SecuredNameState.CHECK_FAILED;
        }
    }

    /** Remembers (or forgets) the label, then asks again what the name is. LOADING meanwhile, so taps can't stack. */
    private void setRequested(String label) {
        if (state == null || state.view == SecuredNameState.View.LOADING) return;
        error = null;
        state = SecuredNameState.LOADING;
        final int g = generation.next();
        rerender.run();
        try {
            engine.setRequestedName(label, result -> AndroidUtilities.runOnUIThread(() -> {
                if (!alive.getAsBoolean() || !generation.isCurrent(g)) return;
                final String why = result instanceof SecuredResult.Err ? failure(((SecuredResult.Err) result).getError()) : null;
                load();   // shows what is true now
                error = why;   // a failure stays under it
                rerender.run();
            }));
        } catch (Throwable t) {
            load();
            rerender.run();
        }
    }

    private void getName() {
        final String suffix = suffix();
        if (suffix == null || state == null || state.view != SecuredNameState.View.NONE) return;
        SecuredNameSheet.show(fragment, engine, suffix, link, label -> {
            if (!alive.getAsBoolean()) return;
            error = null;
            state = SecuredNameState.requested(label);
            rerender.run();
        });
    }

    private void mail(Context c, SecuredNameMail.Kind kind, String label) {
        final String address = SecuredUi.reportAddress();
        final String suffix = suffix();
        if (address == null || suffix == null || label == null) return;
        final boolean ok = SecuredAbuseSheet.launchMail(fragment.getParentActivity(),
                SecuredNameMail.mailto(address, kind, label, suffix, link.get()));
        if (!ok) Toast.makeText(c, R.string.secabuse_no_mail, Toast.LENGTH_LONG).show();
    }

    private String failure(SecuredError e) {
        return fragment.getParentActivity() != null
                ? fragment.getParentActivity().getString(R.string.secname_failed, e.getMessage()) : e.getMessage();
    }

    // ---- views -----------------------------------------------------------------------------------------------

    private static TextInfoPrivacyCell info(Context c, Theme.ResourcesProvider rp, String text) {
        final TextInfoPrivacyCell cell = new TextInfoPrivacyCell(c, rp);
        cell.setText(text);
        return cell;
    }

    private static TextView status(Context c, String text) {
        final TextView t = Kit.text(c, text, 15, Kit.color(Theme.key_windowBackgroundWhiteBlackText), false);
        t.setPadding(dp(21), dp(8), dp(21), dp(8));
        return t;
    }

    /** One row of the action table ({@link SecuredNameActions}). */
    private View actionRow(Context c, Theme.ResourcesProvider rp, SecuredNameActions.Action action, String label, String shown, boolean divider) {
        switch (action) {
            case GET:
                return row(c, rp, R.string.secname_get, divider, v -> getName());
            case SEND_AGAIN:
                return row(c, rp, R.string.secname_send_again, divider, v -> mail(c, SecuredNameMail.Kind.REQUEST, label));
            case ASK_AGAIN:
                return row(c, rp, R.string.secname_ask_again, divider, v -> mail(c, SecuredNameMail.Kind.REQUEST, label));
            case FORGET:
                return row(c, rp, R.string.secname_forget, divider, v -> setRequested(null));
            case TRY_AGAIN:
                return row(c, rp, R.string.secmy_retry, divider, v -> {
                    if (state.view == SecuredNameState.View.CHECK_FAILED) {
                        load();
                        rerender.run();
                    }
                });
            case COPY:
                return rowText(c, rp, c.getString(R.string.secname_copy, shown), divider, v -> {
                    SecuredSheets.copyToClipboard(c, shown, false);   // only "@alice": public, so not marked sensitive
                    Toast.makeText(c, R.string.secname_copied, Toast.LENGTH_SHORT).show();
                });
            case ASK_REMOVE:
            default:
                return row(c, rp, R.string.secname_remove, divider, v -> mail(c, SecuredNameMail.Kind.REMOVAL, label));
        }
    }

    private static TextSettingsCell row(Context c, Theme.ResourcesProvider rp, int textRes, boolean divider, View.OnClickListener click) {
        return rowText(c, rp, c.getString(textRes), divider, click);
    }

    private static TextSettingsCell rowText(Context c, Theme.ResourcesProvider rp, String text, boolean divider, View.OnClickListener click) {
        final TextSettingsCell cell = new TextSettingsCell(c, rp);
        cell.setText(text, divider);
        cell.setOnClickListener(click);
        return cell;
    }
}
