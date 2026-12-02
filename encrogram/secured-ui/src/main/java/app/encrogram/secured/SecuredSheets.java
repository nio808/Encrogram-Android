package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.LaunchActivity;

import app.encrogram.core.api.LinkCheck;
import app.encrogram.core.api.NameLookup;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredEngineKt;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredInvite;
import app.encrogram.core.api.SecuredNames;
import app.encrogram.core.api.SecuredResult;

/**
 * The invite sheet and the connect sheet, plus the small Android helpers Secured screens share (clipboard, share sheet,
 * opening a web address in the browser). Plain views on Telegram's BottomSheet; all data goes through the engine.
 * Nothing here uses Telegram's network, link preview or browser code.
 */
final class SecuredSheets {

    private SecuredSheets() {}

    // ---- invite ----------------------------------------------------------------------------------------------

    static void showInvite(BaseFragment fragment, SecuredEngine engine) {
        final Context context = fragment.getParentActivity();
        if (context == null || engine == null) return;

        final LinearLayout box = column(context);
        box.addView(title(context, R.string.sec_invite_title));

        final LinearLayout progressRow = new LinearLayout(context);
        progressRow.setOrientation(LinearLayout.HORIZONTAL);
        progressRow.setGravity(Gravity.CENTER_VERTICAL);
        final RadialProgressView spinner = new RadialProgressView(context, SecuredResourcesProvider.get());
        spinner.setSize(dp(22));
        spinner.setProgressColor(SecuredResourcesProvider.accentFill());
        progressRow.addView(spinner, LayoutHelper.createLinear(24, 24, 0, 0, 12, 0));
        progressRow.addView(Kit.text(context, context.getString(R.string.sec_invite_creating), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false));
        box.addView(progressRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 8));

        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();
        Kit.show(fragment, sheet);

