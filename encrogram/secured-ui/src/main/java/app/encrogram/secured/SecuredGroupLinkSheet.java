package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;

import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredInvite;
import app.encrogram.core.api.SecuredResult;

/**
 * The group invite link sheet. It copies the look of {@link SecuredSheets#showInvite} (Telegram's BottomSheet, the link
 * in a soft box), never LinkActionView or ShareAlert, which reach Telegram. The link is not selectable; Copy uses the
 * sensitive clipboard and Share goes through {@link SecuredSheets#share}, which excludes our Telegram share target.
 * Admins and the owner only; the caller checks the role.
 * <p>
 * With the group's "password to join" on (owner, 7 December 2026) the engine hands out the locked link, and only to the
 * owner: the sheet says the link needs the password (sent separately), and offers no "Delete link", because changing
 * the password (or turning it off and on) is what makes a new link. Anyone else gets the engine's refusal sentence as
 * it is.
 */
final class SecuredGroupLinkSheet {

    private SecuredGroupLinkSheet() {}

    /** Gets the group's link from the engine. [joinPassword]: the group's password to join is on (the link is locked). */
    static void show(BaseFragment fragment, SecuredEngine engine, long chatId, boolean channel, boolean joinPassword) {
        final Context context = fragment.getParentActivity();
        if (context == null || engine == null) return;

        final LinearLayout box = box(context);
        final LinearLayout progressRow = new LinearLayout(context);
        progressRow.setOrientation(LinearLayout.HORIZONTAL);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        final RadialProgressView spinner = new RadialProgressView(context, SecuredResourcesProvider.get());
        spinner.setSize(dp(22));
        spinner.setProgressColor(SecuredResourcesProvider.accentFill());
        progressRow.addView(spinner, LayoutHelper.createLinear(24, 24, 0, 0, 12, 0));
        progressRow.addView(Kit.text(context, context.getString(R.string.secgroup_link_creating), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false));
        box.addView(progressRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 8));

        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();
        Kit.show(fragment, sheet);

