package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.ShadowSectionCell;
import org.telegram.ui.Cells.TextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.ChatAction;
import app.encrogram.core.api.ChatKind;
import app.encrogram.core.api.ChatSummary;
import app.encrogram.core.api.GroupMember;
import app.encrogram.core.api.GroupProtection;
import app.encrogram.core.api.MediaPreview;
import app.encrogram.core.api.MemberRole;
import app.encrogram.core.api.MemberStatus;
import app.encrogram.core.api.SecuredInvite;
import app.encrogram.core.api.SecuredResult;

/**
 * Group and channel info, opened from the chat header. Built on the ChannelAdminLogActivity pattern (a plain screen
 * of Telegram cells), never on ProfileActivity, which is Telegram-bound.
 *
 * Reuse: HeaderCell, TextCell, TextCheckCell, TextInfoPrivacyCell, ShadowSectionCell, ItemOptions, AlertDialog and
 * AvatarDrawable as they are; {@link SecuredMemberRow} for people; {@link SecuredGroupDialogs#confirmDelete} for leave and
 * delete; the profile header look is a small copy ({@link ProfileHeader}).
 * <p>
 * "Passwords" (owner, 7 December 2026): the rows and what each does come from {@link SecuredGroupLockState} (the table);
 * the password itself from {@link SecuredGroupPasswordSheet}; the state from {@code groupProtection}, read again after
 * every change and on every chat-list change. While a call runs its switch says "Changing…" and nothing else is tappable.
 */
final class SecuredGroupInfoActivity extends SecuredGroupScreen {

    private static final int T_PROFILE = 0, T_SHADOW = 1, T_ACTION = 2, T_INFO = 3, T_HEADER = 4, T_MEMBER = 5, T_CHECK = 6;
    private static final int A_ADD = 1, A_LINK = 2, A_LEAVE = 3, A_DELETE = 4;
    private static final int I_FACTS = 1, I_MEMBERS_ERROR = 2, I_PAUSED = 3;
    private static final int A_PHOTO = 5, A_PHOTO_REMOVE = 6, A_REPORT = 8, REQUEST_PHOTO = 0x5EC4;

    private static final class Row {
        final int type;
        final int id;
        /** A row of the "Passwords" section (its cell type is [type]); null for every other row. */
        final SecuredGroupLockState.Row lock;

        Row(int type, int id) {
            this(type, id, null);
        }

        Row(int type, int id, SecuredGroupLockState.Row lock) {
            this.type = type;
            this.id = id;
            this.lock = lock;
        }
    }

    private final long chatId;
    private ChatSummary summary;
    /** The group's two passwords as last read; null until read (or when this build has none): no section. */
    private GroupProtection protection;
    /** The password call that runs, or null. Separate from [busy] (the photo and leave calls). */
    private SecuredGroupLockState.Busy lockBusy;
    /** Bumped per read: an older read's answer never overwrites the one after a change. */
    private int protectionSeq;
    private final List<GroupMember> members = new ArrayList<>();
    private String membersError;
    private final List<Row> rows = new ArrayList<>();
    private RecyclerListView.SelectionAdapter adapter;
    private ProfileHeader header;
    private boolean busy;
    private MediaPreview shownPreview;
    private Bitmap shownBitmap;

    SecuredGroupInfoActivity(long chatId) {
        this.chatId = chatId;
    }

    @Override
    long watchedChatId() {
        return chatId;
    }

    /** The group's "password to open" covers its info like its chat. */
    @Override
    long lockedGroupId() {
        return chatId;
    }

    // ---- state -----------------------------------------------------------------------------------------------

    private boolean channel() {
        return summary != null && summary.getKind() == ChatKind.CHANNEL;
    }

    private MemberRole myRole() {
        return summary != null && summary.getMyRole() != null ? summary.getMyRole() : MemberRole.MEMBER;
    }

    private boolean owner() {
        return myRole() == MemberRole.OWNER;
    }

    private boolean admin() {
        return myRole() == MemberRole.OWNER || myRole() == MemberRole.ADMIN;
    }

    @Override
    CharSequence title(Context context) {
        return context.getString(R.string.secgroup_info_group);
    }

    @Override
    public View createView(Context context) {
        refreshSummary();
        final View v = super.createView(context);
        actionBar.setTitle(context.getString(channel() ? R.string.secgroup_info_channel : R.string.secgroup_info_group));
        listView.setOnItemClickListener((view, position) -> {
            if (position < 0 || position >= rows.size()) return;
            final Row r = rows.get(position);
            if (r.lock != null) onLockRow(r.lock);
            else if (r.type == T_ACTION) onAction(r.id);
            else if (r.type == T_MEMBER) onMember(view, r.id);
        });
        loadMembers();
        loadProtection();
        return v;
    }

