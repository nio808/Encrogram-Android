package app.encrogram.secured;

import android.app.Application;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.EncrogramHooks;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.messenger.LocaleController;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.ui.LoginActivity;

import app.encrogram.core.api.LockListener;
import app.encrogram.core.api.LockState;
import app.encrogram.core.api.LockStatus;
import app.encrogram.core.api.PlanListener;
import app.encrogram.core.api.PlanStatus;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredLock;
import app.encrogram.core.api.SecuredPlan;
import app.encrogram.core.api.SecuredWipe;
import app.encrogram.core.api.WipeListener;
import app.encrogram.core.api.WipeState;

/**
 * Entry point for the app module. Installs the hook registry and owns the single engine instance.
 *
 * The engine is created lazily, the first time the Secured page needs it, so a phone that never opens Secured
 * never loads the SimpleX libraries.
 */
public final class SecuredUi {

    /** Builds the engine (relay addresses and allowlist come from the app module). */
    public interface EngineProvider {
        SecuredEngine create(Context applicationContext);
    }

    /** Told when a deep link arrives while the Chats page may be on screen. */
    public interface LinkListener {
        void onSecuredLink();
    }

    /** Told when a Secured notification was tapped while the Chats page may be on screen. */
    public interface OpenChatListener {
        void onSecuredOpenChat();
    }

    /** Action and extra of a Secured notification's tap intent (built in the app module). */
    public static final String ACTION_OPEN_CHAT = "app.encrogram.secured.OPEN_CHAT";
    public static final String EXTRA_CHAT_ID = "secured_chat_id";
    /** "Open the Secured tab, no particular chat" (the notification summary). */
    static final long NO_CHAT = Long.MIN_VALUE;

    private static Application app;
    private static SecuredHooks hooks;
    private static EngineProvider provider;
    private static SecuredEngine engine;
    private static String engineError;

    private static String pendingLink;
    private static LinkListener linkListener;
    private static Long pendingOpenChat;
    private static OpenChatListener openChatListener;

    private SecuredUi() {}

    /** Called once from Application.onCreate(), before Telegram initialises. */
    public static void install(Application application, EngineProvider engineProvider) {
        app = application;
        provider = engineProvider;
        hooks = new SecuredHooks();
        EncrogramHooks.install(hooks);
        hooks.watchActivities(application);
    }

    // ---- paid plan (G6) ---------------------------------------------------------------------------------------

    private static SecuredPlan plan;
    private static final java.util.concurrent.CopyOnWriteArrayList<PlanListener> planListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The one listener on the plan; it tells every open screen (several can be open at once). */
    private static final PlanListener planFanOut = status -> {
        for (PlanListener l : planListeners) l.onPlanChanged(status);
    };

    /** Called once from the app module at start. Null: no paid gate in this build, Secured is open as before. */
    public static synchronized void setPlan(SecuredPlan p) {
        if (plan != null) plan.removeListener(planFanOut);
        plan = p;
        if (p != null) p.addListener(planFanOut);
    }

    /** The plan, or null when this build has no gate. Not null does not mean required: see {@link #planRequired}. */
    static synchronized SecuredPlan plan() {
        return plan;
    }

    static boolean planRequired() {
        try {
            final SecuredPlan p = plan();
            return p != null && p.required();
        } catch (Throwable t) {
            return false;
        }
    }

    /** The plan as known now (memory only). No gate: {@link PlanStatus#NOT_REQUIRED}. A plan that throws counts as no plan (fail closed). */
    static PlanStatus planStatus() {
        final SecuredPlan p = plan();
        if (p == null) return PlanStatus.NOT_REQUIRED;
        try {
            return p.status();
        } catch (Throwable t) {
            return PlanStatus.NO_PLAN;
        }
    }

    /** Screens add themselves while alive and remove themselves in onFragmentDestroy. Main thread. */
    static void addPlanListener(PlanListener l) {
        planListeners.addIfAbsent(l);
    }

    static void removePlanListener(PlanListener l) {
        planListeners.remove(l);
    }

