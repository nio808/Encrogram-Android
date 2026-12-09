package app.encrogram.secured;

import android.view.View;
import android.view.ViewGroup;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.LayoutHelper;

import app.encrogram.core.api.ChatSummary;
import app.encrogram.core.api.LockListener;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredListener;
import app.encrogram.core.api.WipeListener;

/**
 * The ONE helper every Secured screen (other than the list page, whose own table has a PASSCODE screen; it hides the
 * rest of the page with the same {@link SecuredCoverMask}) uses for the passcode: {@link #attach} from createView, then
 * {@link #onResume}, {@link #onPause} and {@link #detach} from the same callbacks of the screen. The engine refuses
 * content on its own; this only makes sure the screen never shows what it already holds, to anyone or any service.
 * <pre>
 * cover NONE --(lock LOCKED / BROKEN, or a wipe starts)--> covered:
 *     the lock view on top of root (opaque, takes every touch); root's other children and the action bar's parts the
 *     cover hides ({@link SecuredLockState#hides}: all but the back arrow, or for the group's lock only its menus) made
 *     INVISIBLE by {@link SecuredCoverMask}, so no accessibility service reads them (the message field and its unsent
 *     text included: they stay as they are inside root's hidden child); keyboard down and focus in the cover's field;
 *     the screen's dialogs, sheets, popups and bulletins closed, and Kit opens no new one; onCovered runs once
 * covered --(cover NONE again)--> each view gets what its screen last wanted; onUnlocked runs once (reload what the
 *     engine refused)
 * covered --(another covering kind: PASSCODE <-> GROUP_PASSWORD)--> the lock view redrawn, the header hidden or
 *     shown again; neither onCovered nor onUnlocked runs (the content stayed hidden throughout)
 * a wipe starts --> onWipe runs once (the screen drops what it holds of the old profile: the composer's text), covered
 *     as ERASING, then the screen removes itself from its stack (the list page stays and follows the engine: set-up, or
 *     the plan's lock page). From then on {@link #closingForWipe} is true, also after detach: a "save on close" (a
 *     draft) must not write the old profile back, however short the wipe was.
 * a wipe ended UNFINISHED (or a start found one) --> covered as UNFINISHED: no content, "Try again" calls the wipe again;
 *     the screens never retry by themselves
 * a pane re-layout (onFragmentDestroy, then onFragmentCreate on the same screen with its view kept) --> the screen
 *     attaches a new curtain from onFragmentCreate, as createView does: a detached one covers nothing
 * </pre>
 * Bulletins: Telegram adds them above the cover, so the screens show them only through {@link Kit#showBulletin} (nothing
 * while covered), and the one already showing is hidden after onCovered (which may itself post one: "Recording stopped").
 * Back stays usable (the action bar's arrow and the system Back): leaving a covered screen shows the covered one below.
 * <p>
 * A screen of one group (its chat, its info and sub-screens) passes the group's chat id: the curtain then also follows
 * that group's "password to open" ({@link SecuredLockState#groupLocked} of its summary, re-read on every chat-list change)
 * and shows {@link SecuredLockView}'s group variant. The header (the group's name and avatar) stays; only its menu goes.
 */
final class SecuredLockCurtain {

    /** No one group on this screen: the passcode alone decides. */
    static final long NO_GROUP = Long.MIN_VALUE;

    /** The cover as it is now, from memory only: what a screen asks before it builds or loads anything. */
    static SecuredLockState.Cover coverNow() {
        return coverNow(NO_GROUP);
    }

    static boolean coveredNow() {
        return coverNow().covers();
    }

    /** The same for a screen of one group: the passcode, a wipe, then that group's password to open. */
    static SecuredLockState.Cover coverNow(long groupChatId) {
        return SecuredLockState.of(SecuredUi.lockStatus(), SecuredUi.wipePhase(), groupLockedNow(groupChatId));
    }

    static boolean coveredNow(long groupChatId) {
        return coverNow(groupChatId).covers();
    }

    /**
     * The group's summary as the engine publishes it now. Not found, no engine or a throwing read: not the group's lock
     * (the engine still refuses the content on its own; a cover asking for a password a group may not have would be wrong).
     */
    private static boolean groupLockedNow(long groupChatId) {
        return SecuredLockState.groupLocked(summaryNow(groupChatId));
    }