    @Override
    void onEngineChanged() {
        refreshSummary();
        loadMembers();
        loadProtection();
    }

    private void refreshSummary() {
        ChatSummary found = null;
        try {
            for (ChatSummary c : engine.chats()) {
                if (c.getChatId() == chatId) {
                    found = c;
                    break;
                }
            }
        } catch (Throwable ignored) {
        }
        if (found == null && summary != null && !destroyed) {
            // Deleted, or we were removed and the chat is gone: nothing left to show.
            finishFragment();
            return;
        }
        summary = found;
        rebuild();
    }

    private void loadMembers() {
        if (engine == null) return;
        try {
            engine.members(chatId, result -> ui(() -> {
                if (destroyed) return;
                members.clear();
                if (result instanceof SecuredResult.Ok) {
                    membersError = null;
                    for (GroupMember m : ((SecuredResult.Ok<List<GroupMember>>) result).getValue()) {
                        if (m.getStatus() != MemberStatus.LEFT && m.getStatus() != MemberStatus.REMOVED) members.add(m);
                    }
                    Collections.sort(members, (a, b) -> {
                        if (a.getRole() != b.getRole()) return b.getRole().ordinal() - a.getRole().ordinal();   // owner first
                        return a.getDisplayName().compareToIgnoreCase(b.getDisplayName());
                    });
                } else {
                    membersError = errorText((SecuredResult.Err) result);
                }
                rebuild();
            }));
        } catch (Throwable t) {
            membersError = t.getClass().getSimpleName();
            rebuild();
        }
    }