    // ---- passcode and wipe (owner, 7 December 2026) -----------------------------------------------------------
    //
    // Peers of the plan, held the same way: one object each, one fan-out listener on it, and every open screen on the
    // fan-out (several can be open at once). The screens only show the lock; the engine refuses content on its own.

    private static SecuredLock lock;
    private static final java.util.concurrent.CopyOnWriteArrayList<LockListener> lockListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final LockListener lockFanOut = status -> {
        for (LockListener l : lockListeners) l.onLockChanged(status);
    };
    /** What a lock that cannot answer counts as: covered, never OFF (fail closed, as the plan). */
    private static final LockStatus LOCK_UNREADABLE = new LockStatus(LockState.BROKEN);

    /** Called once from the app module at start, before {@link #install}. Null: no passcode in this build. */
    public static synchronized void setLock(SecuredLock l) {
        if (lock != null) lock.removeListener(lockFanOut);
        lock = l;
        if (l != null) l.addListener(lockFanOut);
    }

    /** The lock, or null when this build has none. */
    static synchronized SecuredLock lock() {
        return lock;
    }

    /** The lock as known now (memory only), or null when this build has none. A lock that throws counts as BROKEN. */
    static LockStatus lockStatus() {
        final SecuredLock l = lock();
        if (l == null) return null;
        try {
            final LockStatus s = l.status();
            return s != null ? s : LOCK_UNREADABLE;
        } catch (Throwable t) {
            return LOCK_UNREADABLE;
        }
    }

    /** Screens add themselves while alive and remove themselves when destroyed. Main thread. */
    static void addLockListener(LockListener l) {
        lockListeners.addIfAbsent(l);
    }

    static void removeLockListener(LockListener l) {
        lockListeners.remove(l);
    }

    /** The whole app left the screen or came back ({@link SecuredHooks#watchActivities}); not a screen change inside it. */
    static void appBackground() {
        final SecuredLock l = lock();
        if (l == null) return;
        try {
            l.onAppBackground();
        } catch (Throwable ignored) {
            // the lock keeps its own state; nothing to show here
        }
    }

    static void appForeground() {
        final SecuredLock l = lock();
        if (l == null) return;
        try {
            l.onAppForeground();
        } catch (Throwable ignored) {
        }
    }

    private static SecuredWipe wipe;
    private static final java.util.concurrent.CopyOnWriteArrayList<WipeListener> wipeListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    // This process's wipe as the fan-out heard it (main thread; read by the covers through wipePhase):
    //   wipeSinceMs  elapsedRealtime of onWipeStarted, 0 once onWipeEnded came (or before any wipe);
    //   wipedBefore  a wipe started in this process.
    // SecuredLockState.wipeOf turns these and the core's WipeState into NONE / RUNNING / SLOW / UNFINISHED / AFTER.
    // UNFINISHED comes from the core alone (a wipe that ended with something left, here or in a process that died), so
    // it holds whatever wipeSinceMs says. WipeListener has no "overdue" call, so the moment a wipe turns SLOW is told
    // through the lock fan-out: every screen re-decides its cover there.
    private static volatile long wipeSinceMs;
    private static volatile boolean wipedBefore;
    private static final Runnable wipeOverdue = () -> {
        if (wipeSinceMs > 0) lockFanOut.onLockChanged(lockStatus());
    };

    /**
     * Forgets this process's traces of the old profile first, then tells every open screen (a snapshot of the list).
     * At the end the drafts and anything that arrived meanwhile are dropped once more: a screen closing for the wipe
     * must not have written one back ({@link SecuredLockCurtain#closingForWipe}).
     */
    private static final WipeListener wipeFanOut = new WipeListener() {
        @Override
        public void onWipeStarted() {
            wipeSinceMs = android.os.SystemClock.elapsedRealtime();
            wipedBefore = true;
            forgetAll();
            AndroidUtilities.cancelRunOnUIThread(wipeOverdue);
            AndroidUtilities.runOnUIThread(wipeOverdue, SecuredLockState.WIPE_SLOW_MS);
            for (WipeListener l : wipeListeners) l.onWipeStarted();
        }

        /**
         * Ended IDLE or UNFINISHED alike: the old profile's traces go once more. While UNFINISHED the state keeps every
         * screen on its own cover, and links, taps and drafts stay refused ({@link #wipeRunning}); only that cover's
         * button calls the wipe again.
         */
        @Override
        public void onWipeEnded(SecuredError error) {
            AndroidUtilities.cancelRunOnUIThread(wipeOverdue);
            forgetAll();
            wipeSinceMs = 0;
            for (WipeListener l : wipeListeners) l.onWipeEnded(error);
        }
    };

