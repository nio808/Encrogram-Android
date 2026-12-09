package app.encrogram.secured;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.os.Build;
import android.text.Editable;
import android.text.InputFilter;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.text.style.DynamicDrawableSpan;
import android.text.style.ImageSpan;
import android.text.style.ReplacementSpan;
import android.text.style.TypefaceSpan;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AnimatedEmojiSpan;
import org.telegram.ui.Components.EditTextCaption;
import org.telegram.ui.Components.URLSpanReplacement;

import app.encrogram.core.api.FormattedText;

/**
 * The Secured message box. Telegram's EditTextCaption with everything that could reach Telegram's network, file or
 * image loaders, or leak Secured text to other apps, switched off:
 * <ul>
 * <li>paste is plain text only (no HTML to custom-emoji conversion);</li>
 * <li>copy and cut are plain text and marked sensitive;</li>
 * <li>selection menus keep only cut, copy, paste, select all, undo, redo, plus our own formatting items (bold, italic,
 * monospace, strikethrough, spoiler, link, regular: the ones SimpleX markdown can carry; no underline, quote or date).
 * They call Telegram's own make-selected methods, which only set spans. Their link dialog is pure UI;</li>
 * <li>an input filter strips image, animated emoji, link and replacement spans from every input path (typing, IME,
 * setText), including
 * Emoji.EmojiSpan: its bitmaps come from EmojiPack (which can fetch emoji packs through Telegram's loaders), so the
 * system font renders emoji instead;</li>
 * <li>the keyboard is told not to learn (IME_FLAG_NO_PERSONALIZED_LEARNING).</li>
 * </ul>
 * A link span comes only from the menu (Editable.setSpan does not pass the filter) or from {@link #setFormattedText}
 * (trusted, http or https only). {@link #getMarkdown()} gives the text to send.
 */
public class SecuredComposerEditText extends EditTextCaption {

    private final Theme.ResourcesProvider rp;

    public SecuredComposerEditText(Context context, Theme.ResourcesProvider resourcesProvider) {
        super(context, resourcesProvider);
        rp = resourcesProvider;
        drawAnimatedEmojiDrawables = false;
        setFilters(new InputFilter[]{new SpanStripFilter()});
    }

    // ---- input ------------------------------------------------------------------------------------------------

    private boolean trustedLinks;

    private boolean isRemote(Object span) {
        if (trustedLinks && span instanceof URLSpanReplacement
                && SecuredMarkdownWriter.isHttpUrl(((URLSpanReplacement) span).getURL())) {
            return false;
        }
        return isRemoteSpan(span);
    }

    private static boolean isRemoteSpan(Object span) {
        return span instanceof AnimatedEmojiSpan || span instanceof ImageSpan || span instanceof DynamicDrawableSpan
                || span instanceof ReplacementSpan || span instanceof ClickableSpan;
    }

    private final class SpanStripFilter implements InputFilter {
        @Override
        public CharSequence filter(CharSequence source, int start, int end, Spanned dest, int dstart, int dend) {
            if (!(source instanceof Spanned)) return null;
            final Spanned spanned = (Spanned) source;
            final Object[] all = spanned.getSpans(start, end, Object.class);
            boolean found = false;
            for (Object o : all) {
                if (isRemote(o)) {
                    found = true;
                    break;
                }
            }
            if (!found) return null;
            final SpannableStringBuilder copy = new SpannableStringBuilder(source, start, end);
            for (Object o : copy.getSpans(0, copy.length(), Object.class)) {
                if (isRemote(o)) copy.removeSpan(o);
            }
            return copy;
        }
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        final InputConnection ic = super.onCreateInputConnection(outAttrs);
        outAttrs.imeOptions |= EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING;
        return ic;
    }

    // ---- clipboard ----------------------------------------------------------------------------------------------

    private void insertPlain(CharSequence text) {
        if (text == null || text.length() == 0) return;
        final Editable editable = getText();
        if (editable == null) return;
        final int a = Math.max(0, Math.min(getSelectionStart(), getSelectionEnd()));
        final int b = Math.min(editable.length(), Math.max(getSelectionStart(), getSelectionEnd()));
        editable.replace(a, b, text.toString());
    }

