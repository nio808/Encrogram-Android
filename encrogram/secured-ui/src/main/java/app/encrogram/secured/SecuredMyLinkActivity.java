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
import app.encrogram.core.api.SecuredResult;

/**
 * "My link" (P14b): one reusable link on our relay. Anyone who opens it sends a request; nothing is accepted here.
 * The states are explicit: LOADING (asking the engine), NO_LINK, CREATING, HAS_LINK, DELETING. Every engine failure
 * is shown as a readable line with a way to retry. The link itself is only ever drawn, copied (sensitive clip),
 * shared (Telegram's share target excluded) or shown as a QR code; it is never logged.
 * Reuse: SecuredBackupScreen's frame (level 2), Telegram's cells, SecuredSheets and SecuredQrSheet (level 1).
 */
final class SecuredMyLinkActivity extends SecuredBackupScreen {

    private enum State { LOADING, NO_LINK, CREATING, HAS_LINK, DELETING }

    private State state = State.LOADING;
    private String link;        // only while HAS_LINK
    private String error;       // last failure, shown until the next action

    @Override
    int titleRes() {
        return R.string.secmy_title;
    }

    @Override
    void onBuild(Context context) {
        content.setPadding(0, 0, 0, 0);
        render();
        load();
    }

    private void load() {
        if (engine == null) {
            error = fragmentView.getContext().getString(R.string.sec_bk_err_unknown);
            state = State.NO_LINK;
            render();
            return;
        }
        state = State.LOADING;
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
                    error = failure(((SecuredResult.Err) result).getError());
                    state = State.NO_LINK;
                }
                render();
            }));
        } catch (Throwable t) {
            error = fragmentView.getContext().getString(R.string.sec_bk_err_unknown);
            state = State.NO_LINK;
            render();
        }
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
                    state = State.HAS_LINK;
                } else {
                    error = failure(((SecuredResult.Err) result).getError());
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

    private void confirmDelete(Context c) {
        if (engine == null || state != State.HAS_LINK) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secmy_delete_title));
        b.setMessage(c.getString(R.string.secmy_delete_text));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.secmy_delete_confirm), (d, w) -> delete());
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    private void delete() {
        if (engine == null || state != State.HAS_LINK) return;
        error = null;
        state = State.DELETING;
        render();
        try {
            engine.deleteMyLink(result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Ok) {
                    link = null;
                    state = State.NO_LINK;
                } else {
                    error = failure(((SecuredResult.Err) result).getError());
                    state = State.HAS_LINK;   // still there: the engine did not delete it
                }
                render();
            }));
        } catch (Throwable t) {
            error = fragmentView.getContext().getString(R.string.secmy_failed, fragmentView.getContext().getString(R.string.sec_bk_err_unknown));
            state = State.HAS_LINK;
            render();
        }
    }
}