    /** This process's wipe now ({@link SecuredLockState#wipeOf}); what every cover reads. */
    static SecuredLockState.Wipe wipePhase() {
        final long since = wipeSinceMs;
        WipeState state = wipeState();
        // The start was heard and its end not yet (the end is told a moment after the core's state turns): still running.
        if (state == WipeState.IDLE && since > 0) state = WipeState.RUNNING;
        return SecuredLockState.wipeOf(state, since, wipedBefore, android.os.SystemClock.elapsedRealtime());
    }

    /**
     * From a wipe's start until it is IDLE again, UNFINISHED included: a waiting link or notification tap is refused (it
     * belongs to nothing), and no draft is kept.
     */
    private static boolean wipeRunning() {
        return wipeSinceMs > 0 || wiping();
    }

    /** Called once from the app module at start, before {@link #install}. Null: no erase in this build. */
    public static synchronized void setWipe(SecuredWipe w) {
        if (wipe != null) wipe.removeListener(wipeFanOut);
        wipe = w;
        if (w != null) w.addListener(wipeFanOut);
    }

    /** "Erase Secured on this phone", or null when this build has none. */
    static synchronized SecuredWipe wipe() {
        return wipe;
    }

    /** A wipe runs or is owed now ({@link #wipeState} not IDLE; memory only). */
    static boolean wiping() {
        return wipeState() != WipeState.IDLE;
    }

    /** The core's wipe state (memory only). No wipe object, or one that throws, counts as IDLE: there is no wipe to wait for. */
    static WipeState wipeState() {
        final SecuredWipe w = wipe();
        if (w == null) return WipeState.IDLE;
        try {
            final WipeState s = w.state();
            return s != null ? s : WipeState.IDLE;
        } catch (Throwable t) {
            return WipeState.IDLE;
        }
    }

    static void addWipeListener(WipeListener l) {
        wipeListeners.addIfAbsent(l);
    }

    static void removeWipeListener(WipeListener l) {
        wipeListeners.remove(l);
    }

    /**
     * A wipe has started (and again when it ends): what this process holds in memory for the old profile goes, in one
     * place. The drafts, a waiting link, a waiting notification tap, decoded photos and an open media viewer. Screens
     * drop their own state through their wipe listener; the files and preferences are the wipe's. Main thread.
     */
    static void forgetAll() {
        synchronized (SecuredUi.class) {
            drafts.clear();
            pendingLink = null;
            pendingOpenChat = null;
        }
        AvatarPhotos.forget();
        SecuredMediaViewer.closeAll();
    }

    // ---- report to Encrogram (Play's user-content rule) -------------------------------------------------------

    private static String reportAddress;

    /**
     * The developer's public report address (a build setting, not a secret), handed over once at start. Empty or not a
     * plain address: "Report to Encrogram" and "Send feedback" stay hidden.
     */
    public static void setReportAddress(String address) {
        reportAddress = SecuredAbuseReport.validAddress(address);
    }

    /** The validated address, or null: every report and feedback entry gates on this. */
    static String reportAddress() {
        return reportAddress;
    }

    static boolean reportEnabled() {
        return reportAddress != null;
    }

    // ---- privacy policy (Play: reachable inside the app) ------------------------------------------------------

    private static String privacyUrl;

    /**
     * Our public privacy policy page (a build setting, not a secret), handed over once at start. Not a plain https
     * address of our own ({@link SecuredWebUrl#ownPage}): the Settings row stays hidden.
     */
    public static void setPrivacyUrl(String url) {
        privacyUrl = SecuredWebUrl.ownPage(url);
    }

