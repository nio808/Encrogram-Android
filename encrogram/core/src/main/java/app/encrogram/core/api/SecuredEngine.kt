package app.encrogram.core.api

/**
 * The contract between the Secured UI and the Secured engine.
 *
 * Rules (see AGENTS.md, "The wall"):
 * - Nothing here knows about Telegram. The UI module talks to Secured only through this interface.
 * - Every callback and listener method is delivered on the Android main thread.
 * - Errors are reported as [SecuredError], never as raw engine JSON or exceptions.
 *
 * v2 (docs/v2-plan.md): one profile, one-time invites, 1:1 text chats with reply, edit, delete,
 * reactions, forward, search, disappearing messages and chat flags; groups, roles and group links (step 6).
 * Photos, GIFs, video, voice and files: see the media section below and SecuredMedia.kt (docs/media-plan.md).
 * Changes caused by our own actions and by the peer arrive the same way: through [SecuredListener].
 */
interface SecuredEngine {

    /** Starts the engine if needed. Safe to call repeatedly. Progress arrives via [SecuredListener.onStateChanged]. */
    fun start()

    /** Stops the engine and closes its database. */
    fun stop()

    fun state(): EngineState

    /**
     * Adds [listener] and then tells it the current state on the main thread, plus the failure when that state is FAILED.
     * That first call reads the state when it runs, while each change carries the state it changed to (all changes are
     * made on the engine thread, in order). So a listener added while the engine is changing state may hear a state or a
     * failure twice, or briefly hear an older state after a newer one, but the last call it gets always carries the
     * current state. Treat [SecuredListener.onStateChanged] as "the state is now" and read [state] when in doubt.
     */
    fun addListener(listener: SecuredListener)
    fun removeListener(listener: SecuredListener)

    /** The local Secured profile, or null before [createProfile] has succeeded. */
    fun profile(): SecuredProfile?

    /** Creates the one local profile. The name is shown to contacts; it is not the Telegram name. */
    fun createProfile(displayName: String, callback: SecuredCallback<SecuredProfile>)

    /** Changes the display name; sent to every contact. */
    fun updateProfile(displayName: String, callback: SecuredCallback<SecuredProfile>)

    /**
     * Current chat list, pinned first, then newest activity first. Cheap: served from the engine-side cache.
     * Always contains Saved Messages ([SAVED_MESSAGES_CHAT_ID]) once a profile exists.
     */
    fun chats(): List<ChatSummary>

    /** Loads the newest [limit] messages of a chat, oldest first. Same as `messages(chatId, MessagePage(limit))`. */
    fun messages(chatId: Long, limit: Int, callback: SecuredCallback<List<SecuredMessage>>)

    /** Loads one page of a chat (older, newer, around an id, or a text search), oldest first. */
    fun messages(chatId: Long, page: MessagePage, callback: SecuredCallback<List<SecuredMessage>>)

    /** Creates a one-time invite link on our relay (for example https://chat.encrogram.co.uk/i#...). */
    fun createInvite(callback: SecuredCallback<SecuredInvite>)

    /**
     * How many one-time invites made on this phone nobody has used yet, not counting [except] (the one just shown;
     * null counts all). Started joins, group links and the contact's side of a connection never count. Never contacts a server.
     */
    fun unusedInviteCount(except: SecuredInvite?, callback: SecuredCallback<Int>) = notYet(callback)

    /**
     * Revokes every unused one-time invite except [except]: deleted here and on our relay, so the links stop working.
     * Only invites nobody has used yet; a connection in progress is never touched. The result is how many were revoked.
     */
    fun revokeUnusedInvites(except: SecuredInvite?, callback: SecuredCallback<Int>) = notYet(callback)

    /** Checks a pasted or tapped link before connecting. Never contacts a server. */
    fun checkLink(link: String): LinkCheck

    /**
     * Connects using a link that [checkLink] approved. The new chat appears via [SecuredListener.onChatsChanged].
     * Our own invite fails with [SecuredError.Kind.OWN_LINK] (notes to yourself go to Saved Messages).
     */
    fun connect(link: String, callback: SecuredCallback<Unit>)

    /**
     * Connects using a locked group link ([LinkCheck.NeedsPassword]) and the password typed for it. Ok: what the password
     * led to ([LockAnswer]): OPENED means the link opened and the join has started as in [connect]; WRONG that it didn't
     * open (nothing was sent anywhere); WIPED that it was this phone's duress code. Err: as [connect].
     * [password] is overwritten when done.
     */
    fun connect(link: String, password: CharArray, callback: SecuredCallback<LockAnswer>) = notYet(callback)

    /** Sends text. Same as `sendMessage(chatId, text, null, callback)`. */
    fun sendText(chatId: Long, text: String, callback: SecuredCallback<SecuredMessage>)

    /** Sends text, optionally as a reply to [replyToId]. The returned message is also the start of its status updates. */
    fun sendMessage(chatId: Long, text: String, replyToId: Long?, callback: SecuredCallback<SecuredMessage>)

    /**
     * [sendMessage] with group mentions: [mentions] maps each [SecuredMentions.MentionToken.key] in [text] to the member's
     * [GroupMember.memberId]. Only keys that still appear as mentions in the text are sent, each member once, at most
     * [SecuredMentions.MAX_MENTIONS]; outside groups they are ignored. If the core refuses the mentions, the text goes
     * without them.
     */
    fun sendMessage(chatId: Long, text: String, replyToId: Long?, mentions: Map<String, Long>, callback: SecuredCallback<SecuredMessage>) =
        sendMessage(chatId, text, replyToId, callback)

    /**
     * Acts on messages of one chat. Results arrive through the listener: [SecuredListener.onMessageChanged] for
     * edits, reactions and "marked deleted", [SecuredListener.onMessagesRemoved] for deletes,
     * [SecuredListener.onMessageReceived] for the forwarded copy in the target chat.
     * [ItemAction.React] and [ItemAction.Edit] take exactly one id.
     */
    fun itemAction(chatId: Long, messageIds: List<Long>, action: ItemAction, callback: SecuredCallback<Unit>)

