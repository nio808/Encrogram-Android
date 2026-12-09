package app.encrogram.core.internal

import app.encrogram.core.api.GroupProtection
import app.encrogram.core.api.MediaFailure
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.lock.LockMessages
import app.encrogram.core.names.NamesClient

/**
 * Turns engine errors into readable [SecuredError]s. Messages are fixed English sentences plus, at most, the
 * engine's error type tags (e.g. "errorStore.duplicateName"): never message text, names, links or keys.
 */
internal object ErrorMapper {

    const val NOT_RUNNING = "Secured isn't running yet."
    const val NO_PROFILE = "Create your Secured profile first."
    const val NETWORK = "Can't reach the Secured server. Check your internet connection and try again."
    const val LINK_USED = "This invite link was already used or has expired. Ask for a new one."
    const val LINK_INVALID = "This isn't a valid Secured invite link."
    /** A short link whose key is cut off ([LinkChecker.hasDamagedKey]), or link data its key can't open (H4). */
    const val LINK_DAMAGED = "This link is damaged or incomplete. Ask for a new one."
    const val CHAT_GONE = "This chat is no longer available."
    const val MESSAGE_GONE = "This message is no longer available."
    const val TOO_LONG = "The message is too long."
    const val CANT_EDIT = "This message can't be edited. Only your own messages can be edited, within 24 hours of sending."
    const val CANT_DELETE_FOR_EVERYONE = "This message can't be deleted for everyone. Only your own messages can be, within a day of sending."
    const val CANT_REACT = "This reaction can't be used here."
    const val CANT_REPLY = "This message can't be replied to."
    const val STORAGE = "Secured storage couldn't be written. Try again."
    const val OWN_LINK = "This is your own invite link. Notes to yourself go in Saved Messages."
    const val NOT_IN_SAVED = "This isn't available in Saved Messages."

    // ---- groups ----
    const val GROUP_ROLE = "Your role in this group doesn't allow this."
    const val NOT_JOINED = "Join the group first."
    const val NOT_A_MEMBER = "You're no longer a member of this group."
    const val GROUP_CONNECTING = "This group is still connecting. Try again in a moment."
    const val ONLY_ADMINS_POST = "Only admins can post here."
    const val ONLY_ADMINS_ADD = "Only admins can add people."
    const val CANT_MODERATE = "Only admins and moderators can delete other members' messages, and never those of someone with a higher role."
    const val CONTACTS_ONLY = "This is only available in a chat with a contact."
    const val NOT_A_CONTACT = "Only your connected Secured contacts can be added."
    const val ALREADY_MEMBER = "This person is already in the group."
    const val INVITATION_GONE = "This invitation is no longer available."
    const val MEMBER_GONE = "This member is no longer in the group."
    const val ALREADY_LEFT = "You already left this group."
    const val ALREADY_JOINED = "You already joined this group."
    const val DECLINE_INSTEAD = "You haven't joined this group. Decline the invitation instead."

    // ---- roles, removal and group links (G3) ----
    const val ONLY_ADMINS_ROLES = "Only admins can change roles."
    const val ONLY_OWNERS_OWNERS = "Only owners can make someone an owner or change an owner's role."
    const val OWN_ROLE = "You can't change your own role."
    const val ONLY_ADMINS_REMOVE = "Only admins can remove people."
    const val ONLY_OWNERS_REMOVE_OWNERS = "Only owners can remove an owner."
    const val REMOVE_SELF = "You can't remove yourself. Leave the group instead."
    const val MEMBER_PENDING = "This person is still waiting to be approved."
    const val ONLY_ADMINS_LINK = "Only admins can manage the group's link."
    const val GROUP_LINK_ELSEWHERE = "The group link wasn't made on Encrogram's server, so it was removed. Try again."
    const val OWN_GROUP_LINK = "This is your group's link."
    const val ALREADY_IN_GROUP = "You're already in this group."
    const val ALREADY_JOINING = "You're already joining this group. It appears in your chats once it connects."
    const val UNSUPPORTED_GROUP_LINK = "This link is for a kind of channel Encrogram doesn't support."
    const val ONLY_OWNERS_PHOTO = "Only the group's owner can change its photo."
    const val ONLY_OWNERS_TIMER = "Only the group's owner can change disappearing messages."

