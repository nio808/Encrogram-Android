package app.encrogram.core.internal

import app.encrogram.core.api.ChatKind
import app.encrogram.core.api.ChatSummary
import app.encrogram.core.api.GroupEvent
import app.encrogram.core.api.MediaKind
import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MessageSender
import app.encrogram.core.api.MessageStatus
import app.encrogram.core.api.QuotePreview
import app.encrogram.core.api.SAVED_MESSAGES_CHAT_ID
import app.encrogram.core.api.SecuredMessage
import app.encrogram.core.internal.media.MediaMapper

/**
 * Turns parsed engine items and chats into the contract's [SecuredMessage] and [ChatSummary]. Pure logic.
 * A deleted message never carries text, a quote or reactions, whatever the engine JSON still holds.
 */
internal object MessageMapper {

    /**
     * [myRole]: our role in the item's group (null for 1:1 chats and notes). Someone else's group message can be
     * deleted for everyone only by a moderator or higher whose role is at least the sender's (Commands.hs:4079-4088).
     */
    fun toMessage(i: CoreItem, myRole: MemberRole? = null): SecuredMessage {
        val deleted = i.deleted
        val event = i.event
        val service = event != null
        // A blocked member's row and a report carry no content of their own beyond what the parser kept (P11).
        val hidden = deleted || service || i.blockedSender
        val sender = i.sender?.takeIf { i.group && !i.outgoing }
        val moderate = !hidden && i.report == null && i.group && !i.outgoing && i.shared && sender != null &&
            myRole != null && myRole >= MemberRole.MODERATOR && myRole >= sender.role
        return SecuredMessage(
            chatId = i.chatId,
            messageId = i.itemId,
            outgoing = i.outgoing,
            text = if (hidden) "" else i.text,
            timeMs = i.timeMs,
            status = i.status,
            replyTo = if (hidden) null else i.quote?.let {
                QuotePreview(it.itemId, InputRules.preview(MediaMapper.quoteText(it.shownText)), it.outgoing,
                    MediaMapper.kindOfContentType(it.msgContentType), blockedSender = it.blockedSender)
            },
            edited = i.edited,
            deleted = deleted,
            // Notes have no shared message id (never sent); the core edits them locally with no time limit
            // (meta.editable: not deleted, not forwarded). "For everyone" has no meaning for a note.
            canEdit = !hidden && i.outgoing && (i.shared || i.local) && i.editable && i.msgContentType == "text",
            canDeleteForEveryone = moderate || (!hidden && i.report == null && !i.local && i.outgoing && i.shared && i.deletable),
            forwarded = i.forwarded,
            reactions = if (hidden || i.report != null) emptyList() else i.reactions,
            expiresAtMs = i.expiresAtMs,
            sender = sender?.let { MessageSender(it.memberId, it.displayName, it.role, it.avatar) },
            event = event,
            media = if (hidden) null else MediaMapper.map(i),
            history = i.history,
            mentions = if (hidden) emptyMap() else i.mentions,
            mentionsMe = i.mentionsMe && !i.outgoing && !hidden,
            unread = i.unread,
            formatted = if (hidden) null else i.formatted,
            report = i.report,
            blockedSender = i.blockedSender,
        )
    }

    /**
     * The chat-list preview text of an item: its text (a media caption may be empty), except a file without a caption,
     * which shows its name. Null for a deleted item.
     */
    private fun previewText(item: CoreItem): String? {
        if (item.deleted || item.blockedSender) return null
        val file = item.file
        if (item.text.isEmpty() && file != null && MediaMapper.kindOf(item) == MediaKind.FILE) {
            return MediaMapper.displayName(file.name)
        }
        return item.formatted?.textWithSecretsHidden() ?: item.text   // as it shows: no markers, secrets hidden
    }

    /** The media kind of an item shown as a row's last message; null for text, deleted items and a null item. */
    private fun mediaOf(item: CoreItem?) = item?.takeUnless { it.deleted || it.blockedSender }?.let { MediaMapper.kindOf(it) }