    /** Acts on a whole chat. The new state arrives through [SecuredListener.onChatsChanged]. */
    fun chatAction(chatId: Long, action: ChatAction, callback: SecuredCallback<Unit>)

    fun markRead(chatId: Long)

    /** The security code to compare with the contact in person (shown as text or QR). */
    fun securityCode(chatId: Long, callback: SecuredCallback<String>)

    /** Marks the contact verified when [code] matches; null clears verification. Result: verified or not. */
    fun verifyContact(chatId: Long, code: String?, callback: SecuredCallback<Boolean>)

    // ---- Backup with 12 words (docs/recovery-phrase-plan.md) -----------------------------------------------------
    // Defaults fail with NOT_ALLOWED so callers compile before an engine implements them.

    /** Current backup state. Cheap. Changes arrive through [SecuredListener.onBackupStateChanged]. */
    fun backupState(): BackupState = BackupState()

    /** 12 new BIP39 English words for this profile. Nothing is stored or uploaded until [enableBackup]. */
    fun newPhrase(callback: SecuredCallback<List<String>>) = notYet(callback)

    /**
     * The user wrote the words down and confirmed some of them: stores them on this phone (behind the screen lock),
     * turns automatic backup on and uploads the first backup.
     */
    fun enableBackup(words: List<String>, callback: SecuredCallback<Unit>) = notYet(callback)

    /**
     * The 12 words again. The UI must first confirm the phone's screen lock (KeyguardManager) and call this within
     * 30 seconds; otherwise it fails with [SecuredError.Kind.NEEDS_UNLOCK].
     */
    fun showPhrase(callback: SecuredCallback<List<String>>) = notYet(callback)

    /** Uploads a fresh backup now (pauses receiving for a second or two), even when [BackupState.otherPhone] is set. */
    fun backupNow(callback: SecuredCallback<Unit>) = notYet(callback)

    /** Turns backup off: deletes the server copy, then the words and keys stored on this phone. */
    fun disableBackup(callback: SecuredCallback<Unit>) = notYet(callback)

    /**
     * Checks [words] and looks the backup up on the server without restoring, so the UI can show its date.
     * Fails with [SecuredError.Kind.WRONG_PHRASE] (not 12 valid words) or [SecuredError.Kind.NO_BACKUP].
     */
    fun findBackup(words: List<String>, callback: SecuredCallback<BackupInfo>) = notYet(callback)

    /**
     * Restores the backup for [words] on a phone with no Secured profile yet ([EngineState.NEEDS_PROFILE]), then
     * re-syncs each chat's encryption and moves it to new relay addresses as contacts come online. Backup stays on.
     */
    fun restore(words: List<String>, callback: SecuredCallback<Unit>) = notYet(callback)

    /** Up to [limit] BIP39 English words starting with [prefix] (lowercase), for typing suggestions. Local only. */
    fun phraseSuggestions(prefix: String, limit: Int): List<String> = emptyList()

    /**
     * Why the engine is [EngineState.FAILED] (the error [SecuredListener.onError] carried), or null in any other state.
     * [SecuredError.Kind.KEY_LOST]: this phone can no longer open Secured's data; only [resetSecured] helps.
     */
    fun failure(): SecuredError? = null

    /**
     * Deletes Secured from this phone and starts over (b3). Stops the engine, then deletes both databases, the database
     * key and its Keystore key, every media file, the 12 words and the backup's local records, archive flags and every
     * other Secured file, and clears Secured notifications. Contacts are not told. Telegram's files are never touched.
     * Works when RUNNING, when FAILED and when locked ([EngineState.NEEDS_PLAN]); ends in [EngineState.NEEDS_PROFILE]
     * (create a profile, or [restore] with the 12 words), or, with no plan, in NEEDS_PLAN with no profile ([profile] is
     * null). Can't be undone. Fails with [SecuredError.Kind.STORAGE] when a file couldn't be deleted (try again).
     */
    fun resetSecured(callback: SecuredCallback<Unit>) = notYet(callback)

    // ---- Groups and channels (docs/groups-plan.md, first release) -----------------------------------------------
    // Group chat ids are GROUP_CHAT_ID_BASE + the core's groupId. messages, sendMessage, itemAction, chatAction and
    // markRead accept them. ChatAction.Delete on a group: the owner with notifyContact=true deletes it for everyone;
    // otherwise you leave and it is deleted on this phone. DeleteForEveryone: your own message is deleted for all;
    // someone else's needs admin and shows "deleted by admin". Status DELIVERED in a group means every member got it.

    /** Creates a group; [channel] = only admins can post and people joining by link are observers. Result: chat id. */
    fun createGroup(name: String, channel: Boolean, callback: SecuredCallback<Long>) = notYet(callback)

    /** Invites Secured contacts (admins and the owner only). */
    fun addMembers(chatId: Long, contactChatIds: List<Long>, callback: SecuredCallback<Unit>) = notYet(callback)

