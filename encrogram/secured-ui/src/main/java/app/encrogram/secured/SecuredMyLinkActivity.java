package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredInvite;
import app.encrogram.core.api.SecuredNames;
import app.encrogram.core.api.SecuredResult;

/**
 * "My link" (P14b): one reusable link on our relay. Anyone who opens it sends a request; nothing is accepted here.
 * The states are explicit: LOADING (asking the engine), LOAD_FAILED (the engine's reason, "Try again", and "Delete
 * link" when a link exists that can't be shown: not on our relay, or found by a refused create), NO_LINK, CREATING,
 * HAS_LINK, DELETING. While HAS_LINK, {@link SecuredNameSection} draws "Your @name" (its own states, see there). Every engine failure is shown as a readable line with a way out (review 28 Nov 2026: a failed
 * load used to offer only "Create", which then failed because a link existed). The link itself is only ever drawn, copied (sensitive clip),
 * shared (Telegram's share target excluded) or shown as a QR code; it is never logged.
 * Reuse: SecuredBackupScreen's frame (level 2), Telegram's cells, SecuredSheets and SecuredQrSheet (level 1).
 */
final class SecuredMyLinkActivity extends SecuredBackupScreen {

    private enum State { LOADING, LOAD_FAILED, NO_LINK, CREATING, HAS_LINK, DELETING }

    private State state = State.LOADING;
    private String link;        // only while HAS_LINK
    private boolean unusableLink;   // LOAD_FAILED only: a link exists here that can't be shown, so it can only be deleted
    private String error;       // last failure, shown until the next action
    private SecuredNameSection names;   // "Your @name": its own state machine, drawn only while HAS_LINK

    @Override
    int titleRes() {
        return R.string.secmy_title;
    }

    @Override
    void onBuild(Context context) {
        content.setPadding(0, 0, 0, 0);
        names = new SecuredNameSection(this, engine, () -> link, () -> !destroyed, this::render);
        render();
        load();
    }

