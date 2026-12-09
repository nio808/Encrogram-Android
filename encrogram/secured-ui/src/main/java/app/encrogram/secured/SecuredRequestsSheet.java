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

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 * <p>
 * Each request on screen is in one state: waiting for the user, busy (an Accept or Reject is on its way: both buttons
 * locked), or failed (the engine's reason under it, buttons back). The sheet keeps that per request id and draws every
 * row from it, so rebuilding the list after another row's Reject never unlocks a row that is still busy, and a failure
 * that comes back after a rebuild still shows (review 28 Nov 2026).
 */
final class SecuredRequestsSheet {

    /** Opens the chat the engine created for an accepted request. */
    interface OpenChat {
        void open(long chatId);
    }

    private static final int NAME_MAX = Kit.NAME_MAX_CHARS;

    private final BaseFragment fragment;
    private final Context context;
    private final SecuredEngine engine;
    private final OpenChat openChat;
    private final LinearLayout box;
    private final BottomSheet sheet;
    /** Requests with an Accept or Reject on its way. */
    private final Set<Long> busy = new HashSet<>();
    /** Requests whose last Accept or Reject failed, with the reason to show. */
    private final Map<Long, String> failed = new HashMap<>();

    private SecuredRequestsSheet(BaseFragment fragment, Context context, SecuredEngine engine, OpenChat openChat) {
        this.fragment = fragment;
        this.context = context;
        this.engine = engine;
        this.openChat = openChat;
        box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(24));
        final ScrollView scroll = new ScrollView(context);
        scroll.addView(box);
        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        builder.setCustomView(scroll);
        sheet = builder.create();
    }

    static void show(BaseFragment fragment, SecuredEngine engine, OpenChat openChat) {
        final Context context = fragment.getParentActivity();
        if (context == null || engine == null) return;
        final SecuredRequestsSheet s = new SecuredRequestsSheet(fragment, context, engine, openChat);
        s.fill();
        if (s.box.getChildCount() == 0) return;   // nothing waiting
        Kit.show(fragment, s.sheet);
    }

    /** Rebuilds the column from the engine's current list and each request's state; closes the sheet when none are left. */
    private void fill() {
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
            box.addView(row(r));
        }
    }

    private void refill() {
        if (sheet.isShowing()) fill();
    }

    private LinearLayout row(ContactRequest r) {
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

        final long id = r.getRequestId();
        final LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        final TextView reject = Kit.button(context, context.getString(R.string.secmy_req_reject), false);
        final TextView accept = Kit.button(context, context.getString(R.string.secmy_req_accept), true);
        buttons.addView(reject, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        buttons.addView(accept, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
        row.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        lock(accept, reject, !busy.contains(id));

        final String why = failed.get(id);
        if (why != null) {
            final TextView error = Kit.text(context, context.getString(R.string.secmy_req_failed, why), 13, Kit.color(Theme.key_text_RedBold), false);
            row.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
        }

        accept.setOnClickListener(v -> start(id, true));
        reject.setOnClickListener(v -> start(id, false));
        return row;
    }

    /** Accept or Reject [id]: busy until the engine answers; every answer redraws the list from the states. */
    private void start(long id, boolean accept) {
        if (accept && SecuredPlanGate.isLocked(engine)) {   // paid gate: accepting makes a queue on our relay
            SecuredPlanGate.showCodeSheet(fragment, null);
            return;
        }
        if (!busy.add(id)) return;
        failed.remove(id);
        refill();
        try {
            if (accept) {
                engine.acceptRequest(id, result -> AndroidUtilities.runOnUIThread(() -> {
                    busy.remove(id);
                    if (result instanceof SecuredResult.Ok) {
                        final long chatId = ((SecuredResult.Ok<Long>) result).getValue();
                        if (sheet.isShowing()) sheet.dismiss();
                        if (fragment.getParentActivity() != null) openChat.open(chatId);
                    } else {
                        final SecuredError e = ((SecuredResult.Err) result).getError();
                        if (!SecuredPlanGate.offerCodeFor(fragment, e)) failed.put(id, reason(e));   // locked: the code sheet
                        refill();
                    }
                }));
            } else {
                engine.rejectRequest(id, result -> AndroidUtilities.runOnUIThread(() -> {
                    busy.remove(id);
                    if (result instanceof SecuredResult.Err) {
                        final SecuredError e = ((SecuredResult.Err) result).getError();
                        if (!SecuredPlanGate.offerCodeFor(fragment, e)) failed.put(id, reason(e));   // locked: the code sheet
                    }
                    refill();
                }));
            }
        } catch (Throwable t) {
            busy.remove(id);
            failed.put(id, reason(null));
            refill();
        }
    }

    private String reason(SecuredError e) {
        return e == null || e.getMessage() == null || e.getMessage().isEmpty()
                ? context.getString(R.string.sec_bk_err_unknown) : e.getMessage();
    }

    private static void lock(TextView accept, TextView reject, boolean enabled) {
        accept.setEnabled(enabled);
        reject.setEnabled(enabled);
        accept.setAlpha(enabled ? 1f : 0.5f);
        reject.setAlpha(enabled ? 1f : 0.5f);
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