    /** Accepts an invitation ([ChatSummary.invited]). Declining = [chatAction] Delete. */
    fun joinGroup(chatId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    fun members(chatId: Long, callback: SecuredCallback<List<GroupMember>>) = notYet(callback)

    fun setMemberRole(chatId: Long, memberId: Long, role: MemberRole, callback: SecuredCallback<Unit>) = notYet(callback)

    fun removeMember(chatId: Long, memberId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    /** The group's invite link on our relay, created if needed (joiners: member, or observer in a channel). */
    fun groupLink(chatId: Long, callback: SecuredCallback<SecuredInvite>) = notYet(callback)

    fun deleteGroupLink(chatId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    /** Leaves the group; the chat stays until deleted. */
    fun leaveGroup(chatId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    // ---- group passwords (research/locks-and-duress.md section 3.3). Two independent locks, each set by the owner. ----

    /** Which passwords the group has, and whether this phone may change them. Memory and the local store only. */
    fun groupProtection(chatId: Long, callback: SecuredCallback<GroupProtection>) = notYet(callback)

    /**
     * "Password to join": locks the group's invite link with [password] (null turns it off). Owner only. Either way the
     * group gets a NEW link (the one shared before must die); Ok carries it: the locked link when a password was set,
     * the plain one when it was turned off. While it is on, [groupLink] answers the locked link and only the owner can
     * get a link. It locks the invite only: adding a contact directly still works, and nobody is removed.
     * Err [SecuredError.Kind.NOT_ALLOWED]: not the owner, or shorter than [GroupProtection.MIN_PASSWORD_LENGTH].
     * [password] is overwritten when done.
     */
    fun setJoinPassword(chatId: Long, password: CharArray?, callback: SecuredCallback<SecuredInvite>) = notYet(callback)

    /**
     * "Password to open": every member's phone asks for [password] before it shows this group (null turns it off).
     * Owner only; the setting travels to members in the group's profile. A lock on the screen, not extra encryption:
     * builds before 0.3.0 and changed apps do not ask. Err as [setJoinPassword]. [password] is overwritten when done.
     */
    fun setOpenPassword(chatId: Long, password: CharArray?, callback: SecuredCallback<Unit>) = notYet(callback)

    /**
     * Tries [typed] as the group's "password to open". Ok: what it led to ([LockAnswer]); OPENED opens the group until
     * [closeGroup], the passcode session's end or the app's restart. [typed] is overwritten when done.
     */
    fun openGroup(chatId: Long, typed: CharArray, callback: SecuredCallback<LockAnswer>) = notYet(callback)

    /** The chat screen closed: a group with a "password to open" is locked again. */
    fun closeGroup(chatId: Long) {}

    // ---- media (docs/media-plan.md). Handles are (chatId, messageId); nothing here names a server or protocol. ----
    // File events never reach onMessageReceived (one message, one notification): states arrive as onMessageChanged,
    // progress as onMediaProgress.

    /** Strips metadata, makes the preview and stores the file encrypted, off the main thread. Errors: TOO_LARGE, UNSUPPORTED, STORAGE. */
    fun prepareMedia(input: MediaInput, callback: SecuredCallback<PreparedMedia>) = notYet(callback)

    /** A fresh private file for one voice recording (AAC in MPEG-4, .m4a). Callback on the main thread. STORAGE when the phone is full. */
    fun startVoiceRecording(callback: SecuredCallback<VoiceRecording>) = notYet(callback)

    /** Gives back a prepared file that won't be sent (its encrypted copy is deleted). */
    fun discardMedia(prepared: PreparedMedia) {}

    fun sendMedia(chatId: Long, prepared: PreparedMedia, callback: SecuredCallback<SecuredMessage>) =
        sendMedia(chatId, prepared, "", null, callback)

    /**
     * Sends [prepared] once, with [caption] (up to 1024 characters, may be empty) in the same message; the UI shows the
     * caption as its own bubble. Returns the message (media UPLOADING). Saved Messages: NOT_ALLOWED in v1.
     */
    fun sendMedia(chatId: Long, prepared: PreparedMedia, caption: String, replyToId: Long?, callback: SecuredCallback<SecuredMessage>) =
        notYet(callback)

    /** Tap to download. Before the file can be checked it is queued (DOWNLOADING, 0 bytes). */
    fun acceptMedia(chatId: Long, messageId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    /** Incoming: stops the download, back to WAITING. Outgoing: stops the upload (FAILED, CANCELLED). */
    fun cancelMedia(chatId: Long, messageId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    /** The plain bytes in memory (photos, GIFs, voice, small video). Over 16 MB: Kind.TOO_LARGE, use [openMediaForPlayback]. */
    fun readMediaBytes(chatId: Long, messageId: Long, callback: SecuredCallback<ByteArray>) = notYet(callback)

    /** Random access to a readable file of any size. Close it (or [releasePlayback]) when the player closes. */
    fun openMediaForPlayback(chatId: Long, messageId: Long, callback: SecuredCallback<MediaPlayback>) = notYet(callback)

    fun releasePlayback(playback: MediaPlayback) {
        playback.close()
    }

    /** Encrypted media kept on this phone. */
    fun mediaStorage(callback: SecuredCallback<MediaStorage>) = notYet(callback)

    /** Days downloaded media is kept on this phone, or null for forever (the default). */
    fun mediaRetentionDays(): Int? = null

    /**
     * Keep media for [days] (null = forever). Older files leave this phone now and once a day; their messages stay and
     * show NOT_ON_DEVICE (the relay keeps files only about 2 days, so they can't come back). Your own sent files count too;
     * Saved Messages files are always kept (they are the only copy). Files in use (sending, downloading, playing) stay.
     */
    fun setMediaRetention(days: Int?, callback: SecuredCallback<Unit>) = notYet(callback)

    /**
     * Removes media files from this phone now; the messages stay (NOT_ON_DEVICE). Saved Messages and files in use stay.
     * Needs the engine RUNNING; STORAGE when the file list can't be read (then nothing is removed).
     */
    fun clearMedia(callback: SecuredCallback<Unit>) = notYet(callback)

    // ---- photos and details (audit round 2) ----------------------------------------------------------------------

    /**
     * Sets (or removes, null) your profile photo: a JPEG the UI re-encoded (so no metadata), at most [AVATAR_MAX_BYTES].
     * Your contacts and groups get it with your profile. Errors: TOO_LARGE, UNSUPPORTED (not a JPEG).
     */
    fun setProfilePhoto(jpeg: ByteArray?, callback: SecuredCallback<SecuredProfile>) = notYet(callback)

    /** Groups, owner only (the core accepts group profile changes only from owners): sets or removes the group photo, same rules as [setProfilePhoto]. Else NOT_ALLOWED. */
    fun setGroupPhoto(chatId: Long, jpeg: ByteArray?, callback: SecuredCallback<Unit>) = notYet(callback)

    /** When a message was sent and received, per-member delivery of your group messages, and earlier versions after edits. */
    fun messageInfo(chatId: Long, messageId: Long, callback: SecuredCallback<MessageInfo>) = notYet(callback)

    // ---- network ----------------------------------------------------------------------------------------------

    /** False while the phone has no usable network; screens then say "Waiting for network…" like Telegram's. */
    fun isOnline(): Boolean = true

    // ---- safety (product v1, research/product-readiness-v1.md A4, A6) --------------------------------------------
    // One-to-one "block" is ChatAction.Delete(notifyContact = false): SimpleX has no user ids, so a deleted contact
    // can't reach you again without a new invite. Groups use the core's own member block and moderator reports.

    /**
     * Groups: hides ([blocked] = true) or shows again this member's messages on this phone only. Other members still see
     * them, and the member isn't told. Their messages arrive as [SecuredMessage.blockedSender] rows. Not for moderators
     * and up (the core refuses: NOT_ALLOWED) and not for yourself.
     */
    fun blockMemberForMe(chatId: Long, memberId: Long, blocked: Boolean, callback: SecuredCallback<Unit>) = notYet(callback)

    /**
     * Groups, moderators and up: hides ([blocked] = true) or shows again this member's messages for every member
     * ("blocked by admin"). Their new messages stop reaching others. Else NOT_ALLOWED.
     */
    fun blockMemberForAll(chatId: Long, memberId: Long, blocked: Boolean, callback: SecuredCallback<Unit>) = notYet(callback)

    /**
     * Groups: reports someone else's message to the group's moderators, admins and owners only. The report travels
     * end-to-end encrypted like any message; Encrogram and the relays can't read it. [comment] may be empty (up to 1024
     * characters). Your own messages, service rows and Saved Messages: NOT_ALLOWED.
     */
    fun reportMessage(chatId: Long, messageId: Long, reason: ReportReason, comment: String, callback: SecuredCallback<Unit>) =
        notYet(callback)

    /**
     * Settings, "Delete Secured profile": deletes your personal link on our relay first, then the backup copies on our
     * server (when backup is on; a failure stops here with NETWORK, nothing deleted), then everything [resetSecured]
     * deletes. Ends in [EngineState.NEEDS_PROFILE], or, with no plan, in NEEDS_PLAN with no profile. Contacts aren't told; their chats with you stop working. Telegram's
     * files are never touched. Can't be undone.
     *
     * The personal link counts as gone only when our relay says so. When it can't be proven gone (offline, our relay not
     * answering, a delete sent earlier that the relay still holds, a link this phone can't ask about), Delete stops with
     * [SecuredError.Kind.LINK_NOT_CONFIRMED] and nothing deleted, unless [linkMayStay]: the user chose "Delete anyway",
     * so Delete goes on and the result says the link may stay on our server (an error message on a finished Delete,
     * like a backup copy that stayed; a null [profile] in NEEDS_PROFILE or NEEDS_PLAN tells a finished Delete from a
     * stopped one).
     *
     * While locked ([EngineState.NEEDS_PLAN]) the phone has no relay password, so a personal link can't be removed from
     * our relay: with a link stored or a link delete still remembered, Delete stops with [SecuredError.Kind.NEEDS_PLAN]
     * and nothing deleted, unless [linkMayStay]. With no link it runs as usual.
     */
    fun deleteSecured(linkMayStay: Boolean, callback: SecuredCallback<Unit>) = notYet(callback)

    /** [deleteSecured] that stops when the personal link can't be proven gone. */
    fun deleteSecured(callback: SecuredCallback<Unit>) = deleteSecured(false, callback)

    // ---- Personal link and contact requests (P14b) ---------------------------------------------------------------
    // One reusable link on our relay, like a username you can hand out. Anyone who opens it sends you a request; a
    // request is never accepted automatically (a blocked or deleted contact can't walk straight back in).

    /** Your personal link, or null when you have none. */
    fun myLink(callback: SecuredCallback<SecuredInvite?>) = notYet(callback)

    /** Makes your personal link on our relay (fails with NOT_ALLOWED when one exists: delete it first). */
    fun createMyLink(callback: SecuredCallback<SecuredInvite>) = notYet(callback)

    /** Deletes your personal link: it stops working for everyone. Contacts you already have stay. */
    fun deleteMyLink(callback: SecuredCallback<Unit>) = notYet(callback)

    /** Requests waiting for you, newest first. Cheap. Changes arrive through [SecuredListener.onContactRequestsChanged]. */
    fun contactRequests(): List<ContactRequest> = emptyList()

    /** Accepts a request: the result is the new 1:1 chat's id (it opens like any new contact). */
    fun acceptRequest(requestId: Long, callback: SecuredCallback<Long>) = notYet(callback)

    /** Rejects a request quietly: the sender isn't told. */
    fun rejectRequest(requestId: Long, callback: SecuredCallback<Unit>) = notYet(callback)

    // ---- @names, route A ([SecuredNames], research/names.md section 3) -------------------------------------------
    // A name is a public record on our own web host that points at a personal link on our relay. Lookups are one
    // HTTPS GET to that host from the engine's network side: never a relay, never Telegram. Off ([namesEnabled]
    // false) when the build has no names host or suffix; every entry point is then hidden.

    /** True when this build has a names host and suffix. Cheap; never contacts a server. */
    fun namesEnabled(): Boolean = false

    /** The suffix of full names in this build (`label.<suffix>`), or null when names are off. Never contacts a server. */
    fun namesSuffix(): String? = null

    /**
     * Looks up what the user typed ([SecuredNames.label]) on our names host. The record must carry exactly that full
     * name and point at a contact link that [checkLink] approves (our relay); anything else fails closed.
     * Errors: not a name, or a record that breaks the rules: INVALID_LINK; names off: NOT_ALLOWED; no answer: NETWORK.
     * Not found is not an error: [NameLookup.Free].
     */
    fun lookUpName(input: String, callback: SecuredCallback<NameLookup>) = notYet(callback)

    /**
     * Your `@name` ([MyName]): the label this phone asked for ([setRequestedName]), checked against the public record
     * and your personal link. [MyName.Off], [MyName.NoLink] and [MyName.None] never contact a server. No answer from
     * the names host: NETWORK.
     */
    fun myName(callback: SecuredCallback<MyName>) = notYet(callback)

    /**
     * Remembers [label] (a [SecuredNames.label]) as the name you asked for, or forgets it (null). Local only: in v1 the
     * request itself goes to Encrogram by mail. Not a valid label: INVALID_LINK. Deleted with the Secured profile.
     */
    fun setRequestedName(label: String?, callback: SecuredCallback<Unit>) = notYet(callback)

    // ---- Message retention (B7) -------------------------------------------------------------------------------

    /** Days after which messages are deleted on this phone (the core's chat item TTL), or null to keep them all. */
    fun messageRetentionDays(callback: SecuredCallback<Int?>) = notYet(callback)

    /** Sets it for every chat ([days] > 0, or null to keep all). Older messages go at once; this can't be undone. */
    fun setMessageRetentionDays(days: Int?, callback: SecuredCallback<Unit>) = notYet(callback)
}

/** Someone opened your personal link. [displayName] and [avatar] are what they chose: unverified, untrusted. */
data class ContactRequest @JvmOverloads constructor(
    val requestId: Long,
    val displayName: String,
    val receivedAtMs: Long,
    val avatar: MediaPreview? = null,
) {
    /** Ids only: names are user content. */
    override fun toString() = "ContactRequest($requestId)"
}

/** Why a message is reported (SimpleX's report reasons; the wire names are spam, content, community, profile, other). */
enum class ReportReason { SPAM, ILLEGAL_CONTENT, COMMUNITY_RULES, PROFILE, OTHER }

/**
 * A message as the core's own markdown parser reads it (SimpleX formattedText). [text] is what to show: the markers are
 * gone (`*bold*` shows as "bold"). [spans] style ranges of [text], UTF-16 offsets, start inclusive, end exclusive,
 * never overlapping and in order. User content: never logged.
 */
data class FormattedText(val text: String, val spans: List<TextSpan>) {
    /**
     * [text] with every secret run drawn as "▒" (whitespace kept): for one-line places that can't reveal on tap, such
     * as chat-list previews and quotes. Each UTF-16 unit is replaced, so no half of an emoji survives.
     */
    fun textWithSecretsHidden(): String {
        if (spans.none { it.style == TextStyle.SECRET }) return text
        val b = StringBuilder(text)
        for (span in spans) {
            if (span.style != TextStyle.SECRET) continue
            for (i in span.start.coerceAtLeast(0) until span.end.coerceAtMost(b.length)) {
                if (!b[i].isWhitespace()) b.setCharAt(i, '\u2592')
            }
        }
        return b.toString()
    }

    override fun toString() = "FormattedText(${spans.size} spans)"
}

/**
 * [url] is set for [TextStyle.LINK] only: the real address. A titled link ("[docs](https://…)") shows its title in
 * [FormattedText.text] and keeps the address here; the UI must show this address before opening it.
 */
data class TextSpan @JvmOverloads constructor(val start: Int, val end: Int, val style: TextStyle, val url: String? = null) {
    override fun toString() = "TextSpan($start-$end, $style)"
}

/** Styles Secured shows. SimpleX's colours, small text and commands show as plain text; mentions use [SecuredMessage.mentions]. */
enum class TextStyle { BOLD, ITALIC, STRIKE, CODE, SECRET, LINK }

/** Groups start here so their chat ids never collide with contacts (small positive) or Saved Messages (-1). */
const val GROUP_CHAT_ID_BASE: Long = 1L shl 40

fun isGroupChatId(chatId: Long): Boolean = chatId >= GROUP_CHAT_ID_BASE

/** Largest photo [SecuredEngine.setProfilePhoto] accepts: its data URL must stay under the core's 12,500 characters. */
const val AVATAR_MAX_BYTES: Int = 9_000

/** Encrypted media on this phone: [bytes] in [files] files. */
data class MediaStorage(val bytes: Long, val files: Int)

/**
 * [sentAtMs]: the sender's time; [receivedAtMs]: when it reached or was made on this phone. [deliveries]: groups, your own
 * messages only: the core's row per member (SENT_TO_SERVER until that member's receipt arrives, if the group sends
 * receipts). [versions]: earlier texts after edits, newest first.
 */
data class MessageInfo @JvmOverloads constructor(
    val sentAtMs: Long,
    val receivedAtMs: Long,
    val status: MessageStatus,
    val deliveries: List<MemberDelivery> = emptyList(),
    val versions: List<MessageVersion> = emptyList(),
)

data class MemberDelivery(val memberId: Long, val displayName: String, val status: MessageStatus)

/** [text] as it shows: markdown markers removed, secrets drawn as "▒". User content: [text] never reaches a log. */
data class MessageVersion(val text: String, val timeMs: Long) {
    override fun toString() = "MessageVersion($timeMs)"
}

enum class ChatKind { DIRECT, GROUP, CHANNEL }

/** SimpleX roles we show (relay/author map to observer/member). */
enum class MemberRole { OBSERVER, MEMBER, MODERATOR, ADMIN, OWNER }

enum class MemberStatus { INVITED, CONNECTING, CONNECTED, LEFT, REMOVED }

/** [memberId] is the core's groupMemberId: stable per member in this group, never a Telegram id. */
data class MessageSender @JvmOverloads constructor(
    val memberId: Long,
    val displayName: String,
    val role: MemberRole,
    /** Their profile photo, untrusted: decode with bounds. */
    val avatar: MediaPreview? = null,
)

/** [contactChatId]: this member's 1:1 Secured chat id when you have them as a contact (core memberContactId), else null. */
data class GroupMember @JvmOverloads constructor(
    val memberId: Long,
    val displayName: String,
    val role: MemberRole,
    val status: MemberStatus,
    val isMe: Boolean,
    val contactChatId: Long? = null,
    /**
     * Our connection with this member has a queue on a relay Encrogram doesn't run (b1): while they stay in the group,
     * sending to it is paused (fail closed, SecuredError.Kind.UNAPPROVED_RELAY). An admin can remove them.
     */
    val foreignRelay: Boolean = false,
    /** Their profile photo, untrusted: decode with bounds. */
    val avatar: MediaPreview? = null,
    /** You hid this member's messages on this phone ([SecuredEngine.blockMemberForMe]). */
    val blockedByMe: Boolean = false,
    /** A moderator hid this member's messages for everyone ([SecuredEngine.blockMemberForAll]). */
    val blockedByAdmin: Boolean = false,
)

/** A service row. [memberName] is who it is about (null when it is you or the group itself). */
/** [groupName]: for [Kind.INVITED] rows in a 1:1 chat, the group you were invited to (else null). */
data class GroupEvent @JvmOverloads constructor(
    val kind: Kind,
    val memberName: String? = null,
    val role: MemberRole? = null,
    val groupName: String? = null,
) {
    /** [JOINED_BY_LINK]: [memberName] joined through the group's invite link (Telegram: "X joined the group via invite link"). */
    enum class Kind { CREATED, INVITED, JOINED, LEFT, REMOVED, YOU_REMOVED, ROLE_CHANGED, GROUP_DELETED, GROUP_UPDATED, DELETED_BY_ADMIN, JOINED_BY_LINK }
}

private fun <T> notYet(callback: SecuredCallback<T>) =
    callback.onResult(SecuredResult.Err(SecuredError(SecuredError.Kind.NOT_ALLOWED, "This isn't available in this version yet.")))

/**
 * [enabled]: the words exist on this phone and backups upload automatically. [lastBackupMs]: the last successful
 * upload. [lastError]: a readable reason the last automatic upload failed, or null. [running]: an upload is under way.
 * [otherPhone]: another phone uploaded a backup with the same words after this phone's last upload, so automatic
 * uploads are paused here (they would overwrite it). [SecuredEngine.backupNow] uploads anyway and makes this phone
 * the backup phone again.
 */
data class BackupState @JvmOverloads constructor(
    val enabled: Boolean = false,
    val lastBackupMs: Long? = null,
    val lastError: String? = null,
    val running: Boolean = false,
    val otherPhone: Boolean = false,
    /** B7: size of the last backup made (encrypted, as uploaded), or null before the first. */
    val sizeBytes: Long? = null,
    /** B7: the largest backup the server takes. The UI warns from about 70 % of it. */
    val limitBytes: Long = BACKUP_LIMIT_BYTES,
    /** B7: the last attempt was refused for being over [limitBytes]; the copy on the server is from [lastBackupMs]. */
    val tooLarge: Boolean = false,
)

/** B7: the largest backup our server takes (the envelope limit, 20 MB). */
const val BACKUP_LIMIT_BYTES: Long = 20L * 1024 * 1024

/** What [SecuredEngine.findBackup] found: when that backup was made. */
data class BackupInfo(val createdAtMs: Long)

/**
 * [NEEDS_PLAN]: Secured is locked because there is no active plan ([RelayAccess.grant] is null). It is not a failure
 * and is never shown as one. The database is open and the SimpleX core is NOT started: nothing is sent or received and
 * no relay is contacted. What still works: [SecuredEngine.profile], [SecuredEngine.chats], [SecuredEngine.showPhrase],
 * [SecuredEngine.deleteSecured] and [SecuredEngine.resetSecured]. So the chat LIST shows, but one chat's messages do
 * not open: the core serves that read only with the chat started (its `withUser`; seen on a device, 6 December 2026),
 * and the engine answers [SecuredError.Kind.NEEDS_PLAN] with a readable sentence. The read is still passed to the
 * core, so a later core that can serve it stopped would work without a change here. Either way nothing reaches a
 * relay. The engine leaves this state by itself when the plan unlocks (to [NEEDS_PROFILE] or [RUNNING]) and returns to
 * it when the plan ends while running.
 */
enum class EngineState { NOT_STARTED, STARTING, NEEDS_PROFILE, RUNNING, FAILED, NEEDS_PLAN }

interface SecuredListener {
    fun onStateChanged(state: EngineState) {}
    fun onChatsChanged() {}
    /** A new message in a chat: incoming, or our own forwarded copy. */
    fun onMessageReceived(message: SecuredMessage) {}
    fun onMessageStatusChanged(chatId: Long, messageId: Long, status: MessageStatus) {}
    /** An existing message changed: edited, reaction, marked deleted, or timer started. */
    fun onMessageChanged(message: SecuredMessage) {}
    /** Messages gone from a chat: deleted (by either side) or expired. */
    fun onMessagesRemoved(chatId: Long, messageIds: List<Long>) {}
    fun onError(error: SecuredError) {}
    /** [SecuredEngine.backupState] changed. */
    fun onBackupStateChanged() {}
    /** [SecuredEngine.isOnline] changed. */
    fun onConnectionChanged(online: Boolean) {}
    /**
     * A file is moving: live progress for one message's media, throttled (about 4 a second, always the final value).
     * Never sent together with onMessageChanged per step: a cell updates its own progress ring, the list doesn't rebuild.
     */
    fun onMediaProgress(chatId: Long, messageId: Long, transferredBytes: Long, totalBytes: Long) {}
    /** [SecuredEngine.contactRequests] changed (a new request, or one accepted or rejected). */
    fun onContactRequestsChanged() {}
    /**
     * A contact request arrived that the last list didn't have (D12): once per request, never for a repeat of a listed
     * one or for those already waiting at start. [requestId] is its [ContactRequest.requestId]; the list itself follows
     * through [onContactRequestsChanged]. For the background notification; screens can ignore it.
     */
    fun onContactRequestReceived(requestId: Long) {}
}

fun interface SecuredCallback<T> {
    fun onResult(result: SecuredResult<T>)
}

sealed class SecuredResult<out T> {
    data class Ok<T>(val value: T) : SecuredResult<T>()
    data class Err(val error: SecuredError) : SecuredResult<Nothing>()
}

/** A user-readable failure. [message] is safe to show; it never contains message text or keys. */
data class SecuredError(val kind: Kind, val message: String) {
    /**
     * Media: [TOO_LARGE] (over 100 MB, or over 16 MB for readMediaBytes), [UNSUPPORTED] (send it as a file), [STORAGE] (phone full).
     * [KEY_LOST] (b3): the phone's key storage no longer opens Secured's data; offer [SecuredEngine.resetSecured].
     * [UNAPPROVED_RELAY] also means a contact or group member is on a relay Encrogram doesn't run ([ChatSummary.foreignRelay]).
     */
    enum class Kind {
        ENGINE_NOT_RUNNING, NO_PROFILE, UNAPPROVED_RELAY, INVALID_LINK, OWN_LINK, WRONG_PHRASE, NO_BACKUP, NEEDS_UNLOCK, NETWORK,
        ENGINE, NOT_ALLOWED, UNKNOWN, TOO_LARGE, UNSUPPORTED, STORAGE, KEY_LOST,
        /**
         * [SecuredEngine.deleteSecured] stopped before deleting anything because your personal link couldn't be proven gone
         * from our relay. Nothing was deleted. The UI offers "Try again" and "Delete anyway" (`linkMayStay = true`).
         */
        LINK_NOT_CONFIRMED,
        /** Secured is locked ([EngineState.NEEDS_PLAN]). The UI offers "Enter code". */
        NEEDS_PLAN,
        /** [SecuredPlan.activate]: the server refused the code (unknown, ended, revoked, in use on too many phones). Nothing changed. */
        CODE_REFUSED,
        /**
         * The plan on this phone is working but doesn't include this ([PlanLimits]: a guest pass sending a file or
         * creating a group, a file or a group above the plan's size, an @name). The message says what; the UI shows the
         * message as it is. Last, so the kinds before it keep their ordinals.
         */
        PLAN_LIMIT,
        /**
         * The content is behind a lock on this phone that hasn't been opened: Secured's passcode ([SecuredLock]) or the
         * group's "password to open" ([SecuredEngine.openGroup]). Nothing is wrong with the engine; the UI shows the lock
         * view. After [PLAN_LIMIT], so the kinds before it keep their ordinals.
         */
        LOCKED,
    }
}

data class SecuredProfile @JvmOverloads constructor(val displayName: String, val avatar: MediaPreview? = null)

data class ChatSummary @JvmOverloads constructor(
    val chatId: Long,
    val displayName: String,
    val lastMessageText: String?,
    val lastMessageTimeMs: Long,
    val unreadCount: Int,
    val verified: Boolean,
    /** False while the contact has not finished connecting. */
    val ready: Boolean,
    /** True when the last message is ours; then [lastMessageStatus] says how far it got. */
    val lastMessageOutgoing: Boolean = false,
    val lastMessageStatus: MessageStatus? = null,
    val pinned: Boolean = false,
    val muted: Boolean = false,
    /** Local only: never sent to the contact. */
    val archived: Boolean = false,
    /** Disappearing-message timer agreed for this chat, or null when off. */
    val disappearingTtlSeconds: Int? = null,
    val kind: ChatKind = ChatKind.DIRECT,
    /** Groups: current members including you. */
    val memberCount: Int? = null,
    /** Groups: your role. */
    val myRole: MemberRole? = null,
    /** False for observers (a channel's subscribers) and while an invitation is not accepted. */
    val canPost: Boolean = true,
    /** Groups: who sent the last message (null when it was you or a service row). */
    val lastMessageSender: String? = null,
    /** Groups: you were invited and have not joined yet ([SecuredEngine.joinGroup] or delete to decline). */
    val invited: Boolean = false,
    /** Set when the newest item is a service row ("Ann joined"): the UI words it as the preview; [lastMessageText] is then null. */
    val lastEvent: GroupEvent? = null,
    /** Groups: you are no longer a member (removed, left, or the group was deleted). The chat stays until deleted. */
    val gone: Boolean = false,
    /** The last message carries media: the UI shows "Photo", "Video"... then [lastMessageText] (the caption, or a file's name). */
    val lastMessageMedia: MediaKind? = null,
    /**
     * A relay Encrogram doesn't run is involved (b1): for a contact, a queue of our connection with them; for a group,
     * the same for at least one member ([GroupMember.foreignRelay]). Sending here is refused with
     * SecuredError.Kind.UNAPPROVED_RELAY until it clears (the contact comes back to our relay, or the member leaves).
     */
    val foreignRelay: Boolean = false,    /** The contact's or group's photo, untrusted: decode with bounds. */
    val avatar: MediaPreview? = null,
    /** Group: its invite link is locked with a password ([SecuredEngine.setJoinPassword]). */
    val joinPassword: Boolean = false,
    /** Group: members' phones ask for a password before showing it ([SecuredEngine.setOpenPassword]). */
    val openPassword: Boolean = false,
    /**
     * This chat's content is withheld right now: the passcode session is locked, or the group has a "password to open"
     * that hasn't been typed in this session. The preview fields above are then empty, and [SecuredEngine.messages]
     * answers [SecuredError.Kind.LOCKED].
     */
    val contentLocked: Boolean = false,
)

/**
 * A group's two password locks.
 *
 * @param canChange this phone is the group's owner.
 */
data class GroupProtection(val joinPassword: Boolean, val openPassword: Boolean, val canChange: Boolean) {
    companion object {
        const val MIN_PASSWORD_LENGTH = 8
        const val MAX_PASSWORD_LENGTH = 64
    }
}

data class SecuredMessage @JvmOverloads constructor(
    val chatId: Long,
    val messageId: Long,
    val outgoing: Boolean,
    /** Empty when [deleted]: the UI shows "Message deleted" and never the old text. */
    val text: String,
    val timeMs: Long,
    val status: MessageStatus,
    val replyTo: QuotePreview? = null,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val canEdit: Boolean = false,
    val canDeleteForEveryone: Boolean = false,
    val forwarded: Boolean = false,
    val reactions: List<ReactionCount> = emptyList(),
    /** When a disappearing message will be removed, or null. */
    val expiresAtMs: Long? = null,
    /** Groups: who sent it (null for 1:1 chats and for your own messages). */
    val sender: MessageSender? = null,
    /** Groups: a service row ("X joined") instead of a message; [text] is empty. */
    val event: GroupEvent? = null,
    /** Photo, GIF, video, voice or file; [text] is then its caption (may be empty). Null for text, service rows and deleted messages. */
    val media: SecuredMedia? = null,
    /**
     * Groups: one of the earlier messages the group sent when you joined. Shown like any other message, but never
     * notifies and never counts as unread (it was already read in the engine).
     */
    val history: Boolean = false,
    /** Groups: each `@name` in [text] that names a member -> that member's [GroupMember.memberId] (members known on this phone). */
    val mentions: Map<String, Long> = emptyMap(),
    /**
     * Groups: someone else's message that mentions you or replies to one of your messages. It notifies even in a muted
     * group, as in SimpleX and Telegram; the UI may highlight it.
     */
    val mentionsMe: Boolean = false,
    /** Received and not yet read when this copy was made (the core's rcvNew, not history): the chat opens at the first one, under "Unread messages". */
    val unread: Boolean = false,
    /**
     * The text as the core's markdown parser read it, or null when it has no formatting (show [text] as it is).
     * For captions too. Never set for deleted messages or service rows.
     */
    val formatted: FormattedText? = null,
    /**
     * Groups: a member's report about another message, shown only to moderators and up. [text] is the reporter's comment
     * (may be empty); [replyTo] quotes the reported message.
     */
    val report: ReportReason? = null,
    /** Groups: the sender is blocked (by you, or by an admin for everyone). The UI shows a collapsed row, not the text. */
    val blockedSender: Boolean = false,
) {
    /**
     * The text as it shows: [formatted]'s text (markers removed, link titles shown) when there is one, else [text].
     * Use it for previews, quotes, copy and the edit strip; send and compare edits with [text] (the markdown source).
     */
    val displayText: String get() = formatted?.text ?: text

    /** Ids and status only: text and quotes are user content and must never reach a log. */
    override fun toString() = "SecuredMessage($chatId/$messageId, $status${media?.let { ", $it" } ?: ""})"
}

/**
 * [mediaKind]: the quoted message carries media (the UI shows "Photo"... when [text] is empty). [blockedSender]: groups,
 * the quoted message is a blocked member's ([SecuredMessage.blockedSender]); [text] is then empty and [mediaKind] null,
 * and the UI shows the wording of a blocked member's row, never their content. A report's quote (moderators only) is
 * never marked: it shows the reported message as evidence.
 */
data class QuotePreview @JvmOverloads constructor(
    val messageId: Long?,
    val text: String,
    val outgoing: Boolean,
    val mediaKind: MediaKind? = null,
    val blockedSender: Boolean = false,
)

data class ReactionCount(val emoji: String, val count: Int, val mine: Boolean)

/** Honest delivery states. There is no "read" state: the protocol has no read receipts. */
enum class MessageStatus { SENDING, SENT_TO_SERVER, DELIVERED, FAILED, RECEIVED }

/** At most one of [beforeId], [afterId], [aroundId] is set. [search] filters by text within the chat. */
data class MessagePage(
    val count: Int,
    val beforeId: Long? = null,
    val afterId: Long? = null,
    val aroundId: Long? = null,
    val search: String? = null,
)

sealed class ItemAction {
    data class Edit(val newText: String) : ItemAction()
    object DeleteForMe : ItemAction()
    object DeleteForEveryone : ItemAction()
    /** [emoji] must be one of [SECURED_REACTIONS]. A user can have at most 3 reactions on one message. */
    data class React(val emoji: String, val add: Boolean) : ItemAction()
    data class ForwardTo(val toChatId: Long) : ItemAction()
}

sealed class ChatAction {
    data class SetPinned(val pinned: Boolean) : ChatAction()
    /** Muting a group still lets messages that mention you notify ([SecuredMessage.mentionsMe]). */
    data class SetMuted(val muted: Boolean) : ChatAction()
    /** Local only. */
    data class SetArchived(val archived: Boolean) : ChatAction()
    object ClearHistory : ChatAction()
    data class Delete(val notifyContact: Boolean) : ChatAction()
    /** Null turns disappearing messages off. */
    data class SetDisappearing(val ttlSeconds: Int?) : ChatAction()
}

/** The only reactions the SimpleX protocol accepts. The heart is U+2764 without a variation selector. */
val SECURED_REACTIONS: List<String> = listOf("👍", "👎", "😀", "😂", "😢", "❤", "🚀", "✅")

/**
 * Saved Messages: the user's own notes (SimpleX's local note folder). Text only, stored on this phone, never sent
 * to any relay. Works with [SecuredEngine.messages], [SecuredEngine.sendMessage] and [ItemAction] Edit, Delete and
 * ForwardTo (both ways); not with reactions, replies, disappearing messages, verification or mute. Its messages are
 * outgoing with status [MessageStatus.DELIVERED]; the UI shows no ticks for them. [ChatAction.ClearHistory] clears all notes (the row stays); Delete, pin and the rest fail with NOT_ALLOWED.
 * [ChatSummary.displayName] is empty; the UI shows its own localized name.
 */
const val SAVED_MESSAGES_CHAT_ID: Long = -1L

/** [id]: the engine's handle for a one-time invite (0 for group links); never shown. toString leaves the link out. */
data class SecuredInvite @JvmOverloads constructor(val link: String, val id: Long = 0L) {
    override fun toString() = "SecuredInvite(id=$id)"
}

sealed class LinkCheck {
    object Approved : LinkCheck()
    data class UnapprovedRelay(val host: String) : LinkCheck()
    object Malformed : LinkCheck()
    /** A group link locked with a password, on our own host: [SecuredEngine.connect] with the password opens it. */
    object NeedsPassword : LinkCheck()
}
