package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import java.util.function.Consumer;
import java.util.function.Supplier;

import app.encrogram.core.api.NameLookup;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredNames;
import app.encrogram.core.api.SecuredResult;

/**
 * "Get an @name": type a label (checked live with {@link SecuredNames#label}), Check it on our names host, then "Ask for
 * @name". Asking remembers the label ({@code setRequestedName}) and opens the user's mail app with a draft
 * ({@link SecuredNameMail}); nothing is sent by the app. Explicit phases: EDITING, CHECKING, TAKEN, FREE, ASKING; any
 * edit goes back to EDITING, so a "free" answer never outlives the label it was for. Reuse level 1 (BottomSheet,
 * Kit, the A4 mail launcher). Labels are never logged.
 */
final class SecuredNameSheet {

    private enum Phase { EDITING, CHECKING, TAKEN, FREE, ASKING }

    private SecuredNameSheet() {}

    /** [onAsked] gets the label once it is remembered, before the mail app opens. */
    static void show(BaseFragment fragment, SecuredEngine engine, String suffix, Supplier<String> link, Consumer<String> onAsked) {
        final Context c = fragment.getParentActivity();
        final String address = SecuredUi.reportAddress();
        if (c == null || address == null || engine == null) return;

        final Phase[] phase = {Phase.EDITING};
        final String[] label = {null};   // the valid label now typed, or null

        final LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.addView(Kit.text(c, c.getString(R.string.secname_sheet_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        box.addView(Kit.text(c, c.getString(R.string.secname_sheet_info), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));

        final EditText input = new EditText(c);
        input.setHint(R.string.secname_sheet_hint);
        input.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        input.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(SecuredNames.MAX_LEN + 1 + suffix.length() + 1)});
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setSingleLine(true);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        box.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        final TextView preview = Kit.text(c, c.getString(R.string.secname_sheet_rules), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        box.addView(preview, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        final TextView result = Kit.text(c, "", 14, Kit.color(Theme.key_text_RedBold), false);
        result.setVisibility(View.GONE);
        box.addView(result, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        final TextView check = Kit.button(c, c.getString(R.string.secname_check), true);
        box.addView(check, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 4));
        final TextView ask = Kit.button(c, "", true);
        ask.setVisibility(View.GONE);
        box.addView(ask, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 4, 0, 4));

        final BottomSheet.Builder builder = new BottomSheet.Builder(c, true, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();

        input.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                phase[0] = Phase.EDITING;   // whatever was checked was for another text
                label[0] = SecuredNames.label(s.toString(), suffix);
                preview.setText(label[0] != null ? c.getString(R.string.secname_sheet_preview, SecuredNames.display(label[0]))
                        : c.getString(R.string.secname_sheet_rules));
                result.setVisibility(View.GONE);
                ask.setVisibility(View.GONE);
                check.setVisibility(View.VISIBLE);
                check.setEnabled(label[0] != null);
                check.setText(R.string.secname_check);
            }
        });
        check.setEnabled(false);

        check.setOnClickListener(v -> {
            final String asked = label[0];
            if (asked == null || phase[0] != Phase.EDITING) return;
            phase[0] = Phase.CHECKING;
            check.setEnabled(false);
            check.setText(R.string.secname_checking);
            result.setVisibility(View.GONE);
            try {
                engine.lookUpName(asked, r -> {
                    if (!sheet.isShowing() || phase[0] != Phase.CHECKING || !asked.equals(label[0])) return;   // late or stale
                    if (r instanceof SecuredResult.Ok) {
                        final NameLookup found = ((SecuredResult.Ok<NameLookup>) r).getValue();
                        check.setVisibility(View.GONE);
                        if (found instanceof NameLookup.Free) {
                            phase[0] = Phase.FREE;
                            ask.setText(c.getString(R.string.secname_ask, SecuredNames.display(asked)));
                            ask.setEnabled(true);
                            ask.setVisibility(View.VISIBLE);
                        } else {
                            phase[0] = Phase.TAKEN;
                            show(result, c.getString(R.string.secname_taken, SecuredNames.display(asked)));
                        }
                    } else {
                        phase[0] = Phase.EDITING;
                        check.setEnabled(true);
                        check.setText(R.string.secname_check);
                        show(result, c.getString(R.string.secname_failed, ((SecuredResult.Err) r).getError().getMessage()));
                    }
                });
            } catch (Throwable t) {
                phase[0] = Phase.EDITING;
                check.setEnabled(true);
                check.setText(R.string.secname_check);
                show(result, c.getString(R.string.secname_failed, t.getClass().getSimpleName()));
            }
        });

        ask.setOnClickListener(v -> {
            final String asked = label[0];
            if (asked == null || phase[0] != Phase.FREE) return;
            phase[0] = Phase.ASKING;
            ask.setEnabled(false);
            try {
                engine.setRequestedName(asked, r -> {
                    if (r instanceof SecuredResult.Ok) {
                        // Remembered even if the sheet was closed meanwhile; the section then shows "waiting".
                        if (sheet.isShowing()) sheet.dismiss();
                        onAsked.accept(asked);
                        if (!SecuredAbuseSheet.launchMail(fragment.getParentActivity(),
                                SecuredNameMail.mailto(address, SecuredNameMail.Kind.REQUEST, asked, suffix, link.get()))) {
                            Toast.makeText(c.getApplicationContext(), R.string.secabuse_no_mail, Toast.LENGTH_LONG).show();
                        }
                    } else if (sheet.isShowing()) {
                        phase[0] = Phase.FREE;
                        ask.setEnabled(true);
                        show(result, c.getString(R.string.secname_failed, ((SecuredResult.Err) r).getError().getMessage()));
                    }
                });
            } catch (Throwable t) {
                phase[0] = Phase.FREE;
                ask.setEnabled(true);
                show(result, c.getString(R.string.secname_failed, t.getClass().getSimpleName()));
            }
        });
        Kit.show(fragment, sheet);
        input.requestFocus();
    }

    private static void show(TextView view, String message) {
        view.setText(message);
        view.setVisibility(View.VISIBLE);
    }
}