    /** The validated address, or null. */
    static String privacyUrl() {
        return privacyUrl;
    }

    // ---- block changes (D2) -----------------------------------------------------------------------------------

    private static int blockEpoch;

    /** Group info blocked or unblocked a member: open chats reload their loaded rows (see {@link #blockEpoch()}). */
    static synchronized void markBlockChanged() {
        blockEpoch++;
    }

    static synchronized int blockEpoch() {
        return blockEpoch;
    }

    // ---- a group's "password to open": when it is asked again --------------------------------------------------

    private static final SecuredOpenGroups openGroups = new SecuredOpenGroups();

    /** A screen of [groupId] that the group's password opens came alive (onFragmentCreate). Main thread. */
    static void groupScreenOpened(long groupId) {
        openGroups.open(groupId);
    }

    /**
     * That screen went (onFragmentDestroy). Only the group's last screen locks it again, and only if no screen opened it
     * again before the post runs: a tablet's pane re-layout re-creates the same screen in the same turn, and a new
     * instance may already hold the group (finding 5 of the fix-round review). Main thread.
     */
    static void groupScreenClosed(long groupId) {
        if (!openGroups.close(groupId)) return;
        AndroidUtilities.runOnUIThread(() -> {
            if (openGroups.isOpen(groupId)) return;
            final SecuredEngine e;
            synchronized (SecuredUi.class) {
                e = engine;   // never made here: a group had a screen, so the engine exists
            }
            if (e == null) return;
            try {
                e.closeGroup(groupId);
            } catch (Throwable ignored) {
                // the session's end locks it anyway
            }
        });
    }

    /** The engine, or null when it cannot be created ({@link #engineError()} then says why). */
    public static synchronized SecuredEngine engine() {
        if (engine == null && provider != null && app != null) {
            try {
                engine = provider.create(app);
                engineError = null;
            } catch (Throwable t) {
                // Never log the throwable through Telegram's FileLog: keep only a short, content-free reason.
                engineError = t.getClass().getSimpleName();
                engine = null;
            }
        }
        return engine;
    }

    public static synchronized String engineError() {
        return engineError;
    }

    // ---- deep links ------------------------------------------------------------------------------------------

    /** Called by the app's link activity. The link is kept in memory only; during a wipe it is dropped. */
    public static void deliverLink(String link) {
        if (wipeRunning()) return;
        synchronized (SecuredUi.class) {
            pendingLink = link;
        }
        final LinkListener l = linkListener;
        if (l != null) {
            new Handler(Looper.getMainLooper()).post(l::onSecuredLink);
        }
    }

    /** Re-offers a waiting link to the listener; called when a Secured screen resumes (after the passcode). */
    static void nudgeLink() {
        final LinkListener l = linkListener;
        if (l != null && hasPendingLink()) {
            new Handler(Looper.getMainLooper()).post(l::onSecuredLink);
        }
    }

    private static synchronized boolean hasPendingLink() {
        return pendingLink != null;
    }

    static synchronized String takePendingLink() {
        final String l = pendingLink;
        pendingLink = null;
        return l;
    }

    static void setLinkListener(LinkListener listener) {
        linkListener = listener;
    }

    /** Clears the link listener only if it is still {@code listener} (a newer owner may have replaced it). */
    static void clearLinkListener(LinkListener listener) {
        if (linkListener == listener) linkListener = null;
    }

    // ---- notification taps -----------------------------------------------------------------------------------

    /**
     * Called by the intent hook. The chat id is kept in memory only; {@link #NO_CHAT} means just the Secured tab. During
     * a wipe it is dropped: the chat it names is being erased.
     */
    public static void deliverOpenChat(long chatId) {
        if (wipeRunning()) return;
        synchronized (SecuredUi.class) {
            pendingOpenChat = chatId;
        }
        final OpenChatListener l = openChatListener;
        if (l != null) {
            new Handler(Looper.getMainLooper()).post(l::onSecuredOpenChat);
        }
    }