    private void load() {
        unusableLink = false;
        if (engine == null) {
            loadFailed(fragmentView.getContext().getString(R.string.sec_bk_err_unknown), false);
            return;
        }
        error = null;
        names.reset();
        state = State.LOADING;
        render();
        try {
            engine.myLink(result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Ok) {
                    final SecuredInvite invite = ((SecuredResult.Ok<SecuredInvite>) result).getValue();
                    link = invite != null ? invite.getLink() : null;
                    error = null;
                    state = link != null && !link.isEmpty() ? State.HAS_LINK : State.NO_LINK;
                } else {
                    link = null;
                    final SecuredError e = ((SecuredResult.Err) result).getError();
                    loadFailed(failure(e), e.getKind() == SecuredError.Kind.UNAPPROVED_RELAY);
                }
                render();
            }));
        } catch (Throwable t) {
            loadFailed(fragmentView.getContext().getString(R.string.sec_bk_err_unknown), false);
        }
    }

    /** The link couldn't be read or used: say why, offer "Try again", and "Delete link" when [linkExists]. */
    private void loadFailed(String why, boolean linkExists) {
        error = why;
        unusableLink = linkExists;
        state = State.LOAD_FAILED;
        render();
    }

    private String failure(SecuredError e) {
        return fragmentView.getContext().getString(R.string.secmy_failed, errorText(fragmentView.getContext(), e));
    }

    // ---- views ---------------------------------------------------------------------------------------------

    private void render() {
        if (destroyed || fragmentView == null || content == null) return;
        final Context c = fragmentView.getContext();
        final Theme.ResourcesProvider rp = SecuredResourcesProvider.get();
        content.removeAllViews();

        switch (state) {
            case LOADING:
            case CREATING:
            case DELETING:
                final TextInfoPrivacyCell busy = new TextInfoPrivacyCell(c, rp);
                busy.setText(c.getString(state == State.CREATING ? R.string.secmy_creating : R.string.secmy_loading));
                content.addView(busy);
                break;
            case LOAD_FAILED:
                renderLoadFailed(c, rp);
                break;
            case NO_LINK:
                renderNoLink(c, rp);
                break;
            case HAS_LINK:
                renderLink(c, rp);
                break;
        }
    }

    private void renderNoLink(Context c, Theme.ResourcesProvider rp) {
        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(R.string.secmy_explain));
        content.addView(info);

        final TextSettingsCell create = new TextSettingsCell(c, rp);
        create.setText(c.getString(R.string.secmy_create), false);
        create.setOnClickListener(v -> create());
        content.addView(create);

        addError(c, rp);
    }

    private void renderLoadFailed(Context c, Theme.ResourcesProvider rp) {
        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(R.string.secmy_explain));
        content.addView(info);

        final TextSettingsCell retry = new TextSettingsCell(c, rp);
        retry.setText(c.getString(R.string.secmy_retry), unusableLink);
        retry.setOnClickListener(v -> {
            if (state == State.LOAD_FAILED) load();
        });
        content.addView(retry);

        if (unusableLink) {
            final TextSettingsCell delete = new TextSettingsCell(c, rp);
            delete.setText(c.getString(R.string.secmy_delete), false);
            delete.setTextColor(Kit.color(Theme.key_text_RedBold));
            delete.setOnClickListener(v -> confirmDelete(c));
            content.addView(delete);
        }

        addError(c, rp);
    }

    private void renderLink(Context c, Theme.ResourcesProvider rp) {
        final HeaderCell header = new HeaderCell(c, rp);
        header.setText(c.getString(R.string.secmy_header));
        content.addView(header);

        final TextView linkView = Kit.text(c, link, 14, Kit.color(Theme.key_windowBackgroundWhiteBlackText), false);
        linkView.setMaxLines(6);
        linkView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        linkView.setTextIsSelectable(false);   // the selection toolbar would bypass the safe Copy and Share
        linkView.setPadding(dp(14), dp(12), dp(14), dp(12));
        linkView.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        content.addView(linkView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 4, 16, 8));

        final TextSettingsCell copy = new TextSettingsCell(c, rp);
        copy.setText(c.getString(R.string.sec_copy), true);
        copy.setOnClickListener(v -> {
            SecuredSheets.copyToClipboard(c, link, true);
            android.widget.Toast.makeText(c, R.string.sec_link_copied, android.widget.Toast.LENGTH_SHORT).show();
        });
        content.addView(copy);

        final TextSettingsCell share = new TextSettingsCell(c, rp);
        share.setText(c.getString(R.string.sec_share), true);
        share.setOnClickListener(v -> SecuredSheets.share(c, link));
        content.addView(share);

        final TextSettingsCell qr = new TextSettingsCell(c, rp);
        qr.setText(c.getString(R.string.secqr_show), false);
        qr.setOnClickListener(v -> SecuredQrSheet.show(this, link, c.getString(R.string.secmy_qr_title)));
        content.addView(qr);

        names.draw(content, c, rp);

        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(R.string.secmy_explain));
        content.addView(info);

        final TextSettingsCell delete = new TextSettingsCell(c, rp);
        delete.setText(c.getString(R.string.secmy_delete), false);
        delete.setTextColor(Kit.color(Theme.key_text_RedBold));
        delete.setOnClickListener(v -> confirmDelete(c));
        content.addView(delete);

        addError(c, rp);
    }

    private void addError(Context c, Theme.ResourcesProvider rp) {
        if (error == null) return;
        final TextView e = Kit.text(c, error, 14, Kit.color(Theme.key_text_RedBold), false);
        e.setPadding(dp(21), dp(12), dp(21), dp(12));
        content.addView(e, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
    }

    // ---- actions -------------------------------------------------------------------------------------------

    private void create() {
        if (engine == null || state != State.NO_LINK) return;
        error = null;
        state = State.CREATING;
        render();
        try {
            engine.createMyLink(result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Ok) {
                    link = ((SecuredResult.Ok<SecuredInvite>) result).getValue().getLink();
                    names.reset();
                    state = State.HAS_LINK;
                } else {
                    final SecuredError e = ((SecuredResult.Err) result).getError();
                    // Refused because a link already exists (one this screen couldn't show): it can only be deleted.
                    if (e.getKind() == SecuredError.Kind.NOT_ALLOWED) {
                        loadFailed(failure(e), true);
                        return;
                    }
                    error = failure(e);
                    state = State.NO_LINK;
                }
                render();
            }));
        } catch (Throwable t) {
            error = fragmentView.getContext().getString(R.string.secmy_failed, fragmentView.getContext().getString(R.string.sec_bk_err_unknown));
            state = State.NO_LINK;
            render();
        }
    }

    private boolean deletable() {
        return state == State.HAS_LINK || (state == State.LOAD_FAILED && unusableLink);
    }

    private void confirmDelete(Context c) {
        if (engine == null || !deletable()) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secmy_delete_title));
        final String activeName = names != null ? names.activeLabel() : null;
        b.setMessage(activeName == null ? c.getString(R.string.secmy_delete_text)
                : c.getString(R.string.secmy_delete_text) + "\n\n" + c.getString(R.string.secname_delete_note, SecuredNames.display(activeName)));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.secmy_delete_confirm), (d, w) -> delete());
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    private void delete() {
        if (engine == null || !deletable()) return;
        final State from = state;
        error = null;
        state = State.DELETING;
        render();
        try {
            engine.deleteMyLink(result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Ok) {
                    link = null;
                    unusableLink = false;
                    names.reset();
                    state = State.NO_LINK;
                } else {
                    error = failure(((SecuredResult.Err) result).getError());
                    state = from;   // still there: the engine did not delete it
                }
                render();
            }));
        } catch (Throwable t) {
            error = fragmentView.getContext().getString(R.string.secmy_failed, fragmentView.getContext().getString(R.string.sec_bk_err_unknown));
            state = from;
            render();
        }
    }
}