    /**
     * One chat-list row. [archived] is our local flag ([ArchiveStore]); everything else comes from the engine. A
     * service row as the newest item (an invitation row) becomes [ChatSummary.lastEvent], with no message text.
     */
    fun summaryOf(chat: CoreChat, archived: Boolean, foreignRelay: Boolean = false): ChatSummary {
        val c = chat.contact
        val last = chat.lastItem?.takeIf { it.isMessage }
        val time = last?.timeMs?.takeIf { it > 0 } ?: maxOf(c.activityTimeMs, chat.lastItem?.timeMs ?: 0L)
        return ChatSummary(
            chatId = c.contactId,
            displayName = c.displayName,
            lastMessageText = last?.let { previewText(it) },
            lastMessageTimeMs = time,
            unreadCount = chat.unreadCount,
            verified = c.verified,
            ready = c.ready,
            lastMessageOutgoing = last?.outgoing == true,
            lastMessageStatus = last?.takeIf { it.outgoing }?.status,
            pinned = c.favorite,
            muted = c.muted,
            archived = archived,
            disappearingTtlSeconds = c.timedTtlSeconds,
            lastEvent = lastEventOf(chat.lastItem),
            lastMessageMedia = mediaOf(last),
            foreignRelay = foreignRelay,
            avatar = c.avatar,
        )
    }

    /** The newest item's service row, when the newest item is one we show (never for a message). */
    private fun lastEventOf(item: CoreItem?): GroupEvent? = item?.takeIf { !it.isMessage }?.event

    /**
     * A group or channel row. Invited: no preview of anything before joining (the UI shows the invitation), and no
     * posting until [ChatSummary.invited] is accepted. Not ready while still connecting after accepting or joining.
     * A service row as the newest item ("Ann joined", "You were removed") is [ChatSummary.lastEvent].
     */
    fun groupSummary(chat: CoreGroupChat, archived: Boolean, foreignRelay: Boolean = false): ChatSummary {
        val g = chat.group
        val last = chat.lastItem?.takeIf { it.isMessage }
        val time = last?.timeMs?.takeIf { it > 0 } ?: maxOf(g.activityTimeMs, chat.lastItem?.timeMs ?: 0L)
        return ChatSummary(
            chatId = g.chatId,
            displayName = g.displayName,
            lastMessageText = if (g.invited) null else last?.let { previewText(it) },
            lastMessageTimeMs = time,
            unreadCount = chat.unreadCount,
            verified = false,
            ready = !CoreJson.groupConnecting(g),
            lastMessageOutgoing = last?.outgoing == true,
            lastMessageStatus = last?.takeIf { it.outgoing }?.status,
            pinned = g.favorite,
            muted = g.muted,
            archived = archived,
            disappearingTtlSeconds = g.timedTtlSeconds,
            kind = if (g.channel) ChatKind.CHANNEL else ChatKind.GROUP,
            // A deleted group has nobody in it; the core's count still holds the others' rows (CoreGroup.deleted).
            memberCount = if (g.deleted) 0 else g.memberCount,
            myRole = g.myRole,
            canPost = !g.invited && CoreJson.canPost(g),
            lastMessageSender = last?.takeIf { !it.outgoing && !it.deleted && !it.blockedSender }?.sender?.displayName,
            invited = g.invited,
            lastEvent = if (g.invited) null else lastEventOf(chat.lastItem),
            gone = g.gone,
            lastMessageMedia = if (g.invited) null else mediaOf(last),
            foreignRelay = foreignRelay,
            avatar = g.avatar,
        )
    }

    /**
     * The Saved Messages row ([SAVED_MESSAGES_CHAT_ID]): empty name (the UI shows its own localized one), always
     * ready, never verified, muted, archived or unread; its last message is ours and DELIVERED.
     */
    fun notesSummary(chat: CoreNoteChat): ChatSummary {
        val last = chat.lastItem?.takeIf { it.isMessage }
        val time = last?.timeMs?.takeIf { it > 0 } ?: maxOf(chat.folder.chatTsMs, chat.lastItem?.timeMs ?: 0L)
        return ChatSummary(
            chatId = SAVED_MESSAGES_CHAT_ID,
            displayName = "",
            lastMessageText = last?.let { previewText(it) },
            lastMessageTimeMs = time,
            unreadCount = 0,
            verified = false,
            ready = true,
            lastMessageOutgoing = last != null,
            lastMessageStatus = last?.let { MessageStatus.DELIVERED },
            pinned = chat.folder.favorite,
            lastMessageMedia = mediaOf(last),
        )
    }

