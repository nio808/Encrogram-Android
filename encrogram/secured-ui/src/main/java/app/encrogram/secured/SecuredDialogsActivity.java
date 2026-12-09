package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.DialogInterface;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.ItemTouchHelper;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FlagSecureReason;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BackDrawable;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.CheckBoxCell;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Components.FragmentFloatingButton;
import org.telegram.ui.Components.FragmentSearchField;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.NumberTextView;
import org.telegram.ui.Components.RadialProgressView;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsActivity;

import androidx.recyclerview.widget.DiffUtil;
import org.telegram.ui.Components.DialogsItemAnimator;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import app.encrogram.core.api.ChatAction;
import app.encrogram.core.api.ChatSummary;
import app.encrogram.core.api.EngineState;
import app.encrogram.core.api.MessageStatus;
import app.encrogram.core.api.SecuredEngine;
import app.encrogram.core.api.SecuredEngineKt;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredListener;
import app.encrogram.core.api.SecuredMessage;
import app.encrogram.core.api.SecuredProfile;
import app.encrogram.core.api.SecuredResult;

/**
 * The Secured page of the Chats tab: first-run profile, engine state, the list of Secured chats and the two ways
 * to start one (create an invite, connect with a link). Rows are Telegram's own DialogCell (through
 * {@link SecuredDialogCell}) fed through its CustomDialog path, which carries only the strings and numbers we put in.
 * The list has a local search row, long-press selection with pin, mute, mark read, archive and delete, swipe to
 * archive, an "Archived chats" row and Telegram's floating button. Everything is wired to {@link SecuredEngine} only.
 */
public class SecuredDialogsActivity extends BaseFragment implements MainTabsActivity.TabFragmentDelegate {

    private final EncrogramChatsHost host;   // null in standalone mode (root screen when Telegram is logged out)
    private final ChatsSwitcherView.Owner owner;
    private final SecuredBackgroundPrompt background = new SecuredBackgroundPrompt(this);
    private ChatsSwitcherView localSwitcher;
    private int localUnread;
    private SecuredEngine engine;
    private boolean listening;
    private boolean destroyed;
    private boolean engineThrew;   // an engine call threw: show FAILED, never let it reach Telegram's Chats tab
    private boolean resumed;
    private String lastError;
    private String pendingLink;
    private SecuredScreenState.Screen mode = SecuredScreenState.Screen.STARTING;   // the one table decides: SecuredScreenState.of
    /** This screen showed a running profile's list since set-up last showed: set-up must not keep that profile's name. */
    private boolean profileRanHere;

    private FrameLayout root;
    private FrameLayout body;
    private View startingView, failedView, profileView, lockedView, listFrame;
    private TextView failedText, profileError, resetButton;
    private EditText nameInput;
    private SecuredPlanCodeEntry lockEntry;     // the lock view's code field
    private SecuredLockView passcodeView;       // the PASSCODE screen: the passcode's (or a wipe's) cover
    /** The curtain's own helper: under the PASSCODE screen the rest of body and the bar (but the switcher) are out of the tree. */
    private SecuredCoverMask coverMask;
    /** The cover as last seen by this page: going from covered to NONE re-offers a waiting tap or link. */
    private SecuredLockState.Cover cover = SecuredLockState.Cover.NONE;
    private SecuredPlanNotice planNotice;       // the list banner: plan ended / needs a plan / grace
    private View planBanner;
    private static boolean graceDismissed;      // the grace notice was closed: for this session (process) only
    private TextView emptyCreate, emptyConnect; // the empty list's two actions: only while unlocked
    private TextView profileButton;
    private RecyclerListView listView;
    private LinearLayout emptyView;
    private FragmentFloatingButton fab;
    private final List<ChatSummary> chats = new ArrayList<>();
    private RecyclerView.Adapter<RecyclerView.ViewHolder> adapter;

    // ---- list state (local only; never persisted, never sent anywhere) ----
    private static final int T_SEARCH = 0, T_CHAT = 1, T_ARCHIVE = 2, T_TEXT = 3;
    private static final int TEXT_BACK = 1, TEXT_NO_RESULTS = 2;
    private static final int ID_PIN = 1, ID_MUTE = 2, ID_ARCHIVE = 3, ID_DELETE = 4, ID_READ = 5;
    private static final String ACTION_MODE_TAG = "secured_list";
    private static final int ID_BACKUP = 20;   // the ⋮ menu: Settings
    private static final int ID_LOCK_NOW = 21; // the ⋮ menu: Lock now (only while a passcode is set and open)

    /** One row of the list. */
    private static final class Item {
        int type;
        long id;
        ChatRowMapper.Row row;   // T_CHAT and T_ARCHIVE
        int textKind;            // T_TEXT
        boolean inArchive;       // T_CHAT: bound with the archive's swipe action

        boolean sameAs(Item o) {
            return type == o.type && textKind == o.textKind && inArchive == o.inArchive
                    && (row == null ? o.row == null : row.sameAs(o.row));
        }
    }

    private final List<Item> items = new ArrayList<>();
    private final Set<Long> selected = new LinkedHashSet<>();
    private final Set<Long> hidden = new HashSet<>();   // removed from view while an engine command is in flight
    private boolean showingArchived;
    private String query = "";
    private FrameLayout searchRow;
    private FragmentSearchField searchField;
    private NumberTextView selectedCount;
    private ActionBarMenuItem pinItem, muteItem, archiveItem, otherItem;
    private ActionBarMenuItem moreItem;     // the ⋮ menu of the list
    private View backupBanner;               // "Back up Secured", while no backup is on
    private View requestsBanner;             // "Contact requests (n)", while someone waits on the personal link
    private TextView requestsBannerTitle;
    private ImageView actionModeClose;
    private ChatRowMapper.Labels labels;
    private FlagSecureReason flagSecure;

    SecuredDialogsActivity(EncrogramChatsHost host) {
        super();
        this.host = host;
        this.owner = host;
    }

    /** Standalone: the root screen when no Telegram account is activated. The switcher is satisfied locally. */
    SecuredDialogsActivity() {
        super();
        this.host = null;
        this.owner = new ChatsSwitcherView.Owner() {
            @Override
            public int selectedNetwork() {
                return ChatsSwitcherView.NETWORK_SECURED;
            }

            @Override
            public void selectNetwork(int network) {
                if (network == ChatsSwitcherView.NETWORK_TELEGRAM) {
                    // HT-2: ask first; only "Sign in" opens the login (this list stays below: Back returns).
                    SecuredUi.askTelegramLogin(SecuredDialogsActivity.this);
                }
            }

            @Override
            public String telegramStatus() {
                return null;
            }

            @Override
            public int securedUnread() {
                return localUnread;
            }

            @Override
            public void attachSwitcher(ChatsSwitcherView view) {
                localSwitcher = view;
            }

            @Override
            public void detachSwitcher(ChatsSwitcherView view) {
                if (localSwitcher == view) localSwitcher = null;
            }
        };
    }

    // ---- standalone mode: what the host does for the Secured page ---------------------------------------------

    @Override
    public boolean onFragmentCreate() {
        destroyed = false;   // also after onFragmentDestroy on this same instance: see reviveView
        SecuredUi.addPlanListener(planListener);
        SecuredUi.addLockListener(lockListener);
        SecuredUi.addWipeListener(wipeListener);
        cover = SecuredLockCurtain.coverNow();
        if (host == null) {
            SecuredUi.setLinkListener(pendingLinkListener);
            SecuredUi.setOpenChatListener(pendingChatListener);
        }
        if (!super.onFragmentCreate()) return false;
        if (fragmentView != null) reviveView();
        return true;
    }

    // ---- passcode and wipe (owner, 7 December 2026) ------------------------------------------------------------

    /** The passcode locked or opened: the page re-decides its screen (the table's PASSCODE row). Main thread. */
    private final app.encrogram.core.api.LockListener lockListener = status -> onCoverChanged();

    /**
     * A wipe started: this page forgets what it holds of the old profile and shows the cover; when it ends, the page
     * follows the engine (set-up, or the plan's lock page). No word about erasing. A wipe with no end after
     * {@link SecuredLockState#WIPE_SLOW_MS} shows the first-run page anyway (cover ERASING_LONG; SecuredUi tells this
     * page through the lock listener), and a lock that can't be read after the wipe is not shown in this session. A wipe
     * that ends UNFINISHED keeps this page on that cover's "Try again" page, whatever the engine says.
     */
    private final app.encrogram.core.api.WipeListener wipeListener = new app.encrogram.core.api.WipeListener() {
        @Override
        public void onWipeStarted() {
            forgetProfile();
            onCoverChanged();
        }

        @Override
        public void onWipeEnded(SecuredError error) {
            onCoverChanged();
        }
    };

    private void onCoverChanged() {
        if (destroyed) return;
        final SecuredLockState.Cover was = cover;
        cover = SecuredLockCurtain.coverNow();
        try {
            updateMode();
        } catch (Throwable t) {
            engineFailed(t);
        }
        if (was.covers() && !cover.covers()) {
            // Exactly what the list would have done with them: a waiting tap opens its chat, a waiting link its sheet.
            SecuredUi.nudgeOpenChat();
            SecuredUi.nudgeLink();
        }
    }