        try {
            engine.createInvite(result -> {
                if (!sheet.isShowing()) return;
                box.removeView(progressRow);
                try {
                    if (result instanceof SecuredResult.Ok) {
                        final SecuredInvite invite = ((SecuredResult.Ok<SecuredInvite>) result).getValue();
                        showInviteLink(fragment, context, box, invite.getLink());
                        showUnusedInvites(fragment, sheet, engine, context, box, invite);
                    } else {
                        final SecuredError e = ((SecuredResult.Err) result).getError();
                        showInviteFailure(context, box, e.getMessage());
                    }
                } catch (Throwable t) {
                    showInviteFailure(context, box, t.getClass().getSimpleName());
                }
            });
        } catch (Throwable t) {
            box.removeView(progressRow);
            showInviteFailure(context, box, t.getClass().getSimpleName());
        }
    }

    private static void showInviteFailure(Context context, LinearLayout box, String detail) {
        box.addView(Kit.text(context, context.getString(R.string.sec_invite_failed, detail), 15,
                Kit.color(Theme.key_text_RedBold), false), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 8));
    }

    private static void showInviteLink(BaseFragment fragment, Context context, LinearLayout box, String link) {
        final TextView linkView = Kit.text(context, link, 14, Kit.color(Theme.key_windowBackgroundWhiteBlackText), false);
        linkView.setMaxLines(6);
        linkView.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        linkView.setTextIsSelectable(false); // selection toolbar would bypass the safe Copy and Share buttons
        linkView.setPadding(dp(14), dp(12), dp(14), dp(12));
        linkView.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        box.addView(linkView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        box.addView(Kit.text(context, context.getString(R.string.sec_invite_explain), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false),
                LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));

        final LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        final TextView copy = Kit.button(context, context.getString(R.string.sec_copy), false);
        final TextView share = Kit.button(context, context.getString(R.string.sec_share), true);
        copy.setOnClickListener(v -> {
            copyToClipboard(context, link, true);
            Toast.makeText(context, R.string.sec_link_copied, Toast.LENGTH_SHORT).show();
        });
        share.setOnClickListener(v -> share(context, link));
        buttons.addView(copy, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 0, 0, 6, 0));
        buttons.addView(share, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f, 6, 0, 0, 0));
        box.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        final TextView qr = Kit.button(context, context.getString(R.string.secqr_show), false);
        qr.setOnClickListener(v -> SecuredQrSheet.show(fragment, link, context.getString(R.string.secqr_title_invite)));
        box.addView(qr, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 4));
    }

    // ---- unused invites (HT-4) -------------------------------------------------------------------------------------

    /** False once the sheet is closed or the screen that opened it is gone: a late callback then changes nothing. */
    private static boolean alive(BaseFragment fragment, BottomSheet sheet) {
        return sheet.isShowing() && fragment.getParentActivity() != null && fragment.getParentLayout() != null;
    }

    /**
     * Under the new link: how many older one-time links nobody has used yet, and a way to revoke them. Any error (NOT_ALLOWED
     * before the engine has it, or anything else) or a count of 0 shows nothing. Asks the engine only; no server is contacted.
     */
    private static void showUnusedInvites(BaseFragment fragment, BottomSheet sheet, SecuredEngine engine, Context context,
                                          LinearLayout box, SecuredInvite invite) {
        try {
            engine.unusedInviteCount(invite, result -> {
                if (!alive(fragment, sheet) || !(result instanceof SecuredResult.Ok)) return;
                final Integer n = ((SecuredResult.Ok<Integer>) result).getValue();
                if (n == null || n <= 0) return;
                final TextView line = Kit.text(context, context.getResources().getQuantityString(R.plurals.sec_invite_unused, n, n), 14,
                        Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
                final TextView revoke = Kit.button(context, context.getString(R.string.sec_invite_revoke_others), false);
                revoke.setOnClickListener(v -> confirmRevoke(fragment, sheet, engine, context, box, invite, line, revoke));
                box.addView(line, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
                box.addView(revoke, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 4));
            });
        } catch (Throwable ignored) {
            // no count: the sheet stays as it was
        }
    }

    /** Telegram's confirm dialog with a red "Revoke", on top of the sheet (showDialog would close the sheet). */
    private static void confirmRevoke(BaseFragment fragment, BottomSheet sheet, SecuredEngine engine, Context context, LinearLayout box,
                                      SecuredInvite invite, View line, View button) {
        if (!alive(fragment, sheet)) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(context, SecuredResourcesProvider.get());
        b.setTitle(context.getString(R.string.sec_invite_revoke_title));
        b.setMessage(context.getString(R.string.sec_invite_revoke_text));
        b.setNegativeButton(context.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(context.getString(R.string.sec_invite_revoke_ok), (d, w) -> revoke(fragment, sheet, engine, context, box, invite, line, button));
        final AlertDialog dialog = b.create();
        Kit.secure(dialog);
        dialog.show();
        dialog.redPositive();
    }

    private static void revoke(BaseFragment fragment, BottomSheet sheet, SecuredEngine engine, Context context, LinearLayout box,
                               SecuredInvite invite, View line, View button) {
        button.setEnabled(false);   // one tap, one revoke
        try {
            engine.revokeUnusedInvites(invite, result -> {
                if (result instanceof SecuredResult.Ok) {
                    final Integer n = ((SecuredResult.Ok<Integer>) result).getValue();
                    if (!alive(fragment, sheet)) return;
                    box.removeView(button);
                    // The result replaces the "unused links" line in the sheet (a system toast would carry the app icon).
                    if (n != null && n > 0 && line instanceof TextView) {
                        ((TextView) line).setText(context.getResources().getQuantityString(R.plurals.sec_invite_revoked, n, n));
                    } else {
                        box.removeView(line);
                    }
                } else {
                    if (!alive(fragment, sheet)) return;
                    button.setEnabled(true);
                    if (line instanceof TextView) ((TextView) line).setText(((SecuredResult.Err) result).getError().getMessage());
                }
            });
        } catch (Throwable t) {
            button.setEnabled(true);
        }
    }

    static void copyToClipboard(Context context, String text, boolean sensitive) {
        final ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return;
        final String label = "Encrogram-" + (++copySeq);
        final ClipData clip = ClipData.newPlainText(label, text);
        if (sensitive) {
            final PersistableBundle extras = new PersistableBundle();
            // Same key as ClipDescription.EXTRA_IS_SENSITIVE (API 33); the string works on every level.
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        // Keyboard clipboard histories would keep it: clear it again after a minute if it is still ours.
        final int mine = copySeq;
        final Context app = context.getApplicationContext();
        AndroidUtilities.runOnUIThread(() -> clearIfStillOurs(app != null ? app : context, label, mine), CLIPBOARD_CLEAR_MS);
    }

    private static final long CLIPBOARD_CLEAR_MS = 60_000;
    private static int copySeq;   // memory only: a later Secured copy owns the clipboard and has its own timer

    /**
     * Clears the clipboard only when our clip is still on it. The description (label) is readable from the background;
     * the text is not (Android 10+). Unreadable or empty description: nothing else is known to be there, so clear.
     * A different label means the user copied something else: leave it alone.
     */
    private static void clearIfStillOurs(Context context, String label, int seq) {
        if (seq != copySeq) return;
        try {
            final ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            final ClipDescription d = cm.getPrimaryClipDescription();
            if (d != null && d.getLabel() != null && !label.contentEquals(d.getLabel())) return;
            if (Build.VERSION.SDK_INT >= 28) {
                cm.clearPrimaryClip();
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("", ""));
            }
        } catch (Throwable ignored) {
            // clipboard not accessible: nothing more to do
        }
    }

    /**
     * Opens a web address in another app (the browser): never Telegram's Browser, and never our own app, whose Telegram
     * side also handles t.me and similar links, so a Secured link can't land there. False when nothing could open it.
     * Used by "Open link?" in chats and by the privacy policy row in Settings.
     */
    static boolean openOutside(Activity activity, Uri uri) {
        final Intent view = new Intent(Intent.ACTION_VIEW, uri);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        try {
            final ArrayList<ComponentName> ours = new ArrayList<>();
            final List<ResolveInfo> handlers = activity.getPackageManager().queryIntentActivities(view, 0);
            for (ResolveInfo ri : handlers) {
                if (ri.activityInfo != null && activity.getPackageName().equals(ri.activityInfo.packageName)) {
                    ours.add(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                }
            }
            if (ours.isEmpty()) {
                activity.startActivity(view);
            } else {
                final Intent chooser = Intent.createChooser(view, null);
                chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, ours.toArray(new ComponentName[0]));
                activity.startActivity(chooser);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Android's own share sheet. Encrogram's Telegram share target is excluded so the link cannot slip into Telegram by accident. */
    static void share(Context context, String link) {
        final Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, link);
        final Intent chooser = Intent.createChooser(send, context.getString(R.string.sec_share_chooser));
        chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, new ComponentName[]{new ComponentName(context, LaunchActivity.class)});
        context.startActivity(chooser);
    }

    // ---- connect ---------------------------------------------------------------------------------------------

    /** Returns true only when the sheet actually showed (showDialog returns null during a screen transition). */
    static boolean showConnect(BaseFragment fragment, SecuredEngine engine, String prefill) {
        final Context context = fragment.getParentActivity();
        if (context == null || engine == null) return false;
        if (!SecuredTermsSheet.isAccepted(context)) {   // P12 (Play UGC): the terms come first, once.
            return SecuredTermsSheet.ensureAccepted(fragment, () -> showConnect(fragment, engine, prefill));
        }

        final LinearLayout box = column(context);
        box.addView(title(context, R.string.sec_connect_title));

        final EditText input = new EditText(context);
        input.setHint(namesSuffix(engine) != null ? R.string.secname_connect_hint : R.string.sec_connect_hint);
        input.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        input.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING); // keyboard doesn't learn invite links
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setMinLines(2);
        input.setMaxLines(5);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setPadding(dp(14), dp(12), dp(14), dp(12));
        input.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 10));
        if (prefill != null) input.setText(prefill);
        box.addView(input, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        final TextView paste = Kit.button(context, context.getString(R.string.sec_paste), false);
        paste.setMinHeight(dp(40));
        paste.setOnClickListener(v -> {
            final ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
            final ClipData clip = cm != null ? cm.getPrimaryClip() : null;
            if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                input.setText(clip.getItemAt(0).getText().toString().trim());
                input.setSelection(input.getText().length());
            }
        });
        box.addView(paste, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.END, 0, 8, 0, 0));

        final TextView error = Kit.text(context, "", 14, Kit.color(Theme.key_text_RedBold), false);
        error.setVisibility(View.GONE);
        box.addView(error, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        final TextView connect = Kit.button(context, context.getString(R.string.sec_connect), true);
        box.addView(connect, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 4));

        final BottomSheet.Builder builder = new BottomSheet.Builder(context, true, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();

        connect.setOnClickListener(v -> {
            final String typed = input.getText().toString().trim();
            final String suffix = namesSuffix(engine);
            switch (SecuredNameInput.pathOf(suffix != null, typed, suffix)) {
                case BAD_NAME:
                    showError(error, context.getString(R.string.secname_invalid));
                    return;
                case NAME:
                    lookUpAndConnect(fragment, engine, sheet, connect, error, typed, SecuredNames.label(typed, suffix));
                    return;
                default:
                    connectWithLink(fragment, engine, sheet, connect, error, typed, null);
            }
        });
        if (Kit.show(fragment, sheet) == null) return false;
        if (prefill == null) {
            input.requestFocus();
        }
        return true;
    }

    /** The names suffix when this build has @names, else null: names off means the sheet behaves exactly as before. */
    private static String namesSuffix(SecuredEngine engine) {
        try {
            return engine.namesEnabled() ? engine.namesSuffix() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The name path: look the label up on our names host, then hand a found link to the one connect path below. */
    private static void lookUpAndConnect(BaseFragment fragment, SecuredEngine engine, BottomSheet sheet, TextView connect,
                                         TextView error, String typed, String label) {
        final Context context = fragment.getParentActivity();
        final String shown = SecuredNames.display(label);
        error.setVisibility(View.GONE);
        connect.setEnabled(false);
        connect.setText(context.getString(R.string.secname_looking_up, shown));
        try {
            engine.lookUpName(typed, result -> {
                if (!sheet.isShowing()) return;   // closed meanwhile: a lookup changes nothing, so nothing to report
                if (result instanceof SecuredResult.Ok) {
                    final NameLookup found = ((SecuredResult.Ok<NameLookup>) result).getValue();
                    if (found instanceof NameLookup.Found) {
                        connectWithLink(fragment, engine, sheet, connect, error, ((NameLookup.Found) found).getLink(), shown);
                        return;
                    }
                    resetConnect(connect);
                    showError(error, context.getString(R.string.secname_free, shown));
                } else {
                    resetConnect(connect);
                    showError(error, ((SecuredResult.Err) result).getError().getMessage());
                }
            });
        } catch (Throwable t) {
            resetConnect(connect);
            showError(error, context.getString(R.string.sec_connect_failed, t.getClass().getSimpleName()));
        }
    }

    private static void resetConnect(TextView connect) {
        connect.setEnabled(true);
        connect.setText(R.string.sec_connect);
    }

    /** The one connect path, for a pasted link and for a link a name resolved to. [nameShown] ("@alice") only changes the success toast. */
    private static void connectWithLink(BaseFragment fragment, SecuredEngine engine, BottomSheet sheet, TextView connect,
                                        TextView error, String link, String nameShown) {
        final Context context = fragment.getParentActivity();
        if (context == null) return;
        LinkCheck check;
        try {
            check = engine.checkLink(link);
        } catch (Throwable t) {
            check = null; // fail closed: a throwing check counts as invalid
        }
        if (check == null || check instanceof LinkCheck.Malformed) {
            resetConnect(connect);   // a name's lookup may have disabled it
            showError(error, context.getString(R.string.sec_connect_malformed));
            return;
        }
        if (check instanceof LinkCheck.UnapprovedRelay) {
            resetConnect(connect);
            showError(error, context.getString(R.string.sec_connect_unapproved, ((LinkCheck.UnapprovedRelay) check).getHost()));
            return;
        }
        error.setVisibility(View.GONE);
        connect.setEnabled(false);
        connect.setText(R.string.sec_connecting);
        final Context appContext = context.getApplicationContext();
        try {
        engine.connect(link, result -> {
            if (!sheet.isShowing()) {
                // Sheet closed before the result arrived: never drop a failure silently.
                if (result instanceof SecuredResult.Err && appContext != null) {
                    final SecuredError late = ((SecuredResult.Err) result).getError();
                    if (late.getKind() == SecuredError.Kind.OWN_LINK) {
                        Toast.makeText(appContext, late.getMessage(), Toast.LENGTH_LONG).show();
                        return;
                    }
                    Toast.makeText(appContext, appContext.getString(R.string.sec_connect_failed, late.getMessage()), Toast.LENGTH_LONG).show();
                }
                return;
            }
            if (result instanceof SecuredResult.Ok) {
                sheet.dismiss();
                Toast.makeText(context, nameShown != null ? context.getString(R.string.secname_request_sent, nameShown)
                        : context.getString(R.string.sec_connect_sent), Toast.LENGTH_LONG).show();
            } else {
                connect.setEnabled(true);
                connect.setText(R.string.sec_connect);
                final SecuredError e = ((SecuredResult.Err) result).getError();
                if (e.getKind() == SecuredError.Kind.OWN_LINK) {
                    // Our own invite: say so, then go to Saved Messages (notes to yourself).
                    sheet.dismiss();
                    Toast.makeText(context, e.getMessage(), Toast.LENGTH_LONG).show();
                    if (fragment instanceof SecuredDialogsActivity) {
                        ((SecuredDialogsActivity) fragment).openSavedMessages();
                    } else {
                        fragment.presentFragment(new SecuredChatActivity(SecuredEngineKt.SAVED_MESSAGES_CHAT_ID));
                    }
                    return;
                }
                showError(error, context.getString(R.string.sec_connect_failed, e.getMessage()));
            }
        });
        } catch (Throwable t) {
            connect.setEnabled(true);
            connect.setText(R.string.sec_connect);
            showError(error, context.getString(R.string.sec_connect_failed, t.getClass().getSimpleName()));
        }
    }

    private static void showError(TextView view, String message) {
        view.setText(message);
        view.setVisibility(View.VISIBLE);
    }

    // ---- shared bits -----------------------------------------------------------------------------------------

    private static LinearLayout column(Context context) {
        final LinearLayout l = new LinearLayout(context);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(20), dp(20), dp(20), dp(16));
        l.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return l;
    }

    private static TextView title(Context context, int res) {
        return Kit.text(context, context.getString(res), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true);
    }
}