    // ---- locks on the screen and group passwords (research/locks-and-duress.md) ----
    /**
     * Content behind the passcode, or behind a group's "password to open" not typed in this session (Kind LOCKED,
     * [ReadGate]). A lock on the screen: never worded as encryption.
     */
    const val LOCKED = "Locked. Enter the password to open it."
    /** An admin asks for the group's link while its "password to join" is on ([GroupRules.linkRefusal]). */
    const val ONLY_OWNER_LINK_PASSWORD = "Only the owner can share this group's link while it has a password."
    /**
     * An owner whose phone doesn't keep the group's locked link asks for the link: a plain one would get round the
     * password ([GroupRules.linkRefusal]). One sentence true for every way there: another owner set the password, this
     * phone was restored, or its own change stopped after the bit went on (review rk3, finding 7). Setting the password
     * to join again works from each of them and makes a new link.
     */
    const val JOIN_LINK_NOT_KEPT =
        "This group's link has a password that isn't kept on this phone. Set the password to join again to get a new link."
    /**
     * The lock can't say right now whether this phone keeps the group's locked link (its file loading, unreadable, or
     * being erased: [app.encrogram.core.api.LockAccess.joinLink] throws). "Not known" is never "none", so no link is
     * handed out, made, deleted or replaced until it can (review rk4, finding 1).
     */
    const val JOIN_LINK_UNKNOWN = "Secured can't read this group's link right now. Try again in a moment."
    const val ONLY_OWNERS_PASSWORD = "Only the group's owner can change its password."
    const val GROUP_PASSWORD_SHORT = "Use at least ${GroupProtection.MIN_PASSWORD_LENGTH} characters."
    const val GROUP_PASSWORD_LONG = "Use at most ${GroupProtection.MAX_PASSWORD_LENGTH} characters."
    /** A password that isn't valid text (a broken character from a keyboard): it can't be turned into bytes the same way twice. */
    const val GROUP_PASSWORD_UNUSABLE = "This password has a character that can't be used. Try another."
    /** "Password to open" while its carrier is switched off ([GroupLock.CARRIER_ENABLED]). */
    const val OPEN_PASSWORD_UNAVAILABLE = "A password to open groups isn't available in this version."
    /** `connect(link)` given a locked group link ([app.encrogram.core.api.LinkCheck.NeedsPassword]): it fails closed. */
    const val LINK_NEEDS_PASSWORD = "This link needs a password."
    /**
     * The owner changes the "password to join" while the group's password settings can't be read: writing them again
     * would turn the "password to open" off for everyone, so that one is set again first.
     */
    const val GROUP_LOCK_DAMAGED = "This group's password to open can't be read. Set it again first."
    /** The group's link is asked for while the owner's "password to join" change replaces it. */
    const val GROUP_LINK_CHANGING = "The group's link is being changed. Try again in a moment."
    /**
     * A group password typed while the lock can't take it (its file still loading, being erased, or not writable): it
     * wasn't checked. Kind LOCKED: the content stays behind the lock, never opened by a failure.
     */
    const val LOCK_NOT_READY = "Secured's lock isn't ready on this phone, so the password wasn't checked. Try again."

    fun locked(): SecuredError = SecuredError(Kind.LOCKED, LOCKED)

    fun needsPassword(): SecuredError = SecuredError(Kind.INVALID_LINK, LINK_NEEDS_PASSWORD)

    /** The lock couldn't take a typed group password ([LOCK_NOT_READY]): nothing was checked, nothing opened. */
    fun lockUnavailable(): SecuredError = SecuredError(Kind.LOCKED, LOCK_NOT_READY)

    /** A group's locked link couldn't be kept or forgotten in the lock's file. */
    fun lockNotSaved(): SecuredError = SecuredError(Kind.STORAGE, LockMessages.NOT_SAVED)

    // ---- member block and reports (product v1, P11) ----
    const val BLOCK_SELF = "You can't block yourself."
    /** The core's own rule for "block for me" (CECantBlockMemberForSelf, Commands.hs:2041): moderators block for everyone. */
    const val BLOCK_FOR_ME_MODERATORS = "Admins and moderators can't hide a member just for themselves. Block them for everyone instead."
    const val ONLY_MODERATORS_BLOCK = "Only admins and moderators can block a member for everyone, and never someone with a higher role."
    const val REPORT_GROUPS_ONLY = "Only messages in groups can be reported."
    const val REPORT_OWN = "You can't report your own message."
    const val REPORT_CANT = "This message can't be reported."
    const val REPORT_COMMENT_LENGTH = "Report comments can be up to ${InputRules.MAX_REPORT_COMMENT_CHARS} characters."
    const val REPORT_COMMENT_TOO_LONG = "This comment is too long for this message. Shorten it."
    /** "no admins support this message" (Internal.hs:1825): no current moderator, admin or owner can receive it. */
    const val REPORT_NO_RECIPIENTS = "This group has no admins or moderators who can receive reports right now."
    const val CANT_FORWARD = "This message can't be forwarded."

    // ---- personal link and contact requests (product v1, P14b) ----
    const val MY_LINK_EXISTS = "You already have a personal link. Delete it first to make a new one."
    /** The core made the link on a server we don't run: deleted at once, never handed out. */
    const val MY_LINK_ELSEWHERE = "Your personal link wasn't made on Encrogram's server, so it was deleted. Try again."
    /** The stored link isn't on our relay (not one this app made): never handed out. */
    const val MY_LINK_NOT_OURS = "Your personal link isn't on Encrogram's server, so it can't be shared. Delete it and make a new one."
    /** The link was set to accept people automatically and couldn't be switched back: never handed out like that. */
    const val MY_LINK_AUTO_ACCEPT = "Your personal link couldn't be set to wait for your approval. Check your internet connection and try again."
    const val REQUEST_GONE = "This request is no longer available."
    /**
     * Accepting failed on the private-routing proxy: with smp-proxy=unknown only a queue on a relay not in our list is
     * reached through a proxy (Commands.NETWORK_CONFIG), and our relays don't forward to others.
     */
    const val REQUEST_FOREIGN = "This person uses a server Encrogram doesn't use, so their request can't be accepted."
    /** Our request to someone's personal link is still waiting: not sent again (the core would repeat it). */
    const val REQUEST_SENT = "You already sent a request to this person. They appear in your chats once they accept."

    /** A failure of the personal link's commands: one already there is NOT_ALLOWED, the rest as any command. */
    fun fromMyLink(e: CoreError): SecuredError =
        if (e.type == "errorStore" && e.detail == "duplicateContactLink") notAllowed(MY_LINK_EXISTS) else fromCore(e, Op.OTHER)

    fun requestGone(): SecuredError = SecuredError(Kind.ENGINE, REQUEST_GONE)