    static synchronized Long takePendingOpenChat() {
        final Long id = pendingOpenChat;
        pendingOpenChat = null;
        return id;
    }

    /** A tap waits (kept while the passcode covers Secured: {@link SecuredScreenState#pendingChatReady}). */
    static synchronized boolean hasPendingOpenChat() {
        return pendingOpenChat != null;
    }

    /** Re-offers a waiting notification tap to its listener; called when the passcode's cover goes away. */
    static void nudgeOpenChat() {
        final OpenChatListener l = openChatListener;
        if (l != null && hasPendingOpenChat()) {
            new Handler(Looper.getMainLooper()).post(l::onSecuredOpenChat);
        }
    }

    static void setOpenChatListener(OpenChatListener listener) {
        openChatListener = listener;
    }

    /** Clears the open-chat listener only if it is still {@code listener}. */
    static void clearOpenChatListener(OpenChatListener listener) {
        if (openChatListener == listener) openChatListener = null;
    }

    /** True while a Secured screen is alive to consume a notification tap. */
    static boolean hasOpenChatListener() {
        return openChatListener != null;
    }

    // ---- drafts (AR9) ----------------------------------------------------------------------------------------

    /** An unsent message. Memory only: never written to disk or a log (the wall forbids Secured text in preferences). */
    static final class Draft {
        final String text;
        final Long replyId;

        Draft(String text, Long replyId) {
            this.text = text;
            this.replyId = replyId;
        }
    }

    private static final java.util.HashMap<Long, Draft> drafts = new java.util.HashMap<>();
    private static String draftLabel = "Draft: ";
    private static Runnable draftListener;

    /** Keeps (or, for blank text, drops) the draft of one chat. {@code label} is the localized "Draft: " for the list row. */
    static synchronized void setDraft(long chatId, String text, Long replyId, String label) {
        if (label != null) draftLabel = label;
        if (wipeRunning()) return;   // also while a wipe is UNFINISHED: whatever a screen still holds is the old profile's
        final Draft old = drafts.get(chatId);
        final boolean blank = text == null || text.trim().isEmpty();
        if (blank) {
            if (drafts.remove(chatId) == null) return;
        } else {
            if (old != null && old.text.equals(text) && java.util.Objects.equals(old.replyId, replyId)) return;
            drafts.put(chatId, new Draft(text, replyId));
        }
        final Runnable l = draftListener;
        if (l != null) new Handler(Looper.getMainLooper()).post(l);   // the list refreshes its row
    }

    /** Reset or restore: drafts belong to the old profile (Saved Messages keeps the same id across profiles). */
    static synchronized void clearDrafts() {
        drafts.clear();
    }

    /** Drops drafts of chats that no longer exist (deleted; ids can be reused by the core). */
    static synchronized void pruneDrafts(java.util.Set<Long> liveChatIds) {
        drafts.keySet().retainAll(liveChatIds);
    }

    static synchronized Draft draft(long chatId) {
        return drafts.get(chatId);
    }

    static synchronized String draftLabel() {
        return draftLabel;
    }

    /** The chat list registers a refresh here (one owner at a time). */
    static synchronized void setDraftListener(Runnable listener) {
        draftListener = listener;
    }

    static synchronized void clearDraftListener(Runnable listener) {
        if (draftListener == listener) draftListener = null;
    }

    // ---- logged-out doors ------------------------------------------------------------------------------------

    /** Secured's own preferences file (never Telegram's). The wipe deletes it whole. */
    public static final String UI_PREFS = "encrogram_secured_ui";
    /**
     * The app shell's preferences: how the app starts, nothing of Secured's content. NOT in the wipe's table, so that
     * after an erase the app starts the way it did in the session of the erase (the Secured set-up page), not on the
     * welcome page with a profile behind it.
     */
    private static final String SHELL_PREFS = "encrogram_shell";
    private static final String KEY_SECURED_ONLY = "secured_only";

