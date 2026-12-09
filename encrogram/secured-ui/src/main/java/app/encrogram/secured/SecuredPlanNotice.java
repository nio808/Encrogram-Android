package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The one plan notice: a sentence, an "Enter code" action and, for the grace notice, a close button. The list banner
 * (ended, grace) and the chat's replacement for the composer draw the same view, each inside its own frame, so the
 * wording and the action are the same everywhere. Reuse level 3: modelled on the backup banner's row.
 */
final class SecuredPlanNotice {

    final LinearLayout view;
    private final TextView text;
    private final TextView action;
    private final ImageView close;

    /**
     * @param textColor the colour of the sentence (the list and the chat panel differ).
     * @param onEnterCode opens the code entry ({@link SecuredPlanGate#showCodeSheet}).
     */
    SecuredPlanNotice(Context c, int textColor, Runnable onEnterCode) {
        view = new LinearLayout(c);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        final LinearLayout texts = new LinearLayout(c);
        texts.setOrientation(LinearLayout.VERTICAL);
        text = Kit.text(c, "", 15, textColor, false);
        texts.addView(text);
        action = Kit.text(c, c.getString(R.string.secplan_enter_code), 15, SecuredResourcesProvider.accentText(), true);
        action.setClickable(true);
        action.setPadding(0, 0, dp(16), 0);
        action.setMinHeight(dp(48));   // a full touch target; the label stays centred in it
        action.setMinWidth(dp(48));
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.setOnClickListener(v -> onEnterCode.run());
        texts.addView(action, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        view.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        close = new ImageView(c);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setImageResource(org.telegram.messenger.R.drawable.msg_close);
        close.setColorFilter(new android.graphics.PorterDuffColorFilter(Kit.color(Theme.key_windowBackgroundWhiteGrayText), android.graphics.PorterDuff.Mode.MULTIPLY));
        close.setContentDescription(c.getString(R.string.secplan_notice_dismiss));
        close.setVisibility(View.GONE);
        view.addView(close, LayoutHelper.createLinear(48, 48));
    }

    void setText(CharSequence message) {
        text.setText(message);
    }

    /** "Enter code" is offered, or hidden while the plan is already unlocked and the engine is catching up. */
    void setActionVisible(boolean visible) {
        action.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    /** Shows the close button, or hides it when [onDismiss] is null. */
    void setDismiss(Runnable onDismiss) {
        close.setVisibility(onDismiss != null ? View.VISIBLE : View.GONE);
        close.setOnClickListener(onDismiss != null ? v -> onDismiss.run() : null);
    }
}