    /** A failure to accept or reject a request ([REQUEST_GONE], [REQUEST_FOREIGN]), else as any command. */
    fun fromRequest(e: CoreError): SecuredError = when {
        e.type == "errorStore" && e.detail in REQUEST_GONE_ERRORS -> requestGone()
        e.type == "errorAgent" && (e.detail == "PROXY" || (e.detail == "SMP" && e.subDetail == "PROXY")) ->
            SecuredError(Kind.UNAPPROVED_RELAY, REQUEST_FOREIGN)
        else -> fromCore(e, Op.OTHER)
    }

    /** StoreError tags of a request (or its contact) that is gone (Store/Shared.hs:96, SEContactNotFound). */
    private val REQUEST_GONE_ERRORS = setOf("contactRequestNotFound", "contactNotFound")

    // ---- "Delete Secured profile" (product v1, P11) ----
    /** The server copy couldn't be deleted: nothing else was deleted either. */
    const val DELETE_SERVER_COPY_FAILED =
        "Couldn't delete your account's saved data from Encrogram's server, so your profile wasn't deleted. Check your internet connection and try again."

    // ---- the database key lost, and "Reset Secured" (b3) ----
    const val KEY_LOST = "Secured's key on this phone can't be read, so its data can't be opened. If restarting the phone doesn't help, " +
        "reset Secured to start again. If you saved your 12 words, they bring your account back."
    /** The Keystore failed for a few seconds at start ([DbKeyStore.KEYSTORE_BUSY]): the key is still there, so never the reset offer. */
    const val KEYSTORE_BUSY = "Secured couldn't unlock its storage just now. Try again in a moment."

    /** [KEYSTORE_BUSY] for a step that changed nothing and can be tried again (Delete, turning off backup: D5). */
    fun keystoreBusy(): SecuredError = SecuredError(Kind.ENGINE, KEYSTORE_BUSY)
    const val RESET_INCOMPLETE = "Some Secured files couldn't be deleted. Try the reset again."
    const val RESET_RUNNING = "Secured is already being reset."

    /** The passphrase that opens the existing databases is gone or can't be decrypted ([DbKeyStore] key_missing / key_unreadable). */
    fun keyLost(): SecuredError = SecuredError(Kind.KEY_LOST, KEY_LOST)

    // ---- relays we don't run (b1) ----
    const val FOREIGN_RELAY_CONTACT = "This contact uses a server Encrogram doesn't use, so messages to them are paused."
    const val FOREIGN_RELAY_GROUP = "Someone in this group uses a server Encrogram doesn't use, so sending here is paused until an admin removes them."
    const val FOREIGN_RELAY_ADD = "This contact uses a server Encrogram doesn't use, so they can't be added to a group."
    const val FOREIGN_RELAY_JOIN = "The person who invited you uses a server Encrogram doesn't use, so you can't join this group."
    const val FOREIGN_RELAY_PROFILE = "A contact of yours uses a server Encrogram doesn't use, so profile changes are paused until they're back on Encrogram's server or you delete them."

    /** A send to a contact or group with a queue on a relay we don't run ([ForeignRelays]). [message] is one of the sentences above. */
    fun foreignRelay(message: String): SecuredError = SecuredError(Kind.UNAPPROVED_RELAY, message)

    /** Some of the people could not be added; the others were. Counts only, never names. */
    fun addFailed(failed: Int, total: Int): SecuredError =
        SecuredError(Kind.ENGINE, if (failed == total) "No one could be added. Try again." else "$failed of $total people couldn't be added. Try again for them.")

    enum class Op { START, PROFILE, INVITE, CONNECT, SEND, LOAD, READ, EDIT, DELETE, REACT, FORWARD, CHAT, VERIFY, OTHER }

    /**
     * "Delete Secured profile" stopped before deleting anything else: the personal link couldn't be proven gone from our
     * relay ([DeleteLinkStep]). The screen offers "Try again" and "Delete anyway".
     */
    const val LINK_NOT_CONFIRMED =
        "Couldn't confirm that your personal link was removed from Encrogram's server, so your profile wasn't deleted. " +
            "Connect to the internet and try again."

    /** A Delete the user finished with "Delete anyway" while the personal link wasn't proven gone ([Stayed]). */
    const val MY_LINK_STAYED = "Removed from this phone, but your personal link may still be on Encrogram's server."

    /** The same, after a backup copy's own note ([Stayed]): the second sentence. */
    const val MY_LINK_ALSO_STAYED = "Your personal link may also still be on Encrogram's server."

    fun linkNotConfirmed(): SecuredError = SecuredError(Kind.LINK_NOT_CONFIRMED, LINK_NOT_CONFIRMED)

    /** B7: "Keep messages" takes a number of days from one up, or "forever". */
    const val RETENTION_RANGE = "Choose how long to keep messages: a number of days, or forever."

    /** A refusal by our own rules or the protocol's (time limits, the reaction set). [message] is a fixed sentence. */
    fun notAllowed(message: String): SecuredError = SecuredError(Kind.NOT_ALLOWED, message)

    /** Malformed input from the UI (empty, too long, bad page). */
    fun invalid(message: String): SecuredError = SecuredError(Kind.UNKNOWN, message)

    // ---- display names: profile and group names (H8, InputRules.mkValidName) ----
    const val NAME_LENGTH = "Enter a name of 1 to ${InputRules.MAX_NAME_CHARS} characters."
    const val NAME_PROHIBITED = "Names can't contain these characters: . , ; / \\ # @ ' \" ` ~"
    const val NAME_START = "Names must start with a letter, number or emoji."
    const val NAME_PUNCTUATION = "Names can't have two punctuation marks in a row."
    const val NAME_EMOJI = "Names can't use emoji with skin tones or combined emoji."
    const val NAME_OTHER = "Names can't contain brackets, quotation marks or some other symbols."