    /**
     * A row after a new message, or a new service row we show, in its chat (no reload). A service row becomes
     * [ChatSummary.lastEvent] with no text, sender or ticks; a message clears it.
     */
    fun withNewItem(row: ChatSummary, item: CoreItem): ChatSummary {
        val event = item.takeIf { !it.isMessage }?.event
        return row.copy(
            lastMessageText = if (row.invited || event != null) null else previewText(item),
            lastMessageTimeMs = if (item.timeMs > 0) item.timeMs else row.lastMessageTimeMs,
            unreadCount = row.unreadCount + if (item.unread) 1 else 0,
            lastMessageOutgoing = event == null && item.outgoing,
            lastMessageStatus = if (event == null && item.outgoing) item.status else null,
            lastMessageSender = item.takeIf { event == null && it.group && !it.outgoing && !it.deleted && !it.blockedSender }?.sender?.displayName,
            lastEvent = if (row.invited) null else event,
            lastMessageMedia = if (row.invited || event != null) null else mediaOf(item),
        )
    }

    /**
     * A8 phase 1: the row after its last message changed in place (edited, or only marked deleted), with no list reload:
     * the preview fields worked out from [item] as [summaryOf], [groupSummary] and [notesSummary] do, everything else
     * (unread count, pin, mute, name, photo...) kept. Null when this isn't covered and the list must be reloaded: [item]
     * is a service row (a moderated message becomes "deleted by admin", whose time the row can't work out alone), or the
     * row's time, and so its place in the list, would change.
     */
    fun withLastItemChanged(row: ChatSummary, item: CoreItem): ChatSummary? {
        if (!item.isMessage || item.chatId != row.chatId) return null
        if (item.timeMs <= 0 || item.timeMs != row.lastMessageTimeMs) return null
        return row.copy(
            lastMessageText = if (row.invited) null else previewText(item),
            lastMessageOutgoing = item.outgoing,
            lastMessageStatus = item.takeIf { it.outgoing }?.status,
            lastMessageSender = item.takeIf { it.group && !it.outgoing && !it.deleted && !it.blockedSender }?.sender?.displayName,
            lastEvent = null,
            lastMessageMedia = if (row.invited) null else mediaOf(item),
        )
    }

    /** The contract's order: pinned first, then newest activity first (ties by id, so the order is stable). */
    fun sortChats(rows: Collection<ChatSummary>): List<ChatSummary> = rows.sortedWith(
        compareByDescending<ChatSummary> { it.pinned }
            .thenByDescending { it.lastMessageTimeMs }
            .thenByDescending { it.chatId },
    )
}

/**
 * Per chat, the newest item id the cached row already counts (A4). A list load takes the core's unread count, which
 * includes items whose `newChatItems` events still wait in the engine queue; [fresh] keeps those from counting twice.
 * Item ids only grow and are never given out again (chat_items.chat_item_id is INTEGER PRIMARY KEY AUTOINCREMENT,
 * Store/SQLite/Migrations/chat_schema.sql:465).
 *
 * That proof holds for contacts and notes, whose row item is their newest by creation (`ORDER BY ci.created_at DESC`,
 * Store/Messages.hs:808, :1024). A group's row item is its newest by item_ts (:910), the sender's or relay's time, so a
 * stored item with a higher id and an older time may already be in the count while its id is above the mark (review
 * of 4bce1db8, #4). So a group's unread count is never added to: [recountGroups] names the groups whose fresh items
 * include an unread one, and the engine takes their count from the core again ([CoreJson.unreadCountOf]). Setting it
 * can't count anything twice, however the events and loads interleave. Engine thread only.
 */
internal class CountedItems {
    private val upTo = HashMap<Long, Long>()

    fun clear() = upTo.clear()

    /** A list load: the row counts every item up to [newestItemId], the core's newest item in the chat (null: none yet). */
    fun loaded(chatId: Long, newestItemId: Long?) {
        if (newestItemId == null) upTo.remove(chatId) else upTo[chatId] = newestItemId
    }

    /**
     * The items newer than their row's mark, in order; then each chat's mark moves to its newest item. Every item is
     * checked against the marks as they were before the batch, so a batch in any order is counted once.
     */
    fun fresh(items: List<CoreItem>): List<CoreItem> {
        val out = items.filter { i -> upTo[i.chatId]?.let { i.itemId > it } ?: true }
        for (i in items) if (i.itemId > (upTo[i.chatId] ?: Long.MIN_VALUE)) upTo[i.chatId] = i.itemId
        return out
    }

    /** Group chats among [fresh] items with an unread one: their count comes from the core, never `+1` (see the class). */
    fun recountGroups(fresh: List<CoreItem>): Set<Long> = fresh.filter { it.group && it.unread }.mapTo(LinkedHashSet()) { it.chatId }
}
