package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.RadioColorCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.ReportReason;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredResult;

/**
 * "Report message" for someone else's message in a group: a reason, an optional comment, and the engine's
 * {@link SecuredEngine#reportMessage}. The report goes only to the group's moderators, end to end encrypted. Reuse
 * level 1: BottomSheet and RadioColorCell on our ResourcesProvider, shown through Kit.show (FLAG_SECURE). The comment
 * is user content: never logged, and the keyboard doesn't learn it.
 */
final class SecuredReportSheet {

    static final int MAX_COMMENT = 1024;

    /** The reasons and their labels, shared with {@link SecuredAbuseSheet} (same list, same order). */
    static final ReportReason[] REASONS = {ReportReason.SPAM, ReportReason.ILLEGAL_CONTENT, ReportReason.COMMUNITY_RULES, ReportReason.PROFILE, ReportReason.OTHER};
    static final int[] REASON_LABELS = {R.string.secsafe_reason_spam, R.string.secsafe_reason_illegal, R.string.secsafe_reason_rules,
            R.string.secsafe_reason_profile, R.string.secsafe_reason_other};

    private SecuredReportSheet() {}

    static void show(BaseFragment fragment, SecuredEngine engine, long chatId, long messageId) {
        final Context c = fragment != null ? fragment.getParentActivity() : null;
        if (c == null || engine == null) return;

        final ReportReason[] reasons = REASONS;
        final int[] labels = REASON_LABELS;
        final int[] chosen = {-1};

        final LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(Kit.text(c, c.getString(R.string.secsafe_report_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        box.addView(Kit.text(c, c.getString(R.string.secsafe_report_info), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 8));

        final RadioColorCell[] cells = new RadioColorCell[reasons.length];
        for (int i = 0; i < reasons.length; i++) {
            final int index = i;
            final RadioColorCell cell = new RadioColorCell(c, SecuredResourcesProvider.get());
            cell.setCheckColor(Kit.color(Theme.key_radioBackground), SecuredResourcesProvider.accentFill());
            cell.setTextAndValue(c.getString(labels[i]), false);
            cell.setOnClickListener(v -> {
                chosen[0] = index;
                for (int j = 0; j < cells.length; j++) cells[j].setChecked(j == index, true);
            });
            cells[i] = cell;
            box.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        final EditText comment = new EditText(c);
        comment.setHint(R.string.secsafe_report_comment_hint);
        comment.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        comment.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        comment.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        comment.setFilters(new InputFilter[]{new InputFilter.LengthFilter(MAX_COMMENT)});
        comment.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        comment.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);   // keyboard doesn't learn the comment
        comment.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        comment.setMinLines(2);
        comment.setMaxLines(5);
        comment.setPadding(dp(14), dp(12), dp(14), dp(12));
        comment.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        box.addView(comment, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));

        final TextView error = Kit.text(c, "", 14, Kit.color(Theme.key_text_RedBold), false);
        error.setVisibility(View.GONE);
        box.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        final TextView send = Kit.button(c, c.getString(R.string.secsafe_report_send), true);
        box.addView(send, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 4));

        final BottomSheet.Builder builder = new BottomSheet.Builder(c, true, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();

        final boolean[] busy = {false};
        send.setOnClickListener(v -> {
            if (busy[0]) return;
            if (chosen[0] < 0) {   // no reason yet: nudge, don't send
                for (RadioColorCell cell : cells) AndroidUtilities.shakeViewSpring(cell, 3);
                return;
            }
            busy[0] = true;
            send.setAlpha(0.5f);
            final String text = comment.getText().toString().trim();
            try {
                engine.reportMessage(chatId, messageId, reasons[chosen[0]], text, result -> AndroidUtilities.runOnUIThread(() -> {
                    busy[0] = false;
                    send.setAlpha(1f);
                    if (result instanceof SecuredResult.Err) {
                        final String m = ((SecuredResult.Err) result).getError().getMessage();
                        error.setText(c.getString(R.string.secsafe_report_failed, m == null || m.isEmpty() ? c.getString(R.string.sec_bk_err_unknown) : m));
                        error.setVisibility(View.VISIBLE);
                        return;
                    }
                    sheet.dismiss();
                    if (fragment.getParentActivity() != null) {
                        Kit.showBulletin(fragment, BulletinFactory.of(fragment).createSimpleBulletin(org.telegram.messenger.R.raw.chats_infotip,
                                c.getString(R.string.secsafe_report_sent)));
                    }
                }));
            } catch (Throwable t) {
                busy[0] = false;
                send.setAlpha(1f);
                error.setText(c.getString(R.string.secsafe_report_failed, c.getString(R.string.sec_bk_err_unknown)));
                error.setVisibility(View.VISIBLE);
            }
        });
        Kit.show(fragment, sheet);
    }
}
