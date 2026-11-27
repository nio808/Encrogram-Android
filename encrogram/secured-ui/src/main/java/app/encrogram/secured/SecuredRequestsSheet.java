package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.Emoji;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import java.util.List;

import app.encrogram.core.api.ContactRequest;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredResult;

/**
 * Contact requests sent through "My link" (P14b). Each request shows the sender's chosen name as unverified, when it
 * came, and Accept or Reject. Nothing is accepted automatically; reject tells the sender nothing. Names are untrusted:
 * one line, ellipsized, never a link, drawn through Emoji like other Secured names. Plain views on Telegram's
 * BottomSheet; all data goes through the engine. No avatars in this sheet (a name is enough to decide, and it keeps
 * untrusted images out of the list).
 */
final class SecuredRequestsSheet {

    /** Opens the chat the engine created for an accepted request. */
    interface OpenChat {
        void open(long chatId);
    }

    private static final int NAME_MAX = Kit.NAME_MAX_CHARS;

    private SecuredRequestsSheet() {}

    static void show(BaseFragment fragment, SecuredEngine engine, OpenChat openChat) {
        final Context context = fragment.getParentActivity();
        if (context == null || engine == null) return;

        final LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(24));
        final ScrollView scroll = new ScrollView(context);
        scroll.addView(box);

        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        builder.setCustomView(scroll);
        final BottomSheet sheet = builder.create();
        fill(fragment, context, sheet, engine, box, openChat);
        if (box.getChildCount() == 0) return;   // nothing waiting
        Kit.show(fragment, sheet);
    }

    /** Rebuilds the column from the engine's current list; closes the sheet when none are left. */
    private static void fill(BaseFragment fragment, Context context, BottomSheet sheet, SecuredEngine engine, LinearLayout box,
                             OpenChat openChat) {
        box.removeAllViews();
        List<ContactRequest> requests;
        try {
            requests = engine.contactRequests();
        } catch (Throwable t) {
            requests = java.util.Collections.emptyList();
        }
        if (requests.isEmpty()) {
            if (sheet.isShowing()) sheet.dismiss();
            return;
        }
        box.addView(Kit.text(context, context.getString(R.string.secmy_req_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        final TextView note = Kit.text(context, context.getString(R.string.secmy_req_note), 13, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        box.addView(note, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 4));
        for (ContactRequest r : requests) {
            box.addView(row(fragment, context, sheet, engine, box, r, openChat));
        }
    }

    private static LinearLayout row(BaseFragment fragment, Context context, BottomSheet sheet, SecuredEngine engine, LinearLayout box,
                                    ContactRequest r, OpenChat openChat) {
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(14), 0, dp(4));

        final TextView name = Kit.text(context, "", 16, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setText(Emoji.replaceEmoji(safeName(context, r.getDisplayName()), name.getPaint().getFontMetricsInt(), false));
        row.addView(name, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        // The name is the sender's claim: say so, next to when it came. Plain text, never a link.
        final TextView meta = Kit.text(context, "", 13, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        final String when = DateUtils.getRelativeTimeSpanString(r.getReceivedAtMs(), System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString();
        meta.setText(context.getString(R.string.secmy_req_unverified, when));
        row.addView(meta, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        final TextView error = Kit.text(context, "", 13, Kit.color(Theme.key_text_RedBold), false);
        error.setVisibility(android.view.View.GONE);

        final LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        final TextView reject = Kit.button(context, context.getString(R.string.secmy_req_reject), false);
        final TextView accept = Kit.button(context, context.getString(R.string.secmy_req_accept), true);
        buttons.addView(reject, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        buttons.addView(accept, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
        row.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        row.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        final long id = r.getRequestId();
        accept.setOnClickListener(v -> {
            lock(accept, reject, false);
            try {
                engine.acceptRequest(id, result -> AndroidUtilities.runOnUIThread(() -> {
                    if (result instanceof SecuredResult.Ok) {
                        final long chatId = ((SecuredResult.Ok<Long>) result).getValue();
                        if (sheet.isShowing()) sheet.dismiss();
                        if (fragment.getParentActivity() != null) openChat.open(chatId);
                    } else {
                        fail(context, error, accept, reject, ((SecuredResult.Err) result).getError());
                    }
                }));
            } catch (Throwable t) {
                fail(context, error, accept, reject, null);
            }
        });
        reject.setOnClickListener(v -> {
            lock(accept, reject, false);
            try {
                engine.rejectRequest(id, result -> AndroidUtilities.runOnUIThread(() -> {
                    if (result instanceof SecuredResult.Ok) {
                        if (sheet.isShowing()) fill(fragment, context, sheet, engine, box, openChat);
                    } else {
                        fail(context, error, accept, reject, ((SecuredResult.Err) result).getError());
                    }
                }));
            } catch (Throwable t) {
                fail(context, error, accept, reject, null);
            }
        });
        return row;
    }

    private static void lock(TextView accept, TextView reject, boolean enabled) {
        accept.setEnabled(enabled);
        reject.setEnabled(enabled);
        accept.setAlpha(enabled ? 1f : 0.5f);
        reject.setAlpha(enabled ? 1f : 0.5f);
    }

    private static void fail(Context context, TextView view, TextView accept, TextView reject, SecuredError e) {
        lock(accept, reject, true);
        final String m = e == null || e.getMessage() == null || e.getMessage().isEmpty()
                ? context.getString(R.string.sec_bk_err_unknown) : e.getMessage();
        view.setText(context.getString(R.string.secmy_req_failed, m));
        view.setVisibility(android.view.View.VISIBLE);
    }

    /** One line, no line breaks, capped; empty becomes "someone". The result is only ever drawn as text. */
    private static String safeName(Context context, String raw) {
        String s = raw == null ? "" : raw.replaceAll("[\\r\\n\\t\\u2028\\u2029]+", " ").trim();
        if (s.codePointCount(0, s.length()) > NAME_MAX) {
            s = s.substring(0, s.offsetByCodePoints(0, NAME_MAX));
        }
        return s.isEmpty() ? context.getString(R.string.secmy_req_noname) : s;
    }
}