    /** What this page holds of the old profile goes with a wipe: rows, search, selection, a link that waited, the name typed. */
    private void forgetProfile() {
        pendingLink = null;
        linkRetries = 0;
        graceDismissed = false;
        profileRanHere = false;
        chats.clear();
        hidden.clear();
        selected.clear();
        showingArchived = false;
        setOpenedChat(SecuredUi.NO_CHAT);
        if (searchField != null) searchField.editText.getText().clear();
        query = "";
        if (nameInput != null) nameInput.setText("");
        if (lockEntry != null) lockEntry.reset();
        rebuildAndNotify();
        setUnread(0);
    }

    /** The switcher's badge. No number while the passcode covers Secured (the count is content too). */
    private void setUnread(int unread) {
        if (host != null) {
            host.setSecuredUnread(unread);
        } else {
            localUnread = unread;
            if (localSwitcher != null) localSwitcher.setSecuredUnread(unread);
        }
    }

    private void lockNow() {
        final app.encrogram.core.api.SecuredLock lock = SecuredUi.lock();
        if (lock == null) return;
        try {
            lock.lockNow();   // its listener covers every Secured screen, this page included
        } catch (Throwable ignored) {
        }
    }

    /** The plan changed (activated, grace, ended, removed): the page re-decides its screen and notice. Main thread. */
    private final app.encrogram.core.api.PlanListener planListener = status -> {
        if (destroyed) return;
        try {
            updateMode();
            refreshPlanBanner();
        } catch (Throwable t) {
            engineFailed(t);
        }
    };

    private final SecuredUi.LinkListener pendingLinkListener = this::consumePending;
    private final SecuredUi.OpenChatListener pendingChatListener = this::consumePending;

    /**
     * Opens a chat like a native one: in the right-hand pane on tablets when inside the tabs host. Standalone (logged
     * out) the list lives in the tablet layers stack, where forceRightLayout would close the list and then the app.
     */
    /** True when shown on its own (no Telegram login), not as the Secured page of the tabs host. */
    boolean isStandalone() {
        return host == null;
    }

    /** Opens Saved Messages (the user's own notes), from the connect sheet when someone pastes their own invite. */
    void openSavedMessages() {
        if (!destroyed) openChat(SecuredEngineKt.SAVED_MESSAGES_CHAT_ID);
    }

    /** Chat shown in the tablet's right pane; its row is highlighted. NO_CHAT when none. */
    private long openedChatId = SecuredUi.NO_CHAT;
    private static java.lang.ref.WeakReference<SecuredDialogsActivity> activeList;

    /** Called by the chat screen when it closes, so the list drops the highlight. */
    public static void chatClosed(long chatId) {
        final SecuredDialogsActivity a = activeList != null ? activeList.get() : null;
        if (a != null) a.setOpenedChat(a.openedChatId == chatId ? SecuredUi.NO_CHAT : a.openedChatId);
    }

    private void setOpenedChat(long id) {
        if (id == openedChatId) return;
        final long old = openedChatId;
        openedChatId = id;
        if (adapter == null) return;
        for (int i = 0; i < items.size(); i++) {
            final Item it = items.get(i);
            if (it.type == T_CHAT && (it.id == old || it.id == id)) adapter.notifyItemChanged(i);
        }
    }

    private void openChat(long chatId) {
        activeList = new java.lang.ref.WeakReference<>(this);
        setOpenedChat(chatId);
        final SecuredChatActivity chat = new SecuredChatActivity(chatId);
        if (host != null) {
            presentFragment(new INavigationLayout.NavigationParams(chat.inRightPane()).forceRightLayout());
        } else {
            presentFragment(chat);
        }
    }

    private void consumePending() {
        if (host != null || destroyed) {
            return;
        }
        // A notification tap opens the chat even while another screen is on top; a link waits for this page. Under the
        // passcode both wait: the tap is taken only once the cover is gone (onCoverChanged offers it again).
        final Long chatId = SecuredScreenState.pendingChatReady(SecuredLockCurtain.coverNow()) ? SecuredUi.takePendingOpenChat() : null;
        if (chatId != null && chatId != SecuredUi.NO_CHAT) {
            openChat(chatId);
        }
        if (!canShowLinkNow()) {
            return;
        }
        final String link = SecuredUi.takePendingLink();
        if (link != null) {
            setPendingLink(link);
            showPendingLinkIfReady();
        }
    }

