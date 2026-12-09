package app.encrogram.core.internal

import app.encrogram.core.api.ChatSummary
import app.encrogram.core.api.LockAccess
import app.encrogram.core.api.isGroupChatId

/**
 * Whether a chat's content may leave the engine right now (research/locks-and-duress.md §3.2): the passcode
 * ([app.encrogram.core.api.SecuredLock]) and a group's "password to open" ([GroupLock]). A lock on the screen, not extra
 * encryption: the engine asks this at its public read calls (messages, search, media reads, message details, the chat
 * list's preview, markRead) and at the write calls that would hand a covered message back (forward, edit, react, delete,
 * report, a reply's quote). Its own work (receiving, notification counts, backup, retention, auto-download) and
 * listener events go on as before. Pure.
 *
 * | passcode session locked | group | open password on (damaged counts as on) | opened in this session | content locked |
 * |-------------------------|-------|------------------------------------------|------------------------|----------------|
 * | yes                     | any   | any                                      | any                    | yes            |
 * | no                      | no    | -                                        | -                      | no             |
 * | no                      | yes   | no                                       | any                    | no             |
 * | no                      | yes   | yes                                      | no                     | yes            |
 * | no                      | yes   | yes                                      | yes                    | no             |
 *
 * Saved Messages and 1:1 chats follow the passcode only.
 */
internal object ReadGate {

    /** The table above. */
    fun locked(passcodeLocked: Boolean, isGroup: Boolean, openPassword: Boolean, groupOpened: Boolean): Boolean =
        passcodeLocked || (isGroup && openPassword && !groupOpened)

    /**
     * The table for [chatId] with the lock as it is now. [openPassword]: [GroupLock.openOn] of the group's settings
     * (false for anything but a group). Asks [lock] whether the group was opened only when that matters.
     */
    fun locked(lock: LockAccess, chatId: Long, openPassword: Boolean): Boolean {
        if (lock.contentLocked()) return true
        val group = isGroupChatId(chatId)
        return locked(passcodeLocked = false, isGroup = group, openPassword = openPassword, groupOpened = group && openPassword && lock.groupOpened(chatId))
    }

    /**
     * The published rows ([rows]) checked again against [lock] as it is now, at the moment they leave the engine (review
     * rk3, finding 3): the lock tells the engine of a change through two thread hops, and until the list is published
     * again the snapshot may still hold rows the lock already covers. Each row not yet covered gets the table above with
     * its own [ChatSummary.openPassword]; a covered row stays covered (only a publish uncovers). Memory reads only; the
     * same list when nothing changes.
     */
    fun coverNow(rows: List<ChatSummary>, lock: LockAccess): List<ChatSummary> {
        if (rows.isEmpty()) return rows
        val passcodeLocked = lock.contentLocked()
        var out: MutableList<ChatSummary>? = null
        for ((i, row) in rows.withIndex()) {
            if (row.contentLocked) continue
            val group = isGroupChatId(row.chatId)
            val opened = !passcodeLocked && group && row.openPassword && lock.groupOpened(row.chatId)
            if (!locked(passcodeLocked, group, row.openPassword, opened)) continue
            val copy = out ?: ArrayList(rows).also { out = it }
            copy[i] = cover(row)
        }
        return out ?: rows
    }

    /**
     * A chat-list row while its chat is [locked]: name, photo, time, unread count, kind, mute and pin stay; the preview
     * (text, sender, media kind, service row, tick) goes, and [ChatSummary.contentLocked] says why.
     */
    fun cover(row: ChatSummary): ChatSummary = row.copy(
        lastMessageText = null,
        lastMessageSender = null,
        lastMessageMedia = null,
        lastEvent = null,
        lastMessageStatus = null,
        contentLocked = true,
    )
}