    @Override
    public boolean onTextContextMenuItem(int id) {
        if (id == android.R.id.paste || id == android.R.id.pasteAsPlainText) {
            try {
                final ClipboardManager cm = (ClipboardManager) getContext().getSystemService(Context.CLIPBOARD_SERVICE);
                final ClipData clip = cm == null ? null : cm.getPrimaryClip();
                if (clip != null) {
                    final StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        final CharSequence t = clip.getItemAt(i).coerceToText(getContext());
                        if (t != null) sb.append(t.toString());
                    }
                    insertPlain(sb.toString());
                }
            } catch (Exception ignore) {
                // Fail closed: nothing is pasted.
            }
            return true;
        }
        if (id == android.R.id.copy || id == android.R.id.cut) {
            final Editable editable = getText();
            final int a = Math.max(0, Math.min(getSelectionStart(), getSelectionEnd()));
            final int b = editable == null ? 0 : Math.min(editable.length(), Math.max(getSelectionStart(), getSelectionEnd()));
            if (editable != null && b > a) {
                SecuredSheets.copyToClipboard(getContext(), editable.subSequence(a, b).toString(), true);
                if (id == android.R.id.cut) {
                    editable.delete(a, b);
                } else {
                    setSelection(a, b);
                }
            }
            return true;
        }
        if (id == android.R.id.shareText) {
            return true;
        }
        return super.onTextContextMenuItem(id);
    }

    // ---- selection and insertion menus --------------------------------------------------------------------------

    private static boolean isFormatting(int id) {
        return id == R.id.menu_bold || id == R.id.menu_italic || id == R.id.menu_mono || id == R.id.menu_strike
                || id == R.id.menu_spoiler || id == R.id.menu_link || id == R.id.menu_regular;
    }

    private static boolean allowed(int id) {
        return isFormatting(id) || id == android.R.id.cut || id == android.R.id.copy || id == android.R.id.paste
                || id == android.R.id.pasteAsPlainText || id == android.R.id.selectAll
                || id == android.R.id.undo || id == android.R.id.redo;
    }

    private static void prune(Menu menu) {
        for (int i = menu.size() - 1; i >= 0; i--) {
            final MenuItem item = menu.getItem(i);
            if (!allowed(item.getItemId())) menu.removeItem(item.getItemId());
        }
    }

    private static CharSequence styled(int resId, Object span) {
        final SpannableStringBuilder b = new SpannableStringBuilder(LocaleController.getString(resId));
        if (span != null) b.setSpan(span, 0, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return b;
    }

    /** Telegram's formatting items (same ids and titles as its own message box), cut to what SimpleX markdown carries. */
    private void addFormatting(Menu menu) {
        if (menu.findItem(R.id.menu_bold) != null || getSelectionStart() == getSelectionEnd()) return;
        int order = 6;
        final int g = R.id.menu_groupbolditalic;
        menu.add(g, R.id.menu_spoiler, order++, LocaleController.getString(R.string.Spoiler));
        menu.add(g, R.id.menu_bold, order++, styled(R.string.Bold, new TypefaceSpan(AndroidUtilities.bold())));
        menu.add(g, R.id.menu_italic, order++,
                styled(R.string.Italic, new TypefaceSpan(AndroidUtilities.getTypeface("fonts/ritalic.ttf"))));
        menu.add(g, R.id.menu_mono, order++, styled(R.string.Mono, new TypefaceSpan(Typeface.MONOSPACE)));
        final org.telegram.ui.Components.TextStyleSpan.TextStyleRun run = new org.telegram.ui.Components.TextStyleSpan.TextStyleRun();
        run.flags |= org.telegram.ui.Components.TextStyleSpan.FLAG_STYLE_STRIKE;
        menu.add(g, R.id.menu_strike, order++,
                styled(R.string.Strike, new org.telegram.ui.Components.TextStyleSpan(run)));
        menu.add(g, R.id.menu_link, order++, LocaleController.getString(R.string.CreateLink));
        menu.add(g, R.id.menu_regular, order, LocaleController.getString(R.string.Regular));
    }

    private ActionMode.Callback restrict(final ActionMode.Callback inner) {
        if (inner == null) return null;
        if (Build.VERSION.SDK_INT >= 23) {
            return new ActionMode.Callback2() {
                @Override
                public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                    final boolean r = inner.onCreateActionMode(mode, menu);
                    prune(menu);
                    addFormatting(menu);
                    return r;
                }

                @Override
                public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                    final boolean r = inner.onPrepareActionMode(mode, menu);
                    prune(menu);
                    addFormatting(menu);
                    return r;
                }

                @Override
                public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                    return allowed(item.getItemId()) && inner.onActionItemClicked(mode, item);
                }

                @Override
                public void onDestroyActionMode(ActionMode mode) {
                    inner.onDestroyActionMode(mode);
                }

                @Override
                public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
                    if (inner instanceof ActionMode.Callback2) {
                        ((ActionMode.Callback2) inner).onGetContentRect(mode, view, outRect);
                    } else {
                        super.onGetContentRect(mode, view, outRect);
                    }
                }
            };
        }
        return new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                final boolean r = inner.onCreateActionMode(mode, menu);
                prune(menu);
                addFormatting(menu);
                return r;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                final boolean r = inner.onPrepareActionMode(mode, menu);
                prune(menu);
                addFormatting(menu);
                return r;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return allowed(item.getItemId()) && inner.onActionItemClicked(mode, item);
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                inner.onDestroyActionMode(mode);
            }
        };
    }

    /** Only our seven formatting items (also from accessibility actions): underline, quote, date and translate do nothing. */
    @Override
    public boolean performMenuAction(int itemId) {
        if (itemId == R.id.menu_underline || itemId == R.id.menu_quote || itemId == R.id.menu_date
                || itemId == R.id.menu_translate) {
            return true;
        }
        return super.performMenuAction(itemId);
    }

    /** Link dialog result: http or https only; a bare "example.com" becomes https. Anything else gets an empty address, which the writer drops. */
    @Override
    protected URLSpanReplacement createUrlSpan(String url) {
        String u = url == null ? "" : url.trim();
        if (!u.isEmpty() && !u.matches("(?i)^[a-z][a-z0-9+.-]*:.*")) u = "https://" + u;
        final String ok = SecuredMarkdownWriter.normalizeUrl(u);
        return super.createUrlSpan(ok == null ? "" : ok);
    }

    // ---- formatted text -------------------------------------------------------------------------------------------

    /** The text to send as SimpleX markdown (trim it first if the caller trims). */
    public String getMarkdown() {
        final Editable e = getText();
        return e == null ? "" : SecuredMarkdownWriter.toMarkdown(e);
    }

    /** Fills the box with a message being edited; links from our own parsed text are kept, others stay stripped. */
    public void setFormattedText(FormattedText ft) {
        trustedLinks = true;
        try {
            setText(SecuredMarkdownWriter.toSpannable(ft));
        } finally {
            trustedLinks = false;
        }
        final Editable e = getText();
        if (e != null) setSelection(e.length());
        invalidateSpoilers();
    }

    /**
     * Fills the box with a message being edited. [source] is its markdown as sent. Styles come back only when writing
     * them out again gives exactly [source]; otherwise the markdown shows as typed. So an edit with no change stays a
     * no-change edit, and a style the box can't make (SimpleX colour, small) is never dropped silently.
     */
    public void setEditText(String source, FormattedText ft) {
        if (ft != null && source.equals(SecuredMarkdownWriter.toMarkdown(SecuredMarkdownWriter.toSpannable(ft)))) {
            setFormattedText(ft);
            return;
        }
        setText(source);
        final Editable e = getText();
        if (e != null) setSelection(e.length());
    }

    /**
     * The "Create link" dialog, kept inside the wall. Telegram's own (EditTextCaption.showInputDialog) is a separate
     * window without FLAG_SECURE and pre-fills from the clipboard, which may hold a copied Secured invite. Same look
     * (Telegram's AlertDialog and EditTextBoldCursor), a secured window, no clipboard read, no keyboard learning.
     */
    @Override
    public void showInputDialog(String title, String hint, String initial, boolean showPaste, boolean adaptive,
                                InputDialogCallback callback) {
        final Context c = getContext();
        final org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(c, rp);
        b.setTitle(title);
        final android.widget.FrameLayout box = new android.widget.FrameLayout(c);
        final org.telegram.ui.Components.EditTextBoldCursor field = new org.telegram.ui.Components.EditTextBoldCursor(c);
        field.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 18);
        field.setText(initial == null ? "" : initial);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, rp));
        field.setHintText(hint);
        field.setHeaderHintColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlueHeader, rp));
        field.setSingleLine(true);
        field.setTransformHintToHeader(true);
        field.setLineColors(Theme.getColor(Theme.key_windowBackgroundWhiteInputField, rp),
                Theme.getColor(Theme.key_windowBackgroundWhiteInputFieldActivated, rp), Theme.getColor(Theme.key_text_RedRegular, rp));
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_VARIATION_URI
                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        field.setBackground(null);
        field.setPadding(0, 0, 0, 0);
        box.addView(field, org.telegram.ui.Components.LayoutHelper.createFrame(org.telegram.ui.Components.LayoutHelper.MATCH_PARENT, 64,
                android.view.Gravity.TOP, 24, 0, 24, 0));
        b.setView(box);
        b.setPositiveButton(LocaleController.getString(R.string.OK), (d, w) -> callback.run(field.getText().toString().trim()));
        b.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        final org.telegram.ui.ActionBar.AlertDialog dialog = b.create();
        Kit.secure(dialog);
        dialog.setOnShowListener(d -> {
            field.requestFocus();
            field.setSelection(field.length());
            AndroidUtilities.showKeyboard(field);
        });
        dialog.setOnDismissListener(d -> {
            if (inputDialog == d) inputDialog = null;
            requestFocus();
        });
        inputDialog = dialog;
        dialog.show();
    }

    /** The "Create link" dialog shown from this box, if any (a View has no screen to remember it under). */
    private android.app.Dialog inputDialog;

    /** The passcode's cover appeared over the chat: the link dialog closes with it. */
    public void dismissInputDialog() {
        final android.app.Dialog d = inputDialog;
        inputDialog = null;
        if (d != null && d.isShowing()) d.dismiss();
    }

    /** Puts back text this box produced itself (a failed send or edit): its own http links are kept, like its styles. */
    public void restoreComposed(CharSequence composed) {
        trustedLinks = true;
        try {
            setText(composed);
        } finally {
            trustedLinks = false;
        }
        final Editable e = getText();
        if (e != null) setSelection(e.length());
        invalidateSpoilers();
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback, int type) {
        return super.startActionMode(restrict(callback), type);
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback) {
        return super.startActionMode(restrict(callback));
    }
}
