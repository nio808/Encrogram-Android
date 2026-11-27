package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The short terms of use of Secured: shown once before a profile is created, a group is joined or a link is connected
 * ({@link #ensureAccepted}), and read-only from Settings ({@link #showReadOnly}). Reuse level 1: Telegram's
 * BottomSheet on our ResourcesProvider, through Kit.show so it carries FLAG_SECURE. The only thing stored is one
 * boolean in Secured's own UI preferences; no Telegram data, no network.
 */
final class SecuredTermsSheet {

    private static final String KEY_ACCEPTED = "terms_accepted_v1";

    private SecuredTermsSheet() {}

    static boolean isAccepted(Context c) {
        try {
            return c.getApplicationContext().getSharedPreferences(SecuredUi.UI_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ACCEPTED, false);
        } catch (Throwable t) {
            return false;   // when unsure, ask again
        }
    }

    private static void markAccepted(Context c) {
        try {
            final SharedPreferences p = c.getApplicationContext().getSharedPreferences(SecuredUi.UI_PREFS, Context.MODE_PRIVATE);
            p.edit().putBoolean(KEY_ACCEPTED, true).apply();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Runs [onAccepted] at once when the terms were agreed before, else after "Agree". "Not now" does nothing.
     * Returns false only when nothing ran and no sheet showed (no activity, or a screen transition), so a caller holding
     * something to do (a pending link) can keep it for later.
     */
    static boolean ensureAccepted(BaseFragment fragment, Runnable onAccepted) {
        final Context c = fragment != null ? fragment.getParentActivity() : null;
        if (c == null) return false;
        if (isAccepted(c)) {
            onAccepted.run();
            return true;
        }
        return show(fragment, c, onAccepted);
    }

    /** Settings: the same text with a Close button. */
    static void showReadOnly(BaseFragment fragment) {
        final Context c = fragment != null ? fragment.getParentActivity() : null;
        if (c != null) show(fragment, c, null);
    }

    private static boolean show(BaseFragment fragment, Context c, Runnable onAccepted) {
        final LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(16));
        box.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(Kit.text(c, c.getString(R.string.secsafe_terms_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true));
        if (onAccepted != null) {
            box.addView(Kit.text(c, c.getString(R.string.secsafe_terms_intro), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        }
        final int[] points = {R.string.secsafe_terms_1, R.string.secsafe_terms_2, R.string.secsafe_terms_3, R.string.secsafe_terms_4, R.string.secsafe_terms_5};
        for (int p : points) {
            final TextView t = Kit.text(c, "•  " + c.getString(p), 15, Kit.color(Theme.key_windowBackgroundWhiteBlackText), false);
            t.setLineSpacing(dp(2), 1f);
            box.addView(t, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
        }

        final BottomSheet.Builder builder = new BottomSheet.Builder(c, true, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();
        if (onAccepted != null) {
            final TextView agree = Kit.button(c, c.getString(R.string.secsafe_terms_agree), true);
            agree.setOnClickListener(v -> {
                markAccepted(c);
                sheet.dismiss();
                onAccepted.run();
            });
            box.addView(agree, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 20, 0, 0));
            final TextView notNow = Kit.button(c, c.getString(R.string.secsafe_terms_not_now), false);
            notNow.setOnClickListener(v -> sheet.dismiss());
            box.addView(notNow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.NO_GRAVITY, 0, 8, 0, 0));
        } else {
            final TextView close = Kit.button(c, c.getString(R.string.secsafe_terms_close), false);
            close.setOnClickListener(v -> sheet.dismiss());
            box.addView(close, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 20, 0, 0));
        }
        return Kit.show(fragment, sheet) != null;
    }
}