    /** The group's summary as the engine publishes it now; null for none, not found, no engine or a throwing read. */
    static ChatSummary summaryNow(long groupChatId) {
        if (groupChatId == NO_GROUP) return null;
        try {
            final SecuredEngine engine = SecuredUi.engine();
            if (engine == null) return null;
            for (ChatSummary c : engine.chats()) {
                if (c.getChatId() == groupChatId) return c;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** Covers [root] (a FrameLayout-like parent that fills the screen below the action bar) now if needed. */
    static SecuredLockCurtain attach(BaseFragment fragment, ViewGroup root) {
        return attach(fragment, root, null, null);
    }

    /**
     * @param onCovered runs once each time the cover appears (stop playback, close what the screen opened itself).
     * @param onUnlocked runs once each time the cover goes away (load what the engine refused meanwhile).
     */
    static SecuredLockCurtain attach(BaseFragment fragment, ViewGroup root, Runnable onCovered, Runnable onUnlocked) {
        return attach(fragment, root, NO_GROUP, onCovered, onUnlocked);
    }

    /** As above, for a screen of one group ([groupChatId]; {@link #NO_GROUP} for none). */
    static SecuredLockCurtain attach(BaseFragment fragment, ViewGroup root, long groupChatId, Runnable onCovered, Runnable onUnlocked) {
        return attach(fragment, root, groupChatId, onCovered, onUnlocked, null);
    }

    /**
     * @param onWipe runs once when a wipe starts, before the screen closes: drop what the screen holds of the old profile
     *               (onCovered does not run when the screen was covered already, the usual case for a duress code).
     */
    static SecuredLockCurtain attach(BaseFragment fragment, ViewGroup root, long groupChatId, Runnable onCovered, Runnable onUnlocked,
                                     Runnable onWipe) {
        final SecuredLockCurtain c = new SecuredLockCurtain(fragment, root, groupChatId, onCovered, onUnlocked, onWipe);
        SecuredUi.addLockListener(c.lockListener);
        SecuredUi.addWipeListener(c.wipeListener);
        if (groupChatId != NO_GROUP) c.watchChats();
        c.update();   // synchronous: the first frame of the screen is already covered
        return c;
    }

    private final BaseFragment fragment;
    private final ViewGroup root;
    private final long groupChatId;
    private final Runnable onCovered;
    private final Runnable onUnlocked;
    private final Runnable onWipe;
    private SecuredLockView view;
    private SecuredLockState.Cover shown = SecuredLockState.Cover.NONE;
    /** Root's other children and the action bar's parts, out of the view tree while covered. */
    private final SecuredCoverMask mask;
    private boolean detached;
    private boolean closing;
    /** The engine this curtain listens to for the group's summary; null for a screen of no one group. */
    private SecuredEngine watched;

    private final LockListener lockListener = status -> update();
    /** The group's password to open is decided again whenever the engine publishes its chats (opened, closed, changed). */
    private final SecuredListener chatsListener = new SecuredListener() {
        @Override
        public void onChatsChanged() {
            update();
        }
    };
    private final WipeListener wipeListener = new WipeListener() {
        @Override
        public void onWipeStarted() {
            final boolean first = !closing;
            closing = true;   // before anything else: from here no save on close writes the old profile back
            if (first && onWipe != null) onWipe.run();
            update();
            closeScreen();
        }

        @Override
        public void onWipeEnded(SecuredError error) {
            update();
        }
    };

    private SecuredLockCurtain(BaseFragment fragment, ViewGroup root, long groupChatId, Runnable onCovered, Runnable onUnlocked,
                               Runnable onWipe) {
        this.fragment = fragment;
        this.root = root;
        this.groupChatId = groupChatId;
        this.onCovered = onCovered;
        this.onUnlocked = onUnlocked;
        this.onWipe = onWipe;
        this.mask = new SecuredCoverMask(root, fragment.getActionBar(), null);
    }

    private void watchChats() {
        try {
            final SecuredEngine engine = SecuredUi.engine();
            if (engine == null) return;
            engine.addListener(chatsListener);
            watched = engine;
        } catch (Throwable ignored) {
            // no engine to follow: the passcode still covers; the engine refuses the group's content on its own
        }
    }

    /** True while the lock view covers the screen. */
    boolean covered() {
        return shown.covers();
    }

    /**
     * A wipe started while this screen was open: it is closing for it. Stays true after detach and after the wipe ended
     * (the removal is posted, and a short wipe may be over before the screen's onFragmentDestroy runs).
     */
    boolean closingForWipe() {
        return closing;
    }

    /** From the screen's onResume: the cover is decided again, and a menu built after attach is hidden too. */
    void onResume() {
        update();
        if (covered()) {
            mask.apply(shown, view);   // views and menu items added since (createMenu after createView) go as well
            if (view != null) view.focusField();
        }
    }

    void onPause() {
        if (covered() && view != null) view.hideKeyboard();
    }

    /** From the screen's onFragmentDestroy (or before createView builds a new root): listeners off, views put back. */
    void detach() {
        if (detached) return;
        detached = true;
        SecuredUi.removeLockListener(lockListener);
        SecuredUi.removeWipeListener(wipeListener);
        if (watched != null) {
            try {
                watched.removeListener(chatsListener);
            } catch (Throwable ignored) {
            }
            watched = null;
        }
        mask.release();
        shown = SecuredLockState.Cover.NONE;
        if (view != null) {
            view.reset();
            AndroidUtilities.removeFromParent(view);
        }
        Kit.setCovered(fragment, false);
    }

    // ---- state -> views --------------------------------------------------------------------------------------

    private void update() {
        if (detached) return;
        final SecuredLockState.Cover next = coverNow(groupChatId);
        if (next == shown) return;
        final SecuredLockState.Cover was = shown;
        shown = next;
        if (next.covers()) {
            cover(next, was);
        } else {
            mask.release();
            if (view != null) {
                view.reset();
                view.setVisibility(View.GONE);
            }
            Kit.setCovered(fragment, false);
            if (onUnlocked != null && !closing) onUnlocked.run();
        }
    }

    /** [was]: the cover before; NONE when this one is appearing. */
    private void cover(SecuredLockState.Cover cover, SecuredLockState.Cover was) {
        if (view == null) {
            // The group's lock view asks this curtain again after its password opened the group (update is idempotent).
            view = new SecuredLockView(root.getContext(), fragment, groupChatId, this::update);
            root.addView(view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        }
        view.setVisibility(View.VISIBLE);
        view.bringToFront();
        view.show(cover);
        Kit.setCovered(fragment, true);
        // Still covered, another kind: only the header's part may change (the group's name shows or goes).
        mask.apply(cover, view);
        if (was.covers()) return;
        AndroidUtilities.hideKeyboard(root);
        Kit.dismissAll(fragment);
        final ActionBar bar = fragment.getActionBar();
        if (bar != null && bar.menu != null) bar.menu.hideAllPopupMenus();
        if (onCovered != null) onCovered.run();
        // onCovered may have changed what the screen shows (search closed, selection ended, recorder gone): what it made
        // VISIBLE goes again now, not only at the next frame.
        mask.apply(cover, view);
        try {
            // After onCovered, which may itself have posted one ("Recording stopped"); an "action failed" or "copied"
            // bulletin may name a chat. Kit.showBulletin shows no new one while covered.
            Bulletin.hideVisible();
        } catch (Throwable ignored) {
        }
        // The hidden views gave up their focus; typing goes to the cover's field, never to a view out of sight. A screen
        // under another one takes it in onResume instead (it must not take the top screen's focus).
        if (!fragment.isPaused()) view.focusField();
    }

    /** The removal below is posted (once per curtain). */
    private boolean closePosted;

    /** A wipe started: this screen goes (posted, so the wipe's listener walk is over), whatever is on top of it. */
    private void closeScreen() {
        if (closePosted) return;
        closePosted = true;
        AndroidUtilities.runOnUIThread(() -> {
            try {
                fragment.removeSelfFromStack(true);
            } catch (Throwable ignored) {
                // already gone with its layout
            }
        });
    }
}