    /**
     * Null when the core takes [name] (already [InputRules.cleanName]d) as it is; else why not, as a fixed sentence.
     * The core refuses any name its mkValidName would change (checkValidName). Never echoes the name.
     */
    fun nameRefusal(name: String): SecuredError? {
        val length = name.codePointCount(0, name.length)
        if (length == 0 || length > InputRules.MAX_NAME_CHARS) return invalid(NAME_LENGTH)
        return when (InputRules.nameProblem(name) ?: return null) {
            InputRules.NameProblem.PROHIBITED -> invalid(NAME_PROHIBITED)
            InputRules.NameProblem.START -> invalid(NAME_START)
            InputRules.NameProblem.PUNCTUATION -> invalid(NAME_PUNCTUATION)
            InputRules.NameProblem.EMOJI -> invalid(NAME_EMOJI)
            InputRules.NameProblem.OTHER -> invalid(NAME_OTHER)
        }
    }

    fun chatGone(): SecuredError = SecuredError(Kind.ENGINE, CHAT_GONE)

    fun messageGone(): SecuredError = SecuredError(Kind.ENGINE, MESSAGE_GONE)

    fun notRunning(state: app.encrogram.core.api.EngineState): SecuredError = when (state) {
        app.encrogram.core.api.EngineState.NEEDS_PROFILE -> SecuredError(Kind.NO_PROFILE, NO_PROFILE)
        app.encrogram.core.api.EngineState.NEEDS_PLAN -> needsPlan()
        app.encrogram.core.api.EngineState.NOT_STARTED, app.encrogram.core.api.EngineState.STARTING,
        app.encrogram.core.api.EngineState.RUNNING, app.encrogram.core.api.EngineState.FAILED ->
            SecuredError(Kind.ENGINE_NOT_RUNNING, NOT_RUNNING)
    }

    // ---- plan lock and plan limits (G3, [EngineGate], [PlanLimitRules]) ----
    // Locked (Kind NEEDS_PLAN): needsPlan, lockedRead, deleteLocked. Not in the plan (Kind PLAN_LIMIT): planNoFiles,
    // planNoGroups, planNoName, planGroupSize, planFileSize. The plan's passwords being renewed (Kind NETWORK): accessRenewing.
    /** Any relay call while Secured is locked ([app.encrogram.core.api.EngineState.NEEDS_PLAN]). */
    const val NEEDS_PLAN = "Secured needs a plan. Enter your code to send and receive."
    /**
     * A read the core only answers once it is started (a chat's messages, a message's details, a group's members): while
     * locked the core stays stopped, so these can't be read. The chat list, profile and phrase still work.
     */
    const val LOCKED_READ = "Secured is locked. Enter your code to open your chats."
    /**
     * "Delete Secured profile" while locked, with a personal link that can only be removed from our relay when Secured is
     * unlocked. Kind NEEDS_PLAN; "Delete anyway" (linkMayStay) goes on and ends with [MY_LINK_STAYED].
     */
    const val DELETE_LOCKED = "Secured is locked, so your personal link can't be removed from Encrogram's server now. " +
        "Enter your code and try again, or delete anyway: the link may stay on the server."
    const val PLAN_NO_FILES = "Your guest pass doesn't include sending files."
    const val PLAN_NO_GROUPS = "Your guest pass doesn't include creating groups."
    const val PLAN_NO_NAME = "Your plan doesn't include an @name."
    /** The plan's relay passwords couldn't be written into our server addresses (characters the core can't read). */
    const val PLAN_ACCESS_INVALID = "Secured couldn't use your plan's server access. Enter your code again."

    /**
     * F10: our relay refused a create that only our relay serves ([AuthCause.OUR_PASSWORD]) while the passwords come from the plan: they
     * were changed on our servers, and the engine has asked the plan for the new ones ([AccessRenewal]). Kind NETWORK, so
     * screens offer to try again; nothing is retried by itself.
     */
    const val ACCESS_RENEWING = "Secured is renewing its access to Encrogram's servers. Try again in a moment."

    fun accessRenewing(): SecuredError = SecuredError(Kind.NETWORK, ACCESS_RENEWING)

    /**
     * F10: an SMP AUTH. Our relay answers it to a create made with an old password, and any relay answers it when a queue
     * on the other side is gone (a used link, a deleted contact or group), so [e] alone can't tell which: the engine call
     * says what it can mean there ([AuthCause]). [fromCore] is unchanged. An upload's XFTP AUTH arrives as a file status
     * instead ([app.encrogram.core.internal.media.FileStatusMapper.uploadAccessRefused]).
     */
    fun isRelayAuth(e: CoreError): Boolean = e.type == "errorAgent" && e.detail == "SMP" && e.subDetail == "AUTH"

    fun needsPlan(): SecuredError = SecuredError(Kind.NEEDS_PLAN, NEEDS_PLAN)
    fun lockedRead(): SecuredError = SecuredError(Kind.NEEDS_PLAN, LOCKED_READ)
    fun deleteLocked(): SecuredError = SecuredError(Kind.NEEDS_PLAN, DELETE_LOCKED)
    fun planNoFiles(): SecuredError = SecuredError(Kind.PLAN_LIMIT, PLAN_NO_FILES)
    fun planNoGroups(): SecuredError = SecuredError(Kind.PLAN_LIMIT, PLAN_NO_GROUPS)
    fun planNoName(): SecuredError = SecuredError(Kind.PLAN_LIMIT, PLAN_NO_NAME)
    fun planAccessInvalid(): SecuredError = SecuredError(Kind.ENGINE, PLAN_ACCESS_INVALID)

    /** A group above the plan's size: [max] people, the plan's number (never a name). */
    fun planGroupSize(max: Int): SecuredError =
        SecuredError(Kind.PLAN_LIMIT, "Your plan includes groups of up to $max ${if (max == 1) "person" else "people"}.")