    private void rebuild() {
        rows.clear();
        rows.add(new Row(T_PROFILE, 0));
        if (owner()) {   // the core accepts group profile changes only from owners
            rows.add(new Row(T_ACTION, A_PHOTO));
            if (summary != null && summary.getAvatar() != null) rows.add(new Row(T_ACTION, A_PHOTO_REMOVE));
        }
        rows.add(new Row(T_SHADOW, 0));
        if (admin()) {
            rows.add(new Row(T_ACTION, A_ADD));
            rows.add(new Row(T_ACTION, A_LINK));
            rows.add(new Row(T_SHADOW, 0));
        }
        final List<SecuredGroupLockState.Row> lockRows = SecuredGroupLockState.rows(protection);
        if (!lockRows.isEmpty()) {
            for (SecuredGroupLockState.Row lr : lockRows) rows.add(new Row(cellTypeOf(lr), 0, lr));
            rows.add(new Row(T_SHADOW, 0));
        }
        rows.add(new Row(T_HEADER, 0));
        rows.add(new Row(T_INFO, I_FACTS));
        rows.add(new Row(T_SHADOW, 0));
        rows.add(new Row(T_HEADER, 1));
        if (admin() && hasForeignMember()) rows.add(new Row(T_INFO, I_PAUSED));
        if (membersError != null) {
            rows.add(new Row(T_INFO, I_MEMBERS_ERROR));
        } else {
            for (int i = 0; i < members.size(); i++) rows.add(new Row(T_MEMBER, i));
        }
        rows.add(new Row(T_SHADOW, 0));
        if (SecuredAbuseSheet.available()) rows.add(new Row(T_ACTION, A_REPORT));
        rows.add(new Row(T_ACTION, A_LEAVE));
        if (owner()) rows.add(new Row(T_ACTION, A_DELETE));
        rows.add(new Row(T_SHADOW, 0));
        if (header != null) header.bind(chatId, displayName(), subtitle(header.getContext()), groupPhoto());
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    /** The group photo, decoded with bounds and kept while the bytes are unchanged. */
    private Bitmap groupPhoto() {
        final MediaPreview av = summary != null ? summary.getAvatar() : null;
        if (av == null) {
            shownPreview = null;
            shownBitmap = null;
        } else if (!av.equals(shownPreview)) {
            shownPreview = av;
            shownBitmap = MediaBitmaps.decodePreview(av, AvatarImage.SIZE, AvatarImage.SIZE);
        }
        return shownBitmap;
    }

    private void pickPhoto() {
        try {
            startActivityForResult(AvatarImage.pickIntent(), REQUEST_PHOTO);
        } catch (RuntimeException e) {
            showError(getParentActivity().getString(R.string.sec_r2s_no_picker));
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQUEST_PHOTO || destroyed || busy || getParentActivity() == null) return;
        if (resultCode != android.app.Activity.RESULT_OK || data == null || data.getData() == null) return;
        final Context c = getParentActivity();
        busy = true;
        AvatarImage.prepare(c, data.getData(), jpeg -> {
            busy = false;
            if (destroyed) return;
            if (jpeg == null) showError(c.getString(R.string.sec_r2s_photo_failed));
            else storePhoto(jpeg);
        });
    }

    private void storePhoto(byte[] jpeg) {
        if (engine == null || destroyed) return;
        busy = true;
        try {
            engine.setGroupPhoto(chatId, jpeg, result -> ui(() -> {
                busy = false;
                if (destroyed) return;
                if (result instanceof SecuredResult.Err) showError(errorText((SecuredResult.Err) result));
                refreshSummary();
            }));
        } catch (Throwable t) {
            busy = false;
            showThrown(t, R.string.secgroup_action_failed);
        }
    }

    private boolean hasForeignMember() {
        for (GroupMember m : members) if (m.getForeignRelay()) return true;
        return false;
    }

    // ---- passwords (owner, 7 December 2026) --------------------------------------------------------------------

    private static int cellTypeOf(SecuredGroupLockState.Row r) {
        if (r.isSwitch()) return T_CHECK;
        if (r.isChange()) return T_ACTION;
        if (r.isLine()) return T_INFO;
        return T_HEADER;
    }

    private boolean joinPasswordOn() {
        return SecuredGroupLockState.on(SecuredGroupLockState.Lock.JOIN, protection) || (summary != null && summary.getJoinPassword());
    }

    /** Reads the two passwords again; an Err keeps what was known (the engine enforces either way). */
    private void loadProtection() {
        if (engine == null || destroyed) return;
        final int mine = ++protectionSeq;
        try {
            engine.groupProtection(chatId, result -> ui(() -> {
                if (destroyed || mine != protectionSeq) return;
                if (result instanceof SecuredResult.Ok) {
                    protection = ((SecuredResult.Ok<GroupProtection>) result).getValue();
                }
                rebuild();
            }));
        } catch (Throwable ignored) {
            // no section: the passwords stay as the engine has them
        }
    }

    private void onLockRow(SecuredGroupLockState.Row row) {
        if (engine == null || destroyed || covered()) return;
        final SecuredGroupLockState.Lock lock = row.lock;
        switch (SecuredGroupLockState.tap(row, protection, lockBusy)) {
            case ASK_NEW:
                SecuredGroupPasswordSheet.show(this, lock == SecuredGroupLockState.Lock.JOIN, password -> setPassword(lock, password));
                break;
            case CONFIRM_OFF:
                confirmOff(lock);
                break;
            default:
                break;
        }
    }

    private void confirmOff(SecuredGroupLockState.Lock lock) {
        final Context c = getParentActivity();
        if (c == null) return;
        final boolean join = lock == SecuredGroupLockState.Lock.JOIN;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(join ? R.string.secgrouplock_join : R.string.secgrouplock_open));
        b.setMessage(c.getString(join ? R.string.secgrouplock_join_off_text : R.string.secgrouplock_open_off_text));
        b.setNegativeButton(c.getString(R.string.sec_list_cancel), null);
        b.setPositiveButton(c.getString(R.string.secgrouplock_turn_off), (d, w) -> setPassword(lock, null));
        Kit.show(this, b.create());
    }

    /**
     * Sets ([password]) or turns off (null) one password. The switch says "Changing…" until the answer; the engine
     * overwrites [password], and so does the answer here (a build whose engine lacks the call never touched it).
     */
    private void setPassword(SecuredGroupLockState.Lock lock, char[] password) {
        if (engine == null || destroyed || lockBusy != null) {
            zero(password);
            return;
        }
        final SecuredGroupLockState.Busy call = new SecuredGroupLockState.Busy(lock, password != null);
        lockBusy = call;
        rebuild();
        try {
            if (lock == SecuredGroupLockState.Lock.JOIN) {
                engine.setJoinPassword(chatId, password, result -> ui(() -> {
                    zero(password);
                    final boolean ok = result instanceof SecuredResult.Ok;
                    passwordSet(call, ok ? null : (SecuredResult.Err) result,
                            ok ? ((SecuredResult.Ok<SecuredInvite>) result).getValue() : null);
                }));
            } else {
                engine.setOpenPassword(chatId, password, result -> ui(() -> {
                    zero(password);
                    passwordSet(call, result instanceof SecuredResult.Ok ? null : (SecuredResult.Err) result, null);
                }));
            }
        } catch (Throwable t) {
            zero(password);   // the call threw before the engine took it
            if (lockBusy == call) lockBusy = null;
            rebuild();
            showThrown(t, R.string.secgroup_action_failed);
        }
    }