    @Override
    public Theme.ResourcesProvider getResourceProvider() {
        return SecuredResourcesProvider.get();
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    // ---- engine ----------------------------------------------------------------------------------------------

    private final SecuredListener listener = new SecuredListener() {
        @Override
        public void onStateChanged(EngineState state) {
            try {
                updateMode();
            } catch (Throwable t) {
                engineFailed(t);
            }
        }

        // The engine posts onChatsChanged after every change that shows in the list (a new message, a tick on the
        // row's last message, a delete of it, any reload), so it is the only one that reloads, once per burst (H2/P1).
        @Override
        public void onChatsChanged() {
            scheduleRefresh();
        }

        @Override
        public void onContactRequestsChanged() {
            AndroidUtilities.runOnUIThread(() -> refreshRequestsBanner());
        }

        @Override
        public void onBackupStateChanged() {
            AndroidUtilities.runOnUIThread(() -> refreshBackupBanner());
        }

        @Override
        public void onMessageReceived(SecuredMessage message) {
            // covered by the onChatsChanged the engine posts for the same event
        }

        @Override
        public void onMessageStatusChanged(long chatId, long messageId, MessageStatus status) {
            // a tick on a row's last message also posts onChatsChanged; other ticks change nothing in the list
        }

        @Override
        public void onError(SecuredError error) {
            try {
                lastError = error.getMessage();
                if (safeState() == EngineState.FAILED) {
                    updateMode();
                }
            } catch (Throwable t) {
                engineFailed(t);
            }
        }
    };

    /** An engine call threw. Keep only the class name, then show the FAILED screen. */
    private void engineFailed(Throwable t) {
        engineThrew = true;
        Log.w("SecuredUi", "engine call failed: " + t.getClass().getName());
        try {
            if (!destroyed) showMode(SecuredScreenState.Screen.FAILED);
        } catch (Throwable ignored) {
            // the screen itself is not ready; the next updateMode shows FAILED
        }
    }

    /** The engine state, or FAILED if the engine is missing or throws. */
    private EngineState safeState() {
        final SecuredEngine e = engine;
        if (e == null || engineThrew) return EngineState.FAILED;
        try {
            return e.state();
        } catch (Throwable t) {
            engineFailed(t);
            return EngineState.FAILED;
        }
    }

    private void ensureEngine() {
        try {
            if (engine == null) {
                engine = SecuredUi.engine();
            }
            if (engine != null && !listening) {
                listening = true;
                engine.addListener(listener);   // replays the state synchronously; views exist by now
            }
            if (engine != null && safeState() == EngineState.NOT_STARTED) {
                engine.start();   // the engine starts when Secured is first shown, not at app launch
            }
        } catch (Throwable t) {
            engineFailed(t);
        }
    }

    // ---- lifecycle -------------------------------------------------------------------------------------------

    @Override
    public void onResume() {
        super.onResume();
        resumed = true;
        SecuredUi.setDraftListener(draftRefresh);
        SecuredUi.debugSelfCheck(getParentActivity(), currentAccount);
        // Secured screens stay out of Recents thumbnails and screenshots (SPEC: protect screen, on by default).
        if (flagSecure == null && getParentActivity() != null) {
            flagSecure = new FlagSecureReason(getParentActivity().getWindow(), () -> true);
        }
        if (flagSecure != null) flagSecure.attach();
        Kit.reassertSecure(getParentActivity());
        ensureEngine();
        refreshPlanIfDue();
        refreshRequestsBanner();
        if (host == null) {
            background.arm();
            consumePending();
        }
        applyInsets();
        updateMode();
        refreshBackupBanner();
        showPendingLinkIfReady();
        if (mode.hasField()) {
            AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        resumed = false;
        AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
    }

    @Override
    public void onBecomeFullyVisible() {
        super.onBecomeFullyVisible();
        Kit.reassertSecure(getParentActivity());
        if (host == null) SecuredUi.telegramMaybeSleep();   // HT-2: back from Telegram's login, nothing uses Telegram
    }

    // FLAG_SECURE stays through onPause (Home, Recents snapshot); dropped when covered, on the Telegram tab, or gone.
    @Override
    public void onBecomeFullyHidden() {
        super.onBecomeFullyHidden();
        if (flagSecure != null) flagSecure.detach();
    }

    @Override
    public void onFragmentDestroy() {
        destroyed = true;
        SecuredUi.clearDraftListener(draftRefresh);
        SecuredUi.removePlanListener(planListener);
        SecuredUi.removeLockListener(lockListener);
        SecuredUi.removeWipeListener(wipeListener);
        Kit.setCovered(this, false);
        if (coverMask != null) coverMask.release();   // its pre-draw check off; reviveView applies it again
        if (lockEntry != null) lockEntry.detach();
        if (passcodeView != null) passcodeView.reset();
        if (activeList != null && activeList.get() == this) activeList = null;
        AndroidUtilities.cancelRunOnUIThread(refreshRunnable);
        if (flagSecure != null) flagSecure.detach();
        if (host == null) {
            SecuredUi.clearLinkListener(pendingLinkListener);
            SecuredUi.clearOpenChatListener(pendingChatListener);
            background.stop();
        }
        if (engine != null && listening) {
            listening = false;
            try {
                engine.removeListener(listener);
            } catch (Throwable t) {
                Log.w("SecuredUi", "engine call failed: " + t.getClass().getName());
            }
        }
        super.onFragmentDestroy();
    }

    @Override
    public void onParentScrollToTop() {
        if (listView != null) listView.smoothScrollToPosition(0);
    }

    // ---- view ------------------------------------------------------------------------------------------------

    @Override
    public View createView(Context context) {
        hasOwnBackground = true;
        actionBar.setAddToContainer(false);
        actionBar.setCastShadows(false);
        actionBar.setBackgroundColor(getThemedColor(Theme.key_actionBarDefault));
        for (int i = actionBar.getChildCount() - 1; i >= 0; i--) {
            if (actionBar.getChildAt(i) instanceof ChatsSwitcherView) actionBar.removeViewAt(i);
        }
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id >= ID_PIN && id <= ID_READ) onSelectionAction(id);
                else if (id == ID_BACKUP) presentFragment(new SecuredSettingsActivity());
                else if (id == ID_LOCK_NOW) lockNow();
            }
        });
        // The ⋮ menu (only on the list): Backup. Same construction as the chat screen's menu.
        final ActionBarMenu menu = actionBar.createMenu();
        moreItem = menu.addItem(0, org.telegram.messenger.R.drawable.ic_ab_other, SecuredResourcesProvider.get());
        Kit.securePopup(moreItem.getPopupLayout());
        moreItem.setContentDescription(context.getString(R.string.sec_bk_menu_more));
        moreItem.addSubItem(ID_BACKUP, org.telegram.messenger.R.drawable.msg_settings, context.getString(R.string.sec_set_menu), SecuredResourcesProvider.get());
        moreItem.addSubItem(ID_LOCK_NOW, org.telegram.messenger.R.drawable.msg_secret, context.getString(R.string.seclock_lock_now), SecuredResourcesProvider.get());
        refreshLockNow();
        moreItem.setVisibility(mode.hasMenu() ? View.VISIBLE : View.GONE);
        labels = new ChatRowMapper.Labels(context.getString(R.string.sec_connecting), context.getString(R.string.sec_no_messages_yet),
                org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.SavedMessages))
                .withGroup(context.getString(R.string.secgroup_row_invited), context.getString(R.string.secgroup_row_sender_message));
        labels.pausedDirect = context.getString(R.string.secpause_row_direct);
        labels.pausedGroup = context.getString(R.string.secpause_row_group);
        labels.locked = context.getString(R.string.secgrouplock_row_locked);
        labels.events = (e, k) -> SecuredMessageMapper.eventText(context, k, e);
        labels.media = (k, t) -> MediaText.listPreview(context, k, t);
        final ChatsSwitcherView switcher = new ChatsSwitcherView(context, owner);
        actionBar.addView(switcher, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, 48, Gravity.LEFT | Gravity.BOTTOM, 22, 0, 0, 4));

        final LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setBackgroundColor(getThemedColor(Theme.key_windowBackgroundWhite));
        column.addView(actionBar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        body = new FrameLayout(context);
        column.addView(body, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        startingView = buildStarting(context);
        failedView = buildFailed(context);
        profileView = buildProfile(context);
        lockedView = buildLocked(context);
        passcodeView = new SecuredLockView(context, this);
        passcodeView.setVisibility(View.GONE);
        final LinearLayout listColumn = new LinearLayout(context);
        listColumn.setOrientation(LinearLayout.VERTICAL);
        planBanner = buildPlanBanner(context);
        listColumn.addView(planBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        backupBanner = buildBackupBanner(context);
        listColumn.addView(backupBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        requestsBanner = buildRequestsBanner(context);
        listColumn.addView(requestsBanner, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        listColumn.addView(buildList(context), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));
        listFrame = listColumn;
        body.addView(startingView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        body.addView(failedView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        body.addView(profileView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        body.addView(lockedView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        body.addView(listFrame, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        fab = buildFab(context);
        body.addView(fab, FragmentFloatingButton.createDefaultLayoutParams());
        body.addView(passcodeView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));   // over all of it
        // The switcher stays: it carries nothing of Secured (no count while covered) and is the way to the Telegram tab.
        if (coverMask != null) coverMask.release();   // createView again (a theme change): the old views get their values back
        coverMask = new SecuredCoverMask(body, actionBar, switcher);

        root = new FrameLayout(context);
        root.addView(column, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        fragmentView = root;
        applyInsets();
        showMode(mode);
        return root;
    }

    private void applyInsets() {
        // The floating bottom bar of the tabs sits over this page: keep the list and the button clear of it.
        final int bottom = AndroidUtilities.navigationBarHeight + (host != null ? dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS) : 0); // standalone: no tab bar
        if (listView != null) {
            listView.setPadding(0, 0, 0, bottom + dp(72));
        }
        if (fab != null) {
            fab.setTranslationY(-bottom);
        }
        if (failedView != null) failedView.setPadding(0, 0, 0, bottom);
        if (startingView != null) startingView.setPadding(0, 0, 0, bottom);
        if (profileView instanceof ScrollView) {
            profileView.setPadding(0, 0, 0, bottom);
        }
        if (lockedView instanceof ScrollView) {
            lockedView.setPadding(0, 0, 0, bottom);
        }
        if (passcodeView != null) passcodeView.setPadding(0, 0, 0, bottom);
        if (emptyView != null) emptyView.setPadding(dp(32), 0, dp(32), bottom);
    }

    private View buildStarting(Context context) {
        final LinearLayout l = new LinearLayout(context);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        final RadialProgressView p = new RadialProgressView(context, SecuredResourcesProvider.get());
        p.setSize(dp(36));
        p.setProgressColor(SecuredResourcesProvider.accentFill());
        l.addView(p, LayoutHelper.createLinear(40, 40, Gravity.CENTER_HORIZONTAL));
        final TextView t = Kit.text(context, context.getString(R.string.sec_engine_starting), 16, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        l.addView(t, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 16, 0, 0));
        return l;
    }

    private View buildFailed(Context context) {
        final LinearLayout l = new LinearLayout(context);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setPadding(dp(32), 0, dp(32), 0);
        l.addView(Kit.text(context, context.getString(R.string.sec_engine_failed_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        failedText = Kit.text(context, "", 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        failedText.setGravity(Gravity.CENTER);
        l.addView(failedText, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 0));
        final TextView retry = Kit.button(context, context.getString(R.string.sec_try_again), true);
        retry.setOnClickListener(v -> retry());
        l.addView(retry, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 20, 0, 0));
        resetButton = Kit.button(context, context.getString(R.string.secpause_reset), false);
        resetButton.setTextColor(Theme.getColor(Theme.key_text_RedBold));
        resetButton.setVisibility(View.GONE);
        resetButton.setOnClickListener(v -> SecuredResetSheet.confirm(this, engine, err -> {
            if (err != null) {
                failedText.setText(failedText.getContext().getString(R.string.secpause_reset_failed, err));
            } else {
                retry();   // the engine is now in NEEDS_PROFILE: updateMode shows the create-profile screen (restore link included)
            }
        }));
        l.addView(resetButton, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 0));
        return l;
    }

    private void retry() {
        lastError = null;
        engineThrew = false;
        showMode(SecuredScreenState.Screen.STARTING);
        if (engine == null) {
            ensureEngine();   // maybe the engine can be created now
        } else {
            try {
                engine.start();
            } catch (Throwable t) {
                engineFailed(t);
            }
        }
        updateMode();
    }

    private View buildProfile(Context context) {
        final ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        final LinearLayout l = new LinearLayout(context);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        l.setPadding(dp(28), dp(32), dp(28), dp(24));
        scroll.addView(l, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        l.addView(new Kit.LockBadge(context), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        final TextView title = Kit.text(context, context.getString(R.string.sec_profile_title), 22, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true);
        l.addView(title, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 16, 0, 0));
        final TextView explain = Kit.text(context, context.getString(R.string.sec_profile_explain), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        explain.setGravity(Gravity.CENTER);
        l.addView(explain, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        final TextView hint = Kit.text(context, context.getString(R.string.sec_profile_hint), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        hint.setGravity(Gravity.CENTER);
        l.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));

        nameInput = new EditText(context);
        nameInput.setHint(R.string.sec_profile_name_hint);
        nameInput.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        nameInput.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        nameInput.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        nameInput.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        nameInput.setSingleLine(true);
        nameInput.setMaxLines(1);
        nameInput.setFilters(new android.text.InputFilter[]{Kit.nameLengthFilter()});   // H8: 50 characters, capped while typing
        nameInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        nameInput.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING); // keyboard doesn't learn Secured names
        nameInput.setPadding(dp(16), dp(12), dp(16), dp(12));
        nameInput.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 12));
        nameInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                createProfile();
                return true;
            }
            return false;
        });
        l.addView(nameInput, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 20, 0, 0));

        profileError = Kit.text(context, "", 14, Kit.color(Theme.key_text_RedBold), false);
        profileError.setVisibility(View.GONE);
        l.addView(profileError, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        profileButton = Kit.button(context, context.getString(R.string.sec_profile_continue), true);
        profileButton.setOnClickListener(v -> createProfile());
        l.addView(profileButton, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));
        // Only shown while the engine is in NEEDS_PROFILE (this view is only visible then): bring a backup back instead.
        final TextView restoreLink = Kit.button(context, context.getString(R.string.sec_bk_restore_link), false);
        restoreLink.setOnClickListener(v -> SecuredTermsSheet.ensureAccepted(this, () -> presentFragment(new SecuredRestoreActivity(false))));
        l.addView(restoreLink, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
        return scroll;
    }

    /**
     * The lock view (LOCKED: no plan and no profile, or an ended plan before any profile): built like the profile view.
     * Plain text only, no link and no price (Google Play). The code field is {@link SecuredPlanCodeEntry}; on success the
     * page simply follows the engine's next state (the entry shows "Unlocking" until then).
     */
    private View buildLocked(Context context) {
        final ScrollView scroll = new ScrollView(context);
        scroll.setFillViewport(true);
        final LinearLayout l = new LinearLayout(context);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL);
        l.setPadding(dp(28), dp(32), dp(28), dp(24));
        scroll.addView(l, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        l.addView(new Kit.LockBadge(context), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        final TextView title = Kit.text(context, context.getString(R.string.secplan_lock_title), 22, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true);
        l.addView(title, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 16, 0, 0));
        final TextView explain = Kit.text(context, context.getString(R.string.secplan_lock_text), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        explain.setGravity(Gravity.CENTER);
        l.addView(explain, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        lockEntry = newLockEntry(context);
        l.addView(lockEntry.view(), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 20, 0, 0));
        return scroll;
    }

    private static SecuredPlanCodeEntry newLockEntry(Context context) {
        return new SecuredPlanCodeEntry(context, status -> {
            // Nothing to do: the plan and then the engine change state, and updateMode shows what comes next.
        });
    }

    /**
     * The view was kept through onFragmentDestroy and onFragmentCreate on this same instance (a tablet's pane re-layout,
     * see {@link SecuredChatActivity#onFragmentCreate}; this page sits where that never happens today, at the bottom of
     * the host's stack or in the layers stack, but it must not come back dead). The listeners are onFragmentCreate's,
     * the engine's, FLAG_SECURE and the draft listener onResume's; the plan's code field was detached, so it is
     * replaced in place.
     */
    private void reviveView() {
        Kit.reviveFragment(this);
        final SecuredPlanCodeEntry old = lockEntry;
        final View oldView = old != null ? old.view() : null;
        if (oldView != null && oldView.getParent() instanceof ViewGroup) {
            final ViewGroup parent = (ViewGroup) oldView.getParent();
            final int at = parent.indexOfChild(oldView);
            final ViewGroup.LayoutParams lp = oldView.getLayoutParams();
            parent.removeView(oldView);
            lockEntry = newLockEntry(parent.getContext());
            parent.addView(lockEntry.view(), at, lp);
        }
        applyCoverMask();   // onFragmentDestroy released it; still under the PASSCODE screen, nothing of the page shows meanwhile
    }

    /** The notice row on top of the list: ended and needs-a-plan (not dismissible), grace (dismissible for the session). */
    private View buildPlanBanner(Context context) {
        planNotice = new SecuredPlanNotice(context, Kit.color(Theme.key_windowBackgroundWhiteBlackText),
                () -> SecuredPlanGate.showCodeSheet(this, null));
        planNotice.view.setPadding(dp(16), dp(10), dp(4), dp(10));
        planNotice.view.setBackground(Kit.roundRect(androidx.core.graphics.ColorUtils.setAlphaComponent(SecuredResourcesProvider.accentFill(), 0x22), 12));
        final FrameLayout holder = new FrameLayout(context);
        holder.addView(planNotice.view, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 12, 6, 12, 6));
        holder.setVisibility(View.GONE);
        return holder;
    }

    private void refreshPlanBanner() {
        if (destroyed || planBanner == null || planNotice == null || fragmentView == null) return;
        final app.encrogram.core.api.PlanStatus plan = SecuredUi.planStatus();
        SecuredScreenState.Banner b = SecuredScreenState.bannerOf(mode, plan, graceDismissed);
        final Context c = fragmentView.getContext();
        final Long ends = plan.getEndsAtMs();
        final Long graceEnds = plan.getGraceEndsAtMs();
        if (b == SecuredScreenState.Banner.GRACE && (ends == null || graceEnds == null)) b = SecuredScreenState.Banner.NONE;
        planNotice.setActionVisible(b != SecuredScreenState.Banner.UNLOCKING);
        switch (b) {
            case GRACE:
                planNotice.setText(c.getString(R.string.secplan_banner_grace, SecuredBackupScreen.when(c, ends), SecuredBackupScreen.when(c, graceEnds)));
                planNotice.setDismiss(() -> {
                    graceDismissed = true;
                    refreshPlanBanner();
                });
                break;
            case ENDED:
                planNotice.setText(c.getString(R.string.secplan_banner_ended));
                planNotice.setDismiss(null);
                break;
            case NEEDS_PLAN:
                planNotice.setText(c.getString(R.string.secplan_banner_needs));
                planNotice.setDismiss(null);
                break;
            case UNLOCKING:
                planNotice.setText(c.getString(R.string.secplan_unlocking));
                planNotice.setDismiss(null);
                break;
            default:
                break;
        }
        planBanner.setVisibility(b != SecuredScreenState.Banner.NONE ? View.VISIBLE : View.GONE);
    }

    private void createProfile() {
        if (engine == null) return;
        final String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) return;
        if (!SecuredTermsSheet.isAccepted(getParentActivity())) {   // P12 (Play UGC): the terms come first, once.
            SecuredTermsSheet.ensureAccepted(this, this::createProfile);
            return;
        }
        profileError.setVisibility(View.GONE);
        profileButton.setEnabled(false);
        profileButton.setText(R.string.sec_profile_creating);
        try {
            engine.createProfile(name, result -> {
                if (destroyed) return;
                profileButton.setEnabled(true);
                profileButton.setText(R.string.sec_profile_continue);
                if (result instanceof SecuredResult.Err) {
                    final SecuredError e = ((SecuredResult.Err) result).getError();
                    profileError.setText(e.getMessage());
                    profileError.setVisibility(View.VISIBLE);
                } else {
                    AndroidUtilities.hideKeyboard(nameInput);
                    updateMode();
                    offerBackup();
                }
            });
        } catch (Throwable t) {
            engineFailed(t);
        }
    }

    private View buildList(Context context) {
        final FrameLayout frame = new FrameLayout(context);

        listView = new RecyclerListView(context, SecuredResourcesProvider.get());
        listView.setLayoutManager(new LinearLayoutManager(context));
        listView.setClipToPadding(false);
        listView.setHasFixedSize(true);
        // Telegram's chat-list animator (rows slide when a chat moves up); none on weak phones (H2).
        listView.setItemAnimator(EncrogramChatsHost.lowEnd() ? null : new DialogsItemAnimator(listView));
        listView.setVerticalScrollBarEnabled(false);
        searchRow = buildSearchRow(context);
        adapter = new ChatsAdapter(context);
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((view, position) -> onRowClick(view, position));
        listView.setOnItemLongClickListener((view, position) -> onRowLongClick(view, position));
        new ItemTouchHelper(new ArchiveSwipe()).attachToRecyclerView(listView);
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new LinearLayout(context);
        emptyView.setOrientation(LinearLayout.VERTICAL);
        emptyView.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
        emptyView.addView(new Kit.LockBadge(context), LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        emptyView.addView(Kit.text(context, context.getString(R.string.sec_empty_title), 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL, 0, 16, 0, 0));
        final TextView sub = Kit.text(context, context.getString(R.string.sec_empty_text), 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        sub.setGravity(Gravity.CENTER);
        emptyView.addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));
        final TextView create = Kit.button(context, context.getString(R.string.sec_create_invite), true);
        emptyCreate = create;
        create.setOnClickListener(v -> SecuredSheets.showInvite(this, engine));
        emptyView.addView(create, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 20, 0, 0));
        final TextView connect = Kit.button(context, context.getString(R.string.sec_connect_link), false);
        emptyConnect = connect;
        connect.setOnClickListener(v -> SecuredSheets.showConnect(this, engine, null));
        emptyView.addView(connect, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 10, 0, 0));
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER));
        return frame;
    }

    private FragmentFloatingButton buildFab(Context context) {
        // Telegram's own floating button (reuse level 1). Its colours come from our provider (Encro Indigo).
        final FragmentFloatingButton b = new FragmentFloatingButton(context, SecuredResourcesProvider.get());
        b.setImageResource(org.telegram.messenger.R.drawable.msg_add);
        b.setContentDescription(context.getString(R.string.sec_new_chat));
        b.setOnClickListener(x -> showFabMenu());
        return b;
    }

    /** Telegram's search field as the first row of the list, so it scrolls away and comes back like any row. */
    private FrameLayout buildSearchRow(Context context) {
        final FrameLayout row = new FrameLayout(context);
        row.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
        searchField = new FragmentSearchField(context, SecuredResourcesProvider.get());
        searchField.setPadding(dp(4), dp(4), dp(4), dp(4));
        searchField.setHintText(context.getString(R.string.sec_list_search_hint), false);
        searchField.editText.setImeOptions(searchField.editText.getImeOptions() | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        searchField.editText.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                final String next = s == null ? "" : s.toString();
                if (!next.equals(query)) {
                    query = next;   // local only: filters the list below, goes nowhere else
                    rebuildAndNotify();
                }
            }
        });
        searchField.editText.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                AndroidUtilities.hideKeyboard(searchField.editText);
                return true;
            }
            return false;
        });
        searchField.setCloseButtonOnClickListener(() -> {
            searchField.editText.getText().clear();
            AndroidUtilities.hideKeyboard(searchField.editText);
            searchField.editText.clearFocus();
        });
        row.addView(searchField, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        return row;
    }

    private void showFabMenu() {
        final Context context = getParentActivity();
        if (context == null || engine == null) return;
        final BottomSheet.Builder b = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        // A plan without new groups (a guest pass) is not offered the two group items; the engine refuses them anyway.
        final boolean groups = SecuredPlanGate.allows(SecuredPlanLimits.Feature.CREATE_GROUPS);
        b.setItems(
                groups ? new CharSequence[]{context.getString(R.string.sec_create_invite), context.getString(R.string.sec_connect_link),
                        context.getString(R.string.secgroup_new_group), context.getString(R.string.secgroup_new_channel)}
                        : new CharSequence[]{context.getString(R.string.sec_create_invite), context.getString(R.string.sec_connect_link)},
                groups ? new int[]{org.telegram.messenger.R.drawable.msg_link2, org.telegram.messenger.R.drawable.msg_add,
                        org.telegram.messenger.R.drawable.msg_groups, org.telegram.messenger.R.drawable.msg_channel}
                        : new int[]{org.telegram.messenger.R.drawable.msg_link2, org.telegram.messenger.R.drawable.msg_add},
                (d, which) -> {
                    if (which == 0) SecuredSheets.showInvite(this, engine);
                    else if (which == 1) SecuredSheets.showConnect(this, engine, null);
                    else SecuredPlanGate.ensureUnlocked(this, () -> presentFragment(new SecuredNewGroupActivity(which == 3, host != null)));   // new group / new channel
                });
        Kit.show(this, b.create());
    }

    // ---- backup (12 words): offer, banner ----------------------------------------------------------------------

    /** Right after a new profile exists: offer the backup once. "Not now" leaves the banner on the list. */
    private void offerBackup() {
        final Context c = getParentActivity();
        if (c == null || destroyed || SecuredBackupUi.wasOffered(c)) return;
        SecuredBackupUi.markOffered(c);
        presentFragment(new SecuredBackupActivity());
    }

    private View buildBackupBanner(Context context) {
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(10), dp(4), dp(10));
        row.setBackground(Kit.roundRect(androidx.core.graphics.ColorUtils.setAlphaComponent(SecuredResourcesProvider.accentFill(), 0x22), 12));
        row.setClickable(true);
        row.setOnClickListener(v -> presentFragment(new SecuredBackupActivity()));
        final LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.addView(Kit.text(context, context.getString(R.string.sec_bk_banner_title), 15, SecuredResourcesProvider.accentText(), true));
        final TextView sub = Kit.text(context, context.getString(R.string.sec_bk_banner_text), 13, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        texts.addView(sub, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        row.addView(texts, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        final ImageView close = new ImageView(context);
        close.setScaleType(ImageView.ScaleType.CENTER);
        close.setImageResource(org.telegram.messenger.R.drawable.msg_close);
        close.setColorFilter(new android.graphics.PorterDuffColorFilter(Kit.color(Theme.key_windowBackgroundWhiteGrayText), android.graphics.PorterDuff.Mode.MULTIPLY));
        close.setContentDescription(context.getString(R.string.sec_bk_banner_dismiss));
        close.setOnClickListener(v -> {
            SecuredBackupUi.dismissBanner(context);
            refreshBackupBanner();
        });
        row.addView(close, LayoutHelper.createLinear(44, 44));
        final FrameLayout holder = new FrameLayout(context);
        holder.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 12, 6, 12, 6));
        holder.setVisibility(View.GONE);
        return holder;
    }

    /** The banner shows on the list while no backup is on and it was not dismissed. */
    private void refreshBackupBanner() {
        if (destroyed || backupBanner == null || fragmentView == null) return;
        boolean show = false;
        try {
            show = mode == SecuredScreenState.Screen.LIST && engine != null && !engine.backupState().getEnabled()
                    && !SecuredBackupUi.bannerDismissed(fragmentView.getContext());
        } catch (Throwable ignored) {
        }
        backupBanner.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // ---- contact requests (P14b) -------------------------------------------------------------------------------

    private View buildRequestsBanner(Context context) {
        final LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        row.setBackground(Kit.roundRect(androidx.core.graphics.ColorUtils.setAlphaComponent(SecuredResourcesProvider.accentFill(), 0x22), 12));
        row.setClickable(true);
        row.setOnClickListener(v -> SecuredRequestsSheet.show(this, engine, this::openChat));
        requestsBannerTitle = Kit.text(context, "", 15, SecuredResourcesProvider.accentText(), true);
        requestsBannerTitle.setSingleLine(true);
        row.addView(requestsBannerTitle);
        final TextView sub = Kit.text(context, context.getString(R.string.secmy_banner_text), 13, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        row.addView(sub, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        final FrameLayout holder = new FrameLayout(context);
        holder.addView(row, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 12, 6, 12, 6));
        holder.setVisibility(View.GONE);
        return holder;
    }

    /**
     * A plan file the Keystore could not open at start is read again here, not only at the next app start. Cheap and
     * safe to call often; without a paid gate it does nothing.
     */
    private void refreshPlanIfDue() {
        try {
            final app.encrogram.core.api.SecuredPlan plan = SecuredUi.plan();
            if (plan != null) app.encrogram.core.api.SecuredPlans.refreshIfDue(plan);
        } catch (Throwable ignored) {
            // best effort: the plan stays as it is, and the screen shows that
        }
    }

    /** The banner shows while the engine holds at least one waiting request (and only on the list itself). */
    private void refreshRequestsBanner() {
        if (destroyed || requestsBanner == null || fragmentView == null) return;
        int count = 0;
        try {
            if (mode == SecuredScreenState.Screen.LIST && engine != null) count = engine.contactRequests().size();
        } catch (Throwable ignored) {
        }
        if (count > 0 && requestsBannerTitle != null) {
            requestsBannerTitle.setText(fragmentView.getContext().getString(R.string.secmy_banner_title, count));
        }
        requestsBanner.setVisibility(count > 0 ? View.VISIBLE : View.GONE);
    }

    // ---- state -> UI -----------------------------------------------------------------------------------------

    /** The raw inputs of the screen table (not {@link #safeState}, which already folds a missing engine into FAILED). */
    private SecuredScreenState.Screen currentScreen() {
        final SecuredEngine e = engine;
        boolean usable = e != null && !engineThrew;
        EngineState state = null;
        SecuredError.Kind failureKind = null;
        boolean hasProfile = false;
        if (usable) {
            try {
                state = e.state();
                if (state == EngineState.FAILED) {
                    try {
                        final SecuredError f = e.failure();
                        failureKind = f != null ? f.getKind() : null;
                    } catch (Throwable ignored) {
                    }
                } else if (state == EngineState.NEEDS_PLAN || state == EngineState.RUNNING) {
                    hasProfile = e.profile() != null;   // answered while locked too: the list is still shown
                }
            } catch (Throwable t) {
                engineFailed(t);
                usable = false;
            }
        }
        return SecuredScreenState.of(usable, state, failureKind, SecuredUi.planStatus(), hasProfile, SecuredLockCurtain.coverNow());
    }

    /** "Lock now" in the ⋮ menu: only while a passcode is set and open (SecuredLockState's LOCK_NOW row). */
    private void refreshLockNow() {
        if (moreItem == null) return;
        if (SecuredLockState.shows(SecuredLockState.Row.LOCK_NOW, SecuredUi.lockStatus())) {
            moreItem.showSubItem(ID_LOCK_NOW);
        } else {
            moreItem.hideSubItem(ID_LOCK_NOW);
        }
    }

    /**
     * Entering the PASSCODE screen: nothing typed or open stays above or behind it. The search is closed and cleared,
     * the keyboard goes down, the page's dialogs, sheets and popups close (and Kit opens none while covered), and the
     * switcher's badge loses its number.
     */
    private void onPasscodeShown() {
        if (searchField != null) {
            searchField.editText.getText().clear();
            AndroidUtilities.hideKeyboard(searchField.editText);
            searchField.editText.clearFocus();
        }
        if (nameInput != null) AndroidUtilities.hideKeyboard(nameInput);
        Kit.dismissAll(this);
        if (actionBar != null && actionBar.menu != null) actionBar.menu.hideAllPopupMenus();
        if (moreItem != null) moreItem.closeSubMenu();
        setUnread(0);
    }

    private void updateMode() {
        if (destroyed || fragmentView == null) return;
        final SecuredScreenState.Screen next = currentScreen();
        showMode(next);
        if (next.showsList()) {
            refreshChats();   // a locked list is read from the same cache
        }
        if (SecuredScreenState.pendingLinkReady(next)) {
            showPendingLinkIfReady();   // locked list: the link asks for a code (once); no profile yet: it keeps waiting
        }
        if (next.hasField() && resumed) {
            AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
        }
    }

    private void showMode(SecuredScreenState.Screen m) {
        // A profile ran here, then set-up came back (deleted or reset, through STARTING): its old name is a trace of it.
        if (m.showsList()) {
            profileRanHere = true;
        } else if (m == SecuredScreenState.Screen.PROFILE && profileRanHere) {
            profileRanHere = false;
            if (nameInput != null) nameInput.setText("");
        }
        final boolean wasPasscode = mode == SecuredScreenState.Screen.PASSCODE;
        final boolean passcode = m == SecuredScreenState.Screen.PASSCODE;
        mode = m;
        if (!m.showsList()) clearSelection();
        Kit.setCovered(this, passcode);
        // Off before the table below writes what this page shows, so its values land as they are; on again at the end.
        if (!passcode && coverMask != null) coverMask.release();
        if (fragmentView == null || startingView == null || failedView == null || profileView == null || lockedView == null
                || listFrame == null || fab == null || failedText == null) return;
        final Context c = fragmentView.getContext();
        if (passcodeView != null) {
            passcodeView.setVisibility(passcode ? View.VISIBLE : View.GONE);
            if (passcode) {
                passcodeView.show(SecuredLockCurtain.coverNow());   // PASSCODE, BROKEN, ERASING or UNFINISHED
            } else {
                passcodeView.reset();
            }
        }
        if (passcode && !wasPasscode) onPasscodeShown();
        refreshLockNow();
        startingView.setVisibility(m == SecuredScreenState.Screen.STARTING ? View.VISIBLE : View.GONE);
        failedView.setVisibility(m.isFailure() ? View.VISIBLE : View.GONE);
        profileView.setVisibility(m == SecuredScreenState.Screen.PROFILE ? View.VISIBLE : View.GONE);
        lockedView.setVisibility(m == SecuredScreenState.Screen.LOCKED ? View.VISIBLE : View.GONE);
        listFrame.setVisibility(m.showsList() ? View.VISIBLE : View.GONE);
        // Gone, not hidden: it floats above the PASSCODE screen's view (translationZ). The table says when (showsNewChat).
        fab.setVisibility(m.showsNewChat() ? View.VISIBLE : View.GONE);
        if (emptyCreate != null) emptyCreate.setVisibility(m == SecuredScreenState.Screen.LIST ? View.VISIBLE : View.GONE);
        if (emptyConnect != null) emptyConnect.setVisibility(m == SecuredScreenState.Screen.LIST ? View.VISIBLE : View.GONE);
        if (emptyView != null && !m.showsEmptyHint()) emptyView.setVisibility(View.GONE);
        if (moreItem != null) moreItem.setVisibility(m.hasMenu() ? View.VISIBLE : View.GONE);
        if (m != SecuredScreenState.Screen.LOCKED && lockEntry != null) lockEntry.reset();   // the next lock starts with a fresh field
        refreshBackupBanner();
        refreshRequestsBanner();
        refreshPlanBanner();
        if (m.isFailure()) {
            String message = lastError;
            if (message == null && engine == null) {
                message = SecuredUi.engineError() != null
                        ? c.getString(R.string.sec_engine_missing) + " (" + SecuredUi.engineError() + ")"
                        : c.getString(R.string.sec_engine_missing);
            }
            final boolean keyLost = m == SecuredScreenState.Screen.KEY_LOST;
            if (keyLost) message = c.getString(R.string.secpause_keylost_text);
            failedText.setText(message != null ? message : c.getString(R.string.sec_engine_failed_unknown));
            if (resetButton != null) resetButton.setVisibility(keyLost ? View.VISIBLE : View.GONE);
        }
        applyCoverMask();
    }

    /**
     * The PASSCODE screen takes the rest of this page out of the view tree with the curtain's own helper, by the same
     * table ({@link SecuredLockState#hides}); the table above already leaves the list GONE there, so this also catches
     * a view shown under it later (a banner, a menu item). Any other screen shows what the table set.
     */
    private void applyCoverMask() {
        if (coverMask == null) return;
        if (mode == SecuredScreenState.Screen.PASSCODE && !destroyed) {
            coverMask.apply(SecuredLockCurtain.coverNow(), passcodeView);
        } else {
            coverMask.release();
        }
    }

    private static final long REFRESH_COALESCE_MS = 60;
    private boolean refreshScheduled;
    /** A draft changed in a chat: its row shows or drops "Draft:" (also while both panes show on a tablet). */
    private final Runnable draftRefresh = this::scheduleRefresh;

    private final Runnable refreshRunnable = () -> {
        refreshScheduled = false;
        refreshChats();
    };

    /** One reload for a burst of engine events: the first one arms a short timer, the rest ride on it. */
    private void scheduleRefresh() {
        if (refreshScheduled || destroyed) return;
        refreshScheduled = true;
        AndroidUtilities.runOnUIThread(refreshRunnable, REFRESH_COALESCE_MS);
    }

    private void refreshChats() {
        if (refreshScheduled) {   // this load is the newest snapshot: the timed one would only repeat it
            refreshScheduled = false;
            AndroidUtilities.cancelRunOnUIThread(refreshRunnable);
        }
        if (destroyed || engine == null || adapter == null) return;
        if (emptyView == null || listView == null) return;
        final List<ChatSummary> fresh;
        try {
            fresh = engine.chats();
        } catch (Throwable t) {
            engineFailed(t);
            return;
        }
        chats.clear();
        chats.addAll(fresh);
        final java.util.HashSet<Long> live = new java.util.HashSet<>();
        for (ChatSummary c : fresh) live.add(c.getChatId());
        if (!live.isEmpty()) SecuredUi.pruneDrafts(live);   // an empty list may be a not-yet-loaded engine
        rebuildAndNotify();
        // Saved Messages is always listed once a profile exists: the invite/connect hint shows while it is the only chat.
        boolean onlyNotes = true;
        for (ChatSummary c : chats) {
            if (c.getChatId() != SecuredEngineKt.SAVED_MESSAGES_CHAT_ID) onlyNotes = false;
        }
        emptyView.setVisibility(onlyNotes && mode.showsEmptyHint() ? View.VISIBLE : View.GONE);   // locked: the banner says what to do
        listView.setVisibility(chats.isEmpty() ? View.GONE : View.VISIBLE);
        int unread = 0;
        if (!SecuredLockCurtain.coveredNow()) {   // under the passcode the badge shows no number
            for (ChatSummary c : chats) {
                if (!c.getMuted() && !c.getArchived()) unread += c.getUnreadCount();
            }
        }
        setUnread(unread);
    }

    // ---- list model ------------------------------------------------------------------------------------------

    private ChatSummary find(long chatId) {
        for (ChatSummary c : chats) {
            if (c.getChatId() == chatId) return c;
        }
        return null;
    }

    private boolean matches(ChatSummary c, String q) {
        final String name = c.getChatId() == SecuredEngineKt.SAVED_MESSAGES_CHAT_ID && labels != null ? labels.savedMessages : c.getDisplayName();
        // A locked chat matches by name only: its text is withheld (the engine sends none; never searched if it did).
        final String text = c.getContentLocked() ? null : c.getLastMessageText();
        return (name != null && name.toLowerCase(Locale.ROOT).contains(q))
                || (text != null && text.toLowerCase(Locale.ROOT).contains(q));
    }

    private Item chatItem(ChatSummary c) {
        final Item it = new Item();
        it.type = T_CHAT;
        it.id = c.getChatId();
        it.row = ChatRowMapper.map(c, labels, System.currentTimeMillis());
        it.inArchive = showingArchived;
        return it;
    }

    private void rebuildItems() {
        items.clear();
        final Item search = new Item();
        search.type = T_SEARCH;
        search.id = Long.MIN_VALUE; // never a chat id (Saved Messages is -1), so stable ids can't collide
        items.add(search);

        final String q = query.trim().toLowerCase(Locale.ROOT);
        int archivedCount = 0, archivedUnread = 0;
        long archivedTime = 0;
        for (ChatSummary c : chats) {
            if (c.getArchived() && !hidden.contains(c.getChatId())) {
                archivedCount++;
                archivedUnread += c.getUnreadCount();
                archivedTime = Math.max(archivedTime, c.getLastMessageTimeMs());
            }
        }
        if (archivedCount == 0) showingArchived = false;

        if (!q.isEmpty()) {
            boolean any = false;
            for (ChatSummary c : chats) {
                if (hidden.contains(c.getChatId()) || !matches(c, q)) continue;
                items.add(chatItem(c));
                any = true;
            }
            if (!any) items.add(textItem(TEXT_NO_RESULTS));
        } else if (showingArchived) {
            items.add(textItem(TEXT_BACK));
            for (ChatSummary c : chats) {
                if (c.getArchived() && !hidden.contains(c.getChatId())) items.add(chatItem(c));
            }
        } else {
            if (archivedCount > 0) {
                final Context ctx = fragmentView != null ? fragmentView.getContext() : null;
                final Item a = new Item();
                a.type = T_ARCHIVE;
                a.id = -2;
                final ChatRowMapper.Row r = new ChatRowMapper.Row();
                r.chatId = -2;
                r.name = ctx != null ? ctx.getString(R.string.sec_list_archived) : "";
                r.message = ctx != null ? ctx.getString(R.string.sec_list_archived_count, archivedCount) : "";
                r.unread = archivedUnread;
                r.dateSeconds = (int) ((archivedTime > 0 ? archivedTime : System.currentTimeMillis()) / 1000L);
                a.row = r;
                items.add(a);
            }
            for (ChatSummary c : chats) {
                if (!c.getArchived() && !hidden.contains(c.getChatId())) items.add(chatItem(c));
            }
        }

        // Selection only keeps chats that are still listed.
        if (!selected.isEmpty()) {
            final Set<Long> live = new HashSet<>();
            for (ChatSummary c : chats) {
                if (!hidden.contains(c.getChatId())) live.add(c.getChatId());
            }
            selected.retainAll(live);
        }
    }

    private Item textItem(int kind) {
        final Item t = new Item();
        t.type = T_TEXT;
        t.id = -10 - kind;
        t.textKind = kind;
        return t;
    }

    private void rebuildAndNotify() {
        if (adapter == null) return;
        final List<Item> old = new ArrayList<>(items);
        rebuildItems();
        // Only rows that changed are rebound; a moved row slides (DialogsItemAnimator), as in Telegram's list.
        final List<Item> next = items;
        DiffUtil.calculateDiff(new DiffUtil.Callback() {
            @Override
            public int getOldListSize() {
                return old.size();
            }

            @Override
            public int getNewListSize() {
                return next.size();
            }

            @Override
            public boolean areItemsTheSame(int o, int n) {
                return old.get(o).type == next.get(n).type && old.get(o).id == next.get(n).id;
            }

            @Override
            public boolean areContentsTheSame(int o, int n) {
                return old.get(o).sameAs(next.get(n));
            }
        }, true).dispatchUpdatesTo(adapter);
        updateActionMode();
    }

    private void setShowingArchived(boolean value) {
        showingArchived = value;
        rebuildAndNotify();
        if (listView != null) listView.scrollToPosition(0);
    }

    private void onRowClick(View view, int position) {
        if (position < 0 || position >= items.size()) return;
        final Item it = items.get(position);
        switch (it.type) {
            case T_CHAT:
                if (!selected.isEmpty()) {
                    // Saved Messages is never selectable: "Delete chats" must not reach the notes.
                    if (it.id != SecuredEngineKt.SAVED_MESSAGES_CHAT_ID) toggleSelected(it.id, view);
                } else {
                    openChat(it.id);
                }
                break;
            case T_ARCHIVE:
                if (selected.isEmpty()) setShowingArchived(true);
                break;
            case T_TEXT:
                if (it.textKind == TEXT_BACK && selected.isEmpty()) setShowingArchived(false);
                break;
            default:
                break;
        }
    }

    private boolean onRowLongClick(View view, int position) {
        if (position < 0 || position >= items.size()) return false;
        final Item it = items.get(position);
        // Saved Messages has no pin, mute, archive or delete in the list (its history is cleared inside the chat).
        if (mode.isLocked() || it.type != T_CHAT || it.id == SecuredEngineKt.SAVED_MESSAGES_CHAT_ID) return false;   // read-only while locked
        view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        toggleSelected(it.id, view);
        return true;
    }

    // ---- selection mode --------------------------------------------------------------------------------------

    private void toggleSelected(long chatId, View view) {
        if (!selected.remove(chatId)) selected.add(chatId);
        if (view instanceof DialogCell) ((DialogCell) view).setChecked(selected.contains(chatId), true);
        updateActionMode();
    }

    private void ensureActionMode() {
        if (actionBar.actionModeIsExist(ACTION_MODE_TAG)) return;
        final Context context = actionBar.getContext();
        final ActionBarMenu mode = actionBar.createActionMode(false, ACTION_MODE_TAG);

        // Same construction as Telegram's chat list action mode (DialogsActivity.createActionMode), our items only.
        actionModeClose = new ImageView(context);
        actionModeClose.setScaleType(ImageView.ScaleType.CENTER);
        actionModeClose.setImageDrawable(new BackDrawable(true));
        actionModeClose.setColorFilter(new android.graphics.PorterDuffColorFilter(getThemedColor(Theme.key_actionBarActionModeDefaultIcon), android.graphics.PorterDuff.Mode.MULTIPLY));
        actionModeClose.setBackground(Theme.createSelectorDrawable(getThemedColor(Theme.key_actionBarActionModeDefaultSelector)));
        actionModeClose.setOnClickListener(v -> clearSelection());
        mode.addView(actionModeClose, LayoutHelper.createLinear(54, 54, Gravity.CENTER_VERTICAL));

        selectedCount = new NumberTextView(context);
        selectedCount.setTextSize(18);
        selectedCount.setTypeface(AndroidUtilities.bold());
        selectedCount.setTextColor(getThemedColor(Theme.key_actionBarActionModeDefaultIcon));
        mode.addView(selectedCount, LayoutHelper.createLinear(0, LayoutHelper.MATCH_PARENT, 1.0f, 18, 0, 0, 0));
        selectedCount.setOnTouchListener((v, event) -> true);

        pinItem = mode.addItemWithWidth(ID_PIN, org.telegram.messenger.R.drawable.msg_pin, dp(48), context.getString(R.string.sec_list_pin));
        muteItem = mode.addItemWithWidth(ID_MUTE, org.telegram.messenger.R.drawable.msg_mute, dp(48), context.getString(R.string.sec_list_mute));
        archiveItem = mode.addItemWithWidth(ID_ARCHIVE, org.telegram.messenger.R.drawable.msg_archive, dp(48), context.getString(R.string.sec_list_archive));
        mode.addItemWithWidth(ID_DELETE, org.telegram.messenger.R.drawable.msg_delete, dp(48), context.getString(R.string.sec_list_delete));
        otherItem = mode.addItemWithWidth(0, org.telegram.messenger.R.drawable.ic_ab_other, dp(48), context.getString(R.string.sec_list_more));
        otherItem.addSubItem(ID_READ, org.telegram.messenger.R.drawable.msg_markread, context.getString(R.string.sec_list_mark_read));
        Kit.securePopup(otherItem.getPopupLayout());
    }

    private void updateActionMode() {
        if (destroyed || actionBar == null) return;
        if (selected.isEmpty()) {
            if (actionBar.isActionModeShowed(ACTION_MODE_TAG)) actionBar.hideActionMode();
            if (fab != null && !fab.getButtonVisible()) fab.setButtonVisible(true, true);
            return;
        }
        ensureActionMode();
        selectedCount.setNumber(selected.size(), actionBar.isActionModeShowed(ACTION_MODE_TAG));
        boolean allPinned = true, allMuted = true, anyUnread = false;
        for (long id : selected) {
            final ChatSummary c = find(id);
            if (c == null) continue;
            allPinned &= c.getPinned();
            allMuted &= c.getMuted();
            anyUnread |= c.getUnreadCount() > 0;
        }
        final Context ctx = actionBar.getContext();
        pinItem.setIcon(allPinned ? org.telegram.messenger.R.drawable.msg_unpin : org.telegram.messenger.R.drawable.msg_pin);
        pinItem.setContentDescription(ctx.getString(allPinned ? R.string.sec_list_unpin : R.string.sec_list_pin));
        muteItem.setIcon(allMuted ? org.telegram.messenger.R.drawable.msg_unmute : org.telegram.messenger.R.drawable.msg_mute);
        muteItem.setContentDescription(ctx.getString(allMuted ? R.string.sec_list_unmute : R.string.sec_list_mute));
        archiveItem.setIcon(showingArchived ? org.telegram.messenger.R.drawable.msg_unarchive : org.telegram.messenger.R.drawable.msg_archive);
        archiveItem.setContentDescription(ctx.getString(showingArchived ? R.string.sec_list_unarchive : R.string.sec_list_archive));
        if (anyUnread) otherItem.showSubItem(ID_READ);
        else otherItem.hideSubItem(ID_READ);
        if (!actionBar.isActionModeShowed(ACTION_MODE_TAG)) actionBar.showActionMode(true);
        if (fab != null && fab.getButtonVisible()) fab.setButtonVisible(false, true);
    }

    private void clearSelection() {
        if (selected.isEmpty()) return;
        selected.clear();
        if (listView != null) {
            for (int i = 0; i < listView.getChildCount(); i++) {
                final View v = listView.getChildAt(i);
                if (v instanceof DialogCell) ((DialogCell) v).setChecked(false, true);
            }
        }
        updateActionMode();
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        if (!selected.isEmpty()) {
            if (invoked) clearSelection();
            return false;
        }
        if (!query.isEmpty() && searchField != null) {
            if (invoked) searchField.editText.getText().clear();
            return false;
        }
        if (showingArchived) {
            if (invoked) setShowingArchived(false);
            return false;
        }
        return super.onBackPressed(invoked);
    }

    private void onSelectionAction(int id) {
        final List<Long> ids = new ArrayList<>(selected);
        if (ids.isEmpty()) return;
        switch (id) {
            case ID_PIN: {
                boolean all = true;
                for (long c : ids) {
                    final ChatSummary s = find(c);
                    all &= s != null && s.getPinned();
                }
                for (long c : ids) act(c, new ChatAction.SetPinned(!all), false);
                break;
            }
            case ID_MUTE: {
                boolean all = true;
                for (long c : ids) {
                    final ChatSummary s = find(c);
                    all &= s != null && s.getMuted();
                }
                for (long c : ids) act(c, new ChatAction.SetMuted(!all), false);
                break;
            }
            case ID_ARCHIVE:
                for (long c : ids) act(c, new ChatAction.SetArchived(!showingArchived), true);
                break;
            case ID_READ:
                for (long c : ids) markRead(c);
                break;
            case ID_DELETE:
                confirmDelete(ids);
                return;   // the selection stays until the user confirms
            default:
                return;
        }
        clearSelection();
    }

    // ---- engine commands (every call is guarded: nothing may crash Telegram's Chats tab) ----------------------

    /** Sends one chat command. {@code hide} removes the row at once and restores it if the engine says no. */
    private void act(long chatId, ChatAction action, boolean hide) {
        final SecuredEngine e = engine;
        if (e == null || destroyed) return;
        if (hide) {
            hidden.add(chatId);
            rebuildAndNotify();
        }
        try {
            e.chatAction(chatId, action, result -> {
                hidden.remove(chatId);
                if (destroyed) return;
                if (result instanceof SecuredResult.Err) {
                    toast(((SecuredResult.Err) result).getError().getMessage());
                }
                refreshChats();
            });
        } catch (Throwable t) {
            hidden.remove(chatId);
            engineFailed(t);
        }
    }

    private void markRead(long chatId) {
        final SecuredEngine e = engine;
        if (e == null || destroyed) return;
        try {
            e.markRead(chatId);
            refreshChats();
        } catch (Throwable t) {
            engineFailed(t);
        }
    }

    private void toast(String message) {
        final Context c = getParentActivity();
        if (c == null || message == null) return;
        Kit.toast(c, c.getString(R.string.sec_list_action_failed, message), Toast.LENGTH_LONG);   // an answer can come after the lock
    }

    private void confirmDelete(List<Long> ids) {
        final Context context = getParentActivity();
        if (context == null || engine == null) return;
        final boolean one = ids.size() == 1;
        boolean anyGroup = false;
        for (long id : ids) anyGroup |= app.encrogram.core.api.SecuredEngineKt.isGroupChatId(id);
        if (one && anyGroup) {
            // A group or channel: the owner can delete for everyone, anyone else leaves (shared with the chat screen).
            final long gid = ids.get(0);
            final ChatSummary gs = find(gid);
            SecuredGroupDialogs.confirmDelete(this, SecuredResourcesProvider.get(), gs != null ? gs.getDisplayName() : "",
                    gs != null && gs.getMyRole() == app.encrogram.core.api.MemberRole.OWNER,
                    gs != null && gs.getKind() == app.encrogram.core.api.ChatKind.CHANNEL,
                    everyone -> {
                        act(gid, new ChatAction.Delete(everyone), true);
                        clearSelection();
                    });
            return;
        }
        final AlertDialog.Builder b = new AlertDialog.Builder(context, SecuredResourcesProvider.get());
        b.setTitle(one ? context.getString(R.string.sec_list_delete_title) : context.getString(R.string.sec_list_delete_title_n, ids.size()));
        b.setMessage(context.getString(one ? R.string.sec_list_delete_text : R.string.sec_list_delete_text_n)
                + (anyGroup ? "\n\n" + context.getString(R.string.secgroup_delete_mixed_note) : ""));
        final CheckBoxCell also = new CheckBoxCell(context, CheckBoxCell.TYPE_CHECK_BOX_DEFAULT, SecuredResourcesProvider.get());
        also.setText(context.getString(R.string.sec_list_delete_also), "", false, false);
        also.setOnClickListener(v -> also.setChecked(!also.isChecked(), true));
        final FrameLayout holder = new FrameLayout(context);
        holder.addView(also, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 48, Gravity.TOP | Gravity.LEFT, 8, 0, 8, 0));
        b.setView(holder);
        b.setNegativeButton(context.getString(R.string.sec_list_cancel), null);
        b.setPositiveButton(context.getString(R.string.sec_list_delete_confirm), (d, w) -> {
            final boolean notify = also.isChecked();
            // The "tell the contact" box is for contacts; a group in the selection is left (never deleted for everyone here).
            for (long id : ids) act(id, new ChatAction.Delete(notify && !app.encrogram.core.api.SecuredEngineKt.isGroupChatId(id)), true);
            clearSelection();
        });
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        final View ok = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
        if (ok instanceof TextView) ((TextView) ok).setTextColor(Theme.getColor(Theme.key_text_RedBold, SecuredResourcesProvider.get()));
    }

    // ---- swipe to archive (callback copied from DialogsActivity.SwipeController, archive only) ---------------

    private final class ArchiveSwipe extends ItemTouchHelper.Callback {

        @Override
        public int getMovementFlags(RecyclerView recyclerView, RecyclerView.ViewHolder viewHolder) {
            if (mode.isLocked() || !selected.isEmpty() || viewHolder.getItemViewType() != T_CHAT || !(viewHolder.itemView instanceof DialogCell)) {
                return 0;   // read-only while locked: a swipe would hide the row before the engine refuses
            }
            final int pos = viewHolder.getAdapterPosition();
            if (pos >= 0 && pos < items.size() && items.get(pos).id == SecuredEngineKt.SAVED_MESSAGES_CHAT_ID) {
                return 0;
            }
            ((DialogCell) viewHolder.itemView).setSliding(true);
            return makeMovementFlags(0, ItemTouchHelper.LEFT);
        }

        @Override
        public boolean onMove(RecyclerView recyclerView, RecyclerView.ViewHolder source, RecyclerView.ViewHolder target) {
            return false;
        }

        @Override
        public void onSwiped(RecyclerView.ViewHolder viewHolder, int direction) {
            if (viewHolder == null) return;
            final int position = viewHolder.getAdapterPosition();
            if (position < 0 || position >= items.size() || items.get(position).type != T_CHAT) return;
            final long chatId = items.get(position).id;
            // Take the row out right away so the swiped view does not stay half open, then let the engine decide.
            hidden.add(chatId);   // act() clears it when the engine answers
            items.remove(position);
            adapter.notifyItemRemoved(position);
            AndroidUtilities.runOnUIThread(() -> {
                if (!destroyed) rebuildAndNotify();   // archive row count, empty states
            }, 300);
            act(chatId, new ChatAction.SetArchived(!showingArchived), false);
        }

        @Override
        public void onSelectedChanged(RecyclerView.ViewHolder viewHolder, int actionState) {
            if (viewHolder != null) {
                listView.hideSelector(false);
                if (viewHolder.itemView instanceof DialogCell) ((DialogCell) viewHolder.itemView).swipeCanceled = false;
            }
            super.onSelectedChanged(viewHolder, actionState);
        }

        @Override
        public long getAnimationDuration(RecyclerView recyclerView, int animationType, float animateDx, float animateDy) {
            if (animationType == ItemTouchHelper.ANIMATION_TYPE_SWIPE_CANCEL) return 200;
            return super.getAnimationDuration(recyclerView, animationType, animateDx, animateDy);
        }

        @Override
        public float getSwipeThreshold(RecyclerView.ViewHolder viewHolder) {
            return 0.45f;
        }

        @Override
        public float getSwipeEscapeVelocity(float defaultValue) {
            return 3500;
        }

        @Override
        public float getSwipeVelocityThreshold(float defaultValue) {
            return Float.MAX_VALUE;
        }
    }

    // ---- deep links ------------------------------------------------------------------------------------------

    void setPendingLink(String link) {
        pendingLink = link;
    }

    void showPendingLinkIfReady() {
        // Locked with a profile: showConnect asks for a code (once: it takes the link with it). With no profile the link
        // waits through set-up until the list (SecuredScreenState.pendingLinkReady decides).
        if (pendingLink == null || engine == null || !SecuredScreenState.pendingLinkReady(currentScreen())) {
            return;
        }
        final BaseFragment over = linkTarget();
        if (over != null && SecuredSheets.showConnect(over, engine, pendingLink)) {
            pendingLink = null;
            linkRetries = 0;
        } else if (over != null && linkRetries++ < 5) {
            // The screen was mid-transition: keep the link and try again shortly. It is never dropped.
            AndroidUtilities.runOnUIThread(this::showPendingLinkIfReady, 400);
        }
    }

    private int linkRetries;

    /**
     * Where the connect sheet shows: this page when it is on top, else the Secured screen on top (a chat, group info)
     * so a tapped link opens at once, as Telegram's t.me links do. Never over a Telegram screen: then it waits.
     */
    private BaseFragment linkTarget() {
        // Only a screen that is resumed: Telegram holds back onResume while its passcode is up (LaunchActivity
        // onPasscodeResume), so a locked app never gets the sheet. A Secured screen's onResume nudges the link.
        if (resumed && !isPaused()) {
            return this;
        }
        final INavigationLayout layout = host != null ? host.getParentLayout() : getParentLayout();
        final BaseFragment top = layout != null ? layout.getLastFragment() : null;
        return top instanceof SecuredScreen && !top.isPaused() ? top : null;
    }

    /** True when a tapped link can show now: the page is on top or a Secured screen is. */
    boolean canShowLinkNow() {
        return linkTarget() != null;
    }

    // ---- adapter ---------------------------------------------------------------------------------------------

    private final class ChatsAdapter extends RecyclerListView.SelectionAdapter {
        private final Context context;

        ChatsAdapter(Context context) {
            this.context = context;
            setHasStableIds(true);   // keeps the search field (and its keyboard focus) alive while the rows below change
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() != T_SEARCH;
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        @Override
        public long getItemId(int position) {
            return items.get(position).id;
        }

        @Override
        public int getItemViewType(int position) {
            return items.get(position).type;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            final View v;
            if (viewType == T_SEARCH) {
                AndroidUtilities.removeFromParent(searchRow);
                v = searchRow;
            } else if (viewType == T_TEXT) {
                final TextView t = Kit.text(context, "", 15, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
                t.setGravity(Gravity.CENTER_VERTICAL);
                t.setPadding(dp(22), 0, dp(22), 0);
                t.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));
                v = t;
            } else {
                // Telegram's own row, with no fragment and our theme overlay. It only ever sees the CustomDialog.
                v = new SecuredDialogCell(context);
                v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            return new RecyclerListView.Holder(v);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            final Item it = items.get(position);
            switch (it.type) {
                case T_CHAT: {
                    final SecuredDialogCell cell = (SecuredDialogCell) holder.itemView;
                    cell.bind(it.row, showingArchived, true);
                    cell.setChecked(selected.contains(it.id), false);
                    cell.setDialogSelected(AndroidUtilities.isTablet() && it.id == openedChatId);
                    break;
                }
                case T_ARCHIVE:
                    ((SecuredDialogCell) holder.itemView).bind(it.row, false, false);
                    break;
                case T_TEXT: {
                    final TextView t = (TextView) holder.itemView;
                    if (it.textKind == TEXT_BACK) {
                        t.setText(R.string.sec_list_archived_back);
                        t.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlueText));
                    } else {
                        t.setText(R.string.sec_list_no_results);
                        t.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
                    }
                    break;
                }
                default:
                    break;
            }
        }
    }
}