    /** A file above the plan's size cap. A cap of 0 or less means no files at all ([PLAN_NO_FILES]). */
    fun planFileSize(maxBytes: Long): SecuredError {
        if (maxBytes <= 0) return planNoFiles()
        val mib = 1024L * 1024L
        val size = if (maxBytes >= mib) "${maxBytes / mib} MB" else "${maxOf(1L, maxBytes / 1024L)} KB"
        return SecuredError(Kind.PLAN_LIMIT, "This file is too large for your plan. Your plan includes files up to $size.")
    }

    fun unapprovedRelay(host: String): SecuredError =
        SecuredError(Kind.UNAPPROVED_RELAY, "This link points to a server outside Encrogram ($host). Ask your contact for a new Encrogram invite.")

    fun invalidLink(): SecuredError = SecuredError(Kind.INVALID_LINK, LINK_INVALID)

    fun damagedLink(): SecuredError = SecuredError(Kind.INVALID_LINK, LINK_DAMAGED)

    fun ownLink(): SecuredError = SecuredError(Kind.OWN_LINK, OWN_LINK)

    /** Saved Messages (the local note folder) refuses replies, reactions, timers, mute, archive and verification. */
    fun notInSavedMessages(): SecuredError = notAllowed(NOT_IN_SAVED)

    fun engine(tag: String): SecuredError = SecuredError(Kind.ENGINE, "Secured engine error ($tag).")

    fun fromCore(e: CoreError, op: Op): SecuredError {
        when (e.type) {
            "error" -> when (e.detail) {
                "noActiveUser", "noConnectionUser" -> return SecuredError(Kind.NO_PROFILE, NO_PROFILE)
                "chatNotStarted", "chatStoreChanged" -> return SecuredError(Kind.ENGINE_NOT_RUNNING, NOT_RUNNING)
                "invalidConnReq", "unsupportedConnReq" ->
                    return if (op == Op.CONNECT) invalidLink() else engine(e.tag)
                "connReqMessageProhibited", "contactNotReady", "contactNotActive", "contactDisabled" ->
                    return SecuredError(Kind.ENGINE, "This contact isn't ready to receive messages yet.")
                "userExists", "invalidDisplayName" ->
                    return SecuredError(Kind.ENGINE, "This name can't be used. Try a different name.")
                "invalidChatItemUpdate" -> return notAllowed(CANT_EDIT)
                "invalidChatItemDelete" -> return notAllowed(CANT_DELETE_FOR_EVERYONE)
                // Group errors (ChatErrorType, Controller.hs:1465-1478).
                "groupUserRole", "groupContactRole", "groupMemberInitialRole" -> return notAllowed(GROUP_ROLE)
                "groupNotJoined" -> return notAllowed(NOT_JOINED)
                "groupMemberUserRemoved" -> return notAllowed(NOT_A_MEMBER)
                "groupMemberNotActive" -> return SecuredError(Kind.ENGINE, GROUP_CONNECTING)
                "groupMemberNotFound" -> return SecuredError(Kind.ENGINE, MEMBER_GONE)
                "groupDuplicateMember", "groupDuplicateMemberId" -> return notAllowed(ALREADY_MEMBER)
                "groupCantResendInvitation" -> return SecuredError(Kind.ENGINE, INVITATION_GONE)
                "contactIncognitoCantInvite", "groupIncognitoCantInvite" -> return notAllowed(GROUP_ROLE)
                "cantBlockMemberForSelf" -> return notAllowed(BLOCK_FOR_ME_MODERATORS)
                // throwCmdError: "reaction already added/removed", "too many reactions", "no shared item ID"; member
                // block and reports (CoreJson.COMMAND_ERROR_TAGS).
                "commandError" -> when (e.subDetail) {
                    "blockSelf" -> return notAllowed(BLOCK_SELF)
                    "blockPending" -> return notAllowed(MEMBER_PENDING)
                    "noReportRecipients" -> return notAllowed(REPORT_NO_RECIPIENTS)
                    else -> if (op == Op.REACT) return notAllowed(CANT_REACT)
                }
                // Files (ChatErrorType, Controller.hs:1479-1494). Tags only: CEFileNotApproved carries the unknown
                // servers' addresses, CEFileWrite and CEFileSize a path. fileAlreadyReceiving and fileCancel are
                // answers, not failures: the transport turns them into success before they get here.
                "fileNotApproved" -> return mediaFailure(MediaFailure.FOREIGN_SERVER)
                "fileNotFound" -> return messageGone()
                "fileSize", "fileImageSize" -> return mediaFailure(MediaFailure.TOO_LARGE)
                "fileWrite", "fileAlreadyExists" -> return SecuredError(Kind.STORAGE, STORAGE)
                "fallbackToSMPProhibited", "inlineFileProhibited" -> return mediaFailure(MediaFailure.UNSUPPORTED)
                "fileImageType" -> return SecuredError(Kind.UNSUPPORTED, MEDIA_UNSUPPORTED)
                "fileCancelled" -> return mediaFailure(MediaFailure.CANCELLED)
                "fileNotReceived" -> return notAllowed(MEDIA_NOT_READY)
            }
            "errorStore" -> when (e.detail) {
                "duplicateName" -> return SecuredError(Kind.ENGINE, "This name can't be used. Try a different name.")
                "contactNotFound", "contactNotReady" -> return chatGone()
                "chatItemNotFound" -> return messageGone()
                // A file's record is gone with its message (Store/Shared.hs:116-141).
                "fileNotFound", "rcvFileNotFound", "sndFileNotFound", "rcvFileDescrNotFound", "chatItemNotFoundByFileId" ->
                    return messageGone()
                // StoreError, Store/Shared.hs:98-112.
                "groupNotFound", "groupWithoutUser" -> return chatGone()
                "groupMemberNotFound" -> return SecuredError(Kind.ENGINE, MEMBER_GONE)
                "groupInvitationNotFound" -> return SecuredError(Kind.ENGINE, INVITATION_GONE)
                "groupAlreadyJoined" -> return notAllowed(ALREADY_JOINED)
                "groupLinkNotFound" -> return SecuredError(Kind.ENGINE, "This group has no link yet.")
                "invalidQuote" -> return notAllowed(CANT_REPLY)
                // encodeChatMessage: the whole message would be over maxEncodedMsgLength.
                "largeMsg" -> return invalid(TOO_LONG)
            }
            "errorAgent" -> return fromAgent(e, op)
        }
        return engine(e.tag)
    }