    /** [err] null: Ok. The protection moves to the call's result until the re-read; an Err leaves it, so the switch goes back. */
    private void passwordSet(SecuredGroupLockState.Busy call, SecuredResult.Err err, SecuredInvite invite) {
        if (lockBusy == call) lockBusy = null;
        if (destroyed) return;
        if (err != null) {
            showError(errorText(err));
            rebuild();
            loadProtection();
            return;
        }
        protection = SecuredGroupLockState.applied(protection, call);
        rebuild();
        loadProtection();
        if (!call.turnsOn) return;
        if (call.lock == SecuredGroupLockState.Lock.JOIN) {
            // The new locked link (the old one stopped working): shown at once, to share with the password sent apart.
            SecuredGroupLinkSheet.showInvite(this, engine, chatId, channel(), true, invite);
        } else if (getParentActivity() != null) {
            Kit.showBulletin(this, BulletinFactory.of(this).createSimpleBulletin(org.telegram.messenger.R.raw.chats_infotip,
                    getParentActivity().getString(R.string.secgrouplock_open_on)));
        }
    }

    private static void zero(char[] code) {
        if (code != null) Arrays.fill(code, '\0');
    }

    private String displayName() {
        return summary != null ? summary.getDisplayName() : "";
    }

    private CharSequence subtitle(Context c) {
        final boolean channel = channel();
        Integer n = summary != null ? summary.getMemberCount() : null;
        if (n == null && !members.isEmpty()) n = members.size();
        if (n == null) return c.getString(channel ? R.string.secgroup_subtitle_channel : R.string.secgroup_subtitle_group);
        return c.getResources().getQuantityString(channel ? R.plurals.secgroup_subscribers_count : R.plurals.secgroup_members_count, n, n);
    }

    // ---- actions ---------------------------------------------------------------------------------------------

    private void onAction(int id) {
        if (engine == null || destroyed || busy) return;
        if (id == A_PHOTO) {
            pickPhoto();
        } else if (id == A_PHOTO_REMOVE) {
            storePhoto(null);
        } else if (id == A_ADD) {
            presentFragment(new SecuredNewGroupActivity(chatId, channel()));
        } else if (id == A_LINK) {
            SecuredGroupLinkSheet.show(this, engine, chatId, channel(), joinPasswordOn());
        } else if (id == A_REPORT) {
            SecuredAbuseSheet.showForChat(this, true, displayName());
        } else if (id == A_LEAVE) {
            confirmLeaveOrDelete(false);
        } else if (id == A_DELETE) {
            confirmLeaveOrDelete(true);
        }
    }

    /** [deleteForAll] = the owner's "Delete group for everyone" row (the dialog also offers phone-only). */
    private void confirmLeaveOrDelete(boolean deleteForAll) {
        SecuredGroupDialogs.confirmDelete(this, SecuredResourcesProvider.get(), displayName(), deleteForAll && owner(), channel(), everyone -> {
            busy = true;
            try {
                engine.chatAction(chatId, new ChatAction.Delete(everyone), result -> ui(() -> {
                    busy = false;
                    if (destroyed) return;
                    if (result instanceof SecuredResult.Err) {
                        showError(getParentActivity().getString(R.string.secgroup_action_failed, errorText((SecuredResult.Err) result)));
                    } else {
                        closeChatAndSelf();
                    }
                }));
            } catch (Throwable t) {
                busy = false;
                showThrown(t, R.string.secgroup_action_failed);
            }
        });
    }

    /** The chat screen below us has nothing left to show: close it too, then this screen. */
    private void closeChatAndSelf() {
        try {
            if (parentLayout != null) {
                final List<BaseFragment> stack = parentLayout.getFragmentStack();
                final int me = stack.indexOf(this);
                if (me > 0 && stack.get(me - 1) instanceof SecuredChatActivity) {
                    stack.get(me - 1).removeSelfFromStack();
                }
            }
        } catch (Throwable ignored) {
        }
        finishFragment();
    }

    private static boolean moderatorUp(MemberRole r) {
        return r == MemberRole.MODERATOR || r == MemberRole.ADMIN || r == MemberRole.OWNER;
    }