        try {
            engine.groupLink(chatId, result -> {
                if (!sheet.isShowing()) return;
                box.removeView(progressRow);
                try {
                    if (result instanceof SecuredResult.Ok) {
                        showLink(fragment, engine, sheet, context, box, chatId, channel, joinPassword,
                                ((SecuredResult.Ok<SecuredInvite>) result).getValue().getLink());
                    } else {
                        final SecuredError e = ((SecuredResult.Err) result).getError();
                        if (e.getKind() == SecuredError.Kind.NOT_ALLOWED) refusal(context, box, e.getMessage());   // e.g. only the owner, while locked
                        else failure(context, box, e.getMessage());
                    }
                } catch (Throwable t) {
                    failure(context, box, t.getClass().getSimpleName());
                }
            });
        } catch (Throwable t) {
            box.removeView(progressRow);
            failure(context, box, t.getClass().getSimpleName());
        }
    }

    /** The link the engine just made when the password to join was set or changed ({@code setJoinPassword}'s Ok). */
    static void showInvite(BaseFragment fragment, SecuredEngine engine, long chatId, boolean channel, boolean joinPassword, SecuredInvite invite) {
        final Context context = fragment.getParentActivity();
        if (context == null || engine == null || invite == null) return;
        final LinearLayout box = box(context);
        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();
        showLink(fragment, engine, sheet, context, box, chatId, channel, joinPassword, invite.getLink());
        Kit.show(fragment, sheet);
    }

    private static LinearLayout box(Context context) {
        final LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(Kit.text(context, context.getString(R.string.secgroup_invite_link), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        return box;
    }

    private static void failure(Context context, LinearLayout box, String detail) {
        refusal(context, box, context.getString(R.string.secgroup_link_failed, detail));
    }

    /** A sentence in red, as it is (the engine's refusal is already worded for people). */
    private static void refusal(Context context, LinearLayout box, String sentence) {
        box.addView(Kit.text(context, sentence == null ? "" : sentence, 15, Kit.color(Theme.key_text_RedBold), false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 8));
    }

    private static void showLink(BaseFragment fragment, SecuredEngine engine, BottomSheet sheet, Context context, LinearLayout box,
                                 long chatId, boolean channel, boolean joinPassword, String link) {
        if (joinPassword) {
            box.addView(Kit.text(context, context.getString(R.string.secgrouplock_join_on), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 0));
        }
        final TextView linkView = Kit.text(context, link, 14, Kit.color(Theme.key_windowBackgroundWhiteBlackText), false);
        linkView.setMaxLines(6);
        linkView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        linkView.setTextIsSelectable(false);   // the selection toolbar would bypass the safe Copy and Share buttons
        linkView.setPadding(dp(14), dp(12), dp(14), dp(12));
        linkView.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        box.addView(linkView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        // A locked link: "anyone who has this link can join" would not be true; the password goes by another way.
        final int explain = joinPassword ? R.string.secgrouplock_link_needs
                : channel ? R.string.secgroup_link_explain_channel : R.string.secgroup_link_explain_group;
        box.addView(Kit.text(context, context.getString(explain), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));

        final LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        final TextView copy = Kit.button(context, context.getString(R.string.sec_copy), false);
        final TextView share = Kit.button(context, context.getString(R.string.sec_share), true);
        copy.setOnClickListener(v -> {
            SecuredSheets.copyToClipboard(context, link, true);
            Toast.makeText(context, R.string.sec_link_copied, Toast.LENGTH_SHORT).show();
        });
        share.setOnClickListener(v -> SecuredSheets.share(context, link));
        buttons.addView(copy, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        buttons.addView(share, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
        box.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        final TextView qr = Kit.button(context, context.getString(R.string.secqr_show), false);
        qr.setOnClickListener(v -> SecuredQrSheet.show(fragment, link,
                context.getString(channel ? R.string.secqr_title_channel : R.string.secqr_title_group)));
        box.addView(qr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        if (joinPassword) {
            // No "Delete link" (a reset) while locked: changing the password makes the new link, and this says so.
            box.addView(Kit.text(context, context.getString(R.string.secgrouplock_link_new_how), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 4));
            return;
        }
        final TextView delete = Kit.button(context, context.getString(R.string.secgroup_link_delete), false);
        delete.setTextColor(Kit.color(Theme.key_text_RedBold));
        delete.setOnClickListener(v -> confirmDelete(fragment, engine, sheet, context, chatId));
        box.addView(delete, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 4));
    }

    private static void confirmDelete(BaseFragment fragment, SecuredEngine engine, BottomSheet sheet, Context context, long chatId) {
        final AlertDialog.Builder b = new AlertDialog.Builder(context, SecuredResourcesProvider.get());
        b.setTitle(context.getString(R.string.secgroup_link_delete_title));
        b.setMessage(context.getString(R.string.secgroup_link_delete_text));
        b.setNegativeButton(context.getString(R.string.sec_list_cancel), null);
        final Context appContext = context.getApplicationContext();
        b.setPositiveButton(context.getString(R.string.secgroup_link_delete), (d, w) -> {
            try {
                engine.deleteGroupLink(chatId, result -> {
                    // Kit.toast: the answer may come after the lock came down; nothing is shown over the cover.
                    if (result instanceof SecuredResult.Ok) {
                        if (sheet.isShowing()) sheet.dismiss();
                        Kit.toast(appContext, R.string.secgroup_link_deleted, Toast.LENGTH_SHORT);
                    } else {
                        Kit.toast(appContext, appContext.getString(R.string.secgroup_action_failed,
                                ((SecuredResult.Err) result).getError().getMessage()), Toast.LENGTH_LONG);
                    }
                });
            } catch (Throwable t) {
                Kit.toast(appContext, appContext.getString(R.string.secgroup_action_failed, t.getClass().getSimpleName()), Toast.LENGTH_LONG);
            }
        });
        final AlertDialog dialog = b.create();
        Kit.show(fragment, dialog);
        dialog.redPositive();
    }
}