    private fun fromAgent(e: CoreError, op: Op): SecuredError {
        return when (e.detail) {
            "BROKER", "NETWORK", "PROXY" -> SecuredError(Kind.NETWORK, NETWORK)
            "SMP" -> when (e.subDetail) {
                // AUTH on a link operation: the one-time queue is gone (already used, deleted or expired).
                "AUTH", "NO_MSG", "EXPIRED" ->
                    if (op == Op.CONNECT) SecuredError(Kind.INVALID_LINK, LINK_USED) else engine(e.tag)
                "PROXY" -> SecuredError(Kind.NETWORK, NETWORK)
                "QUOTA" -> SecuredError(Kind.NETWORK, "The contact's inbox is full. Try again later.")
                else -> engine(e.tag)
            }
            "CONN" -> if (op == Op.CONNECT) SecuredError(Kind.INVALID_LINK, LINK_USED) else engine(e.tag)
            // On a link: the link's data can't be decrypted with its key (A_CRYPTO), or its hash, signature or address
            // don't match the link (A_LINK) (simplexmq Crypto/ShortLink.hs decryptLinkData, Agent.hs getConnShortLink').
            // Only a cut-off or altered link does that.
            "AGENT" -> when (e.subDetail) {
                "A_CRYPTO", "A_LINK" -> if (op == Op.CONNECT) damagedLink() else engine(e.tag)
                else -> engine(e.tag)
            }
            else -> engine(e.tag)
        }
    }

    /**
     * The verdict of `/_connect plan` before connecting (ConnectPlan.verdict). Our own invite or address: [ownLink]
     * (the core itself would go ahead and connect us to ourselves: connectionPlanProceed is True for ownLink,
     * Controller.hs:1163-1182). Group links (GroupLinkPlan, Controller.hs:1127-1134): our own group's link (the core
     * would also proceed), a group we're in or still joining, and relay channels (noRelays, updateRequired) are refused
     * here, since groups are joined with `/_connect`, which doesn't refuse them itself. Else null: a 1:1 `/connect`
     * decides as before (it refuses known and connecting links with its own `connectionPlan` reply).
     *
     * A group plan never uses [Kind.OWN_LINK]: that kind means "notes to yourself go to Saved Messages".
     */
    fun planRefusal(planTag: String): SecuredError? = when (planTag) {
        "invitationLink.ownLink", "contactAddress.ownLink" -> ownLink()
        "groupLink.ownLink" -> SecuredError(Kind.INVALID_LINK, OWN_GROUP_LINK)
        "groupLink.known" -> SecuredError(Kind.INVALID_LINK, ALREADY_IN_GROUP)
        // A join already sent and not answered yet (Prohibit: the group row exists; ConfirmReconnect: only our
        // request does). Never sent twice: the admin's core would add us twice (Subscriber.hs:1607, review #3).
        "groupLink.connectingProhibit", "groupLink.connectingConfirmReconnect" -> SecuredError(Kind.INVALID_LINK, ALREADY_JOINING)
        "groupLink.noRelays", "groupLink.updateRequired" -> notAllowed(UNSUPPORTED_GROUP_LINK)
        // Our request to this personal link is still waiting (CAPConnectingConfirmReconnect, Controller.hs:1191-1197).
        // The core would send it again (connectionPlanProceed, :1245), and a quietly rejected request would come back
        // as a new one each time: sent once only (P14b).
        "contactAddress.connectingConfirmReconnect" -> SecuredError(Kind.INVALID_LINK, REQUEST_SENT)
        else -> null
    }

    // ---- 12-word backup ------------------------------------------------------------------------------------------

