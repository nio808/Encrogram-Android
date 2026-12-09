package app.encrogram.secured;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.LinearLayoutManager;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredListener;
import app.encrogram.core.api.SecuredMessage;
import app.encrogram.core.api.SecuredResult;

/**
 * Shared frame of the group screens (new group, group info): Telegram's ActionBar plus a RecyclerListView, FLAG_SECURE
 * while visible, and one engine listener that asks the subclass to refresh (coalesced, on the UI thread).
 * Same shape as {@link SecuredBackupScreen}. Reads no Telegram data; every engine call goes through the engine only.
 */
abstract class SecuredGroupScreen extends BaseFragment implements SecuredScreen {

    protected SecuredEngine engine;
    protected boolean destroyed;
    protected RecyclerListView listView;
    private FlagSecureReason flagSecure;
    private boolean listening;
    private SecuredLockCurtain curtain;
    /** The area under the action bar the curtain lies over. */
    private FrameLayout body;

    abstract CharSequence title(Context context);

    abstract RecyclerListView.SelectionAdapter buildAdapter(Context context);

    /** Called on the UI thread after the engine reported a chat-list or message change (coalesced). */
    void onEngineChanged() {}

    /** Chat whose messages (service rows such as "X joined") also trigger {@link #onEngineChanged}; none by default. */
    long watchedChatId() {
        return Long.MIN_VALUE;
    }

    /**
     * The group this screen belongs to (its info, adding people to it), whose "password to open" covers it like the
     * group's chat ({@link SecuredLockCurtain}); {@link SecuredLockCurtain#NO_GROUP} by default (the passcode alone).
     */
    long lockedGroupId() {
        return SecuredLockCurtain.NO_GROUP;
    }

    /** Extra views under the list (a bottom bar), or null. */
    View buildFooter(Context context) {
        return null;
    }

    private final Runnable refreshRun = () -> {
        if (!destroyed) onEngineChanged();
    };

    private void scheduleRefresh() {
        AndroidUtilities.cancelRunOnUIThread(refreshRun);
        AndroidUtilities.runOnUIThread(refreshRun, 150);
    }

    private final SecuredListener listener = new SecuredListener() {
        @Override
        public void onChatsChanged() {
            scheduleRefresh();
        }

        @Override
        public void onMessageReceived(SecuredMessage message) {
            if (message.getChatId() == watchedChatId()) scheduleRefresh();
        }

        @Override
        public void onMessageChanged(SecuredMessage message) {
            if (message.getChatId() == watchedChatId()) scheduleRefresh();
        }
    };

    @Override
    public Theme.ResourcesProvider getResourceProvider() {
        return SecuredResourcesProvider.get();
    }

    /**
     * Also after onFragmentDestroy on this same instance (a tablet's pane re-layout, see
     * {@link SecuredChatActivity#onFragmentCreate}): the listener comes back here, FLAG_SECURE in onResume, and with the
     * view kept the curtain is attached again and what changed meanwhile is read again.
     */
    @Override
    public boolean onFragmentCreate() {
        try {
            engine = SecuredUi.engine();
        } catch (Throwable t) {
            engine = null;
        }
        if (engine == null) return false;
        destroyed = false;
        try {
            engine.addListener(listener);
            listening = true;
        } catch (Throwable t) {
            listening = false;
        }
        if (!super.onFragmentCreate()) return false;
        if (fragmentView != null && body != null) {
            Kit.reviveFragment(this);
            attachCurtain();
            scheduleRefresh();   // as after any engine change: the listener was off for a moment
        }
        return true;
    }

    @Override
    public View createView(Context context) {
        hasOwnBackground = true;
        actionBar.setAddToContainer(false);
        actionBar.setBackButtonImage(org.telegram.messenger.R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(false);
        actionBar.setTitle(title(context));
        actionBar.setBackgroundColor(getThemedColor(Theme.key_actionBarDefault));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) finishFragment();
                else onMenuItem(id);
            }
        });

        final LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundGray));
        column.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        listView = new RecyclerListView(context, SecuredResourcesProvider.get());
        listView.setLayoutManager(new LinearLayoutManager(context));
        listView.setVerticalScrollBarEnabled(false);
        listView.setAdapter(buildAdapter(context));
        // Names and links are never offered to autofill services.
        listView.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        // The list and its footer sit in one frame under the action bar, so the passcode's cover can lie over both
        // and the back arrow stays usable.
        final LinearLayout inner = new LinearLayout(context);
        inner.setOrientation(LinearLayout.VERTICAL);
        inner.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));
        final View footer = buildFooter(context);
        if (footer != null) inner.addView(footer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        body = new FrameLayout(context);
        body.addView(inner, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        column.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));
        fragmentView = column;
        attachCurtain();
        return column;
    }

    /** One curtain per view, over [body] (createView can run again on a theme change; a revived view keeps its body). */
    private void attachCurtain() {
        if (curtain != null) curtain.detach();
        curtain = SecuredLockCurtain.attach(this, body, lockedGroupId(), null, this::onUnlocked);
    }

    void onMenuItem(int id) {}

    /** The passcode's cover went away: what the engine refused meanwhile is read again. */
    void onUnlocked() {
        if (!destroyed) onEngineChanged();
    }

    /** True while the passcode's (or this group's) cover is over this screen. */
    protected boolean covered() {
        return curtain != null && curtain.covered();
    }

    @Override
    public void onPause() {
        super.onPause();
        if (curtain != null) curtain.onPause();
    }

    @Override
    public void onResume() {
        super.onResume();
        if (curtain != null) curtain.onResume();
        SecuredUi.nudgeLink();   // a link that waited (passcode, transition) shows now that this screen is resumed
        if (flagSecure == null && getParentActivity() != null) {
            flagSecure = new FlagSecureReason(getParentActivity().getWindow(), () -> true);
        }
        if (flagSecure != null) flagSecure.attach();
        Kit.reassertSecure(getParentActivity());
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        Kit.reassertSecure(getParentActivity());
    }

    // Kept through onPause (Home, Recents snapshot); dropped only when covered or gone, as in SecuredChatActivity.
    @Override
    public void onBecomeFullyHidden() {
        super.onBecomeFullyHidden();
        if (flagSecure != null) flagSecure.detach();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        if (curtain != null) curtain.detach();
        AndroidUtilities.cancelRunOnUIThread(refreshRun);
        if (flagSecure != null) flagSecure.detach();
        if (engine != null && listening) {
            listening = false;
            try {
                engine.removeListener(listener);
            } catch (Throwable ignored) {
            }
        }
        super.onFragmentDestroy();
    }

    // ---- helpers ---------------------------------------------------------------------------------------------

    protected static void ui(Runnable r) {
        AndroidUtilities.runOnUIThread(r);
    }

    protected static String errorText(SecuredResult.Err err) {
        final SecuredError e = err.getError();
        return e.getMessage();
    }

    /** A short red bulletin. [message] never holds names or message text. Nothing while covered (Kit.showBulletin). */
    protected void showError(String message) {
        if (destroyed || getParentActivity() == null) return;
        Kit.showBulletin(this, BulletinFactory.of(this).createErrorBulletin(message, SecuredResourcesProvider.get()));
    }

    /** The engine call threw: say so with the exception class only. */
    protected void showThrown(Throwable t, int formatRes) {
        final Context c = getParentActivity();
        if (c == null) return;
        showError(c.getString(formatRes, t.getClass().getSimpleName()));
    }
}