    private void onMember(View row, int index) {
        if (index < 0 || index >= members.size() || busy) return;
        final GroupMember m = members.get(index);
        if (m.isMe()) return;
        final MemberRole theirs = m.getRole();
        final MemberRole mine = myRole();
        final Context c = row.getContext();
        final boolean channel = channel();
        final boolean gone = m.getStatus() == MemberStatus.LEFT || m.getStatus() == MemberStatus.REMOVED;
        // Hide messages (this phone only): not for yourself, not when you are moderator+ (block for everyone is yours), and the
        // core refuses it for moderators and up.
        final boolean canHide = !moderatorUp(mine) && !moderatorUp(theirs) && !gone;
        // Block for everyone: moderators and up, never above your own role (the core's rule, else NOT_ALLOWED).
        final boolean canBlockAll = moderatorUp(mine) && theirs.compareTo(mine) <= 0 && !gone;
        // Roles and removal: the core's rule (Commands.hs:2890): admin or owner, and at least the member's old and new role;
        // owners only by owners. An owner may demote or remove a co-owner, never themselves; admins cannot touch owners.
        final boolean canManage = admin() && !(theirs == MemberRole.OWNER && mine != MemberRole.OWNER);
        if (!canHide && !canBlockAll && !canManage) return;
        // Roles can change while the member is still invited or connecting (the core accepts it); not once they left.
        final boolean connected = m.getStatus() == MemberStatus.CONNECTED
                || m.getStatus() == MemberStatus.CONNECTING || m.getStatus() == MemberStatus.INVITED;
        final ItemOptions o = ItemOptions.makeOptions(this, row);
        if (canManage && connected) {
            if (theirs == MemberRole.ADMIN) {
                final MemberRole back = channel ? MemberRole.OBSERVER : MemberRole.MEMBER;
                o.add(org.telegram.messenger.R.drawable.msg_admins, c.getString(R.string.secgroup_remove_admin), false, () -> setRole(m, back));
            } else {
                o.add(org.telegram.messenger.R.drawable.msg_admins, c.getString(R.string.secgroup_make_admin), false, () -> setRole(m, MemberRole.ADMIN));
            }
            if (!channel && theirs != MemberRole.ADMIN) {
                if (theirs != MemberRole.MEMBER) {
                    o.add(org.telegram.messenger.R.drawable.msg_contacts, c.getString(R.string.secgroup_make_member), false, () -> setRole(m, MemberRole.MEMBER));
                }
                if (theirs != MemberRole.OBSERVER) {
                    o.add(org.telegram.messenger.R.drawable.msg_user_remove, c.getString(R.string.secgroup_make_observer), false, () -> setRole(m, MemberRole.OBSERVER));
                }
            }
        }
        if (canHide) {
            o.add(org.telegram.messenger.R.drawable.msg_block2, c.getString(m.getBlockedByMe() ? R.string.secsafe_show_messages : R.string.secsafe_hide_messages),
                    false, () -> confirmHide(m));
        }
        if (canBlockAll) {
            o.add(org.telegram.messenger.R.drawable.msg_block, c.getString(m.getBlockedByAdmin() ? R.string.secsafe_unblock_all : R.string.secsafe_block_all),
                    !m.getBlockedByAdmin(), () -> confirmBlockAll(m));
        }
        if (canManage) {
            o.add(org.telegram.messenger.R.drawable.msg_remove, c.getString(channel ? R.string.secgroup_remove_member_channel : R.string.secgroup_remove_member), true, () -> confirmRemove(m));
        }
        o.show();
        Kit.securePopup(o.actionBarPopupWindow);
        Kit.remember(this, o);   // the passcode's cover closes it
    }

    /** One plain sentence, then the engine call; the list reloads either way so "Blocked" shows the real state. */
    private void confirmHide(GroupMember m) {
        final boolean hide = !m.getBlockedByMe();
        confirmSafety(hide ? R.string.secsafe_hide_title : R.string.secsafe_show_title, hide ? R.string.secsafe_hide_text : R.string.secsafe_show_text,
                hide ? R.string.secsafe_hide_confirm : R.string.secsafe_show_confirm, m, false,
                cb -> engine.blockMemberForMe(chatId, m.getMemberId(), hide, cb));
    }

    private void confirmBlockAll(GroupMember m) {
        final boolean block = !m.getBlockedByAdmin();
        confirmSafety(block ? R.string.secsafe_block_all_title : R.string.secsafe_unblock_all_title,
                block ? R.string.secsafe_block_all_text : R.string.secsafe_unblock_all_text,
                block ? R.string.secsafe_block_all_confirm : R.string.secsafe_unblock_all_confirm, m, block,
                cb -> engine.blockMemberForAll(chatId, m.getMemberId(), block, cb));
    }