    /** True once the user chose "Continue without Telegram". One SharedPreferences read; safe in onCreate. */
    static boolean securedOnly() {
        try {
            if (app == null) return false;
            final android.content.SharedPreferences shell = app.getSharedPreferences(SHELL_PREFS, Context.MODE_PRIVATE);
            if (shell.contains(KEY_SECURED_ONLY)) return shell.getBoolean(KEY_SECURED_ONLY, false);
            // Builds before 0.3.0 kept the choice in Secured's own file: move it once.
            final boolean old = app.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SECURED_ONLY, false);
            if (old) shell.edit().putBoolean(KEY_SECURED_ONLY, true).apply();
            return old;
        } catch (Throwable t) {
            return false;
        }
    }

    static void setSecuredOnly() {
        try {
            if (app != null) {
                app.getSharedPreferences(SHELL_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SECURED_ONLY, true).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * Telegram's own login (the phone-number screen), on top of {@code from} so Back returns. It skips Telegram's
     * IntroActivity, whose first page draws Telegram's official logo (AGENTS.md rule 6). LoginActivity's intro
     * transition is disabled upstream, so it opens fine on its own. A fresh instance each time.
     */
    static void openTelegramLogin(BaseFragment from) {
        from.presentFragment(new SecuredLoginEntry());
        // What IntroActivity did before login: fetch DC settings and the language list. The wake-up hook
        // (willPresentFragment) has already started Telegram's network by this point.
        try {
            final int account = from.getCurrentAccount();
            ConnectionsManager.getInstance(account).updateDcSettings();
            LocaleController.getInstance().loadRemoteLanguages(account);
        } catch (Throwable ignored) {
        }
    }

    /**
     * HT-2: the Telegram segment of the Secured-only list asks first, in Telegram's dialog: signing in connects to
     * Telegram's servers. Only "Sign in" opens the login (the welcome screen's explicit button opens it directly).
     */
    static void askTelegramLogin(BaseFragment from) {
        final Context context = from.getParentActivity();
        if (context == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(context, SecuredResourcesProvider.get());
        b.setTitle(context.getString(R.string.sec_tg_signin_title));
        b.setMessage(context.getString(R.string.sec_tg_signin_text));
        b.setNegativeButton(context.getString(R.string.sec_tg_signin_cancel), null);
        b.setPositiveButton(context.getString(R.string.sec_tg_signin_ok), (d, w) -> openTelegramLogin(from));
        Kit.showAlways(from, b.create());   // also behind the passcode: Telegram is not Secured's to lock
    }

    /** HT-2: a Secured root screen is fully visible again: Telegram goes back to sleep if nothing uses it. Never throws. */
    static void telegramMaybeSleep() {
        final SecuredHooks h = hooks;
        if (h != null) h.sleepTelegramIfUnused();
    }

    /**
     * Telegram's LoginActivity unchanged (reuse level 2: a subclass), only told when it closes, so Telegram can go back to
     * sleep also on tablets, where the login opens in a layer over our screen and our screen gets no visibility callback.
     * Checked after the stack has settled; the check itself refuses while an account is active or a login is half done.
     */
    static final class SecuredLoginEntry extends LoginActivity {
        @Override
        public void onFragmentDestroy() {
            super.onFragmentDestroy();
            AndroidUtilities.runOnUIThread(SecuredUi::telegramMaybeSleep);
        }
    }

    // ---- debug self-check -------------------------------------------------------------------------------------

    private static boolean selfChecked;

    /**
     * Debug builds only: runs the row and message mapper self-checks once per process and logs PASS or the failed
     * check names to logcat (tag EncrogramSelfCheck). The checks use made-up text, never user data.
     */
    static void debugSelfCheck(Context context, int account) {
        if (selfChecked || context == null
                || (context.getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            return;
        }
        selfChecked = true;
        final java.util.ArrayList<String> failed = new java.util.ArrayList<>(ChatRowMapper.selfCheck());
        failed.addAll(SecuredMessageMapper.selfCheck(context, account));
        android.util.Log.i("EncrogramSelfCheck", failed.isEmpty() ? "PASS" : "FAIL " + failed);
    }
}
