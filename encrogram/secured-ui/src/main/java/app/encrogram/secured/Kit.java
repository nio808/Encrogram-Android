package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.text.InputFilter;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.ItemOptions;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Small view helpers for the Secured screens. Colours come from our provider, so they follow the theme. */
final class Kit {

    private Kit() {}

    /** A dialog or sheet is its own window, so the activity's FLAG_SECURE does not cover it: no screenshots, blank in Recents. */
    static void secure(Dialog d) {
        if (d != null && d.getWindow() != null) d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    /**
     * Telegram's story viewer and payment screen clear the activity's FLAG_SECURE directly, behind FlagSecureReason's back.
     * Call when a Secured screen becomes visible again: puts the flag back only while some Secured screen holds a reason.
     */
    static void reassertSecure(android.app.Activity activity) {
        if (activity == null || activity.getWindow() == null) return;
        if (org.telegram.messenger.FlagSecureReason.isSecuredNow(activity.getWindow())) {
            activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        }
    }

    /**
     * A tablet's pane re-layout (LaunchActivity.checkLayout) runs onFragmentDestroy and then onFragmentCreate on the same
     * screen and keeps its view. BaseFragment's own part of that destroy is undone here: finished (finishFragment and
     * removeSelfFromStack, which a wipe uses to close the screen, would do nothing) and the action bar switched off (its
     * back arrow). Called from onFragmentCreate when the view was kept.
     */
    static void reviveFragment(BaseFragment fragment) {
        fragment.isFinished = false;
        fragment.setFinishing(false);
        final org.telegram.ui.ActionBar.ActionBar bar = fragment.getActionBar();
        if (bar != null) bar.setEnabled(true);
    }

    // ---- what a screen shows, for the passcode's cover ------------------------------------------------------------
    //
    // Every dialog, sheet and popup a Secured screen opens is remembered per screen (weak keys and weak values: a closed
    // screen or dialog is simply forgotten), so the cover can close them all (dismissAll). While a screen is covered,
    // show and showOver open nothing: a late callback (a picker result, a timer, an engine answer) must not put a sheet
    // on top of the cover. Main thread only.

    private static final Map<BaseFragment, ArrayList<WeakReference<Object>>> shown = new WeakHashMap<>();
    private static final Set<BaseFragment> covered = Collections.newSetFromMap(new WeakHashMap<>());

    /**
     * The one way a Secured screen shows a dialog or sheet: FLAG_SECURE first, then Telegram's showDialog. Null during a
     * screen transition, and while the passcode covers the screen (callers already treat null as "not shown").
     */
    static Dialog show(BaseFragment fragment, Dialog d) {
        secure(d);
        if (covered.contains(fragment)) return null;
        final Dialog result = fragment.showDialog(d);
        if (result != null) remember(fragment, result);
        return result;
    }

    /**
     * For the lock's own dialogs ("Forgot passcode?", "Erase everything?") and the few that reveal nothing of Secured
     * (signing in to Telegram): shown over the cover too, still secured and remembered.
     */
    static Dialog showAlways(BaseFragment fragment, Dialog d) {
        secure(d);
        final Dialog result = fragment.showDialog(d);
        if (result != null) remember(fragment, result);
        return result;
    }

    /**
     * A dialog or sheet on top of one the screen already shows (showDialog would close that one): FLAG_SECURE, shown,
     * remembered. Null, and nothing shown, while the passcode covers the screen.
     */
    static Dialog showOver(BaseFragment fragment, Dialog d) {
        secure(d);
        if (fragment == null || covered.contains(fragment)) return null;
        d.show();
        remember(fragment, d);
        return d;
    }

    /** A Dialog, PopupWindow or Telegram ItemOptions menu the screen opened itself, so {@link #dismissAll} closes it. */
    static void remember(BaseFragment fragment, Object window) {
        if (fragment == null || window == null) return;
        ArrayList<WeakReference<Object>> list = shown.get(fragment);
        if (list == null) {
            list = new ArrayList<>();
            shown.put(fragment, list);
        }
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).get() == null) list.remove(i);
        }
        list.add(new WeakReference<>(window));
    }

    /** Closes everything this screen showed through Kit, and Telegram's own dialog slot of the screen. */
    static void dismissAll(BaseFragment fragment) {
        if (fragment == null) return;
        final ArrayList<WeakReference<Object>> list = shown.remove(fragment);
        if (list != null) {
            for (WeakReference<Object> ref : list) dismiss(ref.get());
        }
        try {
            fragment.dismissCurrentDialog();
        } catch (Throwable ignored) {
            // already gone
        }
    }

    /** The passcode covers [fragment] (true) or no longer does: {@link #show} and {@link #showOver} follow it. */
    static void setCovered(BaseFragment fragment, boolean on) {
        if (fragment == null) return;
        if (on) covered.add(fragment);
        else covered.remove(fragment);
    }

    static boolean isCovered(BaseFragment fragment) {
        return fragment != null && covered.contains(fragment);
    }

    /**
     * The one way a Secured screen shows a bulletin. Telegram adds a bulletin to the screen's parent, above the
     * passcode's (or a group's) cover, so nothing shows while [fragment] is covered: an "action failed" or "copied"
     * line, or the recorder's "stopped", would sit on the lock screen. Null when not shown.
     */
    static Bulletin showBulletin(BaseFragment fragment, Bulletin bulletin) {
        if (fragment == null || bulletin == null || isCovered(fragment)) return null;
        return bulletin.show();
    }

    /**
     * A system toast for an answer that can arrive late (its sheet or screen may be gone). A toast is drawn above every
     * window, the cover included, so nothing shows while Secured is covered (the passcode, a lock that can't be read,
     * a wipe). Under the cover the answer is dropped, as the cover's own rule: nothing of Secured above it.
     */
    static void toast(Context context, CharSequence text, int duration) {
        if (context == null || text == null || SecuredLockCurtain.coveredNow()) return;
        Toast.makeText(context, text, duration).show();
    }

    static void toast(Context context, int textRes, int duration) {
        if (context == null) return;
        toast(context, context.getString(textRes), duration);
    }

    private static void dismiss(Object window) {
        try {
            if (window instanceof Dialog) {
                if (((Dialog) window).isShowing()) ((Dialog) window).dismiss();
            } else if (window instanceof PopupWindow) {
                if (((PopupWindow) window).isShowing()) ((PopupWindow) window).dismiss();
            } else if (window instanceof ItemOptions) {
                ((ItemOptions) window).dismiss();
            }
        } catch (Throwable ignored) {
            // its window is gone already
        }
    }

    /**
     * A PopupWindow (message menu, "more" menu) is its own window too and has no getWindow(): once its content is attached,
     * add FLAG_SECURE to the window's layout params. Safe to call before or after the popup shows; it re-applies on every show.
     */
    static void securePopup(View content) {
        if (content == null) return;
        if (content.isAttachedToWindow()) {
            secureRootWindow(content);
        }
        content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                v.post(() -> secureRootWindow(v));
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
        });
    }

    static void securePopup(PopupWindow popup) {
        if (popup != null) securePopup(popup.getContentView());
    }

    private static void secureRootWindow(View v) {
        try {
            final View root = v.getRootView();
            final ViewGroup.LayoutParams lp = root.getLayoutParams();
            if (!(lp instanceof WindowManager.LayoutParams)) return;
            final WindowManager.LayoutParams p = (WindowManager.LayoutParams) lp;
            if ((p.flags & WindowManager.LayoutParams.FLAG_SECURE) != 0) return;
            p.flags |= WindowManager.LayoutParams.FLAG_SECURE;
            final WindowManager wm = (WindowManager) v.getContext().getSystemService(Context.WINDOW_SERVICE);
            if (wm != null) wm.updateViewLayout(root, p);
        } catch (Throwable ignored) {
            // popup already gone
        }
    }

    static int color(int key) {
        return SecuredResourcesProvider.get().getColor(key);
    }

    /**
     * Avatar and name colour input: a stable hash of the trimmed display name (String.hashCode is specified, so it is the
     * same on every phone), never a local chat or member id. Telegram's AvatarDrawable colour set picks from it.
     */
    static long colorKey(String name) {
        return name == null ? 0 : name.trim().hashCode();
    }

    /**
     * The one place that sets a Secured avatar's colour and initials. {@code colorKey} is {@link ChatRowMapper#colorId}
     * of the chat id (or a member id), so a chat has the same colour in the list, the header and its info screen.
     * AvatarDrawable takes initials from first and last name, and its single-string path mis-reads a two-word title
     * ("Team Test" gives "TE"), so pass the first and last word ("TT"), see {@link #initialWords}.
     */
    static void setAvatar(AvatarDrawable d, long ignoredLocalId, String name) {
        final String shown = name == null ? "" : name.trim();
        final long colorKey = colorKey(shown);   // the full name, symbols included: the colour never changes (H9)
        final String[] words = initialWords(shown);
        d.setInfo(colorKey, words[0], words[1]);
    }

    /**
     * H9: the first and last name AvatarDrawable takes its initials from. Words with no letter or digit ("<", "🙂", "-")
     * are skipped and each word starts at its first letter or digit, so "Harsh A <b>" gives "HB", not "H<". A name with no
     * letter or digit at all keeps the old split (an emoji-only name still shows its emoji). Pure Java, for the unit test.
     */
    static String[] initialWords(String shown) {
        final ArrayList<String> words = new ArrayList<>();
        for (String w : shown.split("\\s+")) {
            for (int i = 0; i < w.length(); ) {
                final int cp = w.codePointAt(i);
                if (Character.isLetterOrDigit(cp)) {
                    words.add(w.substring(i));
                    break;
                }
                i += Character.charCount(cp);
            }
        }
        if (words.isEmpty()) {
            final int sp = shown.lastIndexOf(' ');
            return new String[]{sp > 0 ? shown.substring(0, sp).trim() : shown, sp > 0 ? shown.substring(sp + 1) : null};
        }
        return new String[]{words.get(0), words.size() > 1 ? words.get(words.size() - 1) : null};
    }

    /** The engine's limit for a Secured display name, in characters (code points), the way the core counts them. */
    static final int NAME_MAX_CHARS = 50;

    /** H8: the one cap for the Secured name fields (profile, Settings, new group): stops typing and pasting at 50 characters. */
    static InputFilter nameLengthFilter() {
        return (source, start, end, dest, dstart, dend) -> capInsert(NAME_MAX_CHARS, source, start, end, dest, dstart, dend);
    }

    /**
     * The InputFilter rule, counted in code points so an emoji counts once and a surrogate pair is never cut in half:
     * null keeps the edit, otherwise the part of {@code source[start, end)} that still fits. Pure Java, for the unit test.
     */
    static CharSequence capInsert(int max, CharSequence source, int start, int end, CharSequence dest, int dstart, int dend) {
        final int kept = Character.codePointCount(dest, 0, dstart) + Character.codePointCount(dest, dend, dest.length());
        final int room = max - kept;
        if (Character.codePointCount(source, start, end) <= room) return null;
        if (room <= 0) return "";
        return source.subSequence(start, Character.offsetByCodePoints(source, start, room));
    }

    static TextView text(Context context, CharSequence s, float sp, int color, boolean bold) {
        final TextView t = new TextView(context);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(AndroidUtilities.bold());
        return t;
    }

    static GradientDrawable roundRect(int fill, float radiusDp) {
        final GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    /** A rounded button: filled with the accent colour, or text-only in the accent colour. */
    static TextView button(Context context, CharSequence label, boolean filled) {
        final TextView b = text(context, label, 16, filled ? 0xFFFFFFFF : SecuredResourcesProvider.accentText(), true);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(48));
        b.setPadding(dp(20), 0, dp(20), 0);
        b.setClickable(true);
        b.setFocusable(true);
        final int ripple = ColorUtils.setAlphaComponent(filled ? 0xFFFFFFFF : SecuredResourcesProvider.accentFill(), 0x33);
        final GradientDrawable shape = filled ? roundRect(SecuredResourcesProvider.accentFill(), 10) : roundRect(0x00000000, 10);
        if (!filled) {
            shape.setStroke(dp(1), ColorUtils.setAlphaComponent(SecuredResourcesProvider.accentFill(), 0x80));
        }
        final GradientDrawable mask = roundRect(0xFFFFFFFF, 10);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), shape, mask));
        return b;
    }

    /** A large lock in a soft indigo disc, for empty and onboarding states. */
    static final class LockBadge extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        LockBadge(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int w, int h) {
            setMeasuredDimension(dp(96), dp(96));
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            final float cx = getWidth() / 2f, cy = getHeight() / 2f;
            final int accent = SecuredResourcesProvider.accentFill();
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(ColorUtils.setAlphaComponent(accent, 0x22));
            canvas.drawCircle(cx, cy, dp(48), paint);
            LockIcon.draw(canvas, paint, cx, cy, dp(44), SecuredResourcesProvider.accentText(),
                    ColorUtils.compositeColors(ColorUtils.setAlphaComponent(accent, 0x22), Kit.color(Theme.key_windowBackgroundWhite)));
        }
    }
}