    private void confirmSafety(int title, int text, int confirm, GroupMember m, boolean red,
                               java.util.function.Consumer<app.encrogram.core.api.SecuredCallback<kotlin.Unit>> call) {
        final Context c = getParentActivity();
        if (c == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(title, m.getDisplayName()));
        b.setMessage(c.getString(text, m.getDisplayName()));
        b.setNegativeButton(c.getString(R.string.sec_list_cancel), null);
        b.setPositiveButton(c.getString(confirm), (d, w) -> {
            try {
                call.accept(result -> ui(() -> {
                    SecuredUi.markBlockChanged();   // D2: open chats reload their loaded rows (even on an error: state may have changed)
                    if (destroyed) return;
                    if (result instanceof SecuredResult.Err) {
                        showError(c.getString(R.string.secsafe_action_failed, errorText((SecuredResult.Err) result)));
                    }
                    loadMembers();
                }));
            } catch (Throwable t) {
                showThrown(t, R.string.secsafe_action_failed);
            }
        });
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        if (red) dialog.redPositive();
    }

    private void setRole(GroupMember m, MemberRole role) {
        try {
            engine.setMemberRole(chatId, m.getMemberId(), role, result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Err) {
                    showError(getParentActivity().getString(R.string.secgroup_action_failed, errorText((SecuredResult.Err) result)));
                }
                loadMembers();
            }));
        } catch (Throwable t) {
            showThrown(t, R.string.secgroup_action_failed);
        }
    }

    private void confirmRemove(GroupMember m) {
        final Context c = getParentActivity();
        if (c == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secgroup_remove_title, m.getDisplayName()));
        b.setMessage(c.getString(channel() ? R.string.secgroup_remove_text_channel : R.string.secgroup_remove_text));
        b.setNegativeButton(c.getString(R.string.sec_list_cancel), null);
        b.setPositiveButton(c.getString(R.string.secgroup_remove_confirm), (d, w) -> {
            try {
                engine.removeMember(chatId, m.getMemberId(), result -> ui(() -> {
                    if (destroyed) return;
                    if (result instanceof SecuredResult.Err) {
                        showError(c.getString(R.string.secgroup_action_failed, errorText((SecuredResult.Err) result)));
                    }
                    loadMembers();
                }));
            } catch (Throwable t) {
                showThrown(t, R.string.secgroup_action_failed);
            }
        });
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    // ---- list ------------------------------------------------------------------------------------------------

    private CharSequence memberSub(Context c, GroupMember m) {
        final String role;
        switch (m.getRole()) {
            case OWNER:
                role = c.getString(R.string.secgroup_role_owner);
                break;
            case ADMIN:
                role = c.getString(R.string.secgroup_role_admin);
                break;
            case MODERATOR:
                role = c.getString(R.string.secgroup_role_moderator);
                break;
            case OBSERVER:
                role = c.getString(R.string.secgroup_role_observer);
                break;
            default:
                role = c.getString(R.string.secgroup_role_member);
                break;
        }
        final String status = m.getStatus() == MemberStatus.INVITED ? c.getString(R.string.secgroup_member_invited)
                : m.getStatus() == MemberStatus.CONNECTING ? c.getString(R.string.secgroup_member_connecting) : null;
        final String blocked = m.getBlockedByMe() || m.getBlockedByAdmin() ? c.getString(R.string.secsafe_blocked_label) : null;
        final String first0 = m.getForeignRelay() ? c.getString(R.string.secpause_member_sub) : status != null ? status : role;
        final String first = blocked != null ? c.getString(R.string.secgroup_member_sub, blocked, first0) : first0;
        return m.isMe() ? c.getString(R.string.secgroup_member_sub, c.getString(R.string.secgroup_member_you), first) : first;
    }

    private String facts(Context c) {
        final StringBuilder sb = new StringBuilder();
        if (channel()) {
            sb.append(c.getString(R.string.secgroup_fact_channel_size));
        } else {
            sb.append(c.getString(R.string.secgroup_fact_sent_each)).append('\n').append(c.getString(R.string.secgroup_fact_ticks));
        }
        sb.append('\n').append(c.getString(R.string.secgroup_fact_admins_add));
        sb.append('\n').append(c.getString(R.string.secgroup_fact_history));
        sb.append('\n').append(c.getString(R.string.secgroup_fact_names_visible));
        return sb.toString();
    }

    @Override
    RecyclerListView.SelectionAdapter buildAdapter(Context context) {
        header = new ProfileHeader(context);
        header.bind(chatId, displayName(), subtitle(context), groupPhoto());
        adapter = new RecyclerListView.SelectionAdapter() {
            @Override
            public boolean isEnabled(RecyclerView.ViewHolder holder) {
                final int pos = holder.getAdapterPosition();
                if (pos >= 0 && pos < rows.size() && rows.get(pos).lock != null) {
                    // A password row: the table decides (off while a call runs, never for lines and the header).
                    return SecuredGroupLockState.enabled(rows.get(pos).lock, protection, lockBusy);
                }
                final int t = holder.getItemViewType();
                return t == T_ACTION || t == T_MEMBER;
            }

            @Override
            public int getItemCount() {
                return rows.size();
            }

            @Override
            public int getItemViewType(int position) {
                return rows.get(position).type;
            }

            @Override
            public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
                final View v;
                switch (viewType) {
                    case T_PROFILE:
                        org.telegram.messenger.AndroidUtilities.removeFromParent(header);
                        v = header;
                        break;
                    case T_SHADOW:
                        v = new ShadowSectionCell(context, SecuredResourcesProvider.get());
                        break;
                    case T_ACTION:
                        v = new TextCell(context, SecuredResourcesProvider.get());
                        break;
                    case T_INFO:
                        v = new TextInfoPrivacyCell(context, SecuredResourcesProvider.get());
                        break;
                    case T_CHECK:
                        v = new TextCheckCell(context, SecuredResourcesProvider.get());
                        break;
                    case T_HEADER:
                        v = new HeaderCell(context, SecuredResourcesProvider.get());
                        break;
                    default:
                        v = new SecuredMemberRow(context, false);
                        break;
                }
                v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return new RecyclerListView.Holder(v);
            }

            @Override
            public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
                final Row r = rows.get(position);
                final Context c = holder.itemView.getContext();
                if (r.lock != null) {
                    bindLockRow(holder.itemView, r.lock, c);
                    return;
                }
                switch (r.type) {
                    case T_ACTION: {
                        final TextCell cell = (TextCell) holder.itemView;
                        cell.setAlpha(1f);   // a recycled "Change password" row may have been dimmed
                        final boolean nextIsAction = position + 1 < rows.size() && rows.get(position + 1).type == T_ACTION;
                        final boolean ch = channel();
                        if (r.id == A_PHOTO) {
                            cell.setTextAndIcon(c.getString(R.string.sec_r2s_set_photo), org.telegram.messenger.R.drawable.msg_addphoto, nextIsAction);
                            cell.setColors(Theme.key_windowBackgroundWhiteBlueIcon, Theme.key_windowBackgroundWhiteBlueText4);
                        } else if (r.id == A_PHOTO_REMOVE) {
                            cell.setTextAndIcon(c.getString(R.string.sec_r2s_remove_photo), org.telegram.messenger.R.drawable.msg_delete, nextIsAction);
                            cell.setColors(Theme.key_text_RedBold, Theme.key_text_RedBold);
                        } else if (r.id == A_ADD) {
                            cell.setTextAndIcon(c.getString(ch ? R.string.secgroup_add_subscribers : R.string.secgroup_add_members), org.telegram.messenger.R.drawable.msg_addcontact, nextIsAction);
                            cell.setColors(Theme.key_windowBackgroundWhiteBlueIcon, Theme.key_windowBackgroundWhiteBlueText4);
                        } else if (r.id == A_LINK) {
                            cell.setTextAndIcon(c.getString(R.string.secgroup_invite_link), org.telegram.messenger.R.drawable.msg_link2, nextIsAction);
                            cell.setColors(Theme.key_windowBackgroundWhiteBlueIcon, Theme.key_windowBackgroundWhiteBlueText4);
                        } else if (r.id == A_REPORT) {
                            cell.setTextAndIcon(c.getString(R.string.secabuse_report_row), org.telegram.messenger.R.drawable.msg_report, nextIsAction);
                            cell.setColors(Theme.key_windowBackgroundWhiteGrayIcon, Theme.key_windowBackgroundWhiteBlackText);
                        } else {
                            final int label = r.id == A_LEAVE ? (ch ? R.string.secgroup_leave_row_channel : R.string.secgroup_leave_row_group)
                                    : (ch ? R.string.secgroup_delete_row_channel : R.string.secgroup_delete_row_group);
                            cell.setTextAndIcon(c.getString(label), r.id == A_LEAVE ? org.telegram.messenger.R.drawable.msg_leave : org.telegram.messenger.R.drawable.msg_delete, nextIsAction);
                            cell.setColors(Theme.key_text_RedBold, Theme.key_text_RedBold);
                        }
                        break;
                    }
                    case T_INFO: {
                        final TextInfoPrivacyCell cell = (TextInfoPrivacyCell) holder.itemView;
                        cell.setText(r.id == I_FACTS ? facts(c) : r.id == I_PAUSED ? c.getString(R.string.secpause_admin_notice) : c.getString(R.string.secgroup_action_failed, membersError));
                        cell.setBackgroundColor(Kit.color(Theme.key_windowBackgroundWhite));
                        break;
                    }
                    case T_HEADER:
                        ((HeaderCell) holder.itemView).setText(c.getString(r.id == 0 ? R.string.secgroup_facts_header
                                : channel() ? R.string.secgroup_members_header_channel : R.string.secgroup_members_header_group));
                        break;
                    case T_MEMBER: {
                        final GroupMember m = members.get(r.id);
                        final boolean last = r.id == members.size() - 1;
                        ((SecuredMemberRow) holder.itemView).set(m.getMemberId(), m.getDisplayName(), memberSub(c, m), false, !last, m.getAvatar());
                        break;
                    }
                    default:
                        break;
                }
            }
        };
        return adapter;
    }

    /** One row of the "Passwords" section, drawn from the table only. */
    private void bindLockRow(View itemView, SecuredGroupLockState.Row lr, Context c) {
        final boolean join = lr.lock == SecuredGroupLockState.Lock.JOIN;
        if (lr.isSwitch()) {
            final TextCheckCell cell = (TextCheckCell) itemView;
            final String label = c.getString(join ? R.string.secgrouplock_join : R.string.secgrouplock_open);
            final boolean checked = SecuredGroupLockState.checked(lr, protection, lockBusy);
            if (SecuredGroupLockState.progress(lr, lockBusy)) {
                cell.setTextAndValueAndCheck(label, c.getString(R.string.secgrouplock_changing), checked, false, false);
            } else {
                cell.setTextAndCheck(label, checked, false);   // its help line follows: no divider
                // Telegram's cell only hides the value: a screen reader would go on reading "Changing…".
                cell.getValueTextView().setText(null);
            }
            cell.setEnabled(SecuredGroupLockState.enabled(lr, protection, lockBusy), null);
        } else if (lr.isChange()) {
            final TextCell cell = (TextCell) itemView;
            cell.setTextAndIcon(c.getString(R.string.secgrouplock_change), org.telegram.messenger.R.drawable.msg_edit, false);
            cell.setColors(Theme.key_windowBackgroundWhiteBlueIcon, Theme.key_windowBackgroundWhiteBlueText4);
            cell.setAlpha(SecuredGroupLockState.enabled(lr, protection, lockBusy) ? 1f : 0.5f);
        } else if (lr.isLine()) {
            final TextInfoPrivacyCell cell = (TextInfoPrivacyCell) itemView;
            final int text;
            switch (lr) {
                case JOIN_HELP:
                    text = R.string.secgrouplock_join_help;
                    break;
                case OPEN_HELP:
                    text = R.string.secgrouplock_open_help;
                    break;
                case JOIN_INFO:
                    text = R.string.secgrouplock_member_join;
                    break;
                default:
                    text = R.string.secgrouplock_member_open;
                    break;
            }
            cell.setText(c.getString(text));
            cell.setBackgroundColor(Kit.color(Theme.key_windowBackgroundWhite));
        } else {
            ((HeaderCell) itemView).setText(c.getString(R.string.secgrouplock_section));
        }
    }

    // ---- profile header (small copy of the look of ProfileActivity's header) ----------------------------------

    private static final class ProfileHeader extends LinearLayout {
        private final AvatarDrawable avatar = new AvatarDrawable(SecuredResourcesProvider.get());
        private final AvatarImage.CircleView avatarView;
        private final TextView title;
        private final TextView sub;

        ProfileHeader(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setGravity(Gravity.CENTER_HORIZONTAL);
            setBackgroundColor(Kit.color(Theme.key_windowBackgroundWhite));
            setPadding(dp(16), dp(20), dp(16), dp(16));
            avatarView = new AvatarImage.CircleView(context, avatar);
            addView(avatarView, LayoutHelper.createLinear(96, 96, Gravity.CENTER_HORIZONTAL));
            title = Kit.text(context, "", 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true);
            title.setGravity(Gravity.CENTER);
            title.setMaxLines(2);
            title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 12, 0, 0));
            sub = Kit.text(context, "", 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
            sub.setGravity(Gravity.CENTER);
            addView(sub, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));
        }

        void bind(long chatId, String name, CharSequence subtitle, Bitmap photo) {
            final String shown = name == null ? "" : name.trim();
            Kit.setAvatar(avatar, ChatRowMapper.colorId(chatId), shown);
            avatarView.setPhoto(photo);
            title.setText(shown);
            sub.setText(subtitle);
            invalidate();
        }
    }
}
