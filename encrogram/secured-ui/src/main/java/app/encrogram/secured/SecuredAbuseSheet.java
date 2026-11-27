package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.InputFilter;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Cells.RadioColorCell;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.FormattedText;
import app.encrogram.core.api.ReportReason;
import app.encrogram.secured.SecuredAbuseReport.Kind;

/**
 * "Report to Encrogram" (a message, a contact, a group) and "Send feedback" (Play's user-content rule: a report the
 * developer can act on). A small sheet that collects a reason, a comment and what the user agrees to include, then
 * opens the user's own mail app with a {@code mailto:} draft; the user reads it and sends it. Nothing is sent by us,
 * nothing is logged, and no Telegram path is used (not Browser, not share, not analytics). Reuse level 2: the same
 * BottomSheet, RadioColorCell and reason list as {@link SecuredReportSheet}, shown through Kit.show (FLAG_SECURE).
 * <p>
 * Every entry point checks {@link #available()} first: while no report address is configured, nothing shows.
 */
final class SecuredAbuseSheet {

    private SecuredAbuseSheet() {}

    /** True when the build has a report address: the menu items and rows are added only then. */
    static boolean available() {
        return SecuredUi.reportEnabled();
    }

    /** A message: its text is offered only when it has some (secret runs hidden, media never). */
    static void showForMessage(BaseFragment fragment, FormattedText formatted, String rawText, boolean hasText, String senderName) {
        final String shareable = hasText ? SecuredAbuseReport.shareableMessageText(formatted, rawText) : null;
        show(fragment, Kind.MESSAGE, shareable, senderName);
    }

    static void showForChat(BaseFragment fragment, boolean group, String name) {
        show(fragment, group ? Kind.GROUP : Kind.CONTACT, null, name);
    }

    static void showFeedback(BaseFragment fragment) {
        show(fragment, Kind.FEEDBACK, null, null);
    }

    private static void show(BaseFragment fragment, Kind kind, String messageText, String name) {
        final Context c = fragment != null ? fragment.getParentActivity() : null;
        final String address = SecuredUi.reportAddress();
        if (c == null || address == null) return;
        final boolean feedback = kind == Kind.FEEDBACK;
        final boolean canQuote = messageText != null && !messageText.trim().isEmpty();
        final String shownName = name != null && !name.trim().isEmpty() ? SecuredAbuseReport.clip(name.trim(), SecuredAbuseReport.MAX_NAME) : null;

        final ReportReason[] reasons = SecuredReportSheet.REASONS;
        final int[] chosen = {-1};

        final LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.addView(Kit.text(c, c.getString(feedback ? R.string.secabuse_feedback_title : R.string.secabuse_report_title), 20,
                Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        box.addView(Kit.text(c, c.getString(R.string.secabuse_info), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 8));

        final RadioColorCell[] cells = new RadioColorCell[feedback ? 0 : reasons.length];
        for (int i = 0; i < cells.length; i++) {
            final int index = i;
            final RadioColorCell cell = new RadioColorCell(c, SecuredResourcesProvider.get());
            cell.setCheckColor(Kit.color(Theme.key_radioBackground), SecuredResourcesProvider.accentFill());
            cell.setTextAndValue(c.getString(SecuredReportSheet.REASON_LABELS[i]), false);
            cell.setOnClickListener(v -> {
                chosen[0] = index;
                for (int j = 0; j < cells.length; j++) cells[j].setChecked(j == index, true);
            });
            cells[i] = cell;
            box.addView(cell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        final EditText comment = new EditText(c);
        comment.setHint(feedback ? R.string.secabuse_feedback_hint : R.string.secabuse_comment_hint);
        comment.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        comment.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        comment.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        comment.setFilters(new InputFilter[]{new InputFilter.LengthFilter(SecuredAbuseReport.MAX_COMMENT)});
        comment.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        comment.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);   // the keyboard doesn't learn it
        comment.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        comment.setMinLines(feedback ? 4 : 2);
        comment.setMaxLines(6);
        comment.setPadding(dp(14), dp(12), dp(14), dp(12));
        comment.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        box.addView(comment, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));

        // Both boxes start off: the mail holds only what the user ticks.
        final CheckBoxCell includeText = canQuote ? checkBox(c, c.getString(R.string.secabuse_include_text)) : null;
        if (includeText != null) {
            box.addView(includeText, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0, 8, 0, 0));
            box.addView(Kit.text(c, c.getString(R.string.secabuse_include_text_note), 12, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 12, 0, 12, 0));
        }
        final CheckBoxCell includeName = !feedback && shownName != null
                ? checkBox(c, c.getString(R.string.secabuse_include_name, shownName)) : null;
        if (includeName != null) {
            box.addView(includeName, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0, 4, 0, 0));
        }

        final TextView error = Kit.text(c, "", 14, Kit.color(Theme.key_text_RedBold), false);
        error.setVisibility(View.GONE);
        box.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        final TextView open = Kit.button(c, c.getString(R.string.secabuse_open_mail), true);
        box.addView(open, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 4));

        final ScrollView scroll = new ScrollView(c);
        scroll.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.addView(box, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final BottomSheet.Builder builder = new BottomSheet.Builder(c, true, SecuredResourcesProvider.get());
        builder.setCustomView(scroll);
        final BottomSheet sheet = builder.create();

        open.setOnClickListener(v -> {
            final String text = comment.getText().toString().trim();
            if (feedback ? text.isEmpty() : chosen[0] < 0) {   // nothing to send yet: nudge, don't open the mail app
                AndroidUtilities.shakeViewSpring(feedback ? comment : cells[0], 3);
                return;
            }
            final ReportReason reason = feedback ? null : reasons[chosen[0]];
            final String subject = SecuredAbuseReport.subject(kind, reason);
            final String body = SecuredAbuseReport.body(kind, reason, text,
                    includeText != null && includeText.isChecked() ? messageText : null,
                    includeName != null && includeName.isChecked() ? shownName : null);
            if (launchMail(fragment.getParentActivity(), SecuredAbuseReport.mailto(address, subject, body))) {
                sheet.dismiss();
            } else {
                error.setText(c.getString(R.string.secabuse_no_mail));
                error.setVisibility(View.VISIBLE);
            }
        });
        Kit.show(fragment, sheet);
    }

    private static CheckBoxCell checkBox(Context c, String label) {
        final CheckBoxCell cell = new CheckBoxCell(c, CheckBoxCell.TYPE_CHECK_BOX_DEFAULT, SecuredResourcesProvider.get());
        cell.setText(label, "", false, false);
        cell.setOnClickListener(v -> cell.setChecked(!cell.isChecked(), true));
        return cell;
    }

    /** The user's own mail app, with the draft filled in. False when the phone has none (the sheet stays open). */
    private static boolean launchMail(Activity activity, String mailto) {
        if (activity == null) return false;
        try {
            activity.startActivity(new Intent(Intent.ACTION_SENDTO, Uri.parse(mailto)));
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            return false;
        }
    }
}