    const val WRONG_PHRASE = "These aren't 12 valid recovery words. Check each word and their order."
    const val NO_BACKUP = "No Secured account was found for this recovery phrase."
    const val NEEDS_UNLOCK = "Unlock your phone to see the 12 words."
    const val BACKUP_NETWORK = "Couldn't connect. Check your internet connection and try again."
    const val BACKUP_BUSY = "Encrogram is busy right now. Try again in a few minutes."
    const val BACKUP_TOO_LARGE = "Your Secured account has grown too large for its recovery phrase (over 20 MB)."
    const val BACKUP_DAMAGED = "This account's saved data is damaged and can't be restored."
    const val BACKUP_ROLLBACK = "Only an older state of this account was available, so it was refused. Try again later."
    const val BACKUP_NEWER_APP = "This account was saved by a newer version of Encrogram. Update the app and try again."
    const val BACKUP_NOT_CONFIGURED = "Recovery phrases aren't available in this version."
    const val BACKUP_OFF = "No recovery phrase is saved on this phone."
    const val NO_SCREEN_LOCK = "Set a screen lock on this phone first: the 12 words are kept behind it."
    const val KEYSTORE = "This phone's secure key storage isn't working, so a recovery phrase can't be used."
    const val PHRASE_INVALIDATED = "Your recovery phrase can't be shown because the phone's screen lock changed. Remove it and save a new one."
    const val PROFILE_EXISTS = "A Secured profile already exists on this phone."
    const val BACKUP_FAILED = "Something went wrong. Try again."
    const val RESTORE_FAILED = "Your account couldn't be restored. Try again."
    const val OTHER_PHONE = "Your account was restored on another phone that uses this recovery phrase."
    const val BACKUP_RUNNING = "Please wait a moment and try again."
    const val BACKUP_SERVER_ODD = "Something went wrong. Encrogram will try again later."
    /** "Turn off" removed everything on this phone, but the server delete failed and is queued for later. */
    const val SERVER_COPY_NOT_DELETED =
        "Removed from this phone. Encrogram will finish removing your account's saved data later."
    /** "Turn off" removed everything on this phone, but the key that names the server copy was unreadable. */
    const val SERVER_COPY_UNREACHABLE =
        "Removed from this phone, but this phone's secure key storage failed, so your old recovery phrase can still restore " +
            "this account for up to 400 days. Keep it safe or destroy it."
    /** "Turn off" removed everything on this phone, but the server copy isn't provably this phone's, so it was kept (R6.3). */
    /** "Delete Secured profile": an older copy was queued for deletion, but this build has no backup server to ask. */
    const val OLD_COPY_STAYED =
        "Removed from this phone, but an older copy of your account's saved data may still be on Encrogram's server."
    const val SERVER_COPY_KEPT =
        "Removed from this phone. Your account stays saved for the other phone that uses this recovery phrase, " +
            "so anyone with the phrase can still restore it."
    /** "Turn off" stopped: the server delete failed and couldn't be queued, so nothing was changed. */
    const val SERVER_COPY_KEEP_ON =
        "Couldn't remove your recovery phrase. Check your internet connection and try again."

    fun wrongPhrase(): SecuredError = SecuredError(Kind.WRONG_PHRASE, WRONG_PHRASE)

    fun noBackup(): SecuredError = SecuredError(Kind.NO_BACKUP, NO_BACKUP)

    fun needsUnlock(): SecuredError = SecuredError(Kind.NEEDS_UNLOCK, NEEDS_UNLOCK)

    /** The backup server's answer: [failure] is BackupClient.Failure's name, [code] the HTTP status (0: none). */
    fun backupHttp(failure: String, code: Int): SecuredError = when (failure) {
        "NETWORK" -> SecuredError(Kind.NETWORK, BACKUP_NETWORK)
        "NOT_FOUND" -> noBackup()
        "BUSY" -> SecuredError(Kind.NETWORK, BACKUP_BUSY)
        "TOO_LARGE" -> SecuredError(Kind.ENGINE, BACKUP_TOO_LARGE)
        else -> SecuredError(Kind.NETWORK, if (code > 0) "The backup server had a problem (error $code). Try again later." else BACKUP_NETWORK)
    }

    /**
     * The fixed error codes kept in the backup's state file (BackupStore.Meta.error), as readable text for
     * BackupState.lastError. Codes are ours only ("http:503", "network", ...), never engine text.
     */
    fun backupErrorText(code: String?): String? {
        if (code == null) return null
        val parts = code.split(':')
        val status = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return when (parts[0]) {
            "network" -> BACKUP_NETWORK
            "busy" -> BACKUP_BUSY
            "too_large" -> BACKUP_TOO_LARGE
            "server" -> if (status > 0) "The backup server had a problem (error $status). Try again later." else BACKUP_NETWORK
            "keystore" -> KEYSTORE
            "not_running" -> NOT_RUNNING
            "other_phone" -> OTHER_PHONE
            "no_tag" -> BACKUP_SERVER_ODD
            "storage" -> STORAGE
            else -> BACKUP_FAILED
        }
    }

    // ---- @names (route A) ------------------------------------------------------------------------------------------

    const val NAMES_OFF = "@names aren't available in this version."
    const val NAME_INVALID = "That isn't a valid @name."
    const val NAME_RECORD_INVALID = "This @name's record isn't valid."
    const val NAMES_NETWORK = "Couldn't look up this @name. Check your internet connection and try again."
    const val NAMES_BUSY = "Too many @name lookups right now. Try again in a minute."

    /** This build has no names host or suffix. */
    fun namesOff(): SecuredError = notAllowed(NAMES_OFF)

    /** What was typed isn't a label ([app.encrogram.core.api.SecuredNames.label]). */
    fun nameInvalid(): SecuredError = SecuredError(Kind.INVALID_LINK, NAME_INVALID)

    /** A record that breaks the rules ([app.encrogram.core.names.NameRules.check]): fail closed. */
    fun nameRecordInvalid(): SecuredError = SecuredError(Kind.INVALID_LINK, NAME_RECORD_INVALID)

    /**
     * The names host's answer ([NamesClient.Failure], [code] the HTTP status or 0): no answer,
     * busy and server errors are NETWORK; a body over the cap or one that isn't a record is a record that breaks the rules.
     */
    fun namesFailure(failure: NamesClient.Failure, code: Int): SecuredError = when (failure) {
        NamesClient.Failure.NETWORK -> SecuredError(Kind.NETWORK, NAMES_NETWORK)
        NamesClient.Failure.BUSY -> SecuredError(Kind.NETWORK, NAMES_BUSY)
        NamesClient.Failure.SERVER ->
            SecuredError(Kind.NETWORK, if (code > 0) "Encrogram's @name server had a problem (error $code). Try again later." else NAMES_NETWORK)
        NamesClient.Failure.TOO_LARGE, NamesClient.Failure.BAD_RECORD -> nameRecordInvalid()
    }

    // ---- media (docs/media-plan.md §4.6) -------------------------------------------------------------------------

    const val MEDIA_TOO_LARGE = "This file is too large. Secured files can be up to 100 MB."
    const val MEDIA_UNSUPPORTED = "This can't be sent as a photo or video. Send it as a file instead."
    const val MEDIA_FOREIGN = "This file is stored on a server outside Encrogram, so it wasn't downloaded."
    const val MEDIA_CHECK_FAILED = "This file couldn't be checked, so it wasn't downloaded. Ask the sender to send it again."
    const val MEDIA_EXPIRED = "This file is no longer on the server (files are kept 48 hours). Ask the sender to send it again."
    const val MEDIA_SERVER_FULL = "The Secured file server is full right now. Try again later."
    const val MEDIA_NOT_READY = "This file hasn't been downloaded yet."
    const val MEDIA_NOT_ON_DEVICE = "This file isn't on this phone."
    /** readMediaBytes over the 16 MB memory limit: the UI opens it with openMediaForPlayback instead. */
    const val MEDIA_TOO_LARGE_TO_OPEN = "This file is too large to open this way."
    const val MEDIA_STORAGE_FULL = "There isn't enough free space on this phone."
    const val VOICE_TOO_LONG = "This voice message is too long. Voice messages can be up to 5 minutes."
    const val VOICE_UNREADABLE = "This recording couldn't be used. Record it again."
    const val MEDIA_CAPTION_TOO_LONG = "Captions can be up to 1024 characters."
    const val MEDIA_PREPARED_GONE = "This attachment is no longer available. Pick it again."
    const val MEDIA_NOT_IN_SAVED = "Photos and files can't be added to Saved Messages in this version."
    const val MEDIA_NONE = "This message has no file."
    /** A forward of a message whose file retention or "clear media" removed (the core would refuse the whole forward). */
    const val MEDIA_GONE_FORWARD = "This file is no longer on this phone."
    /** "Clear media" when Saved Messages' files couldn't be listed: nothing was removed. */
    const val MEDIA_CLEAR_FAILED = "Media couldn't be cleared right now. Try again."
    /** An incoming file offered outside our file server (smp, inline), or a core refusal of such a transfer. */
    const val MEDIA_TRANSFER_REFUSED = "Encrogram moves files only through its own file server, so this transfer was refused."
    const val MEDIA_CANCELLED = "This file transfer was cancelled."
    const val MEDIA_SEND_FAILED = "This file couldn't be sent. Try sending it again."
    const val MEDIA_RECEIVE_FAILED = "This file couldn't be downloaded."
    const val MEDIA_DAMAGED = "This file arrived damaged. Ask the sender to send it again."
    const val MEDIA_OPEN_FAILED = "This file couldn't be opened."
    const val MEDIA_UNREADABLE = "This file couldn't be read. Pick it again."
    /** The picked photo or file has no bytes at all (H7). */
    const val MEDIA_EMPTY = "This file is empty."
    const val MEDIA_TOO_LARGE_TO_PREPARE = "This file is too large for this phone to prepare. Try sending it as a file."
    const val MEDIA_REPLY_TOO_LONG = "This caption is too long for a reply. Shorten it, or send it without the quote."

    /** Why a file can't move or open, as a readable error. Fixed sentences only. */
    fun mediaFailure(f: MediaFailure): SecuredError = when (f) {
        MediaFailure.EXPIRED -> SecuredError(Kind.ENGINE, MEDIA_EXPIRED)
        MediaFailure.SERVER_FULL -> SecuredError(Kind.NETWORK, MEDIA_SERVER_FULL)
        MediaFailure.FOREIGN_SERVER -> SecuredError(Kind.UNAPPROVED_RELAY, MEDIA_FOREIGN)
        MediaFailure.TOO_LARGE -> SecuredError(Kind.TOO_LARGE, MEDIA_TOO_LARGE)
        MediaFailure.CHECK_FAILED -> notAllowed(MEDIA_CHECK_FAILED)
        MediaFailure.CANCELLED -> notAllowed(MEDIA_CANCELLED)
        MediaFailure.SEND_FAILED -> SecuredError(Kind.ENGINE, MEDIA_SEND_FAILED)
        MediaFailure.RECEIVE_FAILED -> SecuredError(Kind.ENGINE, MEDIA_RECEIVE_FAILED)
        MediaFailure.DAMAGED -> SecuredError(Kind.ENGINE, MEDIA_DAMAGED)
        MediaFailure.UNSUPPORTED -> SecuredError(Kind.UNSUPPORTED, MEDIA_TRANSFER_REFUSED)
        MediaFailure.NOT_ON_DEVICE -> SecuredError(Kind.ENGINE, MEDIA_NOT_ON_DEVICE)
    }

    /** A `connectionPlan` reply means the engine refused to proceed with this link. */
    fun fromConnectionPlan(planTag: String): SecuredError = when (planTag) {
        "invitationLink.ownLink", "contactAddress.ownLink" -> ownLink()
        "invitationLink.connecting", "contactAddress.connectingProhibit" ->
            SecuredError(Kind.INVALID_LINK, "You're already connecting with this contact.")
        "invitationLink.known", "contactAddress.known", "contactAddress.contactViaAddress" ->
            SecuredError(Kind.INVALID_LINK, "You're already connected with this contact.")
        else -> planRefusal(planTag) ?: SecuredError(Kind.INVALID_LINK, LINK_INVALID)
    }
}
