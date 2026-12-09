package app.encrogram.core.internal

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.encrogram.core.background.BackgroundState
import app.encrogram.core.background.SecuredBackground
import app.encrogram.core.background.SecuredNotifier
import app.encrogram.core.api.BackupInfo
import app.encrogram.core.api.BackupState
import app.encrogram.core.api.ChatAction
import app.encrogram.core.api.ChatKind
import app.encrogram.core.api.ChatSummary
import app.encrogram.core.api.ContactRequest
import app.encrogram.core.api.EngineState
import app.encrogram.core.api.GroupMember
import app.encrogram.core.api.GroupProtection
import app.encrogram.core.api.ItemAction
import app.encrogram.core.api.LockAccess
import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.LinkCheck
import app.encrogram.core.api.MediaInput
import app.encrogram.core.api.MediaPlayback
import app.encrogram.core.api.MediaStorage
import app.encrogram.core.api.MemberDelivery
import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MemberStatus
import app.encrogram.core.api.MessageInfo
import app.encrogram.core.api.MessagePage
import app.encrogram.core.api.MessageStatus
import app.encrogram.core.api.MyName
import app.encrogram.core.api.NameLookup
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.PreparedMedia
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.ReportReason
import app.encrogram.core.api.SAVED_MESSAGES_CHAT_ID
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredEngine
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredInvite
import app.encrogram.core.api.SecuredListener
import app.encrogram.core.api.SecuredMentions
import app.encrogram.core.api.SecuredMessage
import app.encrogram.core.api.SecuredNames
import app.encrogram.core.api.SecuredProfile
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.api.SecuredWipes
import app.encrogram.core.api.VoiceRecording
import app.encrogram.core.api.WipeState
import app.encrogram.core.api.isGroupChatId
import app.encrogram.core.backup.BackupClient
import app.encrogram.core.backup.BackupSecrets
import app.encrogram.core.backup.BackupServer
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.backup.Bip39
import app.encrogram.core.backup.Envelope
import app.encrogram.core.backup.KeyVault
import app.encrogram.core.backup.Kdf
import app.encrogram.core.backup.OwedEraseBackground
import app.encrogram.core.backup.OwedEraseSender
import app.encrogram.core.backup.RepairKey
import app.encrogram.core.backup.RestoreRepair
import app.encrogram.core.internal.EngineGate.Needs
import app.encrogram.core.internal.ErrorMapper.Op
import app.encrogram.core.internal.InputRules.MAX_PAGE
import app.encrogram.core.internal.SecuredLog.Ev
import app.encrogram.core.internal.media.CtrlGate
import app.encrogram.core.internal.media.MediaCoordinator
import app.encrogram.core.internal.media.MediaHost
import app.encrogram.core.internal.media.MediaLedger
import app.encrogram.core.internal.media.MediaPolicy
import app.encrogram.core.internal.media.MediaRetention
import app.encrogram.core.internal.media.MediaVault
import app.encrogram.core.internal.media.SimplexMediaTransport
import app.encrogram.core.internal.media.SimplexNativeFiles
import app.encrogram.core.internal.media.prep.MediaPreparer
import app.encrogram.core.internal.media.prep.android.AndroidImageCodec
import app.encrogram.core.internal.media.prep.android.AndroidVideoTool
import app.encrogram.core.internal.media.prep.android.ContentInputOpener
import app.encrogram.core.lock.CodeCheck
import app.encrogram.core.lock.GroupCloses
import app.encrogram.core.names.NameResolver
import app.encrogram.core.names.NameRules
import app.encrogram.core.names.NamesWiring
import app.encrogram.core.names.RequestedNameStore
import app.encrogram.core.wipe.OwedErase
import app.encrogram.core.wipe.WipeLatch
import app.encrogram.core.wipe.WipeMachine
import app.encrogram.core.wipe.WipePart
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * [SecuredEngine] over the embedded SimpleX chat core.
 *
 * Threading:
 *  - one engine thread ("encrogram-secured-engine") runs every engine command, all state changes and the chat
 *    list cache, so none of them race;
 *  - one receive thread ("encrogram-secured-recv") blocks in chat_recv_msg_wait and hands each event to the
 *    engine thread;
 *  - one network thread ("encrogram-secured-net") runs only the native call of the commands that reach a relay before
 *    the core answers (connect, invites, joins, group links, adding members, group profile updates: [sendNetAsync],
 *    [netScript]); their checks before and everything after stay on the engine thread;
 *  - every callback and listener call is posted to the Android main thread.
 *
 * Fail closed: the engine reaches RUNNING only after the relay configuration has been applied and read back.
 * Any failure on that path stops the chat and moves to FAILED with a readable [SecuredError]. On a first run
 * (until our servers have been verified once) every connection is held behind an unreachable SOCKS proxy, so the
 * core's preset servers can't be reached between `/_start` and the server check.
 *
 * A listener added with [addListener] immediately receives the current state via onStateChanged (and, when the
 * state is FAILED, the failure via onError), so a screen opened later still learns why Secured is not running.
 */
internal class SimplexSecuredEngine internal constructor(
    private val appContext: Context,
    private val config: RelayConfig,
    /** The core's controller calls (A11): JNI in production, a scripted fake in tests. */
    private val native: NativeApi,
    /** Android's main thread in production: every callback and listener call, and the timers. */
    private val main: MainThread,
    /** The one engine thread. */
    private val executor: ExecutorService,
    /** A6: the network-bound commands' native calls ([sendNetAsync]), so they never hold the engine thread. */
    private val netExecutor: ExecutorService,
    /** N-A1: holds the CPU awake while an arrived event is handled; a no-op in tests. */
    private val wake: WakeGuard = WakeGuard.NONE,
    /** D9: the backup's server and the seal of its bookkeeping; tests pass fakes. */
    private val backupWiring: BackupWiring = BackupWiring.PRODUCTION,
    /** `@names`: the names host and the thread lookups run on; tests pass a fake host. */
    private val namesWiring: NamesWiring = NamesWiring.PRODUCTION,
    /**
     * G3: the relay passwords and plan limits. [RelayAccess.OPEN] (no plan gate): passwords as written in [config], no
     * limits, never NEEDS_PLAN. The grant is asked for at every start and whenever its listener fires, never stored.
     */
    private val access: RelayAccess = RelayAccess.OPEN,
    /**
     * Secured's locks on this phone (passcode session, groups opened with their password, typed-secret checks).
     * [LockAccess.NONE]: nothing is ever locked.
     */
    private val lock: LockAccess = LockAccess.NONE,
    /**
     * K5: the group's password settings ride in its profile's `fullName` ([GroupLock.CARRIER_ENABLED]; a parameter so
     * tests can prove the switch). Off: "password to open" is NOT_ALLOWED and nothing is read from or written to `fullName`.
     */
    private val carrier: Boolean = GroupLock.CARRIER_ENABLED,
    /** The rounds a "password to open" check value from the carrier may ask for ([GroupLock.ROUNDS]; tests read cheap ones). */
    private val openRounds: IntRange = GroupLock.ROUNDS,
    /** elapsedRealtime, for the back-off of a failed link drop ([LinkDrop.Failed]); tests move it by hand. */
    private val elapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    /**
     * Where the installed wipe stands ([app.encrogram.core.api.SecuredWipe.state]; IDLE with none installed), asked the
     * way the lock asks `LockWiring.wiping`. While it isn't IDLE no profile is made or restored ([wipeOwedRefusal]).
     */
    private val wipeState: () -> WipeState = { installedWipeState() },
    /**
     * F9: the process's one sender of what an erase owes ([OwedEraseBackground.sender], same note and same backup address
     * from the same build value); null: none installed (tests), and this engine makes its own on [worker].
     */
    private val owedSender: () -> OwedEraseSender? = { null },
    /** The database passphrase ([DbKeyStore.obtain]); throws [DbKeyStore.KeyFailure]. Last: tests pass it as a trailing lambda. */
    private val databaseKey: (databaseExists: Boolean) -> String,
) : SecuredEngine {

    /** Production wiring with no plan gate. */
    constructor(appContext: Context, config: RelayConfig) : this(appContext, config, RelayAccess.OPEN)

    /** Production wiring with the plan gate and no locks. */
    constructor(appContext: Context, config: RelayConfig, access: RelayAccess) : this(appContext, config, access, LockAccess.NONE)

    /** Production wiring ([app.encrogram.core.api.SecuredEngines]). */
    constructor(appContext: Context, config: RelayConfig, access: RelayAccess, lock: LockAccess) : this(
        appContext, config, JniNativeApi, HandlerMainThread(),
        daemonThread("encrogram-secured-engine"), daemonThread("encrogram-secured-net"), PartialWakeGuard(appContext),
        BackupWiring.PRODUCTION, NamesWiring.PRODUCTION, access, lock, GroupLock.CARRIER_ENABLED, GroupLock.ROUNDS,
        { SystemClock.elapsedRealtime() }, { installedWipeState() }, { OwedEraseBackground.sender() },
        { exists -> DbKeyStore(appContext).obtain(exists) },
    )

    private class StartFailure(val error: SecuredError, val logTag: String) : Exception(logTag)

    /** One receive thread's own stop token, bound to the controller it reads. */
    private class Receiver(val ctrl: Long) {
        @Volatile var running = true
        lateinit var thread: Thread
    }

    private val listeners = CopyOnWriteArrayList<SecuredListener>()

    @Volatile private var state = EngineState.NOT_STARTED
    @Volatile private var lastFailure: SecuredError? = null
    @Volatile private var currentProfile: SecuredProfile? = null
    @Volatile private var chatSnapshot: List<ChatSummary> = emptyList()
    /** Contact requests waiting for the user, newest first, as of the last chat list load ([publishRequests]). */
    @Volatile private var requestSnapshot: List<ContactRequest> = emptyList()
    /** Requests announced as new ([announceRequest]) and not yet answered: each is announced once. Engine thread. */
    private val announcedRequests = HashSet<Long>()
    /** [System.nanoTime] when the state last became STARTING (engine thread). */
    private var startingAtNs = 0L

    // ---- written on the engine thread only (ctrl is also read by the receive thread) ----
    @Volatile private var ctrl = 0L
    private var userId = 0L
    private var chatStarted = false
    private val chatCache = HashMap<Long, ChatSummary>()
    /** Item id of each cached row's last message, so status and edit events can update the row. */
    private val lastItemIds = HashMap<Long, Long>()
    /** Newest item each cached row's unread count already includes, so a queued event after a reload isn't counted twice. */
    private val counted = CountedItems()
    /** Chats where disappearing messages are on (contacts: for both sides); marking read starts received timers. */
    private val timedChats = HashSet<Long>()
    /** The local note folder behind Saved Messages ([SAVED_MESSAGES_CHAT_ID]), from the last chat list load. */
    private var noteFolderId: Long? = null
    /** Each group row's GroupInfo as of the last chat list load, by our chat id (membership status, channel marker). */
    private val groupCache = HashMap<Long, CoreGroup>()
    /**
     * Old group rows left out of [chats] because a rejoin made a newer row for the same group ([GroupRules.successors]).
     * They stay in [chatCache] and [groupCache], so their history can still be opened and deleted.
     */
    private var hiddenChats: Set<Long> = emptySet()
    /**
     * Per group row a rejoin made (chat id): proof of what we sent from its earlier rows ([GroupRules.ownProofs]: our
     * earlier memberIds and the messages each sent), so our earlier messages in the history it received read as ours
     * ([localView]) and nothing else does. Set by every list load.
     */
    private var earlierProofs: Map<Long, OwnProofs> = emptyMap()
    /** Our own sent messages per ended group row (groupId -> [GroupRules.ownSent]), read once: those rows don't change. */
    private val ownSentCache = HashMap<Long, Map<String, String>>()
    /** Rows already searched for our own unread history ([sweepHistory]), with the proofs searched with. */
    private val ownHistorySwept = HashMap<Long, OwnProofs>()
    /** The other members' memberIds per groupId ([CoreJson.otherMemberIds]), with the member count they were read at. */
    private val memberIdCache = HashMap<Long, Pair<Int, Set<String>>>()
    /** When we accepted each group's invitation on this phone (chat id -> ms), a later join time than membership.createdAt (G11). */
    private val joinAcceptedAt = HashMap<Long, Long>()
    /** Group rows already searched for a join's history left unread ([sweepHistory]) in this run. */
    private val joinHistorySwept = HashSet<Long>()
    private var receiver: Receiver? = null

    // ---- the phone's network ([NetworkWatch]): engine thread, except [online] ----
    /** Reports network changes to the core, so it reconnects as soon as the network is back (like the official app). */
    private val network = NetworkWatch(appContext, Handler(Looper.getMainLooper()), ::onNetworkReport)
    /** The watch is registered: from opening the store until [stopOnEngine]. */
    private var watchingNetwork = false
    /** The last network the watch reported; sent again to each newly opened store. */
    private var netInfo: NetInfo? = null
    /** Bumped for each network change, so only the last one of a burst reconnects ([applyNetwork]). */
    private var reconnectGen = 0L
    @Volatile private var online = true

    /**
     * Set only while "Delete Secured profile" runs its link step ([removeMyLinkForDelete]): each `agentRcvQueuesDeleted`
     * adds whether every queue in it went cleanly. The event names no address, so another deletion's can arrive too: it is
     * only the moment to ask our relay again ([DeleteLinkStep]), never proof.
     */
    @Volatile private var queueDeletions: LinkedBlockingQueue<Boolean>? = null

    /** "Keep media" checks ([startRetentionChecks]): bumped at each start and stop, so only the current chain runs. */
    private var retentionGen = 0L
    /** SystemClock.elapsedRealtime of the last retention pass (engine thread): a wall clock set back can't stall them. */
    private var lastRetentionElapsed = 0L

    /** Our own group messages sent with nobody to send them to ([NoRecipientCheck]): engine thread. */
    private val noRecipients = NoRecipientCheck(
        { item -> refOf(item.chatId)?.takeIf { it.isGroup }?.let { send(Commands.itemInfo(it, item.itemId)) } ?: CoreReply.Invalid },
        System::currentTimeMillis,
    )
    /** Bumped at each stop, so a check queued in an earlier run does nothing. */
    private var noRecipientGen = 0L

    /** [lastShown] results: chat id -> (that chat's newest item id when looked up, the item found or null). */
    private val previewCache = HashMap<Long, Pair<Long, CoreItem?>>()
    /** A list reload ran less than [REFRESH_WINDOW_MS] ago; [refreshOwed]: events asked for another one meanwhile. */
    private var refreshWindowOpen = false
    private var refreshOwed = false

    /** Members who came in through one of our group links (their invitedViaGroupLink row), as [CoreJson.linkJoinKey]s. */
    private val linkJoins: ArchiveStore by lazy { ArchiveStore(File(dataDir, LINK_JOINS_FILE)) }

    private val dataDir: File get() = File(appContext.noBackupFilesDir, DATA_DIR)

    /** Local-only archive flags, in the same no-backup folder as the databases. */
    private val archive: ArchiveStore by lazy { ArchiveStore(File(dataDir, ARCHIVE_FILE)) }

    // ---- relays we don't run (b1, [ForeignRelays]): engine thread ----
    /** Contacts and members with a queue on a relay we don't run ([ForeignRelays.mark]); sending to them is paused. */
    private val foreignStore: ArchiveStore by lazy { ArchiveStore(File(dataDir, FOREIGN_RELAYS_FILE)) }

    /** Delete's link step: a personal link whose delete was sent but not yet proven ([removeMyLinkForDelete]). */
    private val pendingLinkDelete: PendingLinkDelete by lazy { PendingLinkDelete(File(dataDir, PENDING_LINK_DELETE_FILE)) }
    /** Marks a failed write couldn't keep: still refused for the rest of this run (fail closed). */
    private val foreignUnsaved = HashSet<Long>()
    /** Our SMP relays, parsed once. */
    private val ourSmp: List<ServerAddress> by lazy { config.smpServers.mapNotNull { ServerAddress.parse(it) } }
    /** The start check's connections still to look at ([queueRelayChecks]), one per engine task. */
    private val relayChecks = ArrayDeque<RepairKey>()
    /** Bumped by each start check and each stop, so a check from an earlier run stops at its next step. */
    private var relayCheckGen = 0L

    /**
     * What is emptying the store right now (engine thread): "Reset Secured" ([resetSecured]) or a wipe ([wipePart]).
     * Anything but [Clearing.NONE] keeps the state STARTING, so commands are refused, [stop] is ignored and a start does
     * nothing.
     *
     * | Now            | Event                                   | Next                                                    |
     * |----------------|-----------------------------------------|---------------------------------------------------------|
     * | NONE           | reset begins                            | RESET                                                   |
     * | NONE           | wipe quiesce begins                     | WIPE_QUIESCING                                          |
     * | RESET, WIPE_*  | reset begins                            | unchanged; refused (RESET_RUNNING)                      |
     * | RESET          | wipe quiesce begins                     | unchanged; the quiesce waits for the reset ([afterReset]) |
     * | RESET          | reset ends                              | NONE, then a waiting quiesce begins                     |
     * | WIPE_QUIESCING | wipe quiesce begins (another wipe)      | unchanged; answered at the chain's end ([whenQuiet])    |
     * | WIPE_QUIESCING | quiesce chain ends                      | WIPE_QUIET, then a waiting reopen runs                  |
     * | WIPE_QUIESCING | wipe reopens (its wait ran out)         | unchanged; the reopen waits for the chain ([reopensWhenQuiet]) |
     * | WIPE_QUIET     | wipe quiesce begins (another wipe)      | unchanged; answered at once                             |
     * | WIPE_QUIET     | wipe reopens                            | NONE: a fresh, empty store                              |
     * | RESET          | wipe reopens                            | the reopen waits too when a quiesce waits, else answered at once |
     * | NONE           | wipe reopens                            | NONE: nothing was stopped for it; answered at once      |
     * | any            | the wipe machine quiesces again (another pass) while a reopen still waits | reopens waiting from the earlier pass answered with an error and dropped ([answerStaleReopens]); then as above |
     *
     * So the sequence "quiesce (still stopping), reopen, quiesce, reopen" ends as one wipe does: quiet once the chain
     * ends, reopened by the last reopen only.
     */
    private enum class Clearing { NONE, RESET, WIPE_QUIESCING, WIPE_QUIET }

    private var clearing = Clearing.NONE

    /** Wipe quiesces that came while a reset ran: begun at its end. Engine thread. */
    private val afterReset = ArrayList<() -> Unit>()

    /** Another wipe's quiesce that came while this one's chain still ran: answered at its end. Engine thread. */
    private val whenQuiet = ArrayList<() -> Unit>()

    /** Wipe reopens that came before the quiesce chain ended: run at its end. Engine thread. */
    private val reopensWhenQuiet = ArrayList<(SecuredError?) -> Unit>()

    /** Present from profile creation until our servers have been verified once: start with the network locked. */
    private val lockdownMarker: File get() = File(dataDir, LOCKDOWN_MARKER)

    // ---- 12-word backup (docs/recovery-phrase-plan.md) ----
    private val backupDir: File get() = File(dataDir, BACKUP_DIR)
    private val vault: KeyVault by lazy { KeyVault(appContext, backupDir) }
    private val backupStore: BackupStore by lazy { BackupStore(backupDir, backupWiring.box(vault)) }
    private val backupClient: BackupServer? = backupWiring.server(config.backupBaseUrl)

    /** Network and sealing work: never on the engine thread, so receiving doesn't wait for an upload. */
    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "encrogram-secured-backup").apply { isDaemon = true }
    }
    /** Keystore and phrase work ("Show 12 words", new words, storing them): never waits behind an upload (finding 6). */
    private val phraseExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "encrogram-secured-phrase").apply { isDaemon = true }
    }

    /**
     * What an erase with EVERYTHING (the duress code) still owes on our server ([OwedErase], beside the wipe's marker),
     * sent ([sendOwedErase]) when this engine is built, after each wipe ([wipePart]) and at each RUNNING, whatever the
     * state (NEEDS_PROFILE and NEEDS_PLAN included). The process's one sender on its own thread when installed (F9:
     * [OwedEraseBackground], which also sends with no engine), else one of this engine's on [worker]. Unrelated to
     * [backupStore]'s own delete queue.
     */
    private val owedErase: OwedEraseSender by lazy {
        owedSender() ?: OwedEraseSender(OwedErase.at(appContext.noBackupFilesDir), backupClient, worker)
    }

    init {
        // An erase that couldn't reach our server before (offline, or the process died) tries again at each start.
        sendOwedErase()
    }
    private val backupLock = Any()
    @Volatile private var backupStatus: BackupState? = null
    // ---- guarded by backupLock ----
    /** The one timer for the next automatic upload ([scheduleAuto]). */
    private var autoTimer: ScheduledFuture<*>? = null
    private var autoTimerAtMs = 0L
    /** Bumped for each new timer, so a stale timer that fired anyway doesn't forget the current one. */
    private var autoTimerGen = 0L
    /** First request of the current burst of urgent requests (coalescing cap), 0 when none. */
    private var firstUrgentMs = 0L
    /** An upload is under way (probe, export or upload); only one at a time. */
    private var attemptRunning = false
    /** "Back up now" / "turn on" requests that arrived during an attempt: one upload for them right after it. */
    private val waitingManual = ArrayList<SecuredCallback<Unit>>()
    /** Counts urgent requests, so an upload that started before one doesn't clear [BackupStore.Meta.urgent]. */
    private var urgentSeq = 0L

    /** Exists from the start of a restore until its databases, repair list and keys are final (finding 8). */
    private val restoreMarker: File get() = File(dataDir, RESTORE_MARKER)

    // engine thread only
    /** Contacts and member connections still being repaired after a restore (mirror of BackupStore.pending()). */
    private var pendingCache: MutableMap<RepairKey, BackupStore.Pending>? = null
    /** Item id the restore started from (BackupStore.repairSince), loaded with [pendingCache]. */
    private var repairSinceCache = Long.MAX_VALUE
    /** When each connection's ratchet was last re-synced automatically (loop guard). */
    private val lastAutoSync = HashMap<RepairKey, Long>()
    /** Connections with a re-check queued for when their sync guard ends (R6.6), so at most one each. */
    private val syncRechecks = HashSet<RepairKey>()

    // ---- @names, route A ([NameResolver]) ----
    /** Null when this build has no usable names address and suffix: names are off. Lookups need nothing from the core. */
    private val names: NameResolver? = NameResolver.create(config, namesWiring, ::checkLink)
    /** The label this phone asked for, next to the databases: engine thread only, wiped with the folder by a reset. */
    private val requestedName: RequestedNameStore get() = RequestedNameStore(File(dataDir, REQUESTED_NAME_FILE))

    // ---- media (docs/media-plan.md §4.5) ----
    /** Native file calls vs. the store's close: every chatCloseStore runs in [CtrlGate.close], each open reopens it. */
    private val ctrlGate = CtrlGate()

    /**
     * Built at the first store open; that creates no folder and no thread (they come with the first file prepared, read
     * or received). Its folders and ledger sit next to `files/`, never inside it: the 12-word export swaps `files/` for
     * an empty folder and takes nothing but the databases (Media never in the backup, media-plan §6).
     */
    private val media: MediaCoordinator by lazy {
        val files = MediaVault(File(dataDir, "files"), File(dataDir, "media"), SimplexNativeFiles(ctrlGate) { ctrl })
        MediaCoordinator(
            // Already receiving, nothing left to cancel: answers, not command errors.
            mediaHost, SimplexMediaTransport { send(it, setOf("fileAlreadyReceiving", "fileCancel")) }, files,
            MediaLedger(File(dataDir, "media_ledger")),
            MediaPreparer(ContentInputOpener(appContext), AndroidImageCodec(), AndroidVideoTool(), files),
            // Identity only (which relays a description may name): the build's addresses, never the plan's passwords.
            config.xftpServers.mapNotNull { ServerAddress.parse(it) },
            MediaCoordinator.lazyThread("encrogram-secured-media-prep"), MediaCoordinator.lazyThread("encrogram-secured-media-read"),
            // G3: the plan's file size, once a prepared file's size is known (the product cap is the preparer's own).
            sendCheck = { size -> planRefusal { PlanLimitRules.fileSize(it, size, MediaPolicy.DEFAULT.capBytes) } },
        )
    }

    private val mediaHost = object : MediaHost {
        override fun run(cmd: String) = send(cmd)
        override fun toMessage(item: CoreItem) = MessageMapper.toMessage(localView(listOf(item)).first(), roleIn(item.chatId))
        override fun currentItem(chatId: Long, itemId: Long): CoreItem? {
            val ref = refOf(chatId) ?: return null
            val r = send(Commands.getChat(ref, 1, aroundId = itemId)) as? CoreReply.Result ?: return null
            if (r.type != "apiChat") return null
            return localView(CoreJson.parseChatItemsOfChat(r.body)).firstOrNull { it.itemId == itemId && it.isMessage }
        }
        // The row's tick follows (a finished upload lifts the clock); never applyNewItems, which would make an older
        // item the row's last message.
        override fun savedFiles(): Set<String>? = savedFileNames()
        override fun messageChanged(items: List<CoreItem>) {
            emitChanged(items)
            applyStatuses(items)
        }
        override fun itemsAdded(items: List<CoreItem>) = applyNewItems(items)
        override fun progress(chatId: Long, itemId: Long, done: Long, total: Long) {
            tellListeners { it.onMediaProgress(chatId, itemId, done, total) }
        }
        override fun <T> deliver(callback: SecuredCallback<T>, result: SecuredResult<T>) {
            main.post { SafeDelivery.one { callback.onResult(result) } }
        }
        override fun onEngine(task: () -> Unit) = post(task)
        override fun running() = state == EngineState.RUNNING && ctrl != 0L
        override fun nowMs() = System.currentTimeMillis()
        override fun elapsedMs() = SystemClock.elapsedRealtime()
        override fun uploadAccessRefused() = renewAccess()
    }

    // ---- locks on the screen and group passwords (K5, research/locks-and-duress.md §3.2-3.3) ----
    /**
     * Groups whose link [setJoinPassword] is replacing: from its first relay step until its answer, [groupLink] hands
     * nothing out, so the plain link it makes never leaves this phone unlocked. Added on the engine thread, removed by
     * the answer (main thread).
     */
    private val linkChanging: MutableSet<Long> = ConcurrentHashMap.newKeySet()

    /** Where this phone's own plain link of a group whose "password to join" is on stands ([dropOwnLinkIfJoinLocked]). */
    private sealed class LinkDrop {
        /** `/_delete link #g` is on its way: no second one. */
        object Sent : LinkDrop()

        /** Deleted, or there was none: nothing to do while the bit stays on. */
        object Gone : LinkDrop()

        /**
         * The delete failed at [atMs] ([elapsedMs]): tried again only once [GroupRules.LINK_DROP_RETRY_MS] has passed or at
         * the next RUNNING ([afterRunning]), never at each list load (review rk4, finding 4).
         */
        class Failed(val atMs: Long) : LinkDrop()
    }

    /** Per group chat id ([dropOwnLinkIfJoinLocked]); absent: not tried (or the bit went off since). Engine thread. */
    private val linkDrops = HashMap<Long, LinkDrop>()
    /** Groups whose damaged settings were logged ([GroupLock.parse] null), once each per store. Engine thread. */
    private val damagedLogged = HashSet<Long>()

    init {
        // The read gate: when the passcode session or a group's open mark changes, the list is published again, so the rows
        // it covers blank and unblank ([publishChats]). The lock calls this on the main thread; the work is the engine's.
        lock.setSessionListener { onLockSessionChanged() }
    }

    private fun onLockSessionChanged() {
        try {
            post {
                publishChats()
                notifyChatsChanged()
            }
        } catch (e: RejectedExecutionException) {
            // The engine thread has ended: there is no list left to publish.
        }
    }

    /** [g]'s password settings behind the carrier switch ([CoreJson.groupLock]): null = damaged, which never unlocks. */
    private fun lockSettingsOf(g: CoreGroup): GroupLock.Settings? = CoreJson.groupLock(g, carrier, openRounds)

    /**
     * A group's two locks as this phone knows them ([GroupLock.protection]); [GroupProtection.canChange]: the owner's checks
     * pass. A lock that can't say whether it keeps the locked link ([KeptLink.Unknown]) makes no claim about it: the join
     * password shows as the group's profile has it.
     */
    private fun protectionOf(g: CoreGroup): GroupProtection =
        GroupLock.protection(lockSettingsOf(g), keptLink(g.chatId) is KeptLink.Kept, GroupRules.passwordRefusal(g) == null)

    /** [KeptLink.of] this engine's lock. */
    private fun keptLink(chatId: Long): KeptLink = KeptLink.of(lock, chatId)

    /**
     * Engine thread: the read gate for [chatId] now ([ReadGate]): the passcode session, or a group's "password to open"
     * (a damaged value counts as on) not typed in this session. Saved Messages and contacts follow the passcode only.
     */
    private fun contentLocked(chatId: Long): Boolean =
        ReadGate.locked(lock, chatId, groupCache[chatId]?.let { GroupLock.openOn(lockSettingsOf(it)) } ?: false)

    /**
     * Engine thread, after the call's [gate]: true when [chatId]'s content is covered, and then [callback] has LOCKED. Only
     * at the public reads that hand content out; the engine's own work (receiving, counts, backup, retention, downloads)
     * and listener events go on: this is a lock on the screen.
     */
    private fun <T> readLocked(chatId: Long, callback: SecuredCallback<T>): Boolean {
        if (!contentLocked(chatId)) return false
        SecuredLog.i(Ev.ACTION_REFUSED, "read_locked")
        err(callback, ErrorMapper.locked())
        return true
    }

    /** The engine's own copy of a typed secret; the caller's array is overwritten at once (as the lock does with codes). */
    private fun takeSecret(typed: CharArray): CharArray = typed.copyOf().also { typed.fill('\u0000') }

    /**
     * [callback] that overwrites [secret] when its one answer comes, before passing it on. Every exit of a chain (a
     * refusal, a store stopped midway, a crash caught by [post] or [onPhrase]) ends in exactly one answer, so none leaves
     * the secret in memory; the step that uses it overwrites it sooner.
     */
    private fun <T> overwritingOnAnswer(secret: CharArray, callback: SecuredCallback<T>) = SecuredCallback<T> { r ->
        secret.fill('\u0000')
        callback.onResult(r)
    }

    // =============================================================================================================
    // SecuredEngine
    // =============================================================================================================

    override fun start() = post { startOnEngine() }

    // During a reset or a wipe the engine is already stopped and reopens at its end ([resetSecured], [wipePart]).
    override fun stop() = post { if (clearing != Clearing.NONE) SecuredLog.i(Ev.RESET, "stop_ignored") else stopOnEngine() }

    override fun state(): EngineState = state

    override fun failure(): SecuredError? = if (state == EngineState.FAILED) lastFailure else null

    override fun addListener(listener: SecuredListener) {
        listeners.addIfAbsent(listener)
        main.post {
            if (!listeners.contains(listener)) return@post
            val s = state
            SafeDelivery.one { listener.onStateChanged(s) }
            if (s == EngineState.FAILED) lastFailure?.let { SafeDelivery.one { listener.onError(it) } }
        }
    }

    override fun removeListener(listener: SecuredListener) {
        listeners.remove(listener)
    }

    override fun profile(): SecuredProfile? = currentProfile

    override fun createProfile(displayName: String, callback: SecuredCallback<SecuredProfile>) =
        post(callback) { createProfileOnEngine(displayName, callback) }

    override fun updateProfile(displayName: String, callback: SecuredCallback<SecuredProfile>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val name = validName(displayName) ?: return@post err(callback, nameError(displayName))
        val local = activeProfileJson() ?: return@post err(callback, ErrorMapper.engine("active_user"))
        // Read-modify-write: the core replaces the whole profile (G4). Our preferences ride along.
        val update = CoreJson.profileUpdate(local, name) ?: return@post ok(callback, profileOf(local))
        sendProfile(update, callback)
    }

    /**
     * `/_profile` with the photo set or removed, every other field kept ([CoreJson.profileUpdate]). The UI re-encoded it;
     * [Avatars.outgoingRefusal] checks it is a small clean JPEG all the same (TOO_LARGE, UNSUPPORTED).
     */
    override fun setProfilePhoto(jpeg: ByteArray?, callback: SecuredCallback<SecuredProfile>) {
        // Copied now: the caller may reuse its array while the engine thread works.
        val bytes = jpeg?.copyOf()
        post(callback) {
            if (!ensureRunning(callback)) return@post
            bytes?.let { Avatars.outgoingRefusal(it) }?.let { return@post err(callback, it) }
            val local = activeProfileJson() ?: return@post err(callback, ErrorMapper.engine("active_user"))
            val change = CoreJson.ImageChange(bytes?.let { Avatars.dataUrl(it) })
            val update = CoreJson.profileUpdate(local, image = change) ?: return@post ok(callback, profileOf(local))
            sendProfile(update, callback)
        }
    }

    /** Our profile as a LocalProfile or Profile JSON holds it. */
    private fun profileOf(p: JSONObject) = SecuredProfile(p.str("displayName").orEmpty(), Avatars.of(p.str("image")))

    /**
     * Sends [update] (a whole Profile, [CoreJson.profileUpdate]) to the core, which sends it to every contact at once:
     * refused while any of them is on a relay we don't run (b1, [ForeignRelays.profileRefusal]). The result is the
     * profile as sent.
     */
    private fun sendProfile(update: JSONObject, callback: SecuredCallback<SecuredProfile>) {
        ForeignRelays.profileRefusal(foreignMarks())?.let { return refuseForeign(callback, it) }
        when (val r = send(Commands.updateProfile(userId, update))) {
            is CoreReply.Result -> when (r.type) {
                "userProfileUpdated", "userProfileNoChange" -> {
                    SecuredLog.i(Ev.PROFILE_UPDATED, r.type)
                    val profile = profileOf(update)
                    currentProfile = profile
                    ok(callback, profile)
                    markChanged()
                }
                else -> err(callback, unexpected(r))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.PROFILE))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** The published list, checked again against the lock as it is now ([ReadGate.coverNow]): a lock never waits for a publish. */
    override fun chats(): List<ChatSummary> = ReadGate.coverNow(chatSnapshot, lock)

    /** Never while locked: nothing is sent or received, so no relay connection is up (G3). */
    override fun isOnline(): Boolean = online && state != EngineState.NEEDS_PLAN

    override fun messages(chatId: Long, limit: Int, callback: SecuredCallback<List<SecuredMessage>>) =
        messages(chatId, MessagePage(limit), callback)

    override fun messages(chatId: Long, page: MessagePage, callback: SecuredCallback<List<SecuredMessage>>) =
        readMessages(chatId, page, startedRead(callback))

    private fun readMessages(chatId: Long, page: MessagePage, callback: SecuredCallback<List<SecuredMessage>>) = post(callback) {
        if (!gate(callback, Needs.STARTED)) return@post
        // A page and a text search alike: both hand out the chat's content.
        if (readLocked(chatId, callback)) return@post
        if (listOfNotNull(page.beforeId, page.afterId, page.aroundId).size > 1) {
            return@post err(callback, ErrorMapper.invalid("Only one of before, after and around can be set."))
        }
        val search = page.search?.takeIf { it.isNotBlank() }?.let { raw ->
            if (raw.length > InputRules.MAX_SEARCH_CHARS) return@post err(callback, ErrorMapper.invalid("The search text is too long."))
            InputRules.searchQuery(raw)
                ?: return@post err(callback, ErrorMapper.notAllowed("Search needs some text: emoji alone can't be searched yet."))
        }
        val want = page.count.coerceIn(1, MAX_PAGE)
        val ref = refOf(chatId) ?: return@post err(callback, ErrorMapper.chatGone())
        val coreCount = InputRules.corePageCount(page, want)
        val cmd = Commands.getChat(ref, coreCount, page.beforeId, page.afterId, page.aroundId, search)
        when (val r = send(cmd)) {
            is CoreReply.Result ->
                if (r.type == "apiChat") {
                    val role = roleIn(chatId)
                    val main = CoreJson.parseChatItemsOfChat(r.body)
                    val withReports = if (search == null) withReportRows(chatId, role, main, page, coreCount) else main
                    val items = InputRules.pageWindow(localView(ReportRows.forRole(withReports, role)), page, want)
                    ok(callback, items.map { MessageMapper.toMessage(it, role) })
                    watchNoRecipients(items)
                } else {
                    err(callback, unexpected(r))
                }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.LOAD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /**
     * Moderators and up: [main] (a page of a group's main chat) with the group's reports in its span merged in
     * ([ReportRows]). Anyone else, and when the reports can't be read (logged, the page still loads): [main].
     */
    private fun withReportRows(chatId: Long, role: MemberRole?, main: List<CoreItem>, page: MessagePage, coreCount: Int): List<CoreItem> {
        if (!ReportRows.visibleTo(role)) return main
        val groupId = CoreJson.groupIdFromChatId(chatId) ?: return main
        val r = send(Commands.getReports(groupId, coreCount, page.beforeId, page.afterId, page.aroundId))
        if (r !is CoreReply.Result || r.type != "apiChat") {
            SecuredLog.w(Ev.GROUP_ACTION, "reports_unread")
            return main
        }
        return ReportRows.merge(main, CoreJson.parseChatItemsOfChat(r.body), page, coreCount)
    }

    override fun createInvite(callback: SecuredCallback<SecuredInvite>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        sendNetAsync(Commands.addContact(userId), callback) { r -> inviteCreated(r, callback) }
    }

    /** Engine thread: the core's answer to `/_connect` (a new invitation). */
    private fun inviteCreated(r: CoreReply, callback: SecuredCallback<SecuredInvite>) {
        when (r) {
            is CoreReply.Result -> {
                if (r.type != "invitation") return err(callback, unexpected(r))
                val created = CoreJson.parseInvitation(r.body)
                // Prefer the short https link on our SMP host; the long simplex: form is the fallback.
                val link = created.shortLink ?: created.fullLink
                    ?: return err(callback, ErrorMapper.engine("invitation.no_link"))
                when (LinkChecker.check(link, config.allowedHosts, config.smpServers)) {
                    // On our relay the short link drops the relay's port and key hash (?p=..&c=..): checkLink and
                    // connect put them back for our relays. Kept full unless the short form checks the same way.
                    LinkCheck.Approved -> ok(callback, SecuredInvite(compactInvite(link), created.pendingConnId ?: 0L))
                    else -> {
                        // Never hand out an invite that would bring a contact to a server we don't run.
                        SecuredLog.e(Ev.INVITE_REFUSED)
                        created.pendingConnId?.let { send(Commands.deletePendingConnection(it)) }
                        err(callback, SecuredError(SecuredError.Kind.UNAPPROVED_RELAY, "The invite wasn't created on Encrogram's server, so it was discarded."))
                    }
                }
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.INVITE, AuthCause.OUR_PASSWORD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** Local only: the core's own list of pending connections ([CoreJson.unusedInviteIds]). */
    override fun unusedInviteCount(except: SecuredInvite?, callback: SecuredCallback<Int>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val ids = unusedInvites(except, callback) ?: return@post
        ok(callback, ids.size)
    }

    /**
     * `/_delete :<id>` for each unused invite: the core deletes the row now and the queue on our relay in the background
     * (APIDeleteChat, Commands.hs:1332, deleteAgentConnectionAsync), so the link stops working. One that became a
     * contact since the list was read is no longer a pending connection and is refused by the core (not counted).
     */
    override fun revokeUnusedInvites(except: SecuredInvite?, callback: SecuredCallback<Int>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val ids = unusedInvites(except, callback) ?: return@post
        var revoked = 0
        for (id in ids) {
            val r = send(Commands.deletePendingConnection(id), expected = setOf("pendingConnectionNotFound"))
            if (r is CoreReply.Result && r.type == "contactConnectionDeleted") revoked++
        }
        SecuredLog.i(Ev.CHAT_ACTION, "invites_revoked", revoked)
        if (revoked < ids.size) SecuredLog.w(Ev.CHAT_ACTION, "invites_not_revoked", ids.size - revoked)
        ok(callback, revoked)
    }

    /** Engine thread, RUNNING: the connection ids of our unused one-time invites but [except]'s, or null (error sent). */
    private fun <T> unusedInvites(except: SecuredInvite?, callback: SecuredCallback<T>): List<Long>? =
        when (val r = send(Commands.getChatsWithPending(userId))) {
            is CoreReply.Result ->
                if (r.type == "apiChats") {
                    CoreJson.unusedInviteIds(r.body).filter { except == null || except.id <= 0L || it != except.id }
                } else {
                    err(callback, unexpected(r))
                    null
                }
            is CoreReply.Error -> {
                err(callback, coreError(r.error, Op.INVITE))
                null
            }
            CoreReply.Invalid -> {
                err(callback, ErrorMapper.engine("invalid_reply"))
                null
            }
        }

    override fun checkLink(link: String): LinkCheck =
        LinkChecker.check(LinkChecker.expand(link, config.smpServers), config.allowedHosts, config.smpServers)

    /** The short form of our own invite, only when it checks exactly like the core's link. */
    private fun compactInvite(link: String): String {
        val short = LinkChecker.compact(link, config.smpServers)
        if (short == link) return link
        return if (checkLink(short) == LinkCheck.Approved) short else link
    }

    override fun connect(link: String, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        connectOnEngine(link, callback)
    }

    /** Same check as [checkLink]: our relays' compact links get their port and key hash back first. */
    private fun analyzeLink(link: String): LinkChecker.Analysis =
        LinkChecker.analyze(LinkChecker.expand(link, config.smpServers), config.allowedHosts, config.smpServers)

    /** Why [connect] refuses a link [analyzeLink] read as [result], with its log tag; null for an approved one. */
    private fun connectRefusal(result: LinkCheck): Pair<String, SecuredError>? = when (result) {
        is LinkCheck.UnapprovedRelay -> "unapproved_relay" to ErrorMapper.unapprovedRelay(result.host)
        LinkCheck.Malformed -> "malformed" to ErrorMapper.invalidLink()
        // A locked group link opens only through connect(link, password, ...): a caller that forgot the password fails closed.
        LinkCheck.NeedsPassword -> "needs_password" to ErrorMapper.needsPassword()
        LinkCheck.Approved -> null
    }

    /**
     * Engine thread, after the gate: [connect]'s checks, the plan and the connect. Also the second half of [connect] with a
     * password, with the plain link the password opened: a secret there, so nothing here logs or returns [link] (every
     * refusal is fixed words; an unapproved relay names the host, which the locked link showed already).
     */
    private fun connectOnEngine(link: String, callback: SecuredCallback<Unit>) {
        val analysis = analyzeLink(link)
        connectRefusal(analysis.result)?.let { (tag, error) ->
            SecuredLog.w(Ev.CONNECT_REFUSED, tag)
            return err(callback, error)
        }
        val normalized = analysis.normalized ?: return err(callback, ErrorMapper.invalidLink())
        // A cut-off key never opens the link's data, and asking for the plan of a one-time invite already uses it up (H4).
        if (LinkChecker.hasDamagedKey(normalized)) {
            SecuredLog.w(Ev.CONNECT_REFUSED, "damaged_key")
            return err(callback, ErrorMapper.damagedLink())
        }
        // Always ask for the plan first, and connect only on its verdict (ConnectPlan): the request a short link holds
        // must be on our relay too, our own invite would connect us to ourselves (the core proceeds on ownLink), and
        // group links are joined with exactly the checked request. No plan, no connect: a short link we couldn't
        // resolve here would only fail the same way inside /connect.
        // A `/g` link may only join a group: any other plan for it is refused (review #4).
        val groupInput = LinkChecker.isShortGroupLink(normalized)
        sendNetAsync(Commands.connectPlan(userId, normalized), callback) { plan -> connectWithPlan(plan, normalized, groupInput, callback) }
    }

    /**
     * A locked group link ([LinkCheck.NeedsPassword]) and the password typed for it (K5 part 2, [GroupLinkLock]).
     * - Engine thread: the gate, then the link's shape and host. Anything but a locked link is refused as [connect] would
     *   refuse it (a plain link: "not a valid link"; the password is never tried on it).
     * - Phrase thread (typed secrets and Keystore work: the key stretch keeps neither the engine thread nor the network
     *   thread's queue waiting): the lock's one entry point, duress code first ([LockPurpose.GROUP_LINK], not counted),
     *   then [GroupLinkLock.open]. A lock that can't answer (its file loading, being erased, unwritable) is LOCKED
     *   ([ErrorMapper.lockUnavailable]), never OPENED.
     * - OPENED goes back to the engine thread, gated again (a wipe may have begun meanwhile: then NOT_RUNNING like every
     *   call during one), into [connectOnEngine] with the plain link; its Ok is OPENED, its Err passes as it is.
     * - WRONG and WIPED (and WAIT, which a link never gets) are answered as they are: nothing was sent anywhere.
     */
    override fun connect(link: String, password: CharArray, callback: SecuredCallback<LockAnswer>) {
        val typed = takeSecret(password)
        val answer = overwritingOnAnswer(typed, callback)
        post(answer) {
            if (!ensureRunning(answer)) return@post
            val analysis = analyzeLink(link)
            val locked = analysis.normalized
            if (analysis.result != LinkCheck.NeedsPassword || locked == null) {
                val (tag, error) = connectRefusal(analysis.result) ?: ("not_locked" to ErrorMapper.invalidLink())
                SecuredLog.w(Ev.CONNECT_REFUSED, tag)
                return@post err(answer, error)
            }
            onPhrase(answer) { openLockedLink(locked, typed, answer) }
        }
    }

    /** Phrase thread: [typed] tried on [locked] through the lock, overwritten before the lock's answer is acted on. */
    private fun openLockedLink(locked: String, typed: CharArray, answer: SecuredCallback<LockAnswer>) {
        var plain: String? = null
        val tried = try {
            // The plain link is kept from inside the check, so the key is stretched once.
            lock.attempt(LockPurpose.GROUP_LINK, null, typed) { t -> GroupLinkLock.open(locked, t).also { plain = it } != null }
        } catch (e: IOException) {
            SecuredLog.w(Ev.CONNECT_REFUSED, "lock_unavailable")
            return err(answer, ErrorMapper.lockUnavailable())
        } finally {
            typed.fill('\u0000')
        }
        val opened = plain
        if (tried.result != LockAnswer.Result.OPENED || opened == null) {
            SecuredLog.i(Ev.CONNECT_REFUSED, "link_password_" + tried.result.name.lowercase())
            // OPENED with no link can't happen (the check says yes only with one); it never passes as opened.
            return if (tried.result == LockAnswer.Result.OPENED) err(answer, ErrorMapper.engine("link_open")) else ok(answer, tried)
        }
        post(answer) {
            if (!ensureRunning(answer)) return@post
            connectOnEngine(opened, SecuredCallback<Unit> { r ->
                answer.onResult(
                    when (r) {
                        is SecuredResult.Ok -> SecuredResult.Ok(LockAnswer.OPENED)
                        is SecuredResult.Err -> r
                    },
                )
            })
        }
    }

    /** Engine thread: [connect] after the core's `/_connect plan` answer. */
    private fun connectWithPlan(plan: CoreReply, normalized: String, groupInput: Boolean, callback: SecuredCallback<Unit>) {
        val verdict = when (plan) {
            is CoreReply.Result ->
                if (plan.type == "connectionPlan") ConnectPlan.verdict(plan.body, config.allowedHosts, config.smpServers, groupInput)
                else ConnectPlan.Verdict.Refuse(unexpected(plan), "plan_reply")
            is CoreReply.Error -> ConnectPlan.Verdict.Refuse(coreError(plan.error, Op.CONNECT), "plan_error")
            CoreReply.Invalid -> ConnectPlan.Verdict.Refuse(ErrorMapper.engine("invalid_reply"), "plan_reply")
        }
        when (verdict) {
            is ConnectPlan.Verdict.Refuse -> {
                SecuredLog.i(Ev.CONNECT_REFUSED, verdict.logTag)
                return err(callback, verdict.error)
            }
            is ConnectPlan.Verdict.JoinGroup -> return joinGroupLinkOnEngine(verdict, callback)
            ConnectPlan.Verdict.Connect -> Unit
        }
        sendNetAsync(Commands.connect(normalized), callback) { r ->
            when (r) {
                is CoreReply.Result -> when (r.type) {
                    "sentConfirmation", "sentInvitation" -> {
                        ok(callback, Unit)
                        refreshChats(notify = true)
                    }
                    "contactAlreadyExists" -> err(callback, SecuredError(SecuredError.Kind.INVALID_LINK, "You're already connected with this contact."))
                    "connectionPlan" -> err(callback, ErrorMapper.fromConnectionPlan(CoreJson.connectionPlanTag(r.body)))
                    else -> err(callback, unexpected(r))
                }
                is CoreReply.Error -> err(callback, coreError(r.error, Op.CONNECT, AuthCause.EITHER))
                CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
            }
        }
    }

    // ---- Personal link and contact requests (P14b) ------------------------------------------------------------------
    //
    // The personal link is the core's user address. Its three commands run on the network thread one after the other
    // (like a group link's), so a myLink or a delete close behind a create sees what the create made. Requests are read
    // with every chat list load ([refreshChats], [AddressJson.requests]); someone opening your personal link with
    // [connect] needs nothing more: `contactAddress.ok` goes on to `/connect` like an invite.

    /**
     * `/_show_address`. Hands the link out only when it is on our relay and waits for the user on every request: an
     * address set to accept on its own is switched back first ([AddressJson.manualSettings]), or nothing is shown.
     */
    override fun myLink(callback: SecuredCallback<SecuredInvite?>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val uid = userId
        netScript(callback, { net ->
            val shown = net(Commands.showMyAddress(uid), false)
            val manual = (shown as? CoreReply.Result)?.takeIf { it.type == "userContactLink" }
                ?.let { AddressJson.shown(it.body) }?.let { AddressJson.manualSettings(it.settings) }
            // The settings change rewrites the link's data on our relay: one attempt more after a timeout is safe.
            shown to manual?.let { net(Commands.setAddressSettings(uid, it), true) }
        }) { (shown, fixed) -> myLinkShown(shown, fixed, callback) }
    }

    /** Engine thread: [myLink]'s answers, the address as stored and, when it accepted on its own, the settings change. */
    private fun myLinkShown(shown: CoreReply, fixed: CoreReply?, callback: SecuredCallback<SecuredInvite?>) {
        val address = when (shown) {
            is CoreReply.Result -> {
                if (shown.type != "userContactLink") return err(callback, unexpected(shown))
                AddressJson.shown(shown.body) ?: return err(callback, ErrorMapper.engine("address.no_link"))
            }
            is CoreReply.Error ->
                return if (isNoAddress(shown.error)) ok(callback, null) else err(callback, myLinkError(shown.error))
            CoreReply.Invalid -> return err(callback, ErrorMapper.engine("invalid_reply"))
        }
        if (fixed != null) {
            val now = (fixed as? CoreReply.Result)?.takeIf { it.type == "userContactLinkUpdated" }?.let { AddressJson.shown(it.body) }
            if (now == null || AddressJson.manualSettings(now.settings) != null) {
                SecuredLog.e(Ev.CHAT_ACTION, "my_link_auto_accept_stuck")
                return err(callback, if (fixed is CoreReply.Error) myLinkError(fixed.error) else SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.MY_LINK_AUTO_ACCEPT))
            }
            SecuredLog.w(Ev.CHAT_ACTION, "my_link_auto_accept_off")
        }
        val invite = myLinkInvite(address)
        if (invite == null) {
            // Not one this app made: never handed out, never deleted behind the user's back.
            SecuredLog.e(Ev.INVITE_REFUSED, "my_link")
            return err(callback, SecuredError(SecuredError.Kind.UNAPPROVED_RELAY, ErrorMapper.MY_LINK_NOT_OURS))
        }
        ok(callback, invite)
    }

    /**
     * `/_address`: a new queue and its short link on our relay. A second link is NOT_ALLOWED (the core refuses before
     * making anything). One that isn't on our relay is deleted at once and never handed out.
     */
    override fun createMyLink(callback: SecuredCallback<SecuredInvite>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        sendNetAsync(Commands.createMyAddress(userId), callback) { r -> myLinkCreated(r, callback) }
    }

    /** Engine thread: the core's answer to `/_address`. A new address accepts nothing on its own (auto_accept DEFAULT 0). */
    private fun myLinkCreated(r: CoreReply, callback: SecuredCallback<SecuredInvite>) {
        when (r) {
            is CoreReply.Result -> {
                if (r.type != "userContactLinkCreated") return err(callback, unexpected(r))
                val address = AddressJson.created(r.body)
                val invite = address?.let { myLinkInvite(it) }
                if (invite == null) {
                    // Never hand out a link that would bring people to a server we don't run (or one we can't read).
                    SecuredLog.e(Ev.INVITE_REFUSED, if (address == null) "my_link_no_link" else "my_link_created")
                    val error = when (address) {
                        null -> ErrorMapper.engine("address.no_link")
                        else -> SecuredError(SecuredError.Kind.UNAPPROVED_RELAY, ErrorMapper.MY_LINK_ELSEWHERE)
                    }
                    return sendNetAsync(Commands.deleteMyAddress(userId), callback) { err(callback, error) }
                }
                SecuredLog.i(Ev.CHAT_ACTION, "my_link_created")
                ok(callback, invite)
                markChanged()
            }
            is CoreReply.Error -> err(callback, myLinkError(r.error, AuthCause.OUR_PASSWORD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /**
     * `/_delete_address`: the link stops working for everyone; contacts stay, and so do requests already received
     * (they can still be accepted or rejected). No link is not an error: the result is the same.
     */
    override fun deleteMyLink(callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        sendNetAsync(Commands.deleteMyAddress(userId), callback) { r ->
            when (r) {
                is CoreReply.Result -> {
                    if (r.type != "userContactLinkDeleted") return@sendNetAsync err(callback, unexpected(r))
                    SecuredLog.i(Ev.CHAT_ACTION, "my_link_deleted")
                    // An old request without a contact of its own is listed only while the address exists.
                    refreshChats(notify = true)
                    ok(callback, Unit)
                }
                is CoreReply.Error -> if (isNoAddress(r.error)) ok(callback, Unit) else err(callback, myLinkError(r.error))
                CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
            }
        }
    }

    /** The link to hand out (short when there is one, compacted for our relay), or null unless all of it is on our relay. */
    private fun myLinkInvite(address: CoreAddress): SecuredInvite? {
        val links = listOfNotNull(address.fullLink, address.shortLink)
        if (links.isEmpty() || links.any { LinkChecker.check(it, config.allowedHosts, config.smpServers) != LinkCheck.Approved }) return null
        return SecuredInvite(compactInvite(address.shortLink ?: address.fullLink!!))
    }

    private fun isNoAddress(e: CoreError) = e.type == "errorStore" && e.detail in NO_ADDRESS

    /**
     * At start (never fails it): an address that would accept anyone on its own is switched back to waiting for the
     * user, as soon as the engine runs. Nothing in Encrogram turns it on; this keeps it off whatever set it.
     */
    private fun checkMyLinkOnStart() {
        val r = send(Commands.showMyAddress(userId), expected = NO_ADDRESS)
        if (r !is CoreReply.Result || r.type != "userContactLink") return
        val manual = AddressJson.shown(r.body)?.let { AddressJson.manualSettings(it.settings) } ?: return
        SecuredLog.w(Ev.CHAT_ACTION, "my_link_auto_accept_found")
        sendNetAsync(Commands.setAddressSettings(userId, manual), SecuredCallback<Unit> { }) { fixed ->
            val now = (fixed as? CoreReply.Result)?.takeIf { it.type == "userContactLinkUpdated" }?.let { AddressJson.shown(it.body) }
            val off = now != null && AddressJson.manualSettings(now.settings) == null
            // Not fixed: tried again at the next start and by myLink, which shows no link until it is.
            if (off) SecuredLog.w(Ev.CHAT_ACTION, "my_link_auto_accept_off") else SecuredLog.e(Ev.CHAT_ACTION, "my_link_auto_accept_stuck")
        }
    }

    override fun contactRequests(): List<ContactRequest> = requestSnapshot

    /**
     * `/_accept incognito=off`: the sender's queue is joined and our profile sent (network thread). The list is
     * reloaded before the answer, so the new chat is in [chats] when the UI opens it and the request has left
     * [contactRequests]. Only a request this engine listed is accepted.
     */
    override fun acceptRequest(requestId: Long, callback: SecuredCallback<Long>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (!requestListed(requestId, callback)) return@post
        sendNetAsync(Commands.acceptContact(requestId), callback) { r ->
            when (r) {
                is CoreReply.Result -> {
                    if (r.type != "acceptingContactRequest") return@sendNetAsync err(callback, unexpected(r))
                    val chatId = AddressJson.acceptedContactId(r.body) ?: return@sendNetAsync err(callback, ErrorMapper.engine("accept.no_contact"))
                    SecuredLog.i(Ev.CHAT_ACTION, "request_accepted")
                    refreshChats(notify = true)
                    ok(callback, chatId)
                }
                is CoreReply.Error -> {
                    err(callback, requestError(r.error, AuthCause.EITHER))
                    // A request gone meanwhile (rejected or accepted elsewhere) leaves the list.
                    refreshChats(notify = true)
                }
                CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
            }
        }
    }

    /** `/_reject notify=off`: deleted on this phone only, the sender isn't told. Local, so the engine thread. */
    override fun rejectRequest(requestId: Long, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (!requestListed(requestId, callback)) return@post
        when (val r = send(Commands.rejectContact(requestId))) {
            is CoreReply.Result -> {
                if (r.type != "contactRequestRejected") return@post err(callback, unexpected(r))
                SecuredLog.i(Ev.CHAT_ACTION, "request_rejected")
                refreshChats(notify = true)
                ok(callback, Unit)
            }
            is CoreReply.Error -> {
                err(callback, requestError(r.error))
                refreshChats(notify = true)
            }
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** True when [requestId] is a request this engine listed; else [callback] gets REQUEST_GONE. */
    private fun <T> requestListed(requestId: Long, callback: SecuredCallback<T>): Boolean {
        if (requestSnapshot.any { it.requestId == requestId }) return true
        SecuredLog.i(Ev.ACTION_REFUSED, "request_gone")
        err(callback, ErrorMapper.requestGone())
        return false
    }

    /** Engine thread: the requests as of the last list load; listeners hear of every change. */
    private fun publishRequests(requests: List<ContactRequest>) {
        announcedRequests.retainAll(requests.mapTo(HashSet()) { it.requestId })
        if (requests == requestSnapshot) return
        requestSnapshot = requests
        SecuredLog.i(Ev.EVENT, "contact_requests", requests.size)
        tellListeners { it.onContactRequestsChanged() }
    }

    /**
     * D12: a receivedContactRequest's [requestId], told to listeners as new when the last list load didn't have it, once.
     * A repeat of a listed request (it came again with a new name or photo) isn't news, nor are the requests a start
     * finds waiting (they come with the list, never as this event). Runs before the event's list reload. Engine thread.
     */
    private fun announceRequest(requestId: Long?) {
        if (requestId == null || requestSnapshot.any { it.requestId == requestId } || !announcedRequests.add(requestId)) return
        SecuredLog.i(Ev.EVENT, "contact_request_new")
        tellListeners { it.onContactRequestReceived(requestId) }
    }

    // ---- @names, route A ([NameResolver], research/names.md section 3) ----------------------------------------------
    //
    // A name is a public record on our own web host pointing at a personal link on our relay. Lookups are one HTTPS GET
    // on the names thread ([NamesWiring.thread]), never on the engine or network thread: a lookup never waits behind a
    // relay command or an upload, and needs nothing from the chat core but the pure [checkLink]. Answers are posted to
    // the main thread like every other callback.

    override fun namesEnabled(): Boolean = names != null

    override fun namesSuffix(): String? = names?.suffix

    override fun lookUpName(input: String, callback: SecuredCallback<NameLookup>) {
        val n = names ?: return err(callback, ErrorMapper.namesOff())
        val label = SecuredNames.label(input, n.suffix) ?: return err(callback, ErrorMapper.nameInvalid())
        runGuarded(n.thread, callback) {
            when (val r = n.resolve(label)) {
                is NameResolver.Resolution.Found -> ok(callback, NameLookup.Found(label, r.link))
                NameResolver.Resolution.Free -> ok(callback, NameLookup.Free(label))
                is NameResolver.Resolution.Refused -> err(callback, r.error)
                is NameResolver.Resolution.Failed -> err(callback, r.error)
            }
        }
    }

    /**
     * [MyName] in order ([NameRules]): Off from the config alone; then, on the engine thread with the engine running, the
     * personal link as stored ([storedLink], local) and the stored label; only with both is the record read, on the names
     * thread, and compared with the link ([NameRules.afterRecord]). What that changes in the stored label (seen active, or
     * forgotten once an approved name is gone) is written back on the engine thread ([changeLabel]). The link stays in
     * locals: never in a field, never logged.
     */
    override fun myName(callback: SecuredCallback<MyName>) {
        val n = names ?: return myNameIs(callback, MyName.Off)
        post(callback) {
            if (!ensureRunning(callback)) return@post
            val stored = storedLink()
            if (stored == StoredLink.Unreadable) return@post err(callback, ErrorMapper.engine("address"))
            val entry = requestedName.get()
            val label = when (val step = NameRules.beforeRecord(hasLink = stored is StoredLink.Present, label = entry?.label)) {
                is NameRules.MyNameStep.Known -> return@post myNameIs(callback, step.state)
                is NameRules.MyNameStep.ReadRecord -> step.label
            }
            val seenActive = entry?.seenActive == true
            // Our relay's short form of the link, or null (no short form, or another relay's): then no record matches it.
            val myLink = ourShortLink((stored as StoredLink.Present).shortLink)
            runGuarded(n.thread, callback) {
                val record = when (val r = n.resolve(label)) {
                    NameResolver.Resolution.Free -> NameRules.Record.Free
                    is NameResolver.Resolution.Found -> NameRules.Record.Points(r.link)
                    is NameResolver.Resolution.Refused -> NameRules.Record.Refused
                    is NameResolver.Resolution.Failed -> return@runGuarded err(callback, r.error)
                }
                val after = NameRules.afterRecord(label, seenActive, myLink, record)
                if (after.change == NameRules.LabelChange.KEEP) {
                    myNameIs(callback, after.state)
                } else {
                    post(callback) {
                        changeLabel(label, after.change)
                        myNameIs(callback, after.state)
                    }
                }
            }
        }
    }

    /**
     * Engine thread: [change] to the stored label, only while the engine runs and [label] is still the one stored, so a
     * reset or a new request made while the record was read is never written over (nor into the next profile's folder).
     */
    private fun changeLabel(label: String, change: NameRules.LabelChange) {
        if (state != EngineState.RUNNING || ctrl == 0L) return
        val done = when (change) {
            NameRules.LabelChange.KEEP -> return
            NameRules.LabelChange.MARK_SEEN_ACTIVE -> requestedName.markSeenActive(label)
            NameRules.LabelChange.FORGET -> requestedName.forget(label)
        }
        val word = if (change == NameRules.LabelChange.FORGET) "requested_removed" else "requested_seen_active"
        if (done) SecuredLog.i(Ev.NAMES, word) else SecuredLog.w(Ev.NAMES, word + "_not_written")
    }

    private fun myNameIs(callback: SecuredCallback<MyName>, state: MyName) {
        SecuredLog.i(Ev.NAMES, NameRules.logWord(state))
        ok(callback, state)
    }

    /**
     * Local only (in v1 the request itself goes to Encrogram by mail). Engine thread with the engine running, so a call
     * queued during "Reset Secured" (which holds STARTING) can't write into the next profile's folder. Forgetting (null)
     * is allowed with names off; storing a label is not.
     */
    override fun setRequestedName(label: String?, callback: SecuredCallback<Unit>) {
        val n = names
        if (label != null) {
            if (n == null) return err(callback, ErrorMapper.namesOff())
            if (SecuredNames.label(label, n.suffix) != label) return err(callback, ErrorMapper.nameInvalid())
        }
        post(callback) {
            if (!ensureRunning(callback)) return@post
            // Forgetting a requested name is always allowed; claiming one needs a plan that includes it.
            if (label != null && planRefused(callback, "plan_name") { PlanLimitRules.claimName(it) }) return@post
            if (!requestedName.set(label)) return@post err(callback, SecuredError(SecuredError.Kind.STORAGE, ErrorMapper.STORAGE))
            SecuredLog.i(Ev.NAMES, if (label == null) "requested_forgotten" else "requested_set")
            ok(callback, Unit)
        }
    }

    override fun sendText(chatId: Long, text: String, callback: SecuredCallback<SecuredMessage>) =
        sendMessage(chatId, text, null, callback)

    override fun sendMessage(chatId: Long, text: String, replyToId: Long?, callback: SecuredCallback<SecuredMessage>) =
        sendMessage(chatId, text, replyToId, emptyMap(), callback)

    override fun sendMessage(
        chatId: Long,
        text: String,
        replyToId: Long?,
        mentions: Map<String, Long>,
        callback: SecuredCallback<SecuredMessage>,
    ) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (text.isBlank()) return@post err(callback, ErrorMapper.invalid("The message is empty."))
        if (!InputRules.textFits(text)) return@post err(callback, ErrorMapper.invalid(ErrorMapper.TOO_LONG))
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post createNoteOnEngine(text, replyToId, callback)
        val ref = refOf(chatId) ?: return@post err(callback, ErrorMapper.chatGone())
        postRefusal(chatId)?.let { return@post refuse(callback, "send_group", it) }
        foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        if (replyToId != null) {
            // The answer quotes the message replied to: never one the read gate covers (review rk3, finding 4).
            if (readLocked(chatId, callback)) return@post
            val quoted = itemOrErr(chatId, replyToId, callback) ?: return@post
            if (quoted.deleted) return@post refuse(callback, "reply_deleted", ErrorMapper.CANT_REPLY)
            // The core copies the quoted content to every member: never a report or a blocked member's message (P11).
            if (quoted.report != null || quoted.blockedSender) return@post refuse(callback, "reply_hidden", ErrorMapper.CANT_REPLY)
            // The core copies the whole quoted text into the message (it can't be shortened), so it uses up
            // part of the body cap; a photo's or video's preview too ([textReplyFits]).
            if (!textReplyFits(text, quoted)) {
                return@post err(callback, ErrorMapper.invalid("This reply is too long. Shorten it, or send it without the quote."))
            }
        }
        // Only names the core reads as mentions in the text, each member once, at most 3 (getCIMentions).
        val wanted = if (ref.isGroup) SecuredMentions.forSend(text, mentions) else emptyMap()
        var reply = send(Commands.sendText(ref, text, replyToId, wanted))
        var sentMentions = wanted
        if (wanted.isNotEmpty() && reply is CoreReply.Error && reply.error.type == "errorStore" && reply.error.detail in MENTION_REFUSALS) {
            // The core checks mentions before anything is sent (Commands.hs:716-718): the text still goes, without them.
            SecuredLog.w(Ev.ITEM_ACTION, "mentions_dropped", wanted.size)
            reply = send(Commands.sendText(ref, text, replyToId))
            sentMentions = emptyMap()
        }
        when (val r = reply) {
            is CoreReply.Result -> {
                // localView: a reply to one of our earlier messages in a rejoin's history quotes it as ours.
                val parsed = if (r.type == "newChatItems") localView(CoreJson.parseChatItems(r.body)).firstOrNull { it.chatId == chatId } else null
                if (parsed == null) return@post err(callback, unexpected(r))
                // The send reply's mentions carry no memberRef yet (parseMentions drops them); the stored copy has them.
                val item = if (parsed.mentions.isEmpty() && sentMentions.isNotEmpty()) parsed.copy(mentions = sentMentions) else parsed
                ok(callback, MessageMapper.toMessage(item, roleIn(chatId)))
                applyNewItems(listOf(item))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.SEND))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    override fun itemAction(chatId: Long, messageIds: List<Long>, action: ItemAction, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val ids = messageIds.distinct()
        if (ids.isEmpty() || ids.size > InputRules.MAX_ITEM_IDS) {
            return@post err(callback, ErrorMapper.invalid("Select 1 to ${InputRules.MAX_ITEM_IDS} messages."))
        }
        if (chatCache[chatId] == null) return@post err(callback, ErrorMapper.chatGone())
        // Review rk3, finding 4: every action on a covered chat's messages is refused, as a read is. A forward copies them
        // into an open chat; an edit, a reaction and a delete that only marks hand the whole message back
        // (onMessageChanged); and their refusals tell whose a message is. A screen showing the lock view has nothing to
        // select, so nothing honest is lost. A forward into a covered chat is refused too: its copies land there.
        if (readLocked(chatId, callback)) return@post
        if (action is ItemAction.ForwardTo && readLocked(action.toChatId, callback)) return@post
        val notes = chatId == SAVED_MESSAGES_CHAT_ID
        // Edits, reactions and deletes for everyone are sent to the other side (b1); forwards are checked at their target.
        if (action is ItemAction.Edit || action is ItemAction.React || action == ItemAction.DeleteForEveryone) {
            foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        }
        when (action) {
            is ItemAction.Edit -> editOnEngine(chatId, ids, action.newText, callback)
            ItemAction.DeleteForMe -> deleteOnEngine(chatId, ids, Commands.DeleteMode.INTERNAL, callback)
            // A note exists only on this phone: deleting it "for everyone" is the same local delete.
            ItemAction.DeleteForEveryone -> when {
                notes -> deleteOnEngine(chatId, ids, Commands.DeleteMode.INTERNAL, callback)
                isGroupChatId(chatId) -> deleteInGroupOnEngine(chatId, ids, callback)
                else -> deleteOnEngine(chatId, ids, Commands.DeleteMode.BROADCAST, callback)
            }
            is ItemAction.React ->
                if (notes) refuse(callback, "react_notes", ErrorMapper.NOT_IN_SAVED) else reactOnEngine(chatId, ids, action, callback)
            is ItemAction.ForwardTo -> forwardOnEngine(chatId, ids, action.toChatId, callback)
        }
    }

    override fun chatAction(chatId: Long, action: ChatAction, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (chatCache[chatId] == null) return@post err(callback, ErrorMapper.chatGone())
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post notesChatAction(action, callback)
        val group = isGroupChatId(chatId)
        when (action) {
            is ChatAction.SetPinned ->
                updateChatSettings(chatId, "pin", callback) { it.put("favorite", action.pinned) }
            // A muted group still notifies mentions of us (MsgFilter "mentions", the official app's first mute step).
            is ChatAction.SetMuted ->
                updateChatSettings(chatId, "mute", callback) { it.put("enableNtfs", if (!action.muted) "all" else if (group) "mentions" else "none") }
            is ChatAction.SetArchived -> setArchivedOnEngine(chatId, action.archived, callback)
            ChatAction.ClearHistory -> {
                val ref = refOf(chatId) ?: return@post err(callback, ErrorMapper.chatGone())
                chatCommand("clear", Commands.clearChat(ref), "chatCleared", callback) { media.onChatRemoved(chatId) }
            }
            // The reload that follows drops the chat's archive flag (ArchiveStore.retainOnly).
            is ChatAction.Delete ->
                if (group) deleteGroupOnEngine(chatId, action.notifyContact, callback)
                // Telling a contact on a relay we don't run would be a send to it (b1): deleted quietly instead.
                else chatCommand("delete", Commands.deleteContact(chatId, action.notifyContact && foreignRefusal(chatId) == null), "contactDeleted", callback) {
                    media.onChatRemoved(chatId)
                }
            is ChatAction.SetDisappearing -> {
                val ttl = action.ttlSeconds
                if (ttl != null && !InputRules.ttlAllowed(ttl)) {
                    return@post err(callback, ErrorMapper.invalid("Choose a timer between 1 second and 1 year."))
                }
                if (group) return@post setGroupTimerOnEngine(chatId, ttl, callback)
                foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
                val contact = contactOrErr(chatId, callback) ?: return@post
                chatCommand("disappearing", Commands.setContactPrefs(chatId, CoreJson.contactPrefsUpdate(contact, ttl)), "contactPrefsUpdated", callback)
            }
        }
    }

    override fun markRead(chatId: Long) = post {
        if (gateRefusal(Needs.RELAY) != null) return@post
        // Notes are never unread.
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post
        // A covered chat isn't being read: its unread count stays (the screen shows the lock view, not the messages).
        if (contentLocked(chatId)) return@post
        val ref = refOf(chatId) ?: return@post
        val r = send(Commands.markRead(ref))
        if (r is CoreReply.Result) {
            val s = chatCache[chatId] ?: return@post
            if (s.unreadCount != 0) {
                chatCache[chatId] = s.copy(unreadCount = 0)
                publishChats()
                notifyChatsChanged()
                // Reading starts the countdown of received disappearing messages (APIChatRead).
                if (chatId in timedChats) reportStartedTimers(chatId, s.unreadCount)
            }
        }
    }

    override fun securityCode(chatId: Long, callback: SecuredCallback<String>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post err(callback, ErrorMapper.notInSavedMessages())
        if (isGroupChatId(chatId)) return@post refuse(callback, "code_group", ErrorMapper.CONTACTS_ONLY)
        when (val r = send(Commands.getCode(chatId))) {
            is CoreReply.Result -> {
                val code = if (r.type == "contactCode") CoreJson.contactCode(r.body) else null
                if (code == null) return@post err(callback, unexpected(r))
                // The core clears the verified mark here when the keys changed since verification. Refresh the
                // cache first, so a caller reading chats() in the callback never sees a stale "verified".
                val verified = CoreJson.parseContact(r.body.optJSONObject("contact"))?.verified
                if (verified != null && verified != chatCache[chatId]?.verified) refreshChats(notify = true)
                ok(callback, code)
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.VERIFY))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    override fun verifyContact(chatId: Long, code: String?, callback: SecuredCallback<Boolean>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post err(callback, ErrorMapper.notInSavedMessages())
        if (isGroupChatId(chatId)) return@post refuse(callback, "verify_group", ErrorMapper.CONTACTS_ONLY)
        val checked = code?.let { InputRules.securityCode(it) ?: return@post err(callback, ErrorMapper.invalid("A security code has only digits and spaces.")) }
        when (val r = send(Commands.verifyCode(chatId, checked))) {
            is CoreReply.Result -> {
                if (r.type != "connectionVerified") return@post err(callback, unexpected(r))
                ok(callback, checked != null && CoreJson.connectionVerified(r.body))
                refreshChats(notify = true)
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.VERIFY))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    // ---- media: the engine's checks, then MediaCoordinator (docs/media-plan.md §4.5) ----

    override fun prepareMedia(input: MediaInput, callback: SecuredCallback<PreparedMedia>) {
        // Off the engine thread, as before: the state and the plan as they are now; the size is checked once known.
        val refusal = if (state != EngineState.RUNNING) ErrorMapper.notRunning(state) else planRefusal { PlanLimitRules.sendFiles(it) }
        if (refusal != null) {
            MediaCoordinator.release(input)
            if (state == EngineState.RUNNING) SecuredLog.i(Ev.ACTION_REFUSED, "plan_files")
            return err(callback, refusal)
        }
        media.prepare(input, callback)
    }

    override fun startVoiceRecording(callback: SecuredCallback<VoiceRecording>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (planRefused(callback, "plan_files") { PlanLimitRules.sendFiles(it) }) return@post
        media.startVoiceRecording(callback)
    }

    override fun discardMedia(prepared: PreparedMedia) = media.discard(prepared)

    override fun sendMedia(chatId: Long, prepared: PreparedMedia, caption: String, replyToId: Long?, callback: SecuredCallback<SecuredMessage>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        // Again at send: the plan may have changed since the file was prepared.
        if (planRefused(callback, "plan_files") { PlanLimitRules.fileSize(it, prepared.sizeBytes, MediaPolicy.DEFAULT.capBytes) }) return@post
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post refuse(callback, "media_notes", ErrorMapper.MEDIA_NOT_IN_SAVED)
        val ref = refOf(chatId) ?: return@post err(callback, ErrorMapper.chatGone())
        postRefusal(chatId)?.let { return@post refuse(callback, "send_group", it) }
        foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        // As [sendMessage]: the answer would quote a covered message.
        if (replyToId != null && readLocked(chatId, callback)) return@post
        val quoted = replyToId?.let { itemOrErr(chatId, it, callback) ?: return@post }
        if (quoted?.deleted == true) return@post refuse(callback, "reply_deleted", ErrorMapper.CANT_REPLY)
        if (quoted != null && (quoted.report != null || quoted.blockedSender)) return@post refuse(callback, "reply_hidden", ErrorMapper.CANT_REPLY)
        media.send(chatId, ref, prepared, caption, quoted, callback)
    }

    override fun acceptMedia(chatId: Long, messageId: Long, callback: SecuredCallback<Unit>) =
        withItem(chatId, messageId, callback) { media.accept(it, callback) }

    override fun cancelMedia(chatId: Long, messageId: Long, callback: SecuredCallback<Unit>) =
        withItem(chatId, messageId, callback) { media.cancel(it, callback) }

    override fun readMediaBytes(chatId: Long, messageId: Long, callback: SecuredCallback<ByteArray>) =
        startedRead(callback).let { cb -> withItem(chatId, messageId, cb, Needs.STARTED, contentRead = true) { media.readBytes(it, cb) } }

    override fun openMediaForPlayback(chatId: Long, messageId: Long, callback: SecuredCallback<MediaPlayback>) =
        startedRead(callback).let { cb -> withItem(chatId, messageId, cb, Needs.STARTED, contentRead = true) { media.openPlayback(it, cb) } }

    // ---- storage and "keep media" (A7) ----

    /** Any thread: lists and stats the files folder, no core call. */
    override fun mediaStorage(callback: SecuredCallback<MediaStorage>) {
        val storage = try {
            media.storage()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.MEDIA_IO_FAILED, t)
            return err(callback, SecuredError(SecuredError.Kind.STORAGE, ErrorMapper.STORAGE))
        }
        ok(callback, storage)
    }

    override fun mediaRetentionDays(): Int? = media.retentionDays()

    /** B7, "Keep messages": the core's chat item TTL for this profile ([Retention]). */
    override fun messageRetentionDays(callback: SecuredCallback<Int?>) = post(callback) {
        if (!gate(callback, Needs.LOCAL)) return@post
        when (val r = send(Retention.getCommand(userId))) {
            is CoreReply.Result ->
                if (r.type == "chatItemTTL") ok(callback, Retention.daysOf(r.body)) else err(callback, unexpected(r))
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** B7: a shorter time deletes what is already older at once (the core expires inside the command). */
    override fun setMessageRetentionDays(days: Int?, callback: SecuredCallback<Unit>) = post(callback) {
        if (!Retention.valid(days)) return@post err(callback, ErrorMapper.notAllowed(ErrorMapper.RETENTION_RANGE))
        if (!ensureRunning(callback)) return@post
        when (val r = send(Retention.setCommand(userId, days))) {
            is CoreReply.Result -> {
                if (r.type != "cmdOk") return@post err(callback, unexpected(r))
                SecuredLog.i(Ev.CHAT_ACTION, "retention")
                ok(callback, Unit)
                refreshChats(notify = true)   // older messages may be gone from every chat
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** Saved at once; while running, what is already older goes now (and its shown messages are sent again). */
    override fun setMediaRetention(days: Int?, callback: SecuredCallback<Unit>) = post(callback) {
        media.setRetentionDays(days)?.let { return@post err(callback, it) }
        ok(callback, Unit)
    }

    /** Needs the core: Saved Messages' files are listed first and always kept. */
    override fun clearMedia(callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (media.clearAll() == null) return@post err(callback, SecuredError(SecuredError.Kind.STORAGE, ErrorMapper.MEDIA_CLEAR_FAILED))
        ok(callback, Unit)
    }

    /** Engine thread: a retention pass now (nothing when the setting is forever). Never throws. */
    private fun runRetention() {
        lastRetentionElapsed = SystemClock.elapsedRealtime()
        try {
            media.applyRetention()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.MEDIA_IO_FAILED, t)
        }
    }

    /**
     * Engine thread, at each start: a fresh chain of hourly checks that runs a pass once a day of elapsedRealtime (deep
     * sleep included, unlike an uptime timer; and unlike the wall clock, set back it can't stall the passes). A stop, or
     * the next start, ends the old chain. What a pass measures file ages against is [MediaCoordinator.applyRetention]'s.
     */
    private fun startRetentionChecks() {
        val gen = ++retentionGen
        main.postDelayed({ post { retentionCheck(gen) } }, RETENTION_CHECK_MS)
    }

    private fun retentionCheck(gen: Long) {
        if (gen != retentionGen || state != EngineState.RUNNING) return
        if (SystemClock.elapsedRealtime() - lastRetentionElapsed >= MediaRetention.DAY_MS) runRetention()
        followMessageExpiry()
        main.postDelayed({ post { retentionCheck(gen) } }, RETENTION_CHECK_MS)
    }

    /**
     * D10b, "Keep messages": the core deletes expired messages on its own timer (every 30 minutes, 30 s after start:
     * startExpireCIThread, Commands.hs:5117-5136, ciExpirationInterval, Chat.hs:127) and sends no event for it, so the
     * list kept showing them (last message, unread counts) until something else reloaded it. On each hourly check, when a
     * time is set, the list is reloaded; screens hear of it only when a row changed, and nothing is marked for a backup
     * (no user change). The setting counts in days, so an hour late is invisible. An open chat isn't told which rows
     * went: no event names them; it drops them on its next page load. Engine thread; never throws (the chain goes on).
     */
    private fun followMessageExpiry() {
        try {
            val r = send(Retention.getCommand(userId))
            if (r !is CoreReply.Result || r.type != "chatItemTTL" || Retention.daysOf(r.body) == null) return
            val before = chatSnapshot
            refreshChats(notify = false)
            if (chatSnapshot != before) notifyChatsChanged()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.EVENT_ERROR, t)
        }
    }

    /**
     * Engine thread: the bare names of every file in Saved Messages, read page by page from the newest; null when not
     * running, on any core error, or past [SAVED_MAX_PAGES] pages (then retention removes nothing).
     */
    private fun savedFileNames(): Set<String>? {
        if (state != EngineState.RUNNING || ctrl == 0L) return null
        val ref = ChatRef.notes(noteFolderId ?: return null)
        val names = HashSet<String>()
        var before: Long? = null
        repeat(SAVED_MAX_PAGES) {
            val r = send(Commands.getChat(ref, SAVED_PAGE, beforeId = before)) as? CoreReply.Result ?: return null
            if (r.type != "apiChat") return null
            val page = CoreJson.filePage(r.body) ?: return null
            names += page.paths
            if (page.rows < SAVED_PAGE) return names
            // A full page without an older readable id can't move the cursor: the rest can't be listed.
            val next = page.oldestId ?: return null
            val prev = before
            if (prev != null && next >= prev) return null
            before = next
        }
        SecuredLog.w(Ev.MEDIA_IO_FAILED, "saved_too_many")
        return null
    }

    /**
     * Engine thread, as [needs] allows ([EngineGate]): [chatId]'s message [messageId] as the chat shows it, or the reason
     * goes to [callback]. [contentRead]: the call hands the content out (media bytes, playback), so the read gate applies
     * ([readLocked]); taps that only move a file (accept, cancel) don't ask it.
     */
    private fun <T> withItem(
        chatId: Long,
        messageId: Long,
        callback: SecuredCallback<T>,
        needs: Needs = Needs.RELAY,
        contentRead: Boolean = false,
        block: (CoreItem) -> Unit,
    ) = post(callback) {
        if (!gate(callback, needs)) return@post
        if (contentRead && readLocked(chatId, callback)) return@post
        block(itemOrErr(chatId, messageId, callback) ?: return@post)
    }

    // =============================================================================================================
    // Groups and channels (docs/groups-plan.md, first release). Engine thread, like every other command. Logs carry
    // only fixed tags and counts: never group names, member names or text.
    // =============================================================================================================

    /** `/_group` with history and full delete on; a channel also carries our marker (CoreJson.CHANNEL_MARKER_PREF). */
    override fun createGroup(name: String, channel: Boolean, callback: SecuredCallback<Long>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (planRefused(callback, "plan_groups") { PlanLimitRules.createGroup(it) }) return@post
        val groupName = validName(name) ?: return@post err(callback, nameError(name))
        when (val r = send(Commands.newGroup(userId, CoreJson.newGroupProfile(groupName, channel)))) {
            is CoreReply.Result -> {
                val groupId = if (r.type == "groupCreated") CoreJson.createdGroupId(r.body) else null
                if (groupId == null) return@post err(callback, unexpected(r))
                SecuredLog.i(Ev.GROUP_ACTION, if (channel) "create_channel" else "create_group")
                // The row first, so a caller reading chats() in the callback finds it.
                refreshChats(notify = true)
                // A group made after the last upload would be missing after a restore (G7).
                requestUrgentBackup("group", CONTACT_BACKUP_DELAY_MS)
                ok(callback, CoreJson.groupChatId(groupId))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /**
     * `/_add #g <contactId> member` (observer in a channel) for each contact. Only our own ready contacts, checked
     * before anything is sent; the core then checks our role (admin). Failures don't stop the rest; the result says
     * how many failed. Someone already in the group counts as added.
     */
    override fun addMembers(chatId: Long, contactChatIds: List<Long>, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        if (g.invited) return@post refuse(callback, "add_not_joined", ErrorMapper.NOT_JOINED)
        if (g.myRole < MemberRole.ADMIN) return@post refuse(callback, "add_role", ErrorMapper.ONLY_ADMINS_ADD)
        val ids = contactChatIds.distinct()
        if (ids.isEmpty() || ids.size > InputRules.MAX_ITEM_IDS) {
            return@post err(callback, ErrorMapper.invalid("Choose 1 to ${InputRules.MAX_ITEM_IDS} people."))
        }
        for (id in ids) {
            val row = chatCache[id]
            val contact = row != null && row.kind == ChatKind.DIRECT && id > 0 && !isGroupChatId(id) && row.ready
            if (!contact) return@post refuse(callback, "add_not_contact", ErrorMapper.NOT_A_CONTACT)
        }
        if (planRefused(callback, "plan_group_size") { PlanLimitRules.groupSize(it, g.memberCount + ids.size) }) return@post
        // A new member is introduced to everyone (b1): not while someone is on a relay we don't run, nor such a contact.
        foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        if (ids.any { foreignRefusal(it) != null }) return@post refuseForeign(callback, ErrorMapper.FOREIGN_RELAY_ADD)
        val role = if (g.channel) Commands.ROLE_OBSERVER else Commands.ROLE_MEMBER
        // Each invitation creates a queue on our relay (A6: the network thread, one after the other, no retry as before).
        onNetThread(ids.map { Commands.addMember(g.groupId, it, role) }, retry = false, callback) { replies ->
            var failed = 0
            for (r in replies) {
                when (r) {
                    is CoreReply.Result -> if (r.type != "sentGroupInvitation") {
                        SecuredLog.w(Ev.CMD_UNEXPECTED_REPLY, r.type)
                        failed++
                    }
                    is CoreReply.Error -> if (r.error.detail != "groupDuplicateMember") failed++
                    CoreReply.Invalid -> failed++
                }
            }
            SecuredLog.i(Ev.GROUP_ACTION, "add", ids.size)
            if (failed > 0) SecuredLog.w(Ev.GROUP_ACTION, "add_failed", failed)
            refreshChats(notify = true)
            if (failed == 0) ok(callback, Unit) else err(callback, ErrorMapper.addFailed(failed, ids.size))
        }
    }

    /** `/_join #g`: accepts an invitation ([ChatSummary.invited]). Declining is chatAction(Delete). */
    override fun joinGroup(chatId: Long, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        if (!g.invited) return@post refuse(callback, "join_not_invited", ErrorMapper.ALREADY_JOINED)
        // Joining answers the inviter's own queue (APIJoinGroup -> joinConnection): not when that contact is on a relay we don't run (b1).
        if (g.invitedByContactId?.let { foreignRefusal(it) } != null) return@post refuseForeign(callback, ErrorMapper.FOREIGN_RELAY_JOIN)
        val acceptedAt = System.currentTimeMillis()
        sendNetAsync(Commands.joinGroup(g.groupId), callback) { r ->
            when (r) {
                is CoreReply.Result -> {
                    if (r.type != "userAcceptedGroupSent") return@sendNetAsync err(callback, unexpected(r))
                    // The history the group sends once we're connected covers everything up to now (G11).
                    joinAcceptedAt[chatId] = acceptedAt
                    SecuredLog.i(Ev.GROUP_ACTION, "join")
                    refreshChats(notify = true)
                    ok(callback, Unit)
                }
                is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT, AuthCause.EITHER))
                CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
            }
        }
    }

    /**
     * `/_members #g`, with us first. [GroupMember.contactChatId] is the member's 1:1 chat when the core links them to
     * one of our contacts (memberContactId) that is in our chat list. In a group its owner deleted nobody is a member
     * any more: the core keeps the others' rows as they were (xGrpDel changes only ours, Subscriber.hs:3717-3727), so
     * they are reported REMOVED, matching the row's member count of 0.
     */
    override fun members(chatId: Long, callback: SecuredCallback<List<GroupMember>>) = readMembers(chatId, startedRead(callback))

    private fun readMembers(chatId: Long, callback: SecuredCallback<List<GroupMember>>) = post(callback) {
        if (!gate(callback, Needs.STARTED)) return@post
        val groupId = CoreJson.groupIdFromChatId(chatId) ?: return@post err(callback, ErrorMapper.chatGone())
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        when (val r = send(Commands.listMembers(groupId))) {
            is CoreReply.Result -> {
                if (r.type != "groupMembers") return@post err(callback, unexpected(r))
                val marks = foreignMarks()
                val list = CoreJson.parseMembers(r.body).map { m ->
                    val contactChat = m.memberContactId?.takeIf { id -> chatCache[id]?.kind == ChatKind.DIRECT && !isGroupChatId(id) }
                    val status = if (g.deleted) MemberStatus.REMOVED else m.status
                    val foreign = !m.isMe && ForeignRelays.memberMarked(marks, groupId, m.groupMemberId)
                    GroupMember(
                        m.groupMemberId, m.displayName, m.role, status, m.isMe, contactChat, foreign, m.avatar,
                        blockedByMe = m.blockedByMe, blockedByAdmin = m.blockedByAdmin,
                    )
                }
                ok(callback, list)
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.LOAD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** `/_leave #g`: the members are told, the chat stays (status left) until it is deleted. */
    override fun leaveGroup(chatId: Long, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        if (g.invited) return@post refuse(callback, "leave_invited", ErrorMapper.DECLINE_INSTEAD)
        if (g.gone) return@post refuse(callback, "leave_gone", ErrorMapper.ALREADY_LEFT)
        when (val r = send(Commands.leaveGroup(g.groupId))) {
            is CoreReply.Result -> {
                if (r.type != "leftMemberUser") return@post err(callback, unexpected(r))
                SecuredLog.i(Ev.GROUP_ACTION, "leave")
                forgetJoinLinkSoon(chatId)
                refreshChats(notify = true)
                requestUrgentBackup("group", CONTACT_BACKUP_DELAY_MS)
                ok(callback, Unit)
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    // ---- Roles, removal and group links (G3) ----------------------------------------------------------------------

    /**
     * `/_member role #g <groupMemberId> <role>`, after the core's own rule ([GroupRules.roleChangeRefusal]) on a fresh
     * member list. Everyone sees a "X is now <role>" row (ROLE_CHANGED), which arrives as newChatItems.
     */
    override fun setMemberRole(chatId: Long, memberId: Long, role: MemberRole, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        // Everyone is told the new role (b1); removing, leaving and deleting stay possible.
        foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        val members = membersOrErr(g, callback) ?: return@post
        GroupRules.roleChangeRefusal(members.firstOrNull { it.isMe }, members.firstOrNull { !it.isMe && it.groupMemberId == memberId }, role)
            ?.let { return@post refuse(callback, "role", it) }
        chatCommand("member_role", Commands.setMemberRole(g.groupId, memberId, role), "membersRoleUser", callback)
    }

    /**
     * `/_remove #g <groupMemberId> messages=off`, after [GroupRules.removeRefusal]. Members see "X was removed"; the
     * removed member's row gets YOU_REMOVED and their chat stays readable (status removed, can't post) until deleted.
     */
    override fun removeMember(chatId: Long, memberId: Long, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        val members = membersOrErr(g, callback) ?: return@post
        GroupRules.removeRefusal(members.firstOrNull { it.isMe }, members.firstOrNull { !it.isMe && it.groupMemberId == memberId })
            ?.let { return@post refuse(callback, "remove", it) }
        chatCommand("member_remove", Commands.removeMember(g.groupId, memberId), "userDeletedMembers", callback) {
            setForeign(RepairKey.member(g.groupId, memberId), false)
        }
    }

    // ---- Safety: member block and reports (product v1, P11) -------------------------------------------------------

    /**
     * `/_member settings #g <groupMemberId> {"showMessages":..}`, after [GroupRules.blockForMeRefusal] on a fresh member
     * list. Local only: nothing is sent and the member isn't told. The core reads the member's settings with every item,
     * so their messages, older ones included, read as [SecuredMessage.blockedSender] from the next page or event on.
     */
    override fun blockMemberForMe(chatId: Long, memberId: Long, blocked: Boolean, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        val members = membersOrErr(g, callback) ?: return@post
        val target = members.firstOrNull { it.groupMemberId == memberId }
        GroupRules.blockForMeRefusal(members.firstOrNull { it.isMe }, target, blocked)?.let { return@post refuse(callback, "block_me", it) }
        val settings = SafetyJson.memberSettingsUpdate(target?.settingsJson, showMessages = !blocked)
        chatCommand(if (blocked) "block_me" else "unblock_me", Commands.setMemberSettings(g.groupId, memberId, settings), "cmdOk", callback)
    }

    /**
     * `/_block #g <groupMemberId> blocked=on|off`, after [GroupRules.blockForAllRefusal]. Every member is told
     * (x.grp.mem.restrict) and sees a service row; from then on their new messages reach others as placeholders.
     */
    override fun blockMemberForAll(chatId: Long, memberId: Long, blocked: Boolean, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        // Sent to every member, like a role change (b1).
        foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        val members = membersOrErr(g, callback) ?: return@post
        GroupRules.blockForAllRefusal(members.firstOrNull { it.isMe }, members.firstOrNull { it.groupMemberId == memberId })
            ?.let { return@post refuse(callback, "block_all", it) }
        chatCommand(if (blocked) "block_all" else "unblock_all", Commands.blockForAll(g.groupId, memberId, blocked), "membersBlockedForAllUser", callback)
    }

    /**
     * `/_report #g <itemId> reason=<r>[ <comment>]` ([Commands.report]): an end-to-end encrypted message to the group's
     * moderators, admins and owners only, quoting the reported message ([ReportRows]). The comment is sanitised
     * ([InputRules.reportComment]: emoji are dropped, as they can't cross JNI in plain text) and is never logged.
     */
    override fun reportMessage(
        chatId: Long,
        messageId: Long,
        reason: ReportReason,
        comment: String,
        callback: SecuredCallback<Unit>,
    ) = post(callback) {
        if (!ensureRunning(callback)) return@post
        if (chatId == SAVED_MESSAGES_CHAT_ID) return@post refuse(callback, "report_saved", ErrorMapper.NOT_IN_SAVED)
        if (!isGroupChatId(chatId)) return@post refuse(callback, "report_contact", ErrorMapper.REPORT_GROUPS_ONLY)
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        // Its checks read the message (whose it is, how long): not while the read gate covers the group (rk3, finding 4).
        if (readLocked(chatId, callback)) return@post
        if (g.invited) return@post refuse(callback, "report_invited", ErrorMapper.NOT_JOINED)
        if (g.gone) return@post refuse(callback, "report_gone", ErrorMapper.NOT_A_MEMBER)
        if (comment.length > InputRules.MAX_REPORT_COMMENT_CHARS) return@post err(callback, ErrorMapper.invalid(ErrorMapper.REPORT_COMMENT_LENGTH))
        val text = InputRules.reportComment(comment)
        foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
        val item = itemOrErr(chatId, messageId, callback, anyItem = true) ?: return@post
        GroupRules.reportRefusal(item)?.let { return@post refuse(callback, "report_item", it) }
        // The report quotes the whole message, as a reply does (prepareGroupMsg).
        if (!textReplyFits(text, item)) return@post err(callback, ErrorMapper.invalid(ErrorMapper.REPORT_COMMENT_TOO_LONG))
        when (val r = send(Commands.report(g.groupId, messageId, reason, text))) {
            is CoreReply.Result -> {
                // The reply's item sits in our own support scope: never shown to us ([ReportRows]).
                if (r.type != "newChatItems") return@post err(callback, unexpected(r))
                SecuredLog.i(Ev.GROUP_ACTION, "report")
                ok(callback, Unit)
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.SEND))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /**
     * The group's link: the existing one (`/_get link #g`) or a new one (`/_create link #g <role>`). People join as
     * members, or as observers in a channel; an existing link with another role is set right (`/_set link role`).
     * Both the link and the connection request behind it (what a joiner's core reads from the short link) must be
     * on our relay, else the link is deleted and nothing is handed out. The short link is compacted like our invites
     * (`https://<relay>/g#<key>`, the relay's `?p=..&c=..` dropped); without a short link the full link is returned.
     *
     * The read and the create run as one task on the network thread (review of 8c89dfd6, finding 3): its tasks run one
     * at a time in the order issued, so a second call close behind reads the link the first one made (never a second
     * queue on our relay), and a call after [deleteGroupLink] reads only once the delete went through, so it never
     * hands out the link being deleted.
     *
     * K5, "password to join": while it is on, the rule is [GroupRules.linkRefusal]'s table (the owner keeping the locked
     * link gets that link and nothing is made; anyone else is refused). While [setJoinPassword] replaces the link nothing
     * is handed out, and a plain link read on the network thread is handed out only if no join password came meanwhile.
     * While the lock can't say whether it keeps the locked link ([KeptLink.Unknown]) nothing is handed out or made:
     * [ErrorMapper.JOIN_LINK_UNKNOWN], before and after the network thread.
     */
    override fun groupLink(chatId: Long, callback: SecuredCallback<SecuredInvite>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        val kept = when (val k = keptLink(chatId)) {
            KeptLink.Unknown -> return@post refuse(callback, "link_unknown", ErrorMapper.JOIN_LINK_UNKNOWN)
            KeptLink.None -> null
            is KeptLink.Kept -> k.link
        }
        GroupRules.linkRefusal(g, joinPassword = kept != null || GroupLock.joinOn(lockSettingsOf(g)), lockedLinkHere = kept != null)
            ?.let { return@post refuse(callback, "link_role", it) }
        if (chatId in linkChanging) return@post refuse(callback, "link_changing", ErrorMapper.GROUP_LINK_CHANGING)
        // Joins through a link don't pass our check: hand one out only while the group has room under the plan's size.
        if (planRefused(callback, "plan_group_size") { PlanLimitRules.groupLink(it, g.memberCount) }) return@post
        if (kept != null) {
            SecuredLog.i(Ev.GROUP_ACTION, "link_locked")
            return@post ok(callback, SecuredInvite(kept))
        }
        fetchGroupLink(g, callback) { plain ->
            val now = groupCache[chatId] ?: g
            val keptNow = keptLink(chatId)
            when {
                keptNow is KeptLink.Unknown -> refuse(callback, "link_unknown", ErrorMapper.JOIN_LINK_UNKNOWN)
                chatId in linkChanging || keptNow is KeptLink.Kept || GroupLock.joinOn(lockSettingsOf(now)) ->
                    refuse(callback, "link_changing", ErrorMapper.GROUP_LINK_CHANGING)
                else -> ok(callback, SecuredInvite(plain))
            }
        }
    }

    /** The role people join a group's link with: observers in a channel, else members. */
    private fun linkRole(g: CoreGroup): String = if (g.channel) Commands.ROLE_OBSERVER else Commands.ROLE_MEMBER

    /**
     * Engine thread, after the caller's checks: the group's link read or made in one network task ([groupLink]), checked
     * ([handOutGroupLink]), then [then] with it as it is handed out (the short link compacted, else the full link), back on
     * the engine thread. Every failure goes to [callback].
     */
    private fun <T> fetchGroupLink(g: CoreGroup, callback: SecuredCallback<T>, then: (String) -> Unit) {
        val role = linkRole(g)
        netScript(callback, { net ->
            val got = net(Commands.getGroupLink(g.groupId), false)
            // No link yet (StoreError SEGroupLinkNotFound, Store/Groups.hs:342-345): a new one is a new queue on our relay.
            // A link exists: never create a second one (the core would make an unused connection, then refuse).
            if (got is CoreReply.Error && got.error.type == "errorStore" && got.error.detail == "groupLinkNotFound") {
                net(Commands.createGroupLink(g.groupId, role), true) to true
            } else {
                got to false
            }
        }) { (r, created) -> groupLinkReplied(g, role, r, created, callback, then) }
    }

    /** Engine thread: [fetchGroupLink]'s answer from the core, the existing link ([created] false) or a new one. */
    private fun <T> groupLinkReplied(
        g: CoreGroup,
        role: String,
        r: CoreReply,
        created: Boolean,
        callback: SecuredCallback<T>,
        then: (String) -> Unit,
    ) {
        val existing: CoreGroupLink = when (r) {
            is CoreReply.Result -> when {
                created && r.type == "groupLinkCreated" -> return handOutGroupLink(g, CoreJson.parseGroupLink(r.body), role, created = true, callback, then)
                !created && r.type == "groupLink" -> CoreJson.parseGroupLink(r.body) ?: return err(callback, ErrorMapper.engine("group_link.reply"))
                else -> return err(callback, unexpected(r))
            }
            is CoreReply.Error -> return err(callback, coreError(r.error, Op.INVITE, AuthCause.OUR_PASSWORD))
            CoreReply.Invalid -> return err(callback, ErrorMapper.engine("invalid_reply"))
        }
        if (CoreJson.roleWord(existing.role) == role) return handOutGroupLink(g, existing, role, created = false, callback, then)
        // Stored on this phone only (APIGroupLinkMemberRole, Commands.hs:3255-3264): no relay, so the engine thread.
        val fixed = when (val f = send(Commands.setGroupLinkRole(g.groupId, role))) {
            is CoreReply.Result -> if (f.type == "groupLink") CoreJson.parseGroupLink(f.body) else return err(callback, unexpected(f))
            is CoreReply.Error -> return err(callback, coreError(f.error, Op.INVITE))
            CoreReply.Invalid -> return err(callback, ErrorMapper.engine("invalid_reply"))
        }
        SecuredLog.i(Ev.GROUP_ACTION, "link_role_fixed")
        handOutGroupLink(g, fixed, role, created = false, callback, then)
    }

    /**
     * Engine thread: [fetchGroupLink]'s last step. Both the link and its connection request must be on our relay, else the
     * link is deleted and nothing is handed out; a channel link must let people in as observers only.
     */
    private fun <T> handOutGroupLink(
        g: CoreGroup,
        link: CoreGroupLink?,
        role: String,
        created: Boolean,
        callback: SecuredCallback<T>,
        then: (String) -> Unit,
    ) {
        val l = link ?: return err(callback, ErrorMapper.engine("group_link.no_link"))
        val full = l.fullLink
        val approved = full != null && listOfNotNull(full, l.shortLink).all {
            LinkChecker.check(it, config.allowedHosts, config.smpServers) == LinkCheck.Approved
        }
        if (!approved) {
            // Never hand out a link that would bring people to a server we don't run.
            SecuredLog.e(Ev.INVITE_REFUSED, "group_link")
            return sendNetAsync(Commands.deleteGroupLink(g.groupId), callback) {
                err(callback, SecuredError(SecuredError.Kind.UNAPPROVED_RELAY, ErrorMapper.GROUP_LINK_ELSEWHERE))
            }
        }
        if (CoreJson.roleWord(l.role) != role) return err(callback, ErrorMapper.engine("group_link.role"))
        SecuredLog.i(Ev.GROUP_ACTION, if (created) "link_create" else "link_get")
        then(compactInvite(l.shortLink ?: full!!))
    }

    /**
     * `/_delete link #g`. No role or membership check, like the core (APIDeleteGroupLink, Commands.hs:3265-3268): the
     * link is our own, so an admin who was made a member again can still delete the link they made (review #6).
     * No link is not an error: the result is the same. A [groupLink] call made after this reads the link only once the
     * delete went through (both on the one network thread, in order). The locked link this phone keeps for the group goes
     * with it ([dropGroupLink]). Refused while [setJoinPassword] replaces the link (review rk3, finding 6): a delete between
     * its new link and its kept locked link would leave this phone handing out a locked link that opens nothing. Refused
     * as well while the lock can't say whether it keeps a locked link ([KeptLink.Unknown]): the kept one couldn't be
     * forgotten, and would later be handed out opening nothing.
     */
    override fun deleteGroupLink(chatId: Long, callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        if (chatId in linkChanging) return@post refuse(callback, "link_changing", ErrorMapper.GROUP_LINK_CHANGING)
        if (keptLink(chatId) is KeptLink.Unknown) return@post refuse(callback, "link_unknown", ErrorMapper.JOIN_LINK_UNKNOWN)
        dropGroupLink(g, callback) { ok(callback, Unit) }
    }

    /**
     * Engine thread: `/_delete link #g` (no link is not an error), then the locked link this phone keeps for the group
     * forgotten (it opens the link just deleted), then [then] on the engine thread. The forget runs on the phrase thread
     * (the lock's write can wait behind a key stretch) and only when a link is kept. When it can't be written, or the
     * lock stopped being able to say whether one is kept since the caller asked ([KeptLink.Unknown]), [callback] gets the
     * refusal: the group still shows its join password, and the call can be tried again (the delete then finds no link).
     */
    private fun <T> dropGroupLink(g: CoreGroup, callback: SecuredCallback<T>, then: () -> Unit) {
        sendNetAsync(Commands.deleteGroupLink(g.groupId), callback) { r ->
            when (r) {
                is CoreReply.Result -> {
                    if (r.type != "groupLinkDeleted") return@sendNetAsync err(callback, unexpected(r))
                    SecuredLog.i(Ev.GROUP_ACTION, "link_delete")
                }
                is CoreReply.Error -> if (r.error.type != "errorStore" || r.error.detail != "groupLinkNotFound") {
                    return@sendNetAsync err(callback, coreError(r.error, Op.INVITE))
                }
                CoreReply.Invalid -> return@sendNetAsync err(callback, ErrorMapper.engine("invalid_reply"))
            }
            when (keptLink(g.chatId)) {
                KeptLink.None -> return@sendNetAsync then()
                KeptLink.Unknown -> return@sendNetAsync refuse(callback, "link_unknown", ErrorMapper.JOIN_LINK_UNKNOWN)
                is KeptLink.Kept -> Unit
            }
            onPhrase(callback) {
                val forgotten = try {
                    lock.setJoinLink(g.chatId, null)
                    true
                } catch (e: IOException) {
                    false
                }
                post(callback) {
                    if (!forgotten) {
                        SecuredLog.w(Ev.GROUP_ACTION, "join_link_forget_failed")
                        return@post err(callback, ErrorMapper.lockNotSaved())
                    }
                    SecuredLog.i(Ev.GROUP_ACTION, "join_link_forgotten")
                    publishChats()
                    notifyChatsChanged()
                    then()
                }
            }
        }
    }

    /**
     * The group was left or deleted: the locked link kept for it is forgotten, best effort, on the phrase thread. Tried
     * also when the lock can't say whether one is kept ([KeptLink.Unknown]): the lock's own write waits for its file and
     * forgets only from a record it read. The leave never waits for this. A kept link that couldn't be forgotten is
     * harmless: it is never handed out again ([groupLink] refuses a group we left or deleted, and joining again makes a
     * new group row with another chat id), so it only takes a line in the lock's file.
     */
    private fun forgetJoinLinkSoon(chatId: Long) {
        if (keptLink(chatId) is KeptLink.None) return
        val forget = Runnable {
            try {
                lock.setJoinLink(chatId, null)
                SecuredLog.i(Ev.GROUP_ACTION, "join_link_forgotten")
            } catch (e: Exception) {
                SecuredLog.w(Ev.GROUP_ACTION, "join_link_forget_failed")
            }
        }
        try {
            phraseExecutor.execute(forget)
        } catch (e: RejectedExecutionException) {
            SecuredLog.w(Ev.GROUP_ACTION, "join_link_forget_failed")
        }
    }

    /**
     * Joins a group by its link with exactly the request [ConnectPlan] checked (`/_connect <userId> <full> <short>`)
     * -> `sentInvitation`. Nothing shows until the admin's phone answers: then the group appears
     * (groupLinkConnecting, a chat-list event) with the link's role, connecting, and later connected.
     */
    private fun joinGroupLinkOnEngine(join: ConnectPlan.Verdict.JoinGroup, callback: SecuredCallback<Unit>) {
        sendNetAsync(Commands.connectResolved(userId, join.fullLink, join.shortLink), callback) { r ->
            when (r) {
                is CoreReply.Result -> when (r.type) {
                    "sentInvitation" -> {
                        SecuredLog.i(Ev.GROUP_ACTION, "join_link")
                        ok(callback, Unit)
                        refreshChats(notify = true)
                    }
                    else -> err(callback, unexpected(r))
                }
                is CoreReply.Error -> err(callback, coreError(r.error, Op.CONNECT, AuthCause.EITHER))
                CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
            }
        }
    }

    /**
     * The owner sets or removes the group's photo: `/_group_profile #g` with the group's profile as stored now and only its
     * image changed ([CoreJson.groupProfileUpdate]: preferences and every other field kept). Members see "group updated".
     */
    override fun setGroupPhoto(chatId: Long, jpeg: ByteArray?, callback: SecuredCallback<Unit>) {
        // Copied now: the caller may reuse its array while the engine thread works.
        val bytes = jpeg?.copyOf()
        post(callback) {
            if (!ensureRunning(callback)) return@post
            val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
            GroupRules.photoRefusal(g)?.let { return@post refuse(callback, "group_photo", it) }
            bytes?.let { Avatars.outgoingRefusal(it) }?.let { return@post err(callback, it) }
            // Every member gets the new profile (b1).
            foreignRefusal(chatId)?.let { return@post refuseForeign(callback, it) }
            val image = bytes?.let { Avatars.dataUrl(it) }
            updateGroupProfile(if (bytes == null) "group_photo_remove" else "group_photo_set", g, callback) {
                CoreJson.groupProfileUpdate(it, image)
            }
        }
    }

    /**
     * The group's disappearing messages: the owner sets the group preference timedMessages with `/_group_profile #g` (the
     * profile as stored now, only that preference changed: [CoreJson.groupTimerUpdate]); the core then times every
     * member's new messages (groupTimedTTL, Messages.hs:594-597). Anyone else gets NOT_ALLOWED (the core asserts the
     * owner too, runUpdateGroupProfile :4020). Members see "group updated"; the list reload shows the new timer.
     */
    private fun setGroupTimerOnEngine(chatId: Long, ttl: Int?, callback: SecuredCallback<Unit>) {
        val g = groupCache[chatId] ?: return err(callback, ErrorMapper.chatGone())
        GroupRules.timerRefusal(g)?.let { return refuse(callback, "disappearing_group", it) }
        // Every member gets the new profile (b1).
        foreignRefusal(chatId)?.let { return refuseForeign(callback, it) }
        updateGroupProfile(if (ttl == null) "disappearing_group_off" else "disappearing_group", g, callback) {
            CoreJson.groupTimerUpdate(it, ttl)
        }
    }

    /**
     * Engine thread, after the owner's checks: `/_group_profile #g` with [edit] applied to the group's profile as stored
     * now (review of 8c89dfd6, finding 1). For a group with a link the core first saves the new profile
     * (runUpdateGroupProfile, Commands.hs:4025), then writes it into the link's data on our relay (setGroupLinkData',
     * :4043; Internal.hs:1454-1469), and only then sends it to the members. So:
     * - it runs on the network thread (A6) with [NetRetry]'s retry: the relay can take its full timeout;
     * - the profile is read in the same task, so two updates of one group (a photo, a timer) run one after the other
     *   and neither puts back what the other changed;
     * - it is always sent, even when the profile already holds that value: after a relay timeout this phone keeps the
     *   change while the members never got it, and the owner's retry must still send it;
     * - on any failure the chat list is reloaded, so the row shows what this phone stored.
     */
    private fun updateGroupProfile(tag: String, g: CoreGroup, callback: SecuredCallback<Unit>, edit: (JSONObject) -> JSONObject) =
        sendGroupProfile(tag, g, callback, edit) { error -> if (error == null) ok(callback, Unit) else err(callback, error) }

    /**
     * [updateGroupProfile] with the outcome passed to [then] on the engine thread (null: sent) instead of answered, so a
     * longer chain ([setJoinPassword]) can go on. [callback] gets only a store stopped meanwhile ([netScript]). [edit] runs
     * on the network thread: it must read no engine state.
     */
    private fun <T> sendGroupProfile(
        tag: String,
        g: CoreGroup,
        callback: SecuredCallback<T>,
        edit: (JSONObject) -> JSONObject,
        then: (SecuredError?) -> Unit,
    ) {
        val ref = ChatRef.group(g.groupId)
        netScript(callback, { net ->
            val read = net(Commands.getChat(ref, 1), false)
            val current = (read as? CoreReply.Result)?.takeIf { it.type == "apiChat" }
                ?.let { CoreJson.groupInfoOfChat(it.body)?.optJSONObject("groupProfile") }
                ?.takeIf { !it.str("displayName").isNullOrEmpty() }
            read to current?.let { net(Commands.updateGroupProfile(g.groupId, edit(it)), true) }
        }) { (read, update) ->
            if (update == null) {
                // Not sent: the profile couldn't be read.
                return@netScript then(
                    when (read) {
                        is CoreReply.Result -> if (read.type == "apiChat") ErrorMapper.engine("group_profile") else unexpected(read)
                        is CoreReply.Error -> coreError(read.error, Op.CHAT)
                        CoreReply.Invalid -> ErrorMapper.engine("invalid_reply")
                    },
                )
            }
            when (update) {
                is CoreReply.Result ->
                    if (update.type == "groupUpdated") {
                        SecuredLog.i(Ev.CHAT_ACTION, tag)
                        then(null)
                        refreshChats(notify = true)
                        return@netScript
                    } else {
                        then(unexpected(update))
                    }
                is CoreReply.Error -> then(coreError(update.error, Op.CHAT))
                CoreReply.Invalid -> then(ErrorMapper.engine("invalid_reply"))
            }
            // The core may have kept the change (a relay timeout comes after its save): show what it stored.
            refreshSoon()
        }
    }

    // ---- group passwords (K5, research/locks-and-duress.md §3.3): two independent locks, each set by the owner ----
    //
    // "Password to join" locks the group's invite link ([GroupLinkLock]); the owner's phone keeps the locked link in the
    // lock store ([LockAccess.joinLink]). "Password to open" travels to every member in the group profile's fullName
    // ([GroupLock], behind [carrier]) and is checked on each phone ([openGroup]); [contentLocked] keeps the group covered
    // until then. Key stretching runs on the phrase thread, never on the engine or network thread. Logs carry fixed
    // tags only: never a link, a password, a fullName or a check value.

    /** Memory and the lock store only; works while locked for a plan, like the list. */
    override fun groupProtection(chatId: Long, callback: SecuredCallback<GroupProtection>) = post(callback) {
        if (!gate(callback, Needs.LOCAL)) return@post
        val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
        ok(callback, protectionOf(g))
    }

    /**
     * "Password to join" ([SecuredEngine.setJoinPassword]): the group's link is replaced either way; with a password the
     * new one is locked ([GroupLinkLock]) and this phone keeps the locked link ([LockAccess.setJoinLink]).
     *
     * The rule the order keeps: no link of this group is ever handed out plain while it may count as protected, and a
     * failure leaves no plain link anyone was given. Each step runs only after the one before succeeded:
     *
     * | step | what                                                                   | when it fails, the group has                        |
     * |------|------------------------------------------------------------------------|-----------------------------------------------------|
     * | 0    | checks: owner, length, foreign relays, a damaged value, plan, the lock can say whether it keeps a locked link ([KeptLink]), one at a time | what it had: nothing changed |
     * | 1    | the old link deleted on the relay, then the kept locked link forgotten | delete: nothing changed. Forget (or the lock can't say any more): no link; the kept locked link opens nothing |
     * | 2    | with the carrier: the join bit set (or cleared) in the group's profile | no link; the bit as the core stored it (it saves before the relay) |
     * | 3    | a new link made on our relay                                           | no link                                             |
     * | 4    | with a password: locked and kept, on the phrase thread                 | the new link deleted again (best effort), so no link |
     * | 4'   | that delete fails too, the engine stopped during the stretch, or the process dies between steps 3 and 4 | the bit on and a plain link on the relay nobody was given: never handed out (the bit refuses it; without the carrier the group shows no join password) |
     * | 5    | the answer: the locked link, or the new plain link when turned off     |                                                     |
     *
     * The bit goes before the new link: every other phone without the locked link (other owners too) drops its own link
     * as soon as it arrives, and again at later list loads until it is gone ([dropOwnLinkIfJoinLocked]; after a failure,
     * once its back-off has passed); from then on [groupLink] refuses everyone but an owner keeping the locked link; and with
     * the old link gone and the new one not made, the profile update writes no link data on the relay. From step 1 to
     * the answer [groupLink] hands nothing out ([linkChanging]), so step 3's plain link never leaves this phone unlocked.
     */
    override fun setJoinPassword(chatId: Long, password: CharArray?, callback: SecuredCallback<SecuredInvite>) {
        val secret = password?.let { takeSecret(it) }
        val owned = if (secret == null) callback else overwritingOnAnswer(secret, callback)
        val marked = AtomicBoolean(false)
        // The mark goes before the answer is passed on, so a call the screen makes in its callback is answered as usual.
        val answer = SecuredCallback<SecuredInvite> { r ->
            if (marked.get()) linkChanging.remove(chatId)
            owned.onResult(r)
        }
        post(answer) {
            if (!ensureRunning(answer)) return@post
            val g = groupCache[chatId] ?: return@post err(answer, ErrorMapper.chatGone())
            joinPasswordRefusal(g, secret)?.let { (tag, message) -> return@post refuse(answer, tag, message) }
            // The bit goes to every member in the profile (b1).
            if (carrier) foreignRefusal(chatId)?.let { return@post refuseForeign(answer, it) }
            // A new link is handed out at the end: only while the group has room under the plan's size, as [groupLink].
            if (planRefused(answer, "plan_group_size") { PlanLimitRules.groupLink(it, g.memberCount) }) return@post
            // Step 1 forgets the kept locked link: not while the lock can't say whether there is one.
            if (keptLink(chatId) is KeptLink.Unknown) return@post refuse(answer, "link_unknown", ErrorMapper.JOIN_LINK_UNKNOWN)
            if (!linkChanging.add(chatId)) return@post refuse(answer, "link_changing", ErrorMapper.GROUP_LINK_CHANGING)
            marked.set(true)
            SecuredLog.i(Ev.GROUP_ACTION, if (secret == null) "join_password_off" else "join_password_on")
            dropGroupLink(g, answer) { joinBitStep(chatId, secret, answer) }
        }
    }

    /**
     * [setJoinPassword]'s step 0 for [g] and the new [password] (null: off), with its log tag. A damaged value counts as
     * "open password on, nothing opens it"; a join change would have to write it again with "open" off, quietly opening
     * the group for every member, so the owner sets the password to open again first ([setOpenPassword] repairs it).
     */
    private fun joinPasswordRefusal(g: CoreGroup, password: CharArray?): Pair<String, String>? {
        GroupRules.passwordRefusal(g)?.let { return "join_password_role" to it }
        GroupRules.newPasswordRefusal(password)?.let { return "join_password_rule" to it }
        if (carrier && lockSettingsOf(g) == null) return "join_password_damaged" to ErrorMapper.GROUP_LOCK_DAMAGED
        return null
    }

    /** [setJoinPassword]'s step 2, engine thread: the join bit in the group's profile (skipped without the carrier), then step 3. */
    private fun joinBitStep(chatId: Long, secret: CharArray?, answer: SecuredCallback<SecuredInvite>) {
        if (!ensureRunning(answer)) return
        val g = groupCache[chatId] ?: return err(answer, ErrorMapper.chatGone())
        if (!carrier) return newLinkStep(chatId, secret, answer)
        val on = secret != null
        val carry = carrier
        val rounds = openRounds
        // Network thread: the profile as stored now, only the join bit changed (step 0 refused a damaged value).
        val edit = { p: JSONObject ->
            CoreJson.groupLockUpdate(p, GroupLock.editable(CoreJson.groupLockInProfile(p, carry, rounds), on).withJoin(on), carry)
        }
        sendGroupProfile(if (on) "join_bit_on" else "join_bit_off", g, answer, edit) { error ->
            if (error != null) err(answer, error) else newLinkStep(chatId, secret, answer)
        }
    }

    /** [setJoinPassword]'s step 3, engine thread: a new link (the old one is gone); turned off, it is the answer. */
    private fun newLinkStep(chatId: Long, secret: CharArray?, answer: SecuredCallback<SecuredInvite>) {
        if (!ensureRunning(answer)) return
        val g = groupCache[chatId] ?: return err(answer, ErrorMapper.chatGone())
        fetchGroupLink(g, answer) { plain ->
            if (secret == null) return@fetchGroupLink ok(answer, SecuredInvite(plain))
            lockLinkStep(g, plain, secret, answer)
        }
    }

    /**
     * [setJoinPassword]'s step 4: [plain] locked with [secret] and kept, on the phrase thread (the key stretch, then the
     * lock's write); [secret] is overwritten right after the stretch. Any failure deletes the new link again ([undoNewLink]).
     */
    private fun lockLinkStep(g: CoreGroup, plain: String, secret: CharArray, answer: SecuredCallback<SecuredInvite>) {
        // A group link made without a short link is a full link, which can't be locked: fail closed.
        if (!GroupLinkLock.lockable(plain)) {
            SecuredLog.e(Ev.GROUP_ACTION, "join_link_not_lockable")
            return undoNewLink(g, answer, ErrorMapper.engine("group_link.lock"))
        }
        onPhrase(answer) {
            val locked = try {
                GroupLinkLock.lock(plain, secret)
            } catch (e: IllegalArgumentException) {
                null
            } finally {
                secret.fill('\u0000')
            }
            val kept = locked != null && try {
                lock.setJoinLink(g.chatId, locked)
                true
            } catch (e: IOException) {
                false
            } catch (e: IllegalArgumentException) {
                false
            }
            post(answer) {
                // Gated again after the stretch, as every step is (rk3, finding 6): a stop or a wipe that began meanwhile
                // gets neither an answer with the locked link nor a delete sent.
                if (!ensureRunning(answer)) return@post
                when {
                    locked == null -> undoNewLink(g, answer, ErrorMapper.engine("group_link.lock"))
                    !kept -> undoNewLink(g, answer, ErrorMapper.lockNotSaved())
                    else -> {
                        SecuredLog.i(Ev.GROUP_ACTION, "join_link_kept")
                        publishChats()
                        notifyChatsChanged()
                        ok(answer, SecuredInvite(locked))
                    }
                }
            }
        }
    }

    /** [setJoinPassword] failed after step 3: the new link is deleted again (best effort, logged), then [error] is the answer. */
    private fun undoNewLink(g: CoreGroup, answer: SecuredCallback<SecuredInvite>, error: SecuredError) {
        SecuredLog.w(Ev.GROUP_ACTION, "join_link_undo")
        sendNetAsync(Commands.deleteGroupLink(g.groupId), answer) { r ->
            if (!isResult(r, "groupLinkDeleted")) SecuredLog.w(Ev.GROUP_ACTION, "join_link_undo_failed")
            err(answer, error)
        }
    }

    /**
     * "Password to open" ([SecuredEngine.setOpenPassword]): a new check value ([GroupLock.newCheck], a fresh salt; the key
     * stretch on the phrase thread, the password overwritten as soon as it is made) in the group's profile, the join bit
     * kept as the profile holds it. Members see the generic "group updated" row. With the carrier off: NOT_ALLOWED. This
     * phone isn't marked open by it: the owner types it like everyone (marking would go through the lock's duress check).
     */
    override fun setOpenPassword(chatId: Long, password: CharArray?, callback: SecuredCallback<Unit>) {
        val secret = password?.let { takeSecret(it) }
        val answer = if (secret == null) callback else overwritingOnAnswer(secret, callback)
        post(answer) {
            if (!ensureRunning(answer)) return@post
            if (!carrier) return@post refuse(answer, "open_password_off", ErrorMapper.OPEN_PASSWORD_UNAVAILABLE)
            val g = groupCache[chatId] ?: return@post err(answer, ErrorMapper.chatGone())
            GroupRules.passwordRefusal(g)?.let { return@post refuse(answer, "open_password_role", it) }
            GroupRules.newPasswordRefusal(secret)?.let { return@post refuse(answer, "open_password_rule", it) }
            // Every member gets the new profile (b1).
            foreignRefusal(chatId)?.let { return@post refuseForeign(answer, it) }
            if (secret == null) return@post writeOpenPassword(chatId, null, answer)
            onPhrase(answer) {
                val check = try {
                    GroupLock.newCheck(secret)
                } finally {
                    secret.fill('\u0000')
                }
                post(answer) { writeOpenPassword(chatId, check, answer) }
            }
        }
    }

    /** Engine thread, gated again after the phrase thread: [check] (null: off) written as the group's "password to open". */
    private fun writeOpenPassword(chatId: Long, check: CodeCheck.Value?, answer: SecuredCallback<Unit>) {
        if (!ensureRunning(answer)) return
        val g = groupCache[chatId] ?: return err(answer, ErrorMapper.chatGone())
        GroupRules.passwordRefusal(g)?.let { return refuse(answer, "open_password_role", it) }
        // Read here: the edit runs on the network thread. A damaged value is replaced ([GroupLock.editable]) with the join
        // bit this phone knows, so the lock must be able to say: a guess would switch the join password for everyone.
        val joinKept = when (keptLink(chatId)) {
            KeptLink.Unknown -> return refuse(answer, "link_unknown", ErrorMapper.JOIN_LINK_UNKNOWN)
            KeptLink.None -> false
            is KeptLink.Kept -> true
        }
        val carry = carrier
        val rounds = openRounds
        val edit = { p: JSONObject ->
            CoreJson.groupLockUpdate(p, GroupLock.editable(CoreJson.groupLockInProfile(p, carry, rounds), joinKept).withOpen(check), carry)
        }
        updateGroupProfile(if (check == null) "open_password_off" else "open_password_on", g, answer, edit)
    }

    /**
     * Tries [typed] as the group's "password to open". A group with none (the carrier off included) is OPENED without
     * asking the lock. Otherwise the phrase thread asks the lock's one entry point ([LockPurpose.GROUP_OPEN]: the duress
     * code first, the try counted, then [GroupLock.opens]); a damaged value goes the same way and nothing opens it. A lock
     * that can't answer is LOCKED ([ErrorMapper.lockUnavailable]), never OPENED. Works while locked for a plan, like the list.
     *
     * The lock's close count is read here, on the caller's thread, before anything is queued, and carried to the attempt
     * ([GroupCloses]): a [closeGroup] from this moment on keeps the group closed, even one that lands while the engine or
     * phrase thread is still busy (review rk5, finding 2). The lock keeps the count and decides; the engine only carries it.
     */
    override fun openGroup(chatId: Long, typed: CharArray, callback: SecuredCallback<LockAnswer>) {
        val closes = lock as? GroupCloses
        val closedAt = closes?.closesOf(chatId)
        val secret = takeSecret(typed)
        val answer = overwritingOnAnswer(secret, callback)
        post(answer) {
            if (!gate(answer, Needs.LOCAL)) return@post
            val g = groupCache[chatId] ?: return@post err(answer, ErrorMapper.chatGone())
            val settings = lockSettingsOf(g)
            if (!GroupLock.openOn(settings)) return@post ok(answer, LockAnswer.OPENED)
            onPhrase(answer) {
                val opens = { t: CharArray -> GroupLock.opens(t, settings) }
                val tried = try {
                    if (closes != null && closedAt != null) {
                        closes.attemptGroupOpen(chatId, secret, closedAt, opens)
                    } else {
                        // No baseline to carry (the build with no lock): the lock reads its own when the attempt begins.
                        lock.attempt(LockPurpose.GROUP_OPEN, chatId, secret, opens)
                    }
                } catch (e: IOException) {
                    SecuredLog.w(Ev.ACTION_REFUSED, "open_group_lock_unavailable")
                    return@onPhrase err(answer, ErrorMapper.lockUnavailable())
                } finally {
                    secret.fill('\u0000')
                }
                SecuredLog.i(Ev.GROUP_ACTION, "open_group_" + tried.result.name.lowercase())
                // WRONG, WAIT and WIPED are answered as they are (WIPED must reach the screen whatever the engine does).
                // OPENED goes back through the gate, as [connect]'s does: a wipe that began meanwhile answers as it would.
                if (tried.result != LockAnswer.Result.OPENED) return@onPhrase ok(answer, tried)
                post(answer) {
                    if (!gate(answer, Needs.LOCAL)) return@post
                    ok(answer, tried)
                }
            }
        }
    }

    /**
     * Any thread, any engine state: locking a group again never waits for the engine. The lock's listener republishes.
     * A close after [openGroup] was called wins, whether its attempt has begun or not: the lock marks a group open only
     * when no close came since the baseline [openGroup] read (review rk3 and rk5, finding 2; `LockService.closeGroup`).
     */
    override fun closeGroup(chatId: Long) = lock.closeGroup(chatId)

    /** `groupUpdated` (CEvtGroupUpdated, Controller.hs:997): the group as it is now, through [dropOwnLinkIfJoinLocked]. */
    private fun dropOwnLinkOnJoinBit(body: JSONObject) {
        CoreJson.parseGroup(body.optJSONObject("toGroup"))?.let { dropOwnLinkIfJoinLocked(it) }
    }

    /**
     * After every list load while RUNNING (and once on reaching it): each listed group through [dropOwnLinkIfJoinLocked],
     * so a `groupUpdated` this phone missed, a lock that couldn't say before, or a delete that failed long enough ago, is
     * made good at a later load. Groups no longer listed are forgotten.
     */
    private fun dropJoinLockedLinks() {
        if (!carrier) return
        linkDrops.keys.retainAll(groupCache.keys)
        for (g in groupCache.values) dropOwnLinkIfJoinLocked(g)
    }

    /**
     * While a group's "password to join" is on, this phone's own plain link for it is deleted unless it keeps the locked
     * link ([GroupRules.linkMustGo]: any role, the bit as read; review rk3, finding 1). [linkDrops] keeps it to one delete
     * at a time, none once the link is known gone, and after a failure none before [GroupRules.linkDropRetryDue] (review
     * rk4, finding 4: an offline admin's list loads queued a delete each on the one network thread):
     *
     * | the lock's kept link ([KeptLink]) | [linkDrops] for the group | [GroupRules.linkMustGo] | does                                            |
     * |-----------------------------------|---------------------------|-------------------------|-------------------------------------------------|
     * | Unknown                           | any                       | not asked               | nothing, [linkDrops] unchanged: asked again at the next load |
     * | None or Kept                      | any                       | no                      | forgets it: when the bit comes on again, delete again |
     * | None                              | none                      | yes                     | `/_delete link #g` on the network thread -> Sent |
     * | None                              | Failed, retry due         | yes                     | the same -> Sent                                |
     * | None                              | Failed, not due yet       | yes                     | nothing                                         |
     * | None                              | Sent or Gone              | yes                     | nothing                                         |
     *
     * The reply: deleted, or no link ("not found") -> Gone; anything else (an error, a crash) -> Failed at [elapsedMs].
     * Every Failed is forgotten on reaching RUNNING ([afterRunning]), and a stop or a new store forgets everything.
     * Engine thread.
     */
    private fun dropOwnLinkIfJoinLocked(g: CoreGroup) {
        if (!carrier || state != EngineState.RUNNING || ctrl == 0L) return
        val id = g.chatId
        val kept = keptLink(id)
        // "Not known" is never "none" (review rk4, finding 1): a broken or loading lock deletes nothing.
        if (kept is KeptLink.Unknown) return
        val joinBit = lockSettingsOf(g)?.join == true
        if (!GroupRules.linkMustGo(g, joinBit, lockedLinkHere = kept is KeptLink.Kept, changing = id in linkChanging)) {
            linkDrops.remove(id)
            return
        }
        when (val drop = linkDrops[id]) {
            null -> Unit
            is LinkDrop.Failed -> if (!GroupRules.linkDropRetryDue(drop.atMs, elapsedMs())) return
            LinkDrop.Sent, LinkDrop.Gone -> return
        }
        linkDrops[id] = LinkDrop.Sent
        // Only a reply that never comes back here reaches this callback (a crash; a stop has already forgotten it).
        val unanswered = SecuredCallback<Unit> {
            try {
                post { if (linkDrops[id] === LinkDrop.Sent) linkDrops[id] = LinkDrop.Failed(elapsedMs()) }
            } catch (e: RejectedExecutionException) {
                // The engine thread has ended: nothing is left to retry.
            }
        }
        sendNetAsync(Commands.deleteGroupLink(g.groupId), unanswered) { r ->
            val gone = when {
                isResult(r, "groupLinkDeleted") -> {
                    SecuredLog.i(Ev.GROUP_ACTION, "link_dropped_join_password")
                    true
                }
                r is CoreReply.Error && r.error.detail == "groupLinkNotFound" -> true
                else -> {
                    SecuredLog.w(Ev.GROUP_ACTION, "link_drop_failed")
                    false
                }
            }
            if (linkDrops[id] === LinkDrop.Sent) {
                linkDrops[id] = if (gone) LinkDrop.Gone else LinkDrop.Failed(elapsedMs())
            }
        }
    }

    /**
     * `/_get item info` (any chat): times and status as the chat shows the message, earlier versions after edits, and
     * for our own group messages each member's delivery, named from a fresh `/_members` (rows of members the core no
     * longer lists are left out, as the official app does). Version texts are user content: never logged.
     */
    override fun messageInfo(chatId: Long, messageId: Long, callback: SecuredCallback<MessageInfo>) =
        readMessageInfo(chatId, messageId, startedRead(callback))

    private fun readMessageInfo(chatId: Long, messageId: Long, callback: SecuredCallback<MessageInfo>) = post(callback) {
        if (!gate(callback, Needs.STARTED)) return@post
        if (readLocked(chatId, callback)) return@post
        val ref = refOf(chatId) ?: return@post err(callback, ErrorMapper.chatGone())
        val info = when (val r = send(Commands.itemInfo(ref, messageId))) {
            is CoreReply.Result ->
                if (r.type == "chatItemInfo") CoreJson.parseMessageInfo(r.body) ?: return@post err(callback, ErrorMapper.engine("item_info"))
                else return@post err(callback, unexpected(r))
            is CoreReply.Error -> return@post err(callback, coreError(r.error, Op.LOAD))
            CoreReply.Invalid -> return@post err(callback, ErrorMapper.engine("invalid_reply"))
        }
        // As the chat shows it: our own earlier messages in a rejoin's history, a group message that had no recipients.
        val item = localView(listOf(info.item)).single()
        if (item.chatId != chatId || item.itemId != messageId || !item.shown) return@post err(callback, ErrorMapper.messageGone())
        val rows = info.deliveries?.takeIf { item.group && item.outgoing && !item.earlierOwn && it.isNotEmpty() }
        val deliveries = if (rows == null) emptyList() else {
            val g = groupCache[chatId] ?: return@post err(callback, ErrorMapper.chatGone())
            val names = (membersOrErr(g, callback) ?: return@post).filter { !it.isMe }.associate { it.groupMemberId to it.displayName }
            rows.mapNotNull { (memberId, status) -> names[memberId]?.let { MemberDelivery(memberId, it, status) } }
        }
        SecuredLog.i(Ev.ITEM_ACTION, "info", info.versions.size)
        ok(callback, MessageInfo(item.timeMs, info.createdAtMs.takeIf { it > 0 } ?: item.timeMs, item.status, deliveries, info.versions))
    }

    /** `/_members #g` parsed (us first), or null after reporting an error to [callback]. */
    private fun <T> membersOrErr(g: CoreGroup, callback: SecuredCallback<T>): List<CoreMember>? {
        when (val r = send(Commands.listMembers(g.groupId))) {
            is CoreReply.Result -> {
                if (r.type == "groupMembers") return CoreJson.parseMembers(r.body)
                err(callback, unexpected(r))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.LOAD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
        return null
    }

    // =============================================================================================================
    // 12-word backup (docs/recovery-phrase-plan.md). Network and sealing on the backup thread; Keystore and phrase
    // work on the phrase thread, so it never waits behind an upload; export, import and the per-contact repair on the
    // engine thread. Nothing here logs words, ids, keys, URLs, server tags or archives.
    // =============================================================================================================

    override fun backupState(): BackupState = backupStatus ?: synchronized(backupLock) {
        backupStatus ?: loadBackupState().also { backupStatus = it }
    }

    override fun newPhrase(callback: SecuredCallback<List<String>>) = onPhrase(callback) {
        val entropy = Bip39.newEntropy()
        try {
            ok(callback, Bip39.toWords(entropy))
        } finally {
            entropy.fill(0)
        }
    }

    override fun enableBackup(words: List<String>, callback: SecuredCallback<Unit>) = onPhrase(callback) { enableOnPhraseThread(words, callback) }

    /** On the phrase thread: the 30-second unlock window must not run out behind a 20 MB upload or a restore. */
    override fun showPhrase(callback: SecuredCallback<List<String>>) = onPhrase(callback) {
        val entropy = try {
            vault.loadEntropy()
        } catch (e: KeyVault.NeedsUnlock) {
            SecuredLog.i(Ev.PHRASE_REFUSED, "needs_unlock")
            return@onPhrase err(callback, ErrorMapper.needsUnlock())
        } catch (e: KeyVault.Invalidated) {
            SecuredLog.w(Ev.PHRASE_REFUSED, "invalidated")
            return@onPhrase err(callback, ErrorMapper.notAllowed(ErrorMapper.PHRASE_INVALIDATED))
        } catch (e: KeyVault.Missing) {
            return@onPhrase err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_OFF))
        } catch (e: KeyVault.Unavailable) {
            SecuredLog.w(Ev.PHRASE_REFUSED, e.reason)
            return@onPhrase err(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE))
        }
        try {
            SecuredLog.i(Ev.PHRASE_SHOWN)
            ok(callback, Bip39.toWords(entropy))
        } finally {
            entropy.fill(0)
        }
    }

    /** Skips the server-tag check, and on success makes this phone the backup phone again (clears otherPhone). */
    override fun backupNow(callback: SecuredCallback<Unit>) {
        if (backupClient == null) return err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED))
        if (!backupState().enabled) return err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_OFF))
        if (state != EngineState.RUNNING) return err(callback, ErrorMapper.notRunning(state))
        onWorker(callback) { beginAttemptOnWorker("now", manual = true, callback = callback) }
    }

    /**
     * Turns backup off. The server copy's id is queued for deletion (with the tag of this phone's last upload) before
     * the DELETE, so a failed delete is retried later ([retryPendingDeletes]); the words and keys on this phone go
     * either way. Only this phone's own last copy is deleted: a copy another phone made with the same words stays
     * (R6.3, [deleteIfOurs]). When the server copy is still there, the result says so instead of claiming it was
     * deleted (finding 7).
     */
    override fun disableBackup(callback: SecuredCallback<Unit>) = onWorker(callback) {
        val copy = removeServerCopy(queueFailure = true)
        when (copy) {
            ServerCopy.NOT_CONFIGURED -> return@onWorker err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED))
            // Nothing could remember the id for a later try: change nothing, so the user can try again.
            ServerCopy.FAILED -> return@onWorker err(callback, SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.SERVER_COPY_KEEP_ON))
            // D5: the id couldn't be read just now, so nothing could be queued either: change nothing, try again.
            ServerCopy.KEY_BUSY -> return@onWorker err(callback, ErrorMapper.keystoreBusy())
            else -> Unit
        }
        val notDeleted = copy.stayed()
        turnOffBackupHere(notDeleted)
        if (notDeleted != null) err(callback, notDeleted) else ok(callback, Unit)
        if (notDeleted == null) retryPendingDeletes()
    }

    /**
     * Backup thread: deletes this phone's own last server copy ([deleteIfOurs], R6.3), for "turn off backup" and "Delete
     * Secured profile" alike. With [queueFailure] its id is queued for [retryPendingDeletes] before the DELETE (with the
     * tag of this phone's last upload) and stays queued when the delete fails, so turning off can go ahead; without it
     * nothing is remembered and a failure changes nothing ([ServerCopy.FAILED]). The words on this phone stay either way.
     */
    private fun removeServerCopy(queueFailure: Boolean): ServerCopy {
        val secrets = try {
            vault.loadSecrets()
        } catch (e: KeyVault.Unavailable) {
            // D5: gone for good, the id that names the server copy went with the key: it can't be deleted from here, and
            // the caller goes on. A failure that may pass changes nothing: the caller stops, and a retry can work.
            SecuredLog.w(Ev.BACKUP_FAILED, if (e.forGood) "delete_unreadable" else "delete_key_busy")
            return if (e.forGood) ServerCopy.UNREADABLE else ServerCopy.KEY_BUSY
        }
        if (secrets == null) return ServerCopy.NONE
        val id = secrets.id
        secrets.wipe()
        val client = backupClient ?: return ServerCopy.NOT_CONFIGURED
        val tag = when (val read = backupStore.serverTagRead(id)) {
            is BackupStore.TagRead.Tag -> read.tag
            BackupStore.TagRead.Absent -> null
            // The tag that proves the copy is ours can't be read just now: deciding without it would keep our own copy
            // as another phone's while this phone forgets it. Change nothing; the caller stops and a retry can work.
            BackupStore.TagRead.Busy -> {
                SecuredLog.w(Ev.BACKUP_FAILED, "delete_tag_busy")
                return ServerCopy.KEY_BUSY
            }
        }
        val queued = queueFailure && backupStore.addPendingDelete(id, tag)
        return when (val outcome = deleteIfOurs(client, id, tag)) {
            DeleteOutcome.Deleted, DeleteOutcome.Gone -> {
                if (queueFailure && !backupStore.removePendingDelete(id)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "delete_queue")
                ServerCopy.DELETED
            }
            DeleteOutcome.Kept -> {
                if (queueFailure && !backupStore.removePendingDelete(id)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "delete_queue")
                ServerCopy.KEPT
            }
            is DeleteOutcome.Failed -> {
                SecuredLog.w(Ev.BACKUP_FAILED, "delete_" + outcome.failure.name.lowercase(), outcome.code)
                if (queued) ServerCopy.FAILED_QUEUED else ServerCopy.FAILED
            }
        }
    }

    /**
     * Backup thread: the words, keys and backup state leave this phone, after [removeServerCopy] dealt with the server
     * copy. [notDeleted]: what stayed there ([ServerCopy.stayed]), kept as the backup state's last error.
     */
    private fun turnOffBackupHere(notDeleted: SecuredError?) {
        if (!vault.deleteAll()) SecuredLog.w(Ev.BACKUP_IO_FAILED, "delete")
        backupStore.reset()
        cancelAutoTimer()
        SecuredLog.i(Ev.BACKUP_DISABLED, if (notDeleted != null) "server_copy_kept" else null)
        publishBackupState { BackupState(lastError = notDeleted?.message) }
    }

    /** Keeps the downloaded (still sealed) copy for a short while, so a restore right after it skips a second GET (R6.7). */
    override fun findBackup(words: List<String>, callback: SecuredCallback<BackupInfo>) = onWorker(callback) {
        val client = backupClient ?: return@onWorker err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED))
        val secrets = Kdf.secretsFromWords(words) ?: return@onWorker err(callback, ErrorMapper.wrongPhrase())
        try {
            when (val f = fetchBackup(client, secrets, keep = true)) {
                is Fetched.Ok -> {
                    f.payload.archive.fill(0)
                    ok(callback, BackupInfo(f.payload.createdAtMs))
                }
                is Fetched.Failed -> err(callback, f.error)
            }
        } finally {
            secrets.wipe()
        }
    }

    override fun restore(words: List<String>, callback: SecuredCallback<Unit>) = onWorker(callback) { restoreOnWorker(words, callback) }

    override fun phraseSuggestions(prefix: String, limit: Int): List<String> = try {
        Bip39.suggestions(prefix, limit.coerceAtMost(Bip39.words.size))
    } catch (e: Exception) {
        emptyList()
    }

    private fun loadBackupState(): BackupState {
        val meta = backupStore.meta()
        return BackupState(
            enabled = vault.hasSecrets(),
            lastBackupMs = meta.lastBackupMs,
            lastError = ErrorMapper.backupErrorText(meta.error),
            running = false,
            otherPhone = meta.otherPhone,
            sizeBytes = meta.sizeBytes,
        ).withSizeStop()
    }

    /** Every change of the backup state shown goes through here; "stopped for size" is then read from the record. */
    private fun publishBackupState(change: (BackupState) -> BackupState) {
        synchronized(backupLock) { backupStatus = change(backupState()).withSizeStop() }
        tellListeners { it.onBackupStateChanged() }
    }

    /**
     * B7, D10: "stopped for size" ([BackupState.tooLarge]) is the saved record's last error, never a flag of its own, so
     * what is shown always says what the next start would read: another phone's upload, a Keystore failure or a success
     * replaces it, and a write that failed leaves it. Off, nothing is stopped.
     */
    private fun BackupState.withSizeStop(): BackupState =
        copy(tooLarge = enabled && backupStore.meta().error == BackupStore.TOO_LARGE)

    /**
     * Phrase thread. Stores the words (screen-lock key) and the id+key (no-auth key), then asks the backup thread for
     * the first upload. A changed phrase queues the old server copy for deletion once the new words are stored, before
     * the first upload: it must not stay restorable with the old words, even when that upload fails (finding 7). When
     * storing the new words fails, nothing is queued and the old copy stays (R6.8).
     */
    private fun enableOnPhraseThread(words: List<String>, callback: SecuredCallback<Unit>) {
        if (backupClient == null) return err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED))
        if (state != EngineState.RUNNING) return err(callback, ErrorMapper.notRunning(state))
        val entropy = Bip39.toEntropy(words) ?: return err(callback, ErrorMapper.wrongPhrase())
        val secrets = Kdf.secretsFromWords(words)
        try {
            if (secrets == null) return err(callback, ErrorMapper.wrongPhrase())
            if (!vault.deviceSecure()) return err(callback, ErrorMapper.notAllowed(ErrorMapper.NO_SCREEN_LOCK))
            val previous = try {
                vault.loadSecrets()
            } catch (e: KeyVault.Unavailable) {
                null
            }
            val previousId = previous?.id
            previous?.wipe()
            val sameBackup = previousId == secrets.id
            val obsoleteId = previousId?.takeIf { !sameBackup }
            // The tag of this phone's last upload of the old copy, read before the new backup forgets it (R6.3).
            val obsoleteTag = obsoleteId?.let { backupStore.serverTag(it) }
            // These words may have been turned off on this phone before: their copy is wanted again.
            backupStore.removePendingDelete(secrets.id)
            try {
                vault.storeEntropy(entropy)
                vault.storeSecrets(secrets)
            } catch (e: KeyVault.Unavailable) {
                // Never leave words of one phrase next to the keys of another: start again from nothing.
                vault.deleteAll()
                backupStore.reset()
                publishBackupState { BackupState(lastError = ErrorMapper.KEYSTORE) }
                SecuredLog.e(Ev.VAULT_FAILED, e.reason)
                return err(
                    callback,
                    if (e.reason == "no_screen_lock") ErrorMapper.notAllowed(ErrorMapper.NO_SCREEN_LOCK)
                    else SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE),
                )
            }
            // Both stored: only now may the old copy go (R6.8).
            val queued = obsoleteId == null || backupStore.addPendingDelete(obsoleteId, obsoleteTag)
            if (!sameBackup) {
                // A new backup: nothing uploaded yet, no tag, no pause, no backoff.
                backupStore.update { BackupStore.Meta(counter = it.counter, dirty = true) }
                backupStore.setServerTag(secrets.id, null)
            }
            publishBackupState {
                BackupState(
                    enabled = true,
                    lastBackupMs = if (sameBackup) it.lastBackupMs else null,
                    otherPhone = sameBackup && it.otherPhone,
                )
            }
            SecuredLog.i(Ev.BACKUP_ENABLED)
            if (obsoleteId != null && !queued) worker.execute { deleteOldCopyOnWorker(obsoleteId, obsoleteTag) }
            onWorker(callback) { beginAttemptOnWorker("enable", manual = true, callback = callback) }
        } finally {
            entropy.fill(0)
            secrets?.wipe()
        }
    }

    /**
     * Backup thread. One upload at a time:
     *  1. HEAD the server copy while the chat still runs: no answer means no pause and a later try (finding 5); a busy
     *     server (429/503) gets one more HEAD after [BUSY_RETRY_MS], not counted as a failure (R6.7);
     *  2. automatic uploads compare its tag with this phone's last one; when the tag doesn't prove it, the copy is
     *     downloaded and its counter decides ([verifyServerCopy], R6.2), so a copy that another phone made with the
     *     same words is never overwritten (finding 4) and a lost tag never stops uploads; [manual] ("Back up now",
     *     turning backup on) and the first upload after a restore skip that check;
     *  3. the export on the engine thread ([startBackupOnEngine]), then the upload back here ([uploadOnWorker]).
     * Every path ends in [failAttempt], [pauseForOtherPhone] or the success branch of [uploadOnWorker].
     */
    private fun beginAttemptOnWorker(reason: String, manual: Boolean, callback: SecuredCallback<Unit>?) {
        val client = backupClient ?: run {
            callback?.let { err(it, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED)) }
            return
        }
        synchronized(backupLock) {
            if (attemptRunning) {
                // Manual requests get their own upload right after the running one ([endAttempt]).
                if (manual && callback != null) waitingManual.add(callback)
                return
            }
            attemptRunning = true
            firstUrgentMs = 0L
            autoTimer?.cancel(false)
            autoTimer = null
        }
        try {
            if (state != EngineState.RUNNING) return failAttempt(callback, ErrorMapper.notRunning(state), null, manual)
            val meta = backupStore.meta()
            if (!manual && BackupStore.autoPaused(meta)) return endAttempt()
            val secrets = try {
                vault.loadSecrets()
            } catch (e: KeyVault.Unavailable) {
                SecuredLog.e(Ev.VAULT_FAILED, e.reason)
                return failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE), "keystore", manual)
            } ?: return failAttempt(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_OFF), null, manual)
            val id = secrets.id
            if (!manual) backupStore.update { it.copy(lastAttemptMs = System.currentTimeMillis()) }
            SecuredLog.i(Ev.BACKUP_STARTED, reason)
            publishBackupState { it.copy(running = true) }
            var probe = client.head(id)
            if (probe is BackupClient.Probe.Failed && probe.failure == BackupClient.Failure.BUSY) {
                SecuredLog.w(Ev.BACKUP_FAILED, "probe_busy_retry", probe.code)
                sleepQuietly(BUSY_RETRY_MS)
                probe = client.head(id)
            }
            var check = BackupClient.tagDecision(probe, backupStore.serverTag(id), skipCheck = manual || meta.unconditional)
            if (check == BackupClient.Check.VERIFY) {
                val verified = try {
                    verifyServerCopy(client, secrets)
                } finally {
                    secrets.wipe()
                }
                check = verified.first
                verified.second?.let { probe = it }
            } else {
                secrets.wipe()
            }
            when (check) {
                BackupClient.Check.UPLOAD -> post {
                    try {
                        startBackupOnEngine(manual, callback)
                    } catch (t: Throwable) {
                        SecuredLog.crash(Ev.BACKUP_FAILED, t)
                        failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_FAILED), "internal", manual)
                    }
                }
                BackupClient.Check.OTHER_PHONE -> pauseForOtherPhone()
                // verifyServerCopy never returns VERIFY; kept for an exhaustive when.
                BackupClient.Check.VERIFY -> {
                    SecuredLog.w(Ev.BACKUP_FAILED, "no_tag")
                    failAttempt(callback, SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.BACKUP_SERVER_ODD), "no_tag", manual)
                }
                BackupClient.Check.UNREACHABLE -> {
                    val f = probe as? BackupClient.Probe.Failed ?: BackupClient.Probe.Failed(BackupClient.Failure.NETWORK, 0)
                    SecuredLog.w(Ev.BACKUP_FAILED, "probe_" + f.failure.name.lowercase(), f.code)
                    failAttempt(callback, ErrorMapper.backupHttp(f.failure.name, f.code), failureCode(f.failure, f.code), manual)
                }
            }
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
            failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_FAILED), "internal", manual)
        }
    }

    private class Exported(val archive: ByteArray, val dbKey: String, val createdAtMs: Long)

    /**
     * Backup thread, R6.2 part B: the stored copy's tag doesn't prove it is this phone's (another tag, none stored or
     * none sent). Download it once, open it and compare its counter with this phone's ([BackupClient.counterDecision]).
     * Ours: keep its tag and upload. Higher: another phone uploaded after us. A copy nobody can open (damaged or not
     * ours to read) can't be restored by anyone, so it is replaced. Returns the check and, for UNREACHABLE, the failure.
     */
    private fun verifyServerCopy(client: BackupServer, secrets: BackupSecrets): Pair<BackupClient.Check, BackupClient.Probe.Failed?> {
        val download = try {
            client.get(secrets.id)
        } catch (e: BackupClient.HttpFailure) {
            // Gone since the HEAD: nothing to overwrite.
            if (e.failure == BackupClient.Failure.NOT_FOUND) return BackupClient.Check.UPLOAD to null
            SecuredLog.w(Ev.BACKUP_FAILED, "verify_" + e.failure.name.lowercase(), e.code)
            return BackupClient.Check.UNREACHABLE to BackupClient.Probe.Failed(e.failure, e.code)
        }
        return when (val o = Envelope.open(secrets.key, download.body)) {
            is Envelope.Opened.Ok -> {
                val counter = o.payload.counter
                o.payload.archive.fill(0)
                backupStore.noteSeen(secrets.id, counter)
                val decision = BackupClient.counterDecision(counter, backupStore.meta().counter)
                if (decision == BackupClient.Check.UPLOAD) {
                    if (!backupStore.setServerTag(secrets.id, download.etag)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "tag")
                    SecuredLog.i(Ev.BACKUP_STARTED, "verify_ours")
                } else {
                    SecuredLog.w(Ev.BACKUP_FAILED, "verify_other")
                }
                decision to null
            }
            Envelope.Opened.BadKey, Envelope.Opened.BadFormat -> {
                SecuredLog.w(Ev.BACKUP_FAILED, "verify_damaged")
                BackupClient.Check.UPLOAD to null
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** What happened to a server copy we wanted gone ([deleteIfOurs]). */
    private sealed class DeleteOutcome {
        object Deleted : DeleteOutcome()
        /** Nothing stored. */
        object Gone : DeleteOutcome()
        /** Another phone's copy, or one this phone can't prove is its own: left alone. */
        object Kept : DeleteOutcome()
        class Failed(val failure: BackupClient.Failure, val code: Int) : DeleteOutcome()
    }

    /**
     * Backup thread, R6.3: HEAD first, DELETE only when the stored copy carries [tag], the tag of this phone's last
     * upload of [id]. A copy another phone uploaded with the same words is never deleted from here.
     */
    private fun deleteIfOurs(client: BackupServer, id: String, tag: String?): DeleteOutcome {
        val probe = client.head(id)
        return when (BackupClient.deleteDecision(probe, tag)) {
            BackupClient.Del.GONE -> DeleteOutcome.Gone
            BackupClient.Del.KEEP -> DeleteOutcome.Kept
            BackupClient.Del.RETRY -> {
                val f = probe as? BackupClient.Probe.Failed ?: BackupClient.Probe.Failed(BackupClient.Failure.NETWORK, 0)
                DeleteOutcome.Failed(f.failure, f.code)
            }
            BackupClient.Del.DELETE -> try {
                client.delete(id)
                DeleteOutcome.Deleted
            } catch (e: BackupClient.HttpFailure) {
                DeleteOutcome.Failed(e.failure, e.code)
            }
        }
    }

    /**
     * Engine thread. One backup: stop the chat, point the files folder at an empty folder (text-only backup), export,
     * put the folders back, start the chat again, then hand the archive to the backup thread for sealing and upload.
     * Any failure to resume stops Secured (fail closed) rather than leave it half configured.
     */
    private fun startBackupOnEngine(manual: Boolean, callback: SecuredCallback<Unit>?) {
        if (state != EngineState.RUNNING || ctrl == 0L || !chatStarted) {
            return failAttempt(callback, ErrorMapper.notRunning(state), null, manual)
        }
        if (!vault.hasSecrets()) return failAttempt(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_OFF), null, manual)
        val dbKey = try {
            databaseKey(true)
        } catch (f: DbKeyStore.KeyFailure) {
            return failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE), "keystore", manual)
        }
        // Everything up to now is in this export; later changes set the flag (and count as new urgent requests) again.
        backupStore.update { it.copy(dirty = false) }
        val seq = synchronized(backupLock) { urgentSeq }
        val createdAt = System.currentTimeMillis()
        val dir = dataDir
        val temp = File(dir, "tmp")
        val work = File(temp, "backup-" + randomTag())
        val emptyFiles = File(work, "files")
        val emptyAssets = File(work, "assets")
        val zip = File(temp, "backup-" + randomTag() + ".zip")
        var archive: ByteArray? = null
        var failure: SecuredError? = null
        var failTag: String? = null

        // A6: no network command runs while the chat is stopped for the export; one in flight finishes first.
        val pause = netLock.writeLock()
        pause.lock()
        // 1. Export needs a stopped chat (Commands.hs:610 checkChatStopped).
        send(Commands.STOP_CHAT)
        chatStarted = false
        try {
            // /_stop cancels the agent's threads in a forked thread (Commands.hs:353): let them finish first.
            Thread.sleep(STOP_SETTLE_MS)
            // 2. exportArchive copies the files folder and assets/wallpapers (Archive.hs:61-65, listDirectory fails
            //    on a missing folder): point both at empty folders that exist.
            if (!File(emptyAssets, "wallpapers").mkdirs() || !emptyFiles.mkdirs()) throw IllegalStateException("mkdir")
            if (!isResult(send(filePathsCommand(emptyFiles, temp, emptyAssets)), "cmdOk")) {
                failTag = "file_paths"
            } else {
                // 3. The zip of both SQLCipher databases (Archive.hs:55-70).
                val r = send(Commands.exportArchive(zip.absolutePath, temp.absolutePath))
                if (r is CoreReply.Result && r.type == "archiveExported") {
                    val errors = CoreJson.archiveErrorCount(r.body)
                    if (errors > 0) SecuredLog.w(Ev.BACKUP_EXPORTED, "file_errors", errors)
                    val size = zip.length()
                    if (!zip.isFile || size <= 0) {
                        failTag = "export_empty"
                    } else if (size > Envelope.MAX_ARCHIVE_BYTES) {
                        failTag = BackupStore.TOO_LARGE
                        failure = SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_TOO_LARGE)
                    } else {
                        archive = zip.readBytes()
                        SecuredLog.i(Ev.BACKUP_EXPORTED)
                    }
                } else {
                    failTag = "export_" + replyTag(r)
                }
            }
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
            failTag = failTag ?: "export_internal"
        } finally {
            try {
                // 4. Normal folders back, plaintext gone, chat running again.
                val pathsBack = isResult(send(filePathsCommand(File(dir, "files"), temp, File(dir, "assets"))), "cmdOk")
                zip.delete()
                work.deleteRecursively()
                if (!pathsBack || !resumeAfterPause()) {
                    archive?.fill(0)
                    archive = null
                    if (pathsBack) SecuredLog.e(Ev.BACKUP_FAILED, "resume") else SecuredLog.e(Ev.BACKUP_FAILED, "file_paths_back")
                    abortAfterPause(if (pathsBack) "resume" else "file_paths_back")
                }
            } finally {
                pause.unlock()
            }
        }
        val bytes = archive
        if (bytes == null) {
            SecuredLog.e(Ev.BACKUP_FAILED, failTag ?: "export")
            val code = if (failTag == BackupStore.TOO_LARGE) BackupStore.TOO_LARGE else "export"
            return failAttempt(callback, failure ?: SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_FAILED), code, manual)
        }
        val exported = Exported(bytes, dbKey, createdAt)
        worker.execute {
            try {
                uploadOnWorker(exported, manual, callback, seq)
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.BACKUP_FAILED, t)
                exported.archive.fill(0)
                failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_FAILED), "internal", manual)
            }
        }
    }

    /**
     * Backup thread: seal with the backup key, PUT with a `Date` header and keep the copy's tag that the PUT returns
     * ([BackupClient.put], computed like nginx does: no HEAD that could fail and leave no tag, R6.2). A busy server gets
     * one more PUT after [BUSY_RETRY_MS] (R6.7). The plaintext archive is wiped from memory afterwards. [seq]: the
     * urgent request count when the export ran; a newer request keeps the next upload owed.
     */
    private fun uploadOnWorker(ex: Exported, manual: Boolean, callback: SecuredCallback<Unit>?, seq: Long) {
        // For the erase note ([OwedEraseSender.release]): a wipe that comes during this upload keeps what it noted.
        val began = WipeLatch.generation
        val client = backupClient
        var unreadable = false
        val secrets = try {
            vault.loadSecrets()
        } catch (e: KeyVault.Unavailable) {
            SecuredLog.e(Ev.VAULT_FAILED, e.reason)
            unreadable = true
            null
        }
        try {
            if (client == null) return failAttempt(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED), null, manual)
            if (unreadable) return failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE), "keystore", manual)
            // Turned off while exporting: nothing to upload.
            if (secrets == null) return failAttempt(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_OFF), null, manual)
            val counter = maxOf(backupStore.meta().counter, backupStore.highestSeen(secrets.id) ?: 0L) + 1
            if (!backupStore.update { it.copy(counter = counter) }) {
                return failAttempt(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.STORAGE), "storage", manual)
            }
            val sealed = Envelope.seal(secrets.key, Envelope.Payload(ex.createdAtMs, counter, ex.dbKey, ex.archive))
            ex.archive.fill(0)
            val tag = try {
                putOnce(client, secrets.id, sealed)
            } catch (e: BackupClient.HttpFailure) {
                if (e.failure != BackupClient.Failure.BUSY) throw e
                SecuredLog.w(Ev.BACKUP_FAILED, "upload_busy_retry", e.code)
                sleepQuietly(BUSY_RETRY_MS)
                // A second failure is reported (and counted) as usual by the catch below.
                putOnce(client, secrets.id, sealed)
            }
            backupStore.noteSeen(secrets.id, counter)
            if (!backupStore.setServerTag(secrets.id, tag)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "tag")
            // The server copy under this id is this profile's again: an earlier erase no longer owes its deletion.
            owedErase.release(secrets.id, began)
            // One block with requestUrgentBackup's: a request between reading the count and writing the flag would
            // otherwise be lost (R6.4). Lock order backupLock -> store, as in scheduleAuto.
            synchronized(backupLock) {
                val stillOwed = urgentSeq != seq
                backupStore.update {
                    it.copy(
                        lastBackupMs = ex.createdAtMs, error = null, failures = 0, otherPhone = false, unconditional = false,
                        urgent = it.urgent && stillOwed, sizeBytes = sealed.size.toLong(),
                    )
                }
            }
            SecuredLog.i(Ev.BACKUP_UPLOADED, count = sealed.size / 1024)
            publishBackupState {
                it.copy(running = false, lastBackupMs = ex.createdAtMs, lastError = null, otherPhone = false,
                    sizeBytes = sealed.size.toLong())   // B7: the size the warning compares with the limit
            }
            callback?.let { ok(it, Unit) }
            endAttempt()
        } catch (e: BackupClient.HttpFailure) {
            SecuredLog.w(Ev.BACKUP_FAILED, "upload_" + e.failure.name.lowercase(), e.code)
            failAttempt(callback, ErrorMapper.backupHttp(e.failure.name, e.code), failureCode(e.failure, e.code), manual)
        } finally {
            ex.archive.fill(0)
            secrets?.wipe()
        }
    }

    /** One PUT dated now (whole seconds); returns the stored copy's tag. */
    private fun putOnce(client: BackupServer, id: String, sealed: ByteArray): String =
        client.put(id, sealed, System.currentTimeMillis() / 1000L)

    /** Our error code for a failed request (ErrorMapper.backupErrorText). */
    private fun failureCode(f: BackupClient.Failure, code: Int): String = when (f) {
        BackupClient.Failure.NETWORK -> "network"
        BackupClient.Failure.BUSY -> "busy"
        BackupClient.Failure.TOO_LARGE -> BackupStore.TOO_LARGE
        else -> if (code in 100..999) "server:$code" else "server"
    }

    /**
     * A failed attempt: still owed, the error for the settings screen and, for automatic ones, one more failure for
     * the backoff (BackupStore.backoffMs). [code] null: nothing to record (not running, turned off).
     */
    private fun failAttempt(callback: SecuredCallback<Unit>?, error: SecuredError, code: String?, manual: Boolean) {
        if (code != null) backupStore.update { it.copy(dirty = true, error = code, failures = if (manual) it.failures else it.failures + 1) }
        // B7: "stopped for size" follows the record just written ([withSizeStop]).
        publishBackupState { it.copy(running = false, lastError = if (code != null) ErrorMapper.backupErrorText(code) else it.lastError) }
        callback?.let { err(it, error) }
        endAttempt()
    }

    /** Another phone uploaded with these words after this phone's last upload: pause automatic uploads (finding 4). */
    private fun pauseForOtherPhone() {
        SecuredLog.w(Ev.BACKUP_FAILED, BackupStore.OTHER_PHONE)
        backupStore.update { it.copy(otherPhone = true, error = BackupStore.OTHER_PHONE) }
        publishBackupState { it.copy(running = false, otherPhone = true, lastError = ErrorMapper.OTHER_PHONE) }
        endAttempt()
    }

    /** Any thread. The attempt is over: waiting manual requests go next; otherwise the queued deletes and the next timer. */
    private fun endAttempt() {
        val waiting: List<SecuredCallback<Unit>>
        synchronized(backupLock) {
            attemptRunning = false
            waiting = ArrayList(waitingManual)
            waitingManual.clear()
        }
        worker.execute {
            try {
                if (waiting.isNotEmpty()) {
                    val all = SecuredCallback<Unit> { result -> for (c in waiting) SafeDelivery.one { c.onResult(result) } }
                    beginAttemptOnWorker("now", manual = true, callback = all)
                } else {
                    retryPendingDeletes()
                    scheduleAuto(0L)
                }
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.BACKUP_FAILED, t)
            }
        }
    }

    /** The chat couldn't be resumed after a backup: close everything so the next start() opens it from scratch. */
    private fun abortAfterPause(tag: String) {
        stopReceiver()
        stopChatQuietly()
        closeCtrlQuietly()
        userId = 0L
        chatCache.clear()
        lastItemIds.clear()
        counted.clear()
        timedChats.clear()
        groupCache.clear()
        hiddenChats = emptySet()
        earlierProofs = emptyMap()
        ownSentCache.clear()
        ownHistorySwept.clear()
        joinHistorySwept.clear()
        memberIdCache.clear()
        noteFolderId = null
        publishChats()
        publishRequests(emptyList())
        notifyChatsChanged()
        failClosed(StartFailure(SecuredError(SecuredError.Kind.ENGINE, "Secured stopped for safety after a backup. Open it again to restart."), tag))
    }

    /** After an export: the network settings checked again, then the chat started. False when either failed. */
    private fun resumeAfterPause(): Boolean = try {
        applyNetworkConfig("network_resume")
        chatStarted = true
        expectResult(send(Commands.START_CHAT), "start_resume", "chatStarted", "chatRunning")
        true
    } catch (t: Throwable) {
        if (t !is StartFailure) SecuredLog.crash(Ev.BACKUP_FAILED, t)
        false
    }

    /** Engine thread, after any change that is part of the backup: due for the daily backup. */
    private fun markChanged() {
        if (!backupState().enabled) return
        if (!backupStore.meta().dirty) backupStore.update { it.copy(dirty = true) }
        scheduleAuto(0L)
    }

    /**
     * Any thread. An automatic upload is owed soon: a new contact, a finished queue switch or a completed repair sync
     * (item 1). Coalesced: each request in a burst moves the timer to [delayMs] from now, but never later than
     * [MAX_COALESCE_MS] after the burst's first request, so several switches in a row give one upload.
     */
    private fun requestUrgentBackup(reason: String, delayMs: Long) {
        if (backupClient == null || !backupState().enabled) return
        // The count and the flag together, like the upload's success block reads and clears them (R6.4).
        synchronized(backupLock) {
            urgentSeq++
            val m = backupStore.meta()
            if (!m.urgent || !m.dirty) backupStore.update { it.copy(urgent = true, dirty = true) }
        }
        SecuredLog.i(Ev.BACKUP_STARTED, "queued_$reason")
        scheduleAuto(delayMs)
    }

    /**
     * Any thread. The one timer for the next automatic upload, from BackupStore.autoDueMs (urgent now, daily when
     * changed, backoff after failures, none while paused). [debounceMs] > 0: an urgent request that pushes the timer
     * (see [requestUrgentBackup]); otherwise an earlier timer is kept.
     */
    private fun scheduleAuto(debounceMs: Long) {
        synchronized(backupLock) {
            if (backupClient == null || !backupState().enabled) return cancelAutoTimerLocked()
            if (attemptRunning) return   // endAttempt schedules again
            val now = System.currentTimeMillis()
            val meta = backupStore.meta()
            val due = BackupStore.autoDueMs(meta, now) ?: return cancelAutoTimerLocked()
            var at = maxOf(due, now + if (meta.urgent) AUTO_MIN_DELAY_MS else MIN_TIMER_MS)
            if (debounceMs > 0L) {
                if (firstUrgentMs == 0L) firstUrgentMs = now
                at = maxOf(at, minOf(now + debounceMs, firstUrgentMs + MAX_COALESCE_MS))
            } else if (autoTimer?.isDone == false && autoTimerAtMs <= at) {
                return
            }
            autoTimer?.cancel(false)
            autoTimerAtMs = at
            val gen = ++autoTimerGen
            autoTimer = worker.schedule({ autoTimerFired(gen) }, at - now, TimeUnit.MILLISECONDS)
        }
    }

    /** Backup thread: the timer fired. Re-checks that an upload is still due, then starts it. */
    private fun autoTimerFired(gen: Long) {
        try {
            synchronized(backupLock) {
                if (gen != autoTimerGen) return   // replaced by a newer timer
                autoTimer = null
                firstUrgentMs = 0L                // this burst's timer has fired
            }
            // Not running: afterRunning() schedules again at the next start.
            if (state != EngineState.RUNNING || !backupState().enabled) return
            val meta = backupStore.meta()
            val now = System.currentTimeMillis()
            val due = BackupStore.autoDueMs(meta, now) ?: return
            if (due > now + TIMER_SLACK_MS) return scheduleAuto(0L)
            beginAttemptOnWorker(if (meta.urgent) "urgent" else "daily", manual = false, callback = null)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
        }
    }

    private fun cancelAutoTimer() = synchronized(backupLock) { cancelAutoTimerLocked() }

    private fun cancelAutoTimerLocked() {
        autoTimer?.cancel(false)
        autoTimer = null
        firstUrgentMs = 0L
    }

    /**
     * Backup thread. Deletes server copies queued by a failed "turn off" or left by a phrase change (finding 7), but
     * only copies this phone uploaded last ([deleteIfOurs], R6.3); another phone's copy is dropped from the queue and
     * kept. The current backup's id is never deleted. Stops at the first network failure; the next attempt tries again.
     */
    private fun retryPendingDeletes(): OldCopies {
        val queue = backupStore.deleteQueue()
        // D5: a queue the Keystore can't open just now isn't an empty one: Delete waits rather than forget old copies.
        if (queue.busy) return OldCopies.KEY_BUSY
        val entries = queue.entries
        if (entries.isEmpty()) return OldCopies.NONE_LEFT
        val client = backupClient ?: return OldCopies.LEFT_FOR_GOOD
        var left = false
        val current = try {
            vault.loadSecrets()
        } catch (e: KeyVault.Unavailable) {
            // D5: with the key there but unreadable just now, the current copy can't be told apart: try none.
            if (!e.forGood) return OldCopies.KEY_BUSY
            null
        }
        val currentId = current?.id
        current?.wipe()
        for (entry in entries) {
            val id = entry.id
            if (id == currentId) {
                backupStore.removePendingDelete(id)
                continue
            }
            when (val outcome = deleteIfOurs(client, id, entry.tag)) {
                DeleteOutcome.Deleted -> {
                    backupStore.removePendingDelete(id)
                    SecuredLog.i(Ev.BACKUP_DISABLED, "old_copy_deleted")
                }
                DeleteOutcome.Gone -> backupStore.removePendingDelete(id)
                DeleteOutcome.Kept -> {
                    backupStore.removePendingDelete(id)
                    SecuredLog.w(Ev.BACKUP_DISABLED, "old_copy_kept")
                }
                is DeleteOutcome.Failed -> {
                    SecuredLog.w(Ev.BACKUP_FAILED, "delete_queued_" + outcome.failure.name.lowercase(), outcome.code)
                    left = true
                    if (outcome.failure == BackupClient.Failure.NETWORK || outcome.failure == BackupClient.Failure.BUSY) break
                }
            }
        }
        return if (left) OldCopies.LEFT_FOR_NOW else OldCopies.NONE_LEFT
    }

    /**
     * Any thread: [owedErase] sends what an erase with EVERYTHING still owes on our server, on its sender's thread
     * ([OwedEraseSender.send]). Nothing without a backup address. Never throws.
     */
    private fun sendOwedErase() {
        if (backupClient == null) return
        try {
            owedErase.send()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
        }
    }

    /**
     * The profile of backup [id] is on this phone again (a restore committed), so an erase no longer owes its server
     * copy ([OwedEraseSender.release]). [since]: [WipeLatch.generation] when the restore began. On the caller's thread
     * (one small note write): the sender may run on a thread of its own (F9), and the release must come before the send
     * that RUNNING queues. Never throws.
     */
    private fun releaseOwedErase(id: String, since: Long) {
        if (backupClient == null) return
        try {
            owedErase.release(id, since)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_IO_FAILED, t)
        }
    }

    /** Backup thread: best effort for an old copy that couldn't be queued; only if it is still this phone's (R6.3). */
    private fun deleteOldCopyOnWorker(id: String, tag: String?) {
        val client = backupClient ?: return
        val outcome = deleteIfOurs(client, id, tag)
        if (outcome is DeleteOutcome.Failed) SecuredLog.w(Ev.BACKUP_FAILED, "delete_old", outcome.code)
        if (outcome == DeleteOutcome.Kept) SecuredLog.w(Ev.BACKUP_DISABLED, "old_copy_kept")
    }

    /** A sealed envelope findBackup downloaded (backup thread only); [key] is the one-way hash of its id. */
    private class FoundDownload(val key: String, val download: BackupClient.Download, val atMs: Long)

    // backup thread only
    private var foundDownload: FoundDownload? = null

    private sealed class Fetched {
        class Ok(val payload: Envelope.Payload, val etag: String?) : Fetched()
        class Failed(val error: SecuredError) : Fetched()
    }

    /**
     * Backup thread: download, open and check the counter (a copy older than one already seen is refused). [keep]:
     * remember the sealed download for [FOUND_CACHE_MS] (findBackup); [reuse]: take that download instead of a second
     * GET (the restore right after a find, R6.7). Only the sealed envelope is kept, never the opened archive.
     */
    private fun fetchBackup(client: BackupServer, secrets: BackupSecrets, keep: Boolean = false, reuse: Boolean = false): Fetched {
        val key = BackupStore.seenKey(secrets.id)
        val cached = foundDownload?.takeIf { reuse && it.key == key && System.currentTimeMillis() - it.atMs < FOUND_CACHE_MS }
        foundDownload = null
        val download = cached?.download ?: try {
            client.get(secrets.id)
        } catch (e: BackupClient.HttpFailure) {
            SecuredLog.w(Ev.BACKUP_LOOKUP_FAILED, e.failure.name.lowercase(), e.code)
            return Fetched.Failed(ErrorMapper.backupHttp(e.failure.name, e.code))
        }
        return when (val o = Envelope.open(secrets.key, download.body)) {
            is Envelope.Opened.Ok -> {
                val p = o.payload
                if (Envelope.isRollback(p.counter, backupStore.highestSeen(secrets.id))) {
                    p.archive.fill(0)
                    SecuredLog.w(Ev.BACKUP_LOOKUP_FAILED, "rollback")
                    Fetched.Failed(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_ROLLBACK))
                } else {
                    backupStore.noteSeen(secrets.id, p.counter)
                    SecuredLog.i(Ev.BACKUP_LOOKUP, if (cached != null) "reused" else null)
                    if (keep) foundDownload = FoundDownload(key, download, System.currentTimeMillis())
                    Fetched.Ok(p, download.etag)
                }
            }
            Envelope.Opened.BadKey, Envelope.Opened.BadFormat -> {
                SecuredLog.w(Ev.BACKUP_LOOKUP_FAILED, "damaged")
                Fetched.Failed(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_DAMAGED))
            }
        }
    }

    /** Backup thread: checks, download and decryption; the database work then runs on the engine thread. */
    private fun restoreOnWorker(words: List<String>, callback: SecuredCallback<Unit>) {
        // First: no words are read and nothing is fetched while a wipe is owed. Asked again on the engine thread.
        wipeOwedRefusal()?.let { return err(callback, it) }
        val client = backupClient ?: return err(callback, ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED))
        when (state) {
            EngineState.NEEDS_PROFILE -> Unit
            EngineState.RUNNING -> return err(callback, ErrorMapper.notAllowed(ErrorMapper.PROFILE_EXISTS))
            else -> return err(callback, ErrorMapper.notRunning(state))
        }
        val entropy = Bip39.toEntropy(words) ?: return err(callback, ErrorMapper.wrongPhrase())
        val secrets = Kdf.secretsFromWords(words)
        var handedOver = false
        try {
            if (secrets == null) return err(callback, ErrorMapper.wrongPhrase())
            // Checked first: the restored words must be stored behind the screen lock so backup stays on.
            if (!vault.deviceSecure()) return err(callback, ErrorMapper.notAllowed(ErrorMapper.NO_SCREEN_LOCK))
            val fetched = when (val f = fetchBackup(client, secrets, reuse = true)) {
                is Fetched.Ok -> f
                is Fetched.Failed -> return err(callback, f.error)
            }
            handedOver = true
            post(callback) { restoreOnEngine(fetched.payload, fetched.etag, secrets, entropy, callback) }
        } finally {
            if (!handedOver) {
                entropy.fill(0)
                secrets?.wipe()
            }
        }
    }

    private class RestoreFailure(val error: SecuredError, val tag: String) : Exception(tag)

    /**
     * Engine thread. The import sequence (research/v2-plan-review.md §5.3 and the Fable review in
     * docs/recovery-phrase-plan.md):
     *  1. `/_db import` with the chat stopped: it closes both stores, keeps `.bak` copies and copies the backup's
     *     databases in (Archive.hs:72-85), then marks the store changed, so this controller is finished;
     *  2. close it (chatCloseStore is safe on closed stores, simplexmq Agent/Store/SQLite.hs:151-156), store the
     *     backup's passphrase (DbKeyStore.replace, commit() before init), chatMigrateInit with it;
     *  3. `/_db encryption` to a fresh random passphrase (Archive.hs:149-175), so the restored files don't stay under the
     *     old phone's key, store it, close that controller too. (Every later backup carries this key inside its
     *     envelope, so the words open the copy that holds it, as they always do.);
     *  4. delete the `.bak`/`.exported` copies and the zip, open a new controller with the fresh key;
     *  5. list the contacts and groups to repair (groups as placeholders, expanded into member connections once
     *     RUNNING), store the words, keys and server tag (backup stays on, one upload owed at once),
     *     and only then clear the restore marker ([RestoreRepair.commitRestore], finding 8): before that, a crash or a
     *     failed step is wiped at the next start, see [restoreMarker]; after it, nothing wipes the restore;
     *  6. lock the network until our servers are verified, and start like any other start ([configureAndRun]).
     */
    private fun restoreOnEngine(payload: Envelope.Payload, etag: String?, secrets: BackupSecrets, entropy: ByteArray, callback: SecuredCallback<Unit>) {
        // For the erase note ([releaseOwedErase]): a wipe that comes during this restore keeps what it noted.
        val restoreGeneration = WipeLatch.generation
        try {
            // A wipe that began during the fetch: nothing is imported over its marker.
            wipeOwedRefusal()?.let { return err(callback, it) }
            when (state) {
                EngineState.NEEDS_PROFILE -> Unit
                EngineState.RUNNING -> return err(callback, ErrorMapper.notAllowed(ErrorMapper.PROFILE_EXISTS))
                else -> return err(callback, ErrorMapper.notRunning(state))
            }
            if (ctrl == 0L) return err(callback, ErrorMapper.notRunning(state))
            SecuredLog.i(Ev.RESTORE_STARTED)
            setState(EngineState.STARTING)
            try {
                importBackupOnEngine(payload)
            } catch (t: Throwable) {
                val f = t as? RestoreFailure ?: run {
                    SecuredLog.crash(Ev.RESTORE_FAILED, t)
                    RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.RESTORE_FAILED), "internal")
                }
                SecuredLog.e(Ev.RESTORE_FAILED, f.tag)
                backToEmptyProfile()
                return err(callback, f.error)
            }

            // The databases are final and open with the fresh key; the marker still stands.
            try {
                startReceiver()
                val user = activeUser()
                if (user == null) {
                    // A backup without a profile: nothing was restored, so offer a fresh start again.
                    SecuredLog.e(Ev.RESTORE_FAILED, "no_user")
                    backToEmptyProfile()
                    return err(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_DAMAGED))
                }
                userId = user.userId
                val r = send(Commands.getChats(user.userId))
                if (r !is CoreReply.Result || r.type != "apiChats") {
                    // Without the list no contact would be repaired: fail rather than leave them on old ratchets.
                    SecuredLog.e(Ev.RESTORE_FAILED, "chats_" + replyTag(r))
                    backToEmptyProfile()
                    return err(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.RESTORE_FAILED))
                }
                val chats = CoreJson.parseChats(r.body)
                val contacts = chats.filter { it.contact.listed }.map { RepairKey.contact(it.contact.contactId) }
                // Every group member connection joins the same repair, keyed apart from contacts: `/_info #g <memberId>`,
                // one `/_sync #g <memberId> force=on` (Commands.hs:5572), `/_switch #g <memberId>` after proof, and the
                // groupMemberRatchetSync / groupMemberSwitch events (Controller.hs:926-928). The chat isn't started
                // here, and the core refuses `/_members` until it is (8 Nov device test: chatNotStarted), so each
                // group goes on the list as one placeholder, expanded into its members once RUNNING
                // ([expandGroupPlaceholders]). Saved before the marker is cleared, like the contacts.
                val groups = CoreJson.parseGroupChats(r.body)
                val groupKeys = RestoreRepair.groupPlaceholders(groups.map { it.group })
                // Our messages with a higher item id than every restored one were sent after the restore (receipt proof).
                // Item ids are one counter across all chats, so groups and notes count too.
                val since = (chats.mapNotNull { it.lastItem?.itemId } + groups.mapNotNull { it.lastItem?.itemId } +
                    listOfNotNull(CoreJson.parseNoteChat(r.body)?.lastItem?.itemId)).maxOrNull() ?: 0L
                // The restored databases carry the old phone's server list: lock the network until ours are verified.
                if (!markFirstRunLockdown()) SecuredLog.w(Ev.CONFIG_STEP_FAILED, "lockdown_mark")
                val failed = RestoreRepair.commitRestore(
                    saveRepairList = { saveRepairList(contacts + groupKeys, since) },
                    storeKeys = { storeRestoredSecrets(payload, etag, secrets, entropy) },
                    clearMarker = { clearRestoreMarker() },
                )
                if (failed != null) {
                    SecuredLog.e(Ev.RESTORE_FAILED, failed)
                    backToEmptyProfile()
                    val msg = if (failed == "keys") ErrorMapper.KEYSTORE else ErrorMapper.STORAGE
                    return err(callback, SecuredError(SecuredError.Kind.ENGINE, msg))
                }
                SecuredLog.i(Ev.RESTORE_DONE, "contacts", contacts.size)
                SecuredLog.i(Ev.RESTORE_DONE, "groups", groupKeys.size)
                // The profile is back under this id: an earlier erase no longer owes its server copy. Released here,
                // before RUNNING's send ([afterRunning]), which then skips it.
                releaseOwedErase(secrets.id, restoreGeneration)
                configureAndRun(user)
            } catch (f: StartFailure) {
                failClosed(f)
                return err(callback, f.error)
            }
            ok(callback, Unit)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.RESTORE_FAILED, t)
            val f = StartFailure(ErrorMapper.engine("internal"), "internal")
            failClosed(f)
            err(callback, f.error)
        } finally {
            payload.archive.fill(0)
            entropy.fill(0)
            secrets.wipe()
        }
    }

    /** Steps 1-4 of [restoreOnEngine]. Throws [RestoreFailure]; the caller wipes (the marker is still there). */
    private fun importBackupOnEngine(payload: Envelope.Payload) {
        val dir = dataDir
        if (!markRestoreInProgress()) throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.STORAGE), "marker")
        val temp = File(dir, "tmp").apply { mkdirs() }
        val zip = File(temp, "restore-" + randomTag() + ".zip")
        try {
            try {
                zip.writeBytes(payload.archive)
            } catch (e: Exception) {
                throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.STORAGE), "zip_write")
            }
            payload.archive.fill(0)
            // A profile-less engine never started its chat; stop it anyway if it did (import needs it stopped).
            stopChatQuietly()
            val r = send(Commands.importArchive(zip.absolutePath, temp.absolutePath))
            if (r !is CoreReply.Result || r.type != "archiveImported") {
                throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_DAMAGED), "import_" + replyTag(r))
            }
            val errors = CoreJson.archiveErrorCount(r.body)
            if (errors > 0) SecuredLog.w(Ev.RESTORE_STARTED, "file_errors", errors)
            zip.delete()

            stopReceiver()
            closeCtrlQuietly()
            // The store was replaced: file ids start again, so every verdict and transient file goes.
            media.onStoreReplaced()
            val keys = DbKeyStore(appContext)
            try {
                keys.replace(payload.dbKey)
            } catch (f: DbKeyStore.KeyFailure) {
                throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE), f.reason)
            }
            val prefix = File(dir, DB_PREFIX).absolutePath
            val (tag, c) = migrateInit(prefix, payload.dbKey)
            if (tag != "ok" || c == 0L) {
                if (c != 0L) closeQuietly(c)
                val msg = if (tag == "errorMigration") ErrorMapper.BACKUP_NEWER_APP else ErrorMapper.BACKUP_DAMAGED
                throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, msg), "open_$tag")
            }
            // Only for re-keying: the gate stays closed until openDatabase reopens it with the final controller.
            ctrlGate.close { ctrl = c }
            val fresh = keys.freshPassphrase()
            val enc = send(Commands.storageEncryption(payload.dbKey, fresh))
            if (enc !is CoreReply.Result || enc.type != "cmdOk") {
                throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.BACKUP_FAILED), "rekey_" + replyTag(enc))
            }
            try {
                keys.replace(fresh)
            } catch (f: DbKeyStore.KeyFailure) {
                throw RestoreFailure(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE), f.reason)
            }
            closeCtrlQuietly()
            deleteDatabaseCopies(dir)
            try {
                openDatabase()
            } catch (f: StartFailure) {
                throw RestoreFailure(f.error, "reopen_" + f.logTag)
            }
            // Not committed yet: restoreOnEngine clears the marker after the repair list and keys (finding 8).
        } finally {
            zip.delete()
        }
    }

    /** After a restore failed before its commit point: drop the partial databases and offer a fresh start again. */
    private fun backToEmptyProfile() {
        try {
            userId = 0L
            wipePartialRestore()
            openDatabase()
            startReceiver()
            noProfile()
        } catch (f: StartFailure) {
            failClosed(f)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.RESTORE_FAILED, t)
            failClosed(StartFailure(ErrorMapper.engine("internal"), "internal"))
        }
    }

    /**
     * Deletes the databases of an unfinished restore and its leftovers: repair list, and the words and keys it may
     * have stored (a restore runs only without a profile, so they are its own). The passphrase in DbKeyStore stays
     * (a new database takes any). The delete queue and rollback counters stay.
     */
    private fun wipePartialRestore() {
        stopReceiver()
        closeCtrlQuietly()
        val dir = dataDir
        for (db in listOf("_chat.db", "_agent.db")) {
            for (suffix in listOf("", ".bak", ".exported", "-journal")) File(dir, DB_PREFIX + db + suffix).delete()
        }
        media.onStoreReplaced()
        File(dir, "tmp").deleteRecursively()
        savePending(LinkedHashMap())
        if (vault.hasSecrets() || vault.hasPhrase()) {
            if (!vault.deleteAll()) SecuredLog.w(Ev.BACKUP_IO_FAILED, "delete")
            backupStore.reset()
            cancelAutoTimer()
            publishBackupState { BackupState() }
        }
        if (!clearRestoreMarker()) SecuredLog.w(Ev.RESTORE_FAILED, "marker_clear")
        SecuredLog.w(Ev.RESTORE_WIPED)
    }

    /** The `.bak` copies left by import, re-keying (old keys!) and migrations, and any `.exported` leftover. */
    private fun deleteDatabaseCopies(dir: File) {
        for (db in listOf("_chat.db", "_agent.db")) {
            for (suffix in listOf(".bak", ".exported")) {
                val f = File(dir, DB_PREFIX + db + suffix)
                if (f.exists() && !f.delete()) SecuredLog.w(Ev.RESTORE_FAILED, "bak_delete")
            }
        }
    }

    /**
     * The restored words, keys and server tag (from the GET that fetched the copy), so backup stays on with the same
     * phrase. The restored phone becomes the backup phone: one upload is owed right after the start and skips the tag
     * check (item 1). False when they couldn't be stored; the restore then fails and is wiped.
     */
    private fun storeRestoredSecrets(payload: Envelope.Payload, etag: String?, secrets: BackupSecrets, entropy: ByteArray): Boolean {
        try {
            vault.storeEntropy(entropy)
            vault.storeSecrets(secrets)
        } catch (e: KeyVault.Unavailable) {
            SecuredLog.e(Ev.VAULT_FAILED, e.reason)
            vault.deleteAll()
            return false
        }
        // The restored copy must not stay queued for deletion. The queue is sealed, and opening it can wait out the
        // Keystore's retries (KeyVault.existingKey, about 3 s) on this, the engine thread, so it goes to the backup thread,
        // ahead of the retry of queued deletes that the start below queues there ([configureAndRun]).
        val restoredId = secrets.id
        worker.execute {
            try {
                if (!backupStore.removePendingDelete(restoredId)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "delete_queue")
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.BACKUP_FAILED, t)
            }
        }
        if (!backupStore.setServerTag(secrets.id, etag)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "tag")
        // The restored phone's uploads count on from far above the copy's counter, so an upload the old phone still
        // makes from the same counter can never look newer than, or equal to, the restored phone's (R6.2 part B).
        val stored = backupStore.update {
            BackupStore.Meta(
                counter = maxOf(it.counter, payload.counter) + RESTORE_COUNTER_STEP, lastBackupMs = payload.createdAtMs,
                dirty = true, urgent = true, unconditional = true,
            )
        }
        if (!stored) {
            vault.deleteAll()
            return false
        }
        publishBackupState { BackupState(enabled = true, lastBackupMs = payload.createdAtMs) }
        return true
    }

    // ---- per-connection repair after a restore (RestoreRepair): contacts and group member connections ----

    private fun pendingMap(): MutableMap<RepairKey, BackupStore.Pending> =
        pendingCache ?: LinkedHashMap(backupStore.pending()).also {
            pendingCache = it
            repairSinceCache = backupStore.repairSince()
        }

    private fun repairSince(): Long {
        pendingMap()
        return repairSinceCache
    }

    private fun savePending(map: MutableMap<RepairKey, BackupStore.Pending>) {
        pendingCache = map
        if (map.isEmpty()) repairSinceCache = Long.MAX_VALUE
        if (!backupStore.setPending(map)) SecuredLog.w(Ev.BACKUP_IO_FAILED, "pending")
    }

    /** A fresh repair list after a restore. False when it couldn't be written (the restore then fails). */
    private fun saveRepairList(connections: List<RepairKey>, sinceItemId: Long): Boolean {
        val map = connections.associateWithTo(LinkedHashMap()) { BackupStore.Pending() }
        pendingCache = map
        repairSinceCache = if (map.isEmpty()) Long.MAX_VALUE else sinceItemId
        return backupStore.startRepair(map, sinceItemId)
    }

    private fun updatePending(key: RepairKey, change: (BackupStore.Pending) -> BackupStore.Pending?) {
        val map = pendingMap()
        val old = map[key] ?: return
        val next = change(old)
        if (next == old) return
        if (next == null) map.remove(key) else map[key] = next
        savePending(map)
    }

    private fun checkAllPending() {
        if (state != EngineState.RUNNING) return
        expandGroupPlaceholders()
        for (key in pendingMap().keys.toList()) checkPending(key)
    }

    /**
     * Engine thread, RUNNING (the chat is started, so `/_members` works). Each group placeholder the restore listed
     * ([RestoreRepair.groupPlaceholders]) becomes its member connections ([RestoreRepair.memberKeys]). The new list is
     * written in one atomic save, and the placeholder is dropped only when that save succeeded, so a member key is
     * never lost: a failed save or `/_members` keeps the placeholder for the next start. A group that is gone
     * (groupNotFound) has nothing left to repair.
     */
    private fun expandGroupPlaceholders() {
        val placeholders = pendingMap().keys.filter { it.isGroupPlaceholder }
        for (key in placeholders) {
            val r = send(Commands.listMembers(key.groupId))
            val members = when {
                r is CoreReply.Result && r.type == "groupMembers" -> RestoreRepair.memberKeys(key.groupId, CoreJson.parseMembers(r.body))
                r is CoreReply.Error && r.error.detail in GONE_CONNECTION_ERRORS -> emptyList()
                else -> {
                    SecuredLog.w(Ev.RESTORE_REPAIR, "expand_" + replyTag(r))
                    continue
                }
            }
            val next = RestoreRepair.expand(pendingMap(), key, members)
            if (!backupStore.setPending(next)) {
                SecuredLog.w(Ev.BACKUP_IO_FAILED, "pending")
                continue
            }
            pendingCache = next
            if (next.isEmpty()) repairSinceCache = Long.MAX_VALUE
            SecuredLog.i(Ev.RESTORE_REPAIR, "members", members.size)
        }
    }

    /** `/_info @id` or `/_info #g <memberId>`. */
    private fun infoCommand(key: RepairKey): String =
        if (key.isMember) Commands.groupMemberInfo(key.groupId, key.memberId) else Commands.contactInfo(key.contactId)

    /** (connection ready, stats) of an info reply for [key], or null when the reply isn't one. */
    private fun connInfo(key: RepairKey, r: CoreReply.Result): Pair<Boolean, RestoreRepair.ConnStats?>? = when {
        key.isMember && r.type == "groupMemberInfo" -> CoreJson.memberInfoStats(r.body)
        !key.isMember && r.type == "contactInfo" -> CoreJson.contactInfoStats(r.body).let { (c, stats) -> (c?.ready == true) to stats }
        else -> null
    }

    /**
     * One step for one restored connection: `/_info`, fold the sync state into its entry, then sync (plain, or the
     * one forced sync), switch, wait or drop (RestoreRepair.decide).
     */
    private fun checkPending(key: RepairKey) {
        if (state != EngineState.RUNNING || ctrl == 0L) return
        // A group placeholder is no connection: [expandGroupPlaceholders] turns it into member keys first.
        if (key.isGroupPlaceholder || pendingMap()[key] == null) return
        val (ready, stats) = when (val r = send(infoCommand(key))) {
            is CoreReply.Result -> connInfo(key, r) ?: return
            is CoreReply.Error -> {
                if (r.error.detail in GONE_CONNECTION_ERRORS) {
                    SecuredLog.i(Ev.RESTORE_REPAIR, "drop")
                    updatePending(key) { null }
                }
                return
            }
            CoreReply.Invalid -> return
        }
        if (stats != null) observeSync(key, stats.ratchetSyncState)
        val entry = pendingMap()[key] ?: return
        when (RestoreRepair.decide(stats, ready, entry, System.currentTimeMillis())) {
            RestoreRepair.Action.SYNC -> syncRatchet(key, "restore")
            RestoreRepair.Action.FORCE_SYNC -> syncRatchet(key, "restore_force", force = true)
            RestoreRepair.Action.SWITCH -> {
                val cmd = if (key.isMember) Commands.switchGroupMember(key.groupId, key.memberId) else Commands.switchContact(key.contactId)
                val expected = if (key.isMember) "groupMemberSwitchStarted" else "contactSwitchStarted"
                val s = send(cmd)
                if (s is CoreReply.Result && s.type == expected) {
                    SecuredLog.i(Ev.QUEUE_SWITCH, "started")
                    updatePending(key) { it.copy(switched = true) }
                } else {
                    SecuredLog.w(Ev.QUEUE_SWITCH, replyTag(s))
                }
            }
            RestoreRepair.Action.WAIT -> Unit
            RestoreRepair.Action.DONE -> {
                SecuredLog.i(Ev.RESTORE_REPAIR, "done")
                updatePending(key) { null }
                // DONE means our switch finished. Its event may have come while not RUNNING (dropped), so the copy
                // that knows the new address is owed here too; coalesced with any other request (R6.5).
                requestUrgentBackup("switch", SWITCH_BACKUP_DELAY_MS)
            }
            RestoreRepair.Action.DROP -> {
                SecuredLog.i(Ev.RESTORE_REPAIR, "drop")
                updatePending(key) { null }
            }
        }
    }

    /** A sync state seen for a restored connection. A completed sync proves the ratchet and refreshes the server copy. */
    private fun observeSync(key: RepairKey, status: String) {
        val old = pendingMap()[key] ?: return
        val next = RestoreRepair.observe(old, status)
        if (next == old) return
        updatePending(key) { next }
        if (next.proven && !old.proven) {
            SecuredLog.i(Ev.RESTORE_REPAIR, "sync_done")
            requestUrgentBackup("repair_sync", SWITCH_BACKUP_DELAY_MS)
        }
    }

    /**
     * `/_sync @id` or `/_sync #g <memberId>`; [force] only from the restore repair (RestoreRepair.Action.FORCE_SYNC).
     * At most once per connection per [AUTO_SYNC_GAP_MS] (a peer can't make us loop); a refusal by that guard queues a
     * re-check for when it ends, so the sync isn't simply lost (R6.6).
     */
    private fun syncRatchet(key: RepairKey, tag: String, force: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        val last = lastAutoSync[key]
        if (last != null && now - last < AUTO_SYNC_GAP_MS) {
            scheduleSyncRecheck(key, last + AUTO_SYNC_GAP_MS - now)
            return false
        }
        lastAutoSync[key] = now
        val cmd = if (key.isMember) Commands.syncGroupMember(key.groupId, key.memberId, force) else Commands.syncRatchet(key.contactId, force)
        val expected = if (key.isMember) "groupMemberRatchetSyncStarted" else "contactRatchetSyncStarted"
        val r = send(cmd)
        return if (r is CoreReply.Result && r.type == expected) {
            SecuredLog.i(Ev.RATCHET_SYNC, tag)
            updatePending(key) { RestoreRepair.syncAccepted(it, now) }
            true
        } else {
            SecuredLog.w(Ev.RATCHET_SYNC, replyTag(r))
            false
        }
    }

    /** One re-check per connection, on the engine thread, a moment after its sync guard ends (R6.6). */
    private fun scheduleSyncRecheck(key: RepairKey, delayMs: Long) {
        if (!syncRechecks.add(key)) return
        try {
            worker.schedule({ post { syncRechecks.remove(key); recheckSync(key) } }, delayMs + SYNC_RECHECK_SLACK_MS, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            syncRechecks.remove(key)
            SecuredLog.crash(Ev.RATCHET_SYNC, t)
        }
    }

    /**
     * Engine thread. A restored connection takes its normal step; any other connection is synced again only when the
     * core still says it must (`required`, sending blocked).
     */
    private fun recheckSync(key: RepairKey) {
        if (state != EngineState.RUNNING || ctrl == 0L) return
        if (key in pendingMap()) return checkPending(key)
        val r = send(infoCommand(key)) as? CoreReply.Result ?: return
        val stats = connInfo(key, r)?.second ?: return
        if (RestoreRepair.syncOnEvent(stats.ratchetSyncState, restoredContact = false) && RestoreRepair.syncAllowed(stats)) {
            syncRatchet(key, "recheck")
        }
    }

    /** A sync state change for any connection, from a contactRatchetSync or groupMemberRatchetSync event. */
    private fun onRatchetSyncEvent(key: RepairKey, status: String) {
        val restored = key in pendingMap()
        if (restored) observeSync(key, status)
        val synced = RestoreRepair.syncOnEvent(status, restored) && syncRatchet(key, "event_$status")
        if (restored && !synced) checkPending(key)
    }

    /** A queue switch step for any connection, from a contactSwitch or groupMemberSwitch event. */
    private fun onSwitchEvent(key: RepairKey, progress: String) {
        if (!progress.endsWith(".completed")) return
        SecuredLog.i(Ev.QUEUE_SWITCH, progress)
        // The old queue is deleted on the server: a copy from before this switch would restore a dead address
        // (8 Nov device test), so the server copy is refreshed. Coalesced with other switches.
        requestUrgentBackup("switch", SWITCH_BACKUP_DELAY_MS)
        if (progress == "rcv.completed" && key in pendingMap()) updatePending(key) { null }
    }

    /** The connection an incoming item came over: the contact, or the member who sent it in a group. */
    private fun keyOfIncoming(item: CoreItem): RepairKey? = when {
        item.chatId == SAVED_MESSAGES_CHAT_ID -> null
        item.group -> {
            val groupId = CoreJson.groupIdFromChatId(item.chatId)
            val sender = item.sender
            if (groupId != null && sender != null) RepairKey.member(groupId, sender.memberId) else null
        }
        else -> RepairKey.contact(item.chatId)
    }

    /** Events that matter for the backup and for repairing restored connections. Engine thread, RUNNING only. */
    private fun backupOnEvent(reply: CoreReply.Result) {
        // New contacts, member connections and changes to our own memberships: the server copy must have them soon.
        BackupStore.urgentReason(reply.type)?.let { reason ->
            markChanged()
            requestUrgentBackup(reason, CONTACT_BACKUP_DELAY_MS)
        }
        when (reply.type) {
            "contactRatchetSync" -> {
                val (contactId, status) = CoreJson.ratchetSyncEvent(reply.body) ?: return
                onRatchetSyncEvent(RepairKey.contact(contactId), status)
            }
            "groupMemberRatchetSync" -> {
                val (groupId, memberId, status) = CoreJson.memberRatchetSyncEvent(reply.body) ?: return
                onRatchetSyncEvent(RepairKey.member(groupId, memberId), status)
            }
            "contactSwitch" -> {
                val (contactId, progress) = CoreJson.switchEvent(reply.body) ?: return
                onSwitchEvent(RepairKey.contact(contactId), progress)
            }
            "groupMemberSwitch" -> {
                val (groupId, memberId, progress) = CoreJson.memberSwitchEvent(reply.body) ?: return
                onSwitchEvent(RepairKey.member(groupId, memberId), progress)
            }
            "connectedToGroupMember" -> {
                val groupId = reply.body.optJSONObject("groupInfo")?.optLong("groupId", 0L) ?: 0L
                val memberId = reply.body.optJSONObject("member")?.optLong("groupMemberId", 0L) ?: 0L
                if (groupId > 0 && memberId > 0) checkPending(RepairKey.member(groupId, memberId))
            }
            "contactSndReady" -> CoreJson.parseContact(reply.body.optJSONObject("contact"))?.contactId?.let { checkPending(RepairKey.contact(it)) }
            "newChatItems" -> {
                val pending = pendingMap()
                if (pending.isEmpty()) return
                // A message from the other side proves only their direction (finding 1): look again, but it is no proof.
                val heard = CoreJson.parseChatItems(reply.body).filter { it.isMessage && !it.outgoing }
                    .mapNotNull { keyOfIncoming(it) }.filter { it in pending }.toSet()
                for (key in heard) {
                    updatePending(key) { RestoreRepair.received(it) }
                    checkPending(key)
                }
            }
            "chatItemsStatusesUpdated" -> {
                val pending = pendingMap()
                if (pending.isEmpty()) return
                val since = repairSince()
                val delivered = CoreJson.parseChatItems(reply.body).filter { it.outgoing && it.status == MessageStatus.DELIVERED }
                val touched = LinkedHashSet<RepairKey>()
                for (item in delivered) {
                    // In a group DELIVERED means every member sent a receipt (StatusMapper): proof for each of them.
                    val keys = if (item.group) {
                        val groupId = CoreJson.groupIdFromChatId(item.chatId)
                        pending.keys.filter { it.isMember && it.groupId == groupId }
                    } else {
                        listOf(RepairKey.contact(item.chatId)).filter { it in pending }
                    }
                    for (key in keys) {
                        updatePending(key) { RestoreRepair.delivered(it, item.itemId, since) }
                        touched.add(key)
                    }
                }
                for (key in touched) checkPending(key)
            }
            // A decryption error merged into the last item arrives as an update, not as a ratchet sync event (Subscriber.hs:686-692).
            "chatItemUpdated" -> {
                val pending = pendingMap()
                if (pending.isEmpty()) return
                val item = CoreJson.parseAChatItem(reply.body.optJSONObject("chatItem")) ?: return
                if (item.isMessage || item.outgoing) return
                keyOfIncoming(item)?.takeIf { it in pending }?.let { checkPending(it) }
            }
        }
    }

    private fun markRestoreInProgress(): Boolean = try {
        val m = restoreMarker
        m.exists() || m.createNewFile() || m.exists()
    } catch (e: Exception) {
        false
    }

    /** True when the restore marker is gone afterwards. */
    private fun clearRestoreMarker(): Boolean = try {
        val m = restoreMarker
        !m.exists() || m.delete() || !m.exists()
    } catch (e: Exception) {
        false
    }

    private fun closeCtrlQuietly() {
        val c = ctrl
        if (c == 0L) return
        endNetGeneration()
        media.onStop()
        closeQuietly(c)
        ctrl = 0L
        chatStarted = false
        media.afterClose()
    }

    /** Through [CtrlGate.close]: waits for native file calls in flight, and none starts again until the next open. */
    private fun closeQuietly(c: Long) {
        try {
            ctrlGate.close { native.closeStore(c) }
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.STOPPED, t)
        }
    }

    private fun isResult(r: CoreReply, type: String) = r is CoreReply.Result && r.type == type

    private fun replyTag(r: CoreReply): String = when (r) {
        is CoreReply.Result -> r.type
        is CoreReply.Error -> r.error.tag
        CoreReply.Invalid -> "invalid"
    }

    private fun randomTag(): String = Bip39.hex(ByteArray(8).also { SecureRandom().nextBytes(it) })

    /** Runs [task] on the backup thread; a crash becomes a readable error for [callback]. */
    private fun <T> onWorker(callback: SecuredCallback<T>, task: () -> Unit) = runGuarded(worker, callback, task)

    /** Runs [task] on the phrase thread (Keystore and words; never behind an upload). */
    private fun <T> onPhrase(callback: SecuredCallback<T>, task: () -> Unit) = runGuarded(phraseExecutor, callback, task)

    private fun <T> runGuarded(exec: Executor, callback: SecuredCallback<T>, task: () -> Unit) {
        exec.execute {
            try {
                task()
            } catch (e: Bip39.WordListError) {
                SecuredLog.e(Ev.TASK_CRASHED, "wordlist")
                err(callback, SecuredError(SecuredError.Kind.ENGINE, "This app's recovery word list is damaged. Reinstall Encrogram."))
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.TASK_CRASHED, t)
                err(callback, ErrorMapper.engine("internal"))
            }
        }
    }

    // =============================================================================================================
    // Item and chat actions (engine thread)
    // =============================================================================================================

    private fun editOnEngine(chatId: Long, ids: List<Long>, text: String, callback: SecuredCallback<Unit>) {
        val id = ids.singleOrNull() ?: return err(callback, ErrorMapper.invalid("Edit one message at a time."))
        if (text.isBlank()) return err(callback, ErrorMapper.invalid("The message is empty."))
        if (!InputRules.textFits(text)) return err(callback, ErrorMapper.invalid(ErrorMapper.TOO_LONG))
        val ref = refOf(chatId) ?: return err(callback, ErrorMapper.chatGone())
        val item = itemOrErr(chatId, id, callback) ?: return
        // meta.editable: our own text message, under 24 h (no limit for notes), not forwarded, not deleted.
        if (!MessageMapper.toMessage(item).canEdit) return refuse(callback, "edit", ErrorMapper.CANT_EDIT)
        when (val r = send(Commands.updateItem(ref, id, text))) {
            is CoreReply.Result -> when (r.type) {
                "chatItemUpdated" -> {
                    SecuredLog.i(Ev.ITEM_ACTION, "edit")
                    ok(callback, Unit)
                    CoreJson.parseAChatItem(r.body.optJSONObject("chatItem"))?.let { applyItemUpdated(it) }
                }
                "chatItemNotChanged" -> ok(callback, Unit)
                else -> err(callback, unexpected(r))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.EDIT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** `broadcast` sends x.msg.del; with fullDelete on for both, the rows go on both sides, else they are marked. */
    private fun deleteOnEngine(chatId: Long, ids: List<Long>, mode: Commands.DeleteMode, callback: SecuredCallback<Unit>) {
        val ref = refOf(chatId) ?: return err(callback, ErrorMapper.chatGone())
        when (val r = send(Commands.deleteItems(ref, ids, mode))) {
            is CoreReply.Result -> {
                if (r.type != "chatItemsDeleted") return err(callback, unexpected(r))
                SecuredLog.i(Ev.ITEM_ACTION, mode.word, ids.size)
                ok(callback, Unit)
                applyDeletions(CoreJson.parseDeletions(r.body))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.DELETE))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    private fun reactOnEngine(chatId: Long, ids: List<Long>, action: ItemAction.React, callback: SecuredCallback<Unit>) {
        val id = ids.singleOrNull() ?: return err(callback, ErrorMapper.invalid("React to one message at a time."))
        if (!InputRules.reactionAllowed(action.emoji)) return refuse(callback, "react_unknown", ErrorMapper.CANT_REACT)
        val ref = refOf(chatId) ?: return err(callback, ErrorMapper.chatGone())
        val item = itemOrErr(chatId, id, callback) ?: return
        // A reaction to a report would tell every member about it (P11).
        if (item.deleted || !item.shared || item.report != null) return refuse(callback, "react_item", ErrorMapper.CANT_REACT)
        // No own-reaction check here: `/_get chat around=` returns the item itself WITHOUT reactions
        // (Store/Messages.hs getDirectChatAround' uses getDirectChatItem), so the core decides and we map its answer.
        when (val r = send(Commands.reaction(ref, id, action.add, action.emoji))) {
            is CoreReply.Result -> {
                if (r.type != "chatItemReaction") return err(callback, unexpected(r))
                SecuredLog.i(Ev.ITEM_ACTION, if (action.add) "react_on" else "react_off")
                ok(callback, Unit)
                CoreJson.parseReactionItem(r.body)?.let { emitChanged(listOf(it)) }
            }
            is CoreReply.Error -> when (r.error.subDetail) {
                // Adding twice or removing an absent reaction: already the wanted state.
                "reactionAlreadyAdded", "reactionAlreadyRemoved" -> ok(callback, Unit)
                "tooManyReactions" -> refuse(callback, "react_limit", "You can add up to ${InputRules.MAX_OWN_REACTIONS} reactions to a message.")
                else -> err(callback, coreError(r.error, Op.REACT))
            }
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** Between contacts and Saved Messages in any direction. Copies into notes are local; out of notes they are sent. */
    private fun forwardOnEngine(chatId: Long, ids: List<Long>, toChatId: Long, callback: SecuredCallback<Unit>) {
        if (chatCache[toChatId] == null) return err(callback, ErrorMapper.chatGone())
        postRefusal(toChatId)?.let { return refuse(callback, "forward_group", it) }
        foreignRefusal(toChatId)?.let { return refuseForeign(callback, it) }
        val from = refOf(chatId) ?: return err(callback, ErrorMapper.chatGone())
        val to = refOf(toChatId) ?: return err(callback, ErrorMapper.chatGone())
        val current = ids.map { id -> mediaHost.currentItem(chatId, id) }
        // A report goes to moderators only, and a blocked member's message stays hidden (P11): neither is passed on. Nor is
        // a row that can't be read as a message now (D3): the core drops deleted rows itself (forwardMsgContent,
        // Commands.hs:4919-4923) but would copy one hidden only by our block, so an unknown row could be one.
        if (current.any { it == null || it.report != null || it.blockedSender }) return refuse(callback, "forward_hidden", ErrorMapper.CANT_FORWARD)
        // A file that retention or "clear media" removed: the core would fail to copy it and refuse the whole forward.
        if (current.any { it != null && media.fileGone(it) }) {
            return refuse(callback, "forward_gone", ErrorMapper.MEDIA_GONE_FORWARD)
        }
        when (val r = send(Commands.forward(to, from, ids))) {
            is CoreReply.Result -> {
                if (r.type != "newChatItems") return err(callback, unexpected(r))
                val items = CoreJson.parseChatItems(r.body).filter { it.chatId == toChatId }
                val role = roleIn(toChatId)
                val copies = items.filter { it.isMessage }.map { MessageMapper.toMessage(it, role) }
                if (copies.isEmpty()) return refuse(callback, "forward_none", "These messages can't be forwarded.")
                SecuredLog.i(Ev.ITEM_ACTION, "forward", copies.size)
                ok(callback, Unit)
                applyNewItems(items)
                main.post { for (m in copies) SafeDelivery.each(listeners) { it.onMessageReceived(m) } }
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.FORWARD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /**
     * `/_settings` replaces all of ChatSettings: read the current one (the contact's, or the group's GroupInfo), change
     * one field, send it all back.
     */
    private fun updateChatSettings(chatId: Long, tag: String, callback: SecuredCallback<Unit>, edit: (JSONObject) -> Unit) {
        val ref = refOf(chatId) ?: return err(callback, ErrorMapper.chatGone())
        val owner = (if (ref.isGroup) groupInfoOrErr(chatId, callback) else contactOrErr(chatId, callback)) ?: return
        chatCommand(tag, Commands.chatSettings(ref, CoreJson.chatSettingsUpdate(owner, edit)), "cmdOk", callback)
    }

    /** The group's GroupInfo as stored now (for read-modify-write of its settings), or null after an error. */
    private fun <T> groupInfoOrErr(chatId: Long, callback: SecuredCallback<T>): JSONObject? {
        val ref = refOf(chatId) ?: run {
            err(callback, ErrorMapper.chatGone())
            return null
        }
        when (val r = send(Commands.getChat(ref, 1))) {
            is CoreReply.Result -> {
                if (r.type == "apiChat") CoreJson.groupInfoOfChat(r.body)?.let { return it }
                err(callback, unexpected(r))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
        return null
    }

    /** Our role in a group chat as of the last chat list load; null for contacts and notes. */
    private fun roleIn(chatId: Long): MemberRole? = if (isGroupChatId(chatId)) chatCache[chatId]?.myRole else null

    /**
     * Why we can't post to [chatId] right now, or null (contacts and notes: never refused here). Not joined yet, or an
     * observer (a channel's subscriber). Other states (left, removed, still connecting) are left to the core's answer.
     */
    private fun postRefusal(chatId: Long): String? {
        if (!isGroupChatId(chatId)) return null
        val g = groupCache[chatId] ?: return null
        return when {
            g.invited -> ErrorMapper.NOT_JOINED
            g.myRole < MemberRole.MEMBER -> ErrorMapper.ONLY_ADMINS_POST
            else -> null
        }
    }

    /**
     * Delete for everyone in a group. Our own messages: a broadcast delete (`/_delete item #g ids broadcast`, 24 h
     * limit, core :859-865). Someone else's: `/_delete member item #g ids` (:901-907), only as a moderator or higher
     * and never for a sender of a higher role (:4079-4088); anything else is refused before anything is sent.
     */
    private fun deleteInGroupOnEngine(chatId: Long, ids: List<Long>, callback: SecuredCallback<Unit>) {
        val groupId = CoreJson.groupIdFromChatId(chatId) ?: return err(callback, ErrorMapper.chatGone())
        val ref = ChatRef.group(groupId)
        val myRole = roleIn(chatId)
        val own = ArrayList<Long>()
        val others = ArrayList<Long>()
        for (id in ids) {
            val item = itemOrErr(chatId, id, callback) ?: return
            // Our own message from an earlier membership (a rejoin's history): the core holds it as received, so a
            // broadcast delete is refused (Commands.hs:889) and moderating it would delete it for others as an admin.
            if (item.earlierOwn) return refuse(callback, "delete_history", ErrorMapper.CANT_DELETE_FOR_EVERYONE)
            if (item.outgoing) {
                own.add(id)
            } else {
                val sender = item.sender
                val allowed = item.shared && !item.deleted && sender != null && myRole != null &&
                    myRole >= MemberRole.MODERATOR && myRole >= sender.role
                if (!allowed) return refuse(callback, "moderate", ErrorMapper.CANT_MODERATE)
                others.add(id)
            }
        }
        val deletions = ArrayList<CoreDeletion>()
        var failure: SecuredError? = null
        if (own.isNotEmpty()) {
            when (val r = send(Commands.deleteItems(ref, own, Commands.DeleteMode.BROADCAST))) {
                is CoreReply.Result -> if (r.type == "chatItemsDeleted") deletions.addAll(CoreJson.parseDeletions(r.body)) else failure = unexpected(r)
                is CoreReply.Error -> failure = coreError(r.error, Op.DELETE)
                CoreReply.Invalid -> failure = ErrorMapper.engine("invalid_reply")
            }
        }
        if (others.isNotEmpty() && failure == null) {
            when (val r = send(Commands.deleteMemberItems(groupId, others))) {
                is CoreReply.Result -> if (r.type == "chatItemsDeleted") deletions.addAll(CoreJson.parseDeletions(r.body)) else failure = unexpected(r)
                is CoreReply.Error -> failure = coreError(r.error, Op.DELETE)
                CoreReply.Invalid -> failure = ErrorMapper.engine("invalid_reply")
            }
        }
        if (own.isNotEmpty()) SecuredLog.i(Ev.ITEM_ACTION, Commands.DeleteMode.BROADCAST.word, own.size)
        if (others.isNotEmpty()) SecuredLog.i(Ev.ITEM_ACTION, "moderate", others.size)
        val f = failure
        if (f != null) err(callback, f) else ok(callback, Unit)
        applyDeletions(deletions)
    }

    /**
     * ChatAction.Delete on a group. Invited (declining), already left or removed, or the group is gone: delete it here
     * (`/_delete #g`, allowed once we are not a current member, core :1339-1341). The owner with [forEveryone]: delete
     * it for everyone. Anyone else, and the owner who chose "this phone only": leave first (the core would otherwise
     * tell every member, since it deletes for everyone whenever an active owner deletes, :1348), then delete here.
     */
    private fun deleteGroupOnEngine(chatId: Long, forEveryone: Boolean, callback: SecuredCallback<Unit>) {
        val g = groupCache[chatId] ?: return err(callback, ErrorMapper.chatGone())
        val stillMember = !g.invited && !g.gone
        val everyone = forEveryone && stillMember && g.myRole == MemberRole.OWNER
        if (stillMember && !everyone) {
            when (val r = send(Commands.leaveGroup(g.groupId))) {
                is CoreReply.Result -> if (r.type != "leftMemberUser") return err(callback, unexpected(r))
                is CoreReply.Error -> return err(callback, coreError(r.error, Op.CHAT))
                CoreReply.Invalid -> return err(callback, ErrorMapper.engine("invalid_reply"))
            }
            SecuredLog.i(Ev.GROUP_ACTION, "leave")
        }
        // We leave (or end the group for everyone): the server copy must not bring the membership back.
        if (stillMember) requestUrgentBackup("group", CONTACT_BACKUP_DELAY_MS)
        val tag = when {
            everyone -> "delete_everyone"
            g.invited -> "decline"
            else -> "delete_here"
        }
        when (val r = send(Commands.deleteGroup(g.groupId, everyone))) {
            is CoreReply.Result -> {
                if (r.type != "groupDeletedUser") {
                    refreshChats(notify = true)
                    return err(callback, unexpected(r))
                }
                SecuredLog.i(Ev.GROUP_ACTION, tag)
                ok(callback, Unit)
                media.onChatRemoved(chatId)
                forgetJoinLinkSoon(chatId)
                refreshChats(notify = true)
            }
            is CoreReply.Error -> {
                // After a leave the chat stays as "left": show that, then report.
                refreshChats(notify = true)
                err(callback, coreError(r.error, Op.CHAT))
            }
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** Local only: never sent. */
    private fun setArchivedOnEngine(chatId: Long, archived: Boolean, callback: SecuredCallback<Unit>) {
        if (!archive.set(chatId, archived)) return err(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.STORAGE))
        chatCache[chatId]?.let { chatCache[chatId] = it.copy(archived = archived) }
        SecuredLog.i(Ev.CHAT_ACTION, "archive")
        publishChats()
        ok(callback, Unit)
        notifyChatsChanged()
    }

    /** Sends a chat command that answers [expected]; on success runs [done] and reloads the chat list (onChatsChanged). */
    private fun chatCommand(tag: String, cmd: String, expected: String, callback: SecuredCallback<Unit>, done: () -> Unit = {}) {
        when (val r = send(cmd)) {
            is CoreReply.Result -> {
                if (r.type != expected) return err(callback, unexpected(r))
                SecuredLog.i(Ev.CHAT_ACTION, tag)
                ok(callback, Unit)
                done()
                refreshChats(notify = true)
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /** The contact as stored now (for read-modify-write), or null after reporting an error to [callback]. */
    private fun <T> contactOrErr(chatId: Long, callback: SecuredCallback<T>): JSONObject? {
        when (val r = send(Commands.getChat(chatId, 1))) {
            is CoreReply.Result -> {
                if (r.type == "apiChat") CoreJson.contactOfChat(r.body)?.let { return it }
                err(callback, unexpected(r))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.CHAT))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
        return null
    }

    /**
     * One message of a chat as stored now, or null after reporting an error to [callback]. [anyItem]: a service row too
     * (the caller refuses it with its own sentence).
     */
    private fun <T> itemOrErr(chatId: Long, itemId: Long, callback: SecuredCallback<T>, anyItem: Boolean = false): CoreItem? {
        val ref = refOf(chatId) ?: run {
            err(callback, ErrorMapper.chatGone())
            return null
        }
        when (val r = send(Commands.getChat(ref, 1, aroundId = itemId))) {
            is CoreReply.Result -> {
                if (r.type != "apiChat") {
                    err(callback, unexpected(r))
                    return null
                }
                // As the chat shows it: our own earlier messages in a rejoin's history are ours, and not editable.
                localView(CoreJson.parseChatItemsOfChat(r.body)).firstOrNull { it.itemId == itemId && (anyItem || it.isMessage) }?.let { return it }
                err(callback, ErrorMapper.messageGone())
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.LOAD))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
        return null
    }

    /** The chat as the core names it: `*<noteFolderId>` for Saved Messages, `#<groupId>` for groups, `@<contactId>` otherwise. */
    private fun refOf(chatId: Long): ChatRef? = when {
        chatId == SAVED_MESSAGES_CHAT_ID -> noteFolderId?.let { ChatRef.notes(it) }
        isGroupChatId(chatId) -> CoreJson.groupIdFromChatId(chatId)?.let { ChatRef.group(it) }
        chatId > 0 -> ChatRef.contact(chatId)
        else -> null
    }

    /** A text note in Saved Messages: stored on this phone by the core, never sent to any relay. No replies. */
    private fun createNoteOnEngine(text: String, replyToId: Long?, callback: SecuredCallback<SecuredMessage>) {
        if (replyToId != null) return refuse(callback, "reply_notes", ErrorMapper.NOT_IN_SAVED)
        val folderId = noteFolderId ?: return err(callback, ErrorMapper.chatGone())
        when (val r = send(Commands.createNote(folderId, text))) {
            is CoreReply.Result -> {
                val item = if (r.type == "newChatItems") {
                    CoreJson.parseChatItems(r.body).firstOrNull { it.chatId == SAVED_MESSAGES_CHAT_ID }
                } else {
                    null
                }
                if (item == null) return err(callback, unexpected(r))
                ok(callback, MessageMapper.toMessage(item))
                applyNewItems(listOf(item))
            }
            is CoreReply.Error -> err(callback, coreError(r.error, Op.SEND))
            CoreReply.Invalid -> err(callback, ErrorMapper.engine("invalid_reply"))
        }
    }

    /**
     * Saved Messages: Delete and ClearHistory both clear every note (`/_clear chat *<id>`, local). The core has no
     * command to pin a note folder (APISetChatSettings refuses `local`), and mute, archive and timers don't apply.
     */
    private fun notesChatAction(action: ChatAction, callback: SecuredCallback<Unit>) {
        when (action) {
            // Only an explicit Clear empties Saved Messages; a list "Delete chats" must never wipe the notes.
            ChatAction.ClearHistory -> {
                val ref = refOf(SAVED_MESSAGES_CHAT_ID) ?: return err(callback, ErrorMapper.chatGone())
                chatCommand("clear_notes", Commands.clearChat(ref), "chatCleared", callback)
            }
            else -> refuse(callback, "notes_chat_action", ErrorMapper.NOT_IN_SAVED)
        }
    }

    // ---- "Reset Secured" (b3) ---------------------------------------------------------------------------------------

    /**
     * Engine, phrase and backup threads in turn ([SecuredReset]): stop, delete everything under the data folder plus the
     * database key, reopen an empty store. Safe in any state: a start or restore in flight finishes first (one engine
     * thread), media work in flight gives up (generation) or is waited for (CtrlGate) by the stop.
     */
    override fun resetSecured(callback: SecuredCallback<Unit>) =
        SecuredReset(::post, { hop(phraseExecutor, it) }, { hop(worker, it) }, resetSteps(callback)).run()

    /**
     * "Delete Secured profile" (P11): on the backup thread, behind any upload in flight, the personal link first (not
     * proven gone: LINK_NOT_CONFIRMED and nothing else deleted, unless [linkMayStay]), then the server copy (when backup is
     * on; a failure stops here with NETWORK and nothing deleted), then backup off and [resetSecured] as it is
     * ([SecuredDelete]). Telegram's files are never touched: the reset deletes only our data folder and key.
     */
    override fun deleteSecured(linkMayStay: Boolean, callback: SecuredCallback<Unit>) = onWorker(callback) {
        SecuredLog.w(Ev.RESET, if (linkMayStay) "delete_profile_link_may_stay" else "delete_profile")
        // Locked (G3): no relay can be asked, so what the phone holds settles step 1 ([PlanLock.lockedLinkStep]).
        val locked = onEngineThread(LINK_STEP_TIMEOUT_MS) { lockedLinkStep() }
        if (locked == MyLinkRemoval.NOT_CONFIRMED && !linkMayStay) {
            SecuredLog.w(Ev.RESET, "delete_profile_locked")
            return@onWorker err(callback, ErrorMapper.deleteLocked())
        }
        SecuredDelete(object : SecuredDelete.Steps {
            override fun removeMyLink() = locked ?: removeMyLinkForDelete()
            override fun backupOn() = backupState().enabled
            override fun removeServerCopy() = this@SimplexSecuredEngine.removeServerCopy(queueFailure = false)
            override fun turnOffBackup(stayed: SecuredError?) = turnOffBackupHere(stayed)
            override fun removeOldCopies() = retryPendingDeletes()
            override fun reset(done: (SecuredError?) -> Unit) = resetSecured { r -> done((r as? SecuredResult.Err)?.error) }
        }).run(linkMayStay) { error ->
            // A finished Delete can still carry a note on what stayed on the server; no profile tells it from a stop.
            val wiped = currentProfile == null && (state == EngineState.NEEDS_PROFILE || state == EngineState.NEEDS_PLAN)
            SecuredLog.w(Ev.RESET, when {
                error == null -> "delete_profile_done"
                wiped -> "delete_profile_done_with_note"
                else -> "delete_profile_stopped"
            })
            if (error == null) ok(callback, Unit) else err(callback, error)
        }
    }

    /**
     * Worker thread, "Delete Secured profile" step 1: the decision table [DeleteLinkStep] on this engine. Each queue
     * deletion the core reports while it runs is handed to the step ([queueDeletions]); proof waits [confirmTimeoutMs].
     */
    internal fun removeMyLinkForDelete(confirmTimeoutMs: Long = LINK_CONFIRM_TIMEOUT_MS): MyLinkRemoval {
        val events = LinkedBlockingQueue<Boolean>()
        queueDeletions = events
        try {
            return DeleteLinkStep(linkStepIo(events), confirmTimeoutMs, LINK_PLAN_TIMEOUT_MS).run()
        } finally {
            queueDeletions = null
        }
    }

    /** [DeleteLinkStep]'s inputs and effects on this engine: worker thread, each engine call waited for with a limit. */
    private fun linkStepIo(events: LinkedBlockingQueue<Boolean>) = object : DeleteLinkStep.Io {
        override fun phone() = onEngineThread(LINK_STEP_TIMEOUT_MS) { DeleteLinkStep.Phone(linkStepEngine(), storedLink()) }
            ?: DeleteLinkStep.Phone(DeleteLinkStep.Engine.NOT_READABLE, StoredLink.Unreadable)
        override fun remembered() = pendingLinkDelete.read()
        override fun ourShortLink(link: String?) = this@SimplexSecuredEngine.ourShortLink(link)
        override fun online() = online
        override fun relayAnswers() = awaitResult<Unit>(LINK_STEP_TIMEOUT_MS) { relayAnswers(it) } is SecuredResult.Ok
        override fun remember(link: String) = pendingLinkDelete.remember(link)
        override fun forget() = pendingLinkDelete.forget()
        override fun deleteLink() = awaitResult<Unit>(LINK_STEP_TIMEOUT_MS) { deleteMyLink(it) } is SecuredResult.Ok
        override fun ask(shortLink: String, timeoutMs: Long) =
            (awaitResult<AddressJson.LinkProbe>(timeoutMs) { askRelayAboutLink(shortLink, it) } as? SecuredResult.Ok)?.value
                ?: AddressJson.LinkProbe.UNKNOWN
        override fun queueDeleted(timeoutMs: Long) = events.poll(timeoutMs, TimeUnit.MILLISECONDS) != null
    }

    /** Engine thread: null unless locked; then the link step from what this phone holds ([PlanLock.lockedLinkStep]). */
    private fun lockedLinkStep(): MyLinkRemoval? {
        if (state != EngineState.NEEDS_PLAN) return null
        val hasProfile = currentProfile != null
        return PlanLock.lockedLinkStep(hasProfile, if (hasProfile) storedLink() else StoredLink.None, pendingLinkDelete.read())
    }

    /** Engine thread: the engine as [DeleteLinkStep] sees it. NEEDS_PROFILE is the only state known to hold no profile. */
    private fun linkStepEngine(): DeleteLinkStep.Engine = when {
        state == EngineState.RUNNING && ctrl != 0L -> DeleteLinkStep.Engine.RUNNING
        state == EngineState.NEEDS_PROFILE -> DeleteLinkStep.Engine.NO_PROFILE
        else -> DeleteLinkStep.Engine.NOT_READABLE
    }

    /**
     * Engine thread: the personal link as stored, for [DeleteLinkStep] and [myName]. `/_show_address` is a local read that
     * never waits behind a network call, and it takes the link whatever its host or settings (a link [myLink] wouldn't
     * show must still go). Also while locked (it needs no started chat, [Needs.LOCAL]). None in any other state: callers
     * check the state first.
     */
    private fun storedLink(): StoredLink =
        if (EngineGate.refusal(state, ctrl != 0L, Needs.LOCAL) != null) StoredLink.None
        else when (val r = send(Commands.showMyAddress(userId), expected = NO_ADDRESS)) {
            is CoreReply.Result ->
                if (r.type == "userContactLink") AddressJson.shown(r.body).let { StoredLink.Present(it?.shortLink, it?.fullLink) }
                else StoredLink.Unreadable
            is CoreReply.Error -> if (isNoAddress(r.error)) StoredLink.None else StoredLink.Unreadable
            CoreReply.Invalid -> StoredLink.Unreadable
        }

    /**
     * [link] when it is a short contact link on one of our current relays ([LinkChecker]), checked and normalized as
     * [connect] does; else null (a full link, another relay's link, anything else). The only links Delete may ask our
     * relay about, and the only form an `@name` record can match.
     */
    private fun ourShortLink(link: String?): String? {
        val short = link?.takeIf { LinkChecker.isShortContactLink(it) } ?: return null
        val analysis = LinkChecker.analyze(LinkChecker.expand(short, config.smpServers), config.allowedHosts, config.smpServers)
        return analysis.normalized?.takeIf { analysis.result == LinkCheck.Approved }
    }

    /** Engine thread, RUNNING: `/_connect plan` for [shortLink] (already checked: our relay) on the network thread. */
    private fun askRelayAboutLink(shortLink: String, callback: SecuredCallback<AddressJson.LinkProbe>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        sendNetAsync(Commands.connectPlan(userId, shortLink), callback) { r -> ok(callback, AddressJson.linkProbe(r)) }
    }

    /**
     * Engine thread, RUNNING: every relay of ours answers `/_server test` with no failure (network thread, one attempt
     * each). Only our configured relays, which are where the personal link was made.
     */
    private fun relayAnswers(callback: SecuredCallback<Unit>) = post(callback) {
        if (!ensureRunning(callback)) return@post
        val uid = userId
        // `/_server test` makes a queue, so it needs the relay's password: the plan's, asked now (G3), never kept.
        val relays = access.grant()?.let { RelayAddresses.effective(config, it) }
            ?: return@post err(callback, ErrorMapper.engine("relay_test"))
        onNetThread(relays.smp.map { Commands.testServer(uid, it) }, retry = false, callback) { replies ->
            val ok = replies.isNotEmpty() && replies.all {
                it is CoreReply.Result && it.type == "serverTestResult" && !it.body.has("testFailure")
            }
            if (ok) ok(callback, Unit) else err(callback, ErrorMapper.engine("relay_test"))
        }
    }

    /** Worker thread: [work] on the engine thread, waited for; null after [timeoutMs]. Never on the engine thread. */
    private fun <T> onEngineThread(timeoutMs: Long, work: () -> T): T? {
        val task = FutureTask(work)
        try {
            executor.execute(task)
        } catch (e: RejectedExecutionException) {
            return null
        }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            null
        }
    }

    /** Waits on this (worker) thread for one engine call's answer; null after [timeoutMs]. Never on the engine thread. */
    private fun <T> awaitResult(timeoutMs: Long, call: (SecuredCallback<T>) -> Unit): SecuredResult<T>? {
        val latch = java.util.concurrent.CountDownLatch(1)
        val out = java.util.concurrent.atomic.AtomicReference<SecuredResult<T>?>()
        call(SecuredCallback { r ->
            out.set(r)
            latch.countDown()
        })
        return if (latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) out.get() else null
    }

    private fun resetSteps(callback: SecuredCallback<Unit>) = object : SecuredReset.Steps {
        override fun begin(): Boolean {
            if (clearing != Clearing.NONE) {
                refuse(callback, "reset_running", ErrorMapper.RESET_RUNNING)
                return false
            }
            clearing = Clearing.RESET
            SecuredLog.w(Ev.RESET, "start")
            return true
        }

        override fun stopEngine() = stopForClearing()

        override fun wipePhrase() {
            if (!vault.deleteAll()) SecuredLog.w(Ev.RESET, "phrase")
        }

        override fun wipeBackup() {
            cancelAutoTimer()
            // Again: words stored by a phrase task queued after our phrase step.
            if (!vault.deleteAll()) SecuredLog.w(Ev.RESET, "phrase_late")
            publishBackupState { BackupState() }
        }

        override fun wipeFiles(): Boolean {
            // In-memory state first; the empty files these write are then deleted with the folder.
            dropStoreMemory()
            val files = SecuredReset.deleteTree(dataDir)
            // The background flag lived in that folder: its in-memory copy goes too (H11).
            BackgroundState.forget()
            backupStore.forget()
            val key = DbKeyStore(appContext).wipe()
            SecuredNotifier.clearAll(appContext)
            if (!files) SecuredLog.e(Ev.RESET, "files")
            if (!key) SecuredLog.e(Ev.RESET, "key")
            return files && key
        }

        override fun reopen(): SecuredError? = reopenStore()

        override fun end(error: SecuredError?) {
            clearing = Clearing.NONE
            if (error == null) {
                SecuredLog.w(Ev.RESET, "done")
                ok(callback, Unit)
            } else {
                failClosed(StartFailure(error, "reset"))
                err(callback, error)
            }
            // A wipe that came meanwhile quiesces now.
            val waiting = ArrayList(afterReset)
            afterReset.clear()
            for (quiesce in waiting) quiesce()
        }
    }

    /** Engine thread, the reset's and the wipe's stop: the store closed, STARTING until they reopen it. */
    private fun stopForClearing() {
        cancelAutoTimer()
        // Receiver and chat stopped, media generation bumped, the store closed inside CtrlGate.close, caches cleared.
        stopOnEngine()
        setState(EngineState.STARTING)
        currentProfile = null
        lastFailure = null
    }

    /** Engine thread, the reset's and the wipe's: what is held in memory of the store's files goes. */
    private fun dropStoreMemory() {
        media.onStoreReplaced()
        archive.retainIf { false }
        linkJoins.retainIf { false }
        foreignStore.retainIf { false }
        foreignUnsaved.clear()
        pendingCache = null
        repairSinceCache = Long.MAX_VALUE
        lastAutoSync.clear()
        syncRechecks.clear()
        damagedLogged.clear()
    }

    /** Engine thread, the reset's and the wipe's reopen: a fresh, empty store, then NEEDS_PROFILE (or locked). Null, or why not. */
    private fun reopenStore(): SecuredError? = try {
        loadNative()
        openDatabase()
        startReceiver()
        noProfile()
        null
    } catch (f: StartFailure) {
        SecuredLog.e(Ev.RESET, "reopen_" + f.logTag)
        f.error
    }

    // ---- "Erase Secured on this phone": this engine's part ([app.encrogram.core.wipe.WipeMachine]) -------------------

    /**
     * This engine's part in a wipe ([app.encrogram.core.api.SecuredWipe]; registered by `SecuredEngines.create`):
     * - [WipePart.quiesce] is "Reset Secured" up to its memory step ([SecuredReset.Scope.QUIESCE]): the engine stopped,
     *   then behind the phrase and backup threads (a "store 12 words" or an upload in flight finishes first), then what is
     *   held of the store's files dropped and the Secured notification cleared. The stop first tells the background
     *   service a wipe began, so it stops itself at the STARTING it hears ([app.encrogram.core.background.SecuredService]). Nothing is
     *   deleted here: the keys are already gone and the wipe deletes the files.
     * - [WipePart.reopen] is the reset's reopen and end ([reopenEmpty]): a fresh, empty store, NEEDS_PROFILE (NEEDS_PLAN
     *   without a grant), or FAILED with why.
     * From the quiesce until the reopen the state stays STARTING ([clearing]): commands, [stop], a start, "Reset Secured"
     * and a restore are refused or ignored, as during a reset.
     * - [WipePart.AfterWipe.afterWipe]: what an erase with EVERYTHING noted is sent to our server ([sendOwedErase]), in
     *   whatever state the reopen left (NEEDS_PROFILE, NEEDS_PLAN or FAILED). After a THIS_PHONE wipe it sends what an
     *   earlier erase still owes, if anything.
     */
    internal val wipePart: WipePart = object : WipePart, WipePart.AfterWipe {
        override val name = "engine"
        override fun afterWipe() = sendOwedErase()
        override fun quiesce(done: () -> Unit) {
            // Queued before the new chain's begin, so only reopens asked before this quiesce are dropped.
            try {
                post { answerStaleReopens() }
            } catch (e: RejectedExecutionException) {
                // The engine thread has ended: no reopen is waiting on it.
            }
            quiesceForWipe(done)
        }
        override fun reopen(done: (SecuredError?) -> Unit) = reopenAfterWipe(done)
    }

    /**
     * Engine thread, at each quiesce the wipe machine asks for (not at a quiesce a reset held back, [afterReset]): a reopen
     * still waiting ([reopensWhenQuiet]) belongs to an earlier pass whose wait ran out. Left there, the end of a slow chain
     * would reopen the store under this pass, whose files are about to be deleted; so it is answered now, with an error
     * (it reopened nothing), and dropped. This pass's own reopen comes after this quiesce.
     */
    private fun answerStaleReopens() {
        if (reopensWhenQuiet.isEmpty()) return
        val stale = ArrayList(reopensWhenQuiet)
        reopensWhenQuiet.clear()
        SecuredLog.w(Ev.RESET, "wipe_reopen_superseded")
        for (reopen in stale) reopen(ErrorMapper.engine("wipe_reopen"))
    }

    /** Any thread. [done] is called exactly once: at the chain's end, or at once when nothing is left to stop. */
    private fun quiesceForWipe(done: () -> Unit) {
        val answered = AtomicBoolean(false)
        val once = { if (answered.compareAndSet(false, true)) done() }
        try {
            SecuredReset(::post, { hop(phraseExecutor, it) }, { hop(worker, it) }, wipeSteps(once), SecuredReset.Scope.QUIESCE).run()
        } catch (e: RejectedExecutionException) {
            // The engine thread has ended: nothing of this engine touches the disk any more.
            once()
        }
    }

    private fun wipeSteps(done: () -> Unit) = object : SecuredReset.Steps {
        override fun begin(): Boolean {
            when (clearing) {
                Clearing.NONE -> {
                    clearing = Clearing.WIPE_QUIESCING
                    SecuredLog.w(Ev.RESET, "wipe_quiesce")
                    return true
                }
                Clearing.RESET -> afterReset.add { quiesceForWipe(done) }
                Clearing.WIPE_QUIESCING -> whenQuiet.add(done)
                Clearing.WIPE_QUIET -> done()
            }
            return false
        }

        override fun stopEngine() {
            // Before the state changes, so the background service stops at that state call ([SecuredService.stopsForWipe]).
            SecuredBackground.wipeStarted()
            stopForClearing()
        }

        // A barrier only: a "show / store 12 words" in flight finishes first. The keys are gone; the wipe deletes the files.
        override fun wipePhrase() = Unit

        override fun wipeBackup() {
            cancelAutoTimer()
            publishBackupState { BackupState() }
        }

        override fun dropMemory() {
            dropStoreMemory()
            SecuredNotifier.clearAll(appContext)
        }

        // Never called in Scope.QUIESCE: the wipe deletes the files, and [reopenAfterWipe] reopens.
        override fun wipeFiles(): Boolean = false

        override fun reopen(): SecuredError? = null

        override fun end(error: SecuredError?) {
            clearing = Clearing.WIPE_QUIET
            SecuredLog.w(Ev.RESET, if (error == null) "wipe_quiet" else "wipe_quiet_stop_failed")
            done()
            val waiting = ArrayList(whenQuiet)
            whenQuiet.clear()
            for (other in waiting) other()
            if (reopensWhenQuiet.isEmpty()) return
            val reopens = ArrayList(reopensWhenQuiet)
            reopensWhenQuiet.clear()
            reopenEmpty { e -> for (r in reopens) r(e) }
        }
    }

    /** Any thread: [done] once the store is back, or at once when this engine wasn't stopped for a wipe. */
    private fun reopenAfterWipe(done: (SecuredError?) -> Unit) {
        try {
            post {
                when (clearing) {
                    Clearing.WIPE_QUIET -> reopenEmpty(done)
                    // The quiesce outlasted the wipe's wait (an upload in flight): this reopen follows its end.
                    Clearing.WIPE_QUIESCING -> reopensWhenQuiet.add(done)
                    Clearing.RESET -> if (afterReset.isEmpty()) done(null) else reopensWhenQuiet.add(done)
                    Clearing.NONE -> done(null)
                }
            }
        } catch (e: RejectedExecutionException) {
            done(ErrorMapper.engine("wipe_reopen"))
        }
    }

    /** Engine thread: the reset's reopen and end for a wipe. The folder is gone, so what this process held of it goes too. */
    private fun reopenEmpty(done: (SecuredError?) -> Unit) {
        var error: SecuredError? = ErrorMapper.engine("wipe_reopen")
        try {
            BackgroundState.forget()
            backupStore.forget()
            error = reopenStore()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.RESET, t)
        } finally {
            clearing = Clearing.NONE
            val e = error
            if (e == null) SecuredLog.w(Ev.RESET, "wipe_reopened") else failClosed(StartFailure(e, "wipe"))
            done(e)
        }
    }

    /** Runs [task] on [exec] behind what is queued there; on this thread when [exec] refuses it. */
    private fun hop(exec: ExecutorService, task: () -> Unit) {
        val guarded = {
            try {
                task()
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.RESET, t)
            }
        }
        try {
            exec.execute(guarded)
        } catch (e: RejectedExecutionException) {
            guarded()
        }
    }

    // ---- relays we don't run (b1, research/foreign-relays.md) ---------------------------------------------------------

    private fun foreignMarks(): Set<Long> = if (foreignUnsaved.isEmpty()) foreignStore.all() else foreignStore.all() + foreignUnsaved

    /** Why sending to [chatId] is paused (a contact or a group member on a relay we don't run), or null. */
    private fun foreignRefusal(chatId: Long): String? = ForeignRelays.refusal(foreignMarks(), chatId)

    private fun <T> refuseForeign(callback: SecuredCallback<T>, message: String) {
        SecuredLog.i(Ev.ACTION_REFUSED, "foreign_relay")
        err(callback, ErrorMapper.foreignRelay(message))
    }

    /** Records what a check found for one connection and updates its chat row. Engine thread. */
    private fun setForeign(key: RepairKey, foreign: Boolean) {
        val mark = ForeignRelays.mark(key) ?: return
        if ((foreignStore.isArchived(mark) || mark in foreignUnsaved) == foreign) return
        if (foreignStore.set(mark, foreign)) {
            foreignUnsaved.remove(mark)
        } else {
            SecuredLog.w(Ev.ARCHIVE_IO_FAILED, "foreign")
            // Not written: a new mark still holds for this run; a mark that can't be cleared stays (fail closed).
            if (!foreign) return
            foreignUnsaved.add(mark)
        }
        SecuredLog.i(Ev.FOREIGN_RELAY, if (foreign) "marked" else "cleared")
        val chatId = if (key.isMember) CoreJson.groupChatId(key.groupId) else key.contactId
        val row = chatCache[chatId] ?: return
        val now = ForeignRelays.chatMarked(foreignMarks(), chatId)
        if (row.foreignRelay == now) return
        chatCache[chatId] = row.copy(foreignRelay = now)
        publishChats()
        notifyChatsChanged()
    }

    /** One `/_info` for one connection, and its queue servers judged ([ForeignRelays.verdict]). Engine thread. */
    private fun checkRelay(key: RepairKey) {
        if (state != EngineState.RUNNING || ctrl == 0L || key.isGroupPlaceholder) return
        ForeignRelays.verdict(send(infoCommand(key)), ourSmp, GONE_CONNECTION_ERRORS)?.let { setForeign(key, it) }
    }

    /**
     * Connection events get one `/_info`; a queue switch brings its own stats (the new queue is in them from its first
     * step); a member who left or was removed loses the mark. Engine thread, RUNNING.
     */
    private fun relayOnEvent(reply: CoreReply.Result) {
        ForeignRelays.connectionOf(reply.type, reply.body)?.let { return checkRelay(it) }
        ForeignRelays.departedOf(reply.type, reply.body)?.let { return setForeign(it, false) }
        val key = when (reply.type) {
            "contactSwitch" -> CoreJson.switchEvent(reply.body)?.let { RepairKey.contact(it.first) }
            "groupMemberSwitch" -> CoreJson.memberSwitchEvent(reply.body)?.let { RepairKey.member(it.first, it.second) }
            else -> null
        } ?: return
        ForeignRelays.switchVerdict(reply.body, ourSmp)?.let { setForeign(key, it) }
    }

    /**
     * Once per start: every contact, then each group's active members (one `/_members`, then one `/_info` each). One
     * connection per engine task, so commands from the UI queued meanwhile run in between.
     */
    private fun queueRelayChecks() {
        relayChecks.clear()
        val gen = ++relayCheckGen
        for ((id, row) in chatCache) if (row.kind == ChatKind.DIRECT && id > 0 && !isGroupChatId(id)) relayChecks.add(RepairKey.contact(id))
        for (g in groupCache.values) if (!g.invited && !g.gone && g.chatId !in hiddenChats) relayChecks.add(RepairKey.group(g.groupId))
        SecuredLog.i(Ev.FOREIGN_RELAY, "check", relayChecks.size)
        if (relayChecks.isNotEmpty()) post { relayCheckStep(gen) }
    }

    private fun relayCheckStep(gen: Long) {
        if (gen != relayCheckGen || state != EngineState.RUNNING || ctrl == 0L) return
        val key = relayChecks.removeFirstOrNull() ?: return
        try {
            if (key.isGroupPlaceholder) expandRelayCheck(key.groupId) else checkRelay(key)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.FOREIGN_RELAY, t)
        }
        if (relayChecks.isNotEmpty()) post { relayCheckStep(gen) }
    }

    /** A group's active members go to the front of the queue; marks of members who are no longer active go. */
    private fun expandRelayCheck(groupId: Long) {
        val r = send(Commands.listMembers(groupId))
        if (r !is CoreReply.Result || r.type != "groupMembers") return
        val members = CoreJson.parseMembers(r.body)
        val active = RestoreRepair.memberKeys(groupId, members)
        for (m in members) {
            val key = RepairKey.member(groupId, m.groupMemberId)
            if (!m.isMe && key !in active) setForeign(key, false)
        }
        for (key in active.asReversed()) relayChecks.addFirst(key)
    }

    private fun <T> refuse(callback: SecuredCallback<T>, tag: String, message: String) {
        SecuredLog.i(Ev.ACTION_REFUSED, tag)
        err(callback, ErrorMapper.notAllowed(message))
    }

    /** After a read: received timed messages now have a deleteAt. Bounded to the unread ones. Contacts and groups. */
    private fun reportStartedTimers(chatId: Long, unread: Int) {
        val ref = refOf(chatId) ?: return
        val r = send(Commands.getChat(ref, minOf(unread + 50, MAX_PAGE * 2)))
        if (r !is CoreReply.Result || r.type != "apiChat") return
        val started = CoreJson.parseChatItemsOfChat(r.body).filter { it.isMessage && !it.outgoing && it.expiresAtMs != null }
        emitChanged(started)
    }

    // =============================================================================================================
    // Start, profile, stop
    // =============================================================================================================

    /**
     * The one start path: a first start, a start after a stop or failure, and an unlock ([PlanLock.Action.UNLOCK]) all
     * come here. Where it ends ([afterOpen]): NEEDS_PLAN, NEEDS_PROFILE, RUNNING or FAILED.
     */
    private fun startOnEngine() {
        listenToAccess()
        // A reset or a wipe reopens the store by itself at its end ([clearing]).
        if (clearing != Clearing.NONE) return
        when (state) {
            EngineState.STARTING, EngineState.RUNNING, EngineState.NEEDS_PROFILE -> return
            // Locked: going on needs a grant (asked here too: its listener may not have fired yet).
            EngineState.NEEDS_PLAN -> if (access.grant() == null) return
            EngineState.NOT_STARTED, EngineState.FAILED -> Unit
        }
        setState(EngineState.STARTING)
        try {
            ServerConfigPlanner.configProblem(config, access.fromPlan())?.let {
                throw StartFailure(SecuredError(SecuredError.Kind.ENGINE, "Secured's servers aren't set up correctly in this build ($it)."), it)
            }
            loadNative()
            if (ctrl == 0L) {
                // A restore that stopped before its databases were final: drop it and offer a fresh start.
                if (restoreMarker.exists()) wipePartialRestore()
                openDatabase()
            }
            startReceiver()
            afterOpen(activeUser())
        } catch (f: StartFailure) {
            failClosed(f)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.START_FAILED, t)
            failClosed(StartFailure(ErrorMapper.engine("internal"), "internal"))
        }
    }

    /**
     * Null, or why no profile may be made or restored now: the installed wipe isn't IDLE ([WipeState]). Its marker is
     * still on disk, so the next start would erase whatever is made over it.
     *
     * | Wipe | Answer |
     * |---|---|
     * | IDLE | null: go on |
     * | RUNNING, or a probe that throws | the engine's "not running yet" ([ErrorMapper.notRunning] of STARTING). A wipe after a duress code may still run when the first-run page shows: nothing on screen may mention erasing |
     * | UNFINISHED | STORAGE [WipeMachine.INCOMPLETE] (the screens show their own page in that state; this is the backstop) |
     */
    private fun wipeOwedRefusal(): SecuredError? {
        val wipe = try {
            wipeState()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.ACTION_REFUSED, t)
            WipeState.RUNNING
        }
        if (wipe == WipeState.IDLE) return null
        SecuredLog.i(Ev.ACTION_REFUSED, "wipe_owed")
        return when (wipe) {
            WipeState.UNFINISHED -> SecuredError(SecuredError.Kind.STORAGE, WipeMachine.INCOMPLETE)
            WipeState.IDLE, WipeState.RUNNING -> ErrorMapper.notRunning(EngineState.STARTING)
        }
    }

    private fun createProfileOnEngine(name: String, callback: SecuredCallback<SecuredProfile>) {
        // Before anything else: while a wipe is owed nothing of a new profile is written.
        wipeOwedRefusal()?.let { return err(callback, it) }
        when (state) {
            EngineState.NEEDS_PROFILE -> Unit
            EngineState.RUNNING -> return err(callback, SecuredError(SecuredError.Kind.ENGINE, "A Secured profile already exists."))
            else -> return err(callback, ErrorMapper.notRunning(state))
        }
        // The plan ended a moment ago (its listener is queued behind this): a new profile waits for the next code.
        if (access.grant() == null) return err(callback, ErrorMapper.needsPlan())
        val displayName = validName(name) ?: return err(callback, nameError(name))
        // A restore marker that couldn't be cleared would wipe this new profile at the next start.
        if (!clearRestoreMarker()) {
            SecuredLog.e(Ev.RESTORE_FAILED, "marker_clear")
            return err(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.STORAGE))
        }
        // Before the user exists: from here until our servers are verified, every start locks the network first.
        if (!markFirstRunLockdown()) {
            SecuredLog.e(Ev.CONFIG_STEP_FAILED, "lockdown_mark")
            return err(callback, SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.STORAGE))
        }
        setState(EngineState.STARTING)
        val r = send(Commands.createUser(displayName))
        val user = if (r is CoreReply.Result && r.type == "activeUser") CoreJson.parseUser(r.body.optJSONObject("user")) else null
        if (user == null) {
            setState(EngineState.NEEDS_PROFILE)
            return err(callback, if (r is CoreReply.Error) coreError(r.error, Op.PROFILE) else ErrorMapper.engine("create_user"))
        }
        try {
            configureAndRun(user)
            ok(callback, SecuredProfile(user.displayName, user.avatar))
        } catch (f: StartFailure) {
            failClosed(f)
            err(callback, f.error)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.START_FAILED, t)
            val f = StartFailure(ErrorMapper.engine("internal"), "internal")
            failClosed(f)
            err(callback, f.error)
        }
    }

    /**
     * [name] as it is sent ([InputRules.cleanName]: trimmed, spaces one each), or null when the core would refuse it:
     * profile and group names alike go through its checkValidName (mkValidName, at most 50 code points). [nameError]
     * says why, in a fixed sentence.
     */
    private fun validName(name: String): String? = InputRules.cleanName(name).takeIf { ErrorMapper.nameRefusal(it) == null }

    private fun nameError(name: String): SecuredError =
        ErrorMapper.nameRefusal(InputRules.cleanName(name)) ?: ErrorMapper.invalid(ErrorMapper.NAME_LENGTH)

    /** The active user's LocalProfile JSON as stored now (`/u`), or null. */
    private fun activeProfileJson(): JSONObject? {
        val r = send(Commands.SHOW_ACTIVE_USER)
        if (r !is CoreReply.Result || r.type != "activeUser") return null
        val user = r.body.optJSONObject("user") ?: return null
        if (user.optLong("userId") != userId) return null
        return user.optJSONObject("profile")
    }

    /**
     * Profiles created before v2 lack fullDelete=yes and calls=no: merge them in once, with a read-modify-write
     * `/_profile` that keeps every other field. A no-op when they are already there (every new profile). Runs
     * after the relay lock-down is verified, because it sends the profile to every contact. Never fails the
     * start: on any failure it is simply tried again at the next start.
     */
    private fun mergeSecuredPreferences() {
        try {
            val local = activeProfileJson() ?: return SecuredLog.w(Ev.PROFILE_PREFS_FAILED, "active_user")
            val update = CoreJson.profileUpdate(local) ?: return
            val r = send(Commands.updateProfile(userId, update))
            if (r is CoreReply.Result && (r.type == "userProfileUpdated" || r.type == "userProfileNoChange")) {
                SecuredLog.i(Ev.PROFILE_PREFS_MERGED, r.type)
            } else {
                SecuredLog.w(Ev.PROFILE_PREFS_FAILED, (r as? CoreReply.Result)?.type ?: (r as? CoreReply.Error)?.error?.tag)
            }
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.PROFILE_PREFS_FAILED, t)
        }
    }

    private fun loadNative() {
        try {
            native.load()
        } catch (f: NativeCore.LoadFailure) {
            val msg = if (f.reason == "unsupported_abi") {
                "Secured needs a 64-bit ARM phone. It can't run on this device."
            } else {
                "Secured's engine couldn't be loaded on this device."
            }
            throw StartFailure(SecuredError(SecuredError.Kind.ENGINE, msg), f.reason)
        }
    }

    private fun openDatabase() {
        val dir = dataDir
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw StartFailure(SecuredError(SecuredError.Kind.ENGINE, "Secured storage couldn't be created."), "mkdir")
        }
        val prefix = File(dir, DB_PREFIX).absolutePath
        val chatDb = File(prefix + "_chat.db")
        val agentDb = File(prefix + "_agent.db")
        val busyStreak = DbKeyStore.BusyStreak(File(dir, KEYSTORE_BUSY_FILE))
        val key = try {
            databaseKey(chatDb.exists() || agentDb.exists()).also { busyStreak.clear() }
        } catch (failure: DbKeyStore.KeyFailure) {
            // A Keystore that stays "busy" across a reboot never passes: the key is lost after all (review of 4bce1db8, #2).
            val f = if (failure.reason == DbKeyStore.KEYSTORE_BUSY && busyStreak.record(DbKeyStore.bootId(appContext))) {
                DbKeyStore.KeyFailure("key_unreadable")
            } else {
                failure
            }
            SecuredLog.e(Ev.DB_KEY_FAILED, f.reason)
            // The databases are there but their key is gone or unreadable: only a reset helps (b3, KEY_LOST).
            val error = when (f.reason) {
                in KEY_LOST_REASONS -> ErrorMapper.keyLost()
                DbKeyStore.KEYSTORE_BUSY -> SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.KEYSTORE_BUSY)
                else -> SecuredError(SecuredError.Kind.ENGINE, "Secured storage can't be unlocked on this device (${f.reason}).")
            }
            throw StartFailure(error, f.reason)
        }
        var (tag, c) = migrateInit(prefix, key)
        if (tag != "ok" && chatDb.exists() != agentDb.exists()) {
            // A first start that stopped half way leaves one database file; upstream deletes both and retries.
            SecuredLog.w(Ev.DB_RETRY_AFTER_PARTIAL, tag)
            chatDb.delete()
            agentDb.delete()
            // A new store: file ids start again, so no verdict of the old one may survive.
            media.onStoreReplaced()
            val retry = migrateInit(prefix, key)
            tag = retry.first
            c = retry.second
        }
        if (tag != "ok" || c == 0L) {
            SecuredLog.e(Ev.DB_OPEN_FAILED, tag)
            throw StartFailure(SecuredError(SecuredError.Kind.ENGINE, "Secured storage couldn't be opened ($tag)."), tag)
        }
        ctrl = c
        try {
            // Keep the core's tmp: it is the file-transfer work folder (ciphertext chunks), needed to resume
            // transfers after a restart. Only our own backup and restore leftovers (database archives) go.
            val temp = File(dir, "tmp").also { t ->
                t.listFiles()?.filter { it.name.startsWith("backup-") || it.name.startsWith("restore-") }?.forEach { it.deleteRecursively() }
            }
            expectResult(send(filePathsCommand(File(dir, "files"), temp, File(dir, "assets"))), "file_paths", "cmdOk")
            expectResult(send(Commands.ENCRYPT_LOCAL_FILES), "encrypt_files", "cmdOk")
        } catch (t: Throwable) {
            // Never keep a half-open store (no file paths, or no local file encryption): close it so the next
            // start redoes the whole open.
            try {
                ctrlGate.close { native.closeStore(c) }
            } catch (e: Throwable) {
                SecuredLog.crash(Ev.DB_OPEN_FAILED, e)
            }
            ctrl = 0L
            if (t is StartFailure) throw t
            SecuredLog.crash(Ev.DB_OPEN_FAILED, t)
            throw StartFailure(SecuredError(SecuredError.Kind.ENGINE, "Secured storage couldn't be opened (setup)."), "db_setup")
        }
        // A new store (first open, restore): item ids and group ids from an earlier one mean nothing here.
        previewCache.clear()
        memberIdCache.clear()
        joinAcceptedAt.clear()
        joinHistorySwept.clear()
        linkDrops.clear()
        // What a crash left in media prep/, view/ and link/ goes while the gate is still closed; then file calls may run.
        media.onStoreOpened()
        ctrlGate.reopen()
        watchNetwork()
    }

    /** `/set file paths` with our remote-hosts folder; the backup points [files] and [assets] elsewhere for a moment. */
    private fun filePathsCommand(files: File, temp: File, assets: File): String =
        Commands.setFilePaths(files.absolutePath, temp.absolutePath, assets.absolutePath, File(dataDir, "remote_hosts").absolutePath)

    private fun migrateInit(prefix: String, key: String): Pair<String, Long> {
        val out = native.migrateInit(prefix, key, MIGRATION_CONFIRM)
        val tag = CoreJson.migrationResultTag(out.getOrNull(0) as? String)
        val c = (out.getOrNull(1) as? Long) ?: 0L
        SecuredLog.i(Ev.DB_OPEN, tag)
        return tag to c
    }

    /**
     * `/u`: the profile, or null when there is none yet (NEEDS_PROFILE). This probe is how a start finds out, so before
     * the first profile its `noActiveUser` answer is expected and not logged as an error (G7 log noise).
     */
    private fun activeUser(): CoreUser? = when (val r = send(Commands.SHOW_ACTIVE_USER, expected = NO_USER_YET)) {
        is CoreReply.Result ->
            if (r.type == "activeUser") {
                CoreJson.parseUser(r.body.optJSONObject("user")) ?: throw configFailure("active_user", r)
            } else {
                throw configFailure("active_user", r)
            }
        is CoreReply.Error ->
            if (r.error.detail in NO_USER_YET) null
            else throw StartFailure(coreError(r.error, Op.START), r.error.tag)
        CoreReply.Invalid -> throw configFailure("active_user", r)
    }

    /**
     * Restricts the engine to our relays, starts the chat and loads the chat list. Runs on every start, because
     * the preset operators and servers are compiled into the core. Any failure, of any kind, stops the chat and
     * throws [StartFailure]; on a first run the unreachable SOCKS proxy stays in place.
     */
    private fun configureAndRun(user: CoreUser) {
        // G3: asked now, never kept. No grant: locked, the chat never starts. Its passwords live in [relays] for this call.
        val grant = access.grant() ?: return enterLocked(user)
        val relays = RelayAddresses.effective(config, grant)
            ?: throw StartFailure(ErrorMapper.planAccessInvalid(), "relay_password")
        userId = user.userId
        currentProfile = SecuredProfile(user.displayName, user.avatar)
        // First run (or a first run that never finished): the stored servers may still be the core's random
        // presets until step 4 replaces them, so every SMP/XFTP connection goes to a SOCKS proxy that can't be
        // reached (127.0.0.1:9, a privileged port no app can listen on) until step 6.
        val lockNetwork = lockdownMarker.exists()
        var unlockSent = false
        try {
            // 1. Network, set before /_start: unknown relays only through our relay as proxy, never directly.
            if (lockNetwork) {
                val net = expectResult(send(NETWORK_LOCKED), "network_lock", "networkConfig")
                if (!networkLockedOk(net.body)) throw configFailure("network_lock_verify", net)
            } else {
                applyNetworkConfig("network")
            }

            // 2. Disable every preset operator (SimpleX Chat, Flux) and with them all their servers.
            val ops = expectResult(send(Commands.GET_OPERATORS), "operators_get", "serverOperatorConditions")
            ServerConfigPlanner.disabledOperators(ops.body)?.let { disabled ->
                val set = expectResult(send(Commands.setOperators(disabled)), "operators_set", "serverOperatorConditions")
                if (!ServerConfigPlanner.allOperatorsDisabled(set.body)) throw configFailure("operators_verify", set)
            }

            // 3. Start the chat: the engine only accepts user server changes on a started chat. No user-initiated
            //    network action can run before step 4 is verified: every command goes through this thread.
            //    Counted as started once sent, so a lost or garbled reply still gets a /_stop.
            chatStarted = true
            expectResult(send(Commands.START_CHAT), "start", "chatStarted", "chatRunning")

            // 4. Exactly our SMP and XFTP servers (with the plan's passwords), read back the way the engine will use them.
            applyServers(relays)

            // 5. Local only: drop the preset contact card and load the chat list.
            removePresetContactCards()
            refreshChats(notify = false)

            // 6. First run: our servers are verified, so lift the lock and verify the normal network settings.
            if (lockNetwork) {
                unlockSent = true
                applyNetworkConfig("network_unlock")
                clearFirstRunLockdown()
            }

            // 7. Our chat preferences in the profile (existing users, once). Not fatal.
            mergeSecuredPreferences()
        } catch (t: Throwable) {
            val f = t as? StartFailure ?: run {
                SecuredLog.crash(Ev.START_FAILED, t)
                StartFailure(SecuredError(SecuredError.Kind.ENGINE, "Secured stopped for safety after an internal error. Try again."), "internal")
            }
            failSafe(relock = unlockSent)
            throw f
        }
        // The plan ended while the servers were set: never RUNNING without a grant.
        if (access.grant() == null) return enterLocked(user)
        setState(EngineState.RUNNING)
        afterRunning()
    }

    /**
     * Step 4 of [configureAndRun], and [reapplyServers]: exactly [relays] in the custom group, read back and checked as
     * the engine will use them; with a plan, also that its passwords reached the core. The payloads hold the passwords:
     * sent to the core, never logged. Throws [StartFailure].
     */
    private fun applyServers(relays: RelayAddresses.Effective) {
        val current = expectResult(send(Commands.getUserServers(userId)), "servers_get", "userServers")
        val update = ServerConfigPlanner.customServersUpdate(current.body, relays.smp, relays.xftp)
        expectResult(send(Commands.setUserServers(userId, update)), "servers_set", "cmdOk")
        val stored = expectResult(send(Commands.getUserServers(userId)), "servers_read", "userServers")
        ServerConfigPlanner.verifyUserServers(stored.body, relays.smp, relays.xftp)?.let { problem -> throw configFailure(problem, null) }
        if (access.fromPlan() && !ServerConfigPlanner.passwordsApplied(stored.body, relays.smp, relays.xftp)) {
            throw configFailure("servers_password", null)
        }
        SecuredLog.i(Ev.CONFIG_OK)
    }

    /** Backup timer (an upload owed after a restore starts here), queued server deletes, the repair of restored contacts, and media catch-up. Never throws. */
    private fun afterRunning() {
        // The requests the start's list load found (or none): every screen hears of them once RUNNING.
        tellListeners { it.onContactRequestsChanged() }
        try {
            checkMyLinkOnStart()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.CHAT_ACTION, t)
        }
        // The start's list load ran before RUNNING: its groups get their link check now, a failed drop tried again too.
        try {
            linkDrops.values.removeAll { it is LinkDrop.Failed }
            dropJoinLockedLinks()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.GROUP_ACTION, t)
        }
        // N-A9: with `yesUp` the core copies each database to `.bak` before it migrates (simplexmq Agent/Store/SQLite.hs:95-97).
        // A start that reached RUNNING proved the migrated store, and the copy would keep messages deleted or expired later.
        try {
            deleteDatabaseCopies(dataDir)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.DB_OPEN, t)
        }
        try {
            if (backupState().enabled) scheduleAuto(0L)
            if (backupClient != null) {
                worker.execute {
                    try {
                        retryPendingDeletes()
                    } catch (t: Throwable) {
                        SecuredLog.crash(Ev.BACKUP_FAILED, t)
                    }
                }
            }
            sendOwedErase()
            checkAllPending()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.RESTORE_REPAIR, t)
        }
        try {
            queueRelayChecks()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.FOREIGN_RELAY, t)
        }
        // Downloads whose passing check was recorded while the engine wasn't running (during start, or before a restart).
        try {
            media.catchUp()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.MEDIA_CATCHUP, t)
        }
        // "Keep media for N days": a pass now, then once a day while running.
        runRetention()
        startRetentionChecks()
    }

    /** After a failed start: put the unreachable proxy back if it was lifted, then stop the chat. Never throws. */
    private fun failSafe(relock: Boolean) {
        if (relock) {
            try {
                send(NETWORK_LOCKED)
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.START_FAILED, t)
            }
        }
        try {
            stopChatQuietly()
        } catch (t: Throwable) {
            chatStarted = false
            SecuredLog.crash(Ev.START_FAILED, t)
        }
    }

    /**
     * Our network settings: the proxy fields through `/network` (as before), then the official app's mobile timings on
     * top of the config that returns, sent whole with `/_network` so no field is lost; read back and checked in full.
     * Throws [StartFailure] (the step names stay those of the single `/network` before).
     */
    private fun applyNetworkConfig(step: String) {
        val base = expectResult(send(Commands.NETWORK_CONFIG), step, "networkConfig")
        val tuned = ServerConfigPlanner.tunedNetworkConfig(base.body) ?: throw configFailure("${step}_verify", base)
        expectResult(send(Commands.setNetworkConfig(tuned)), "${step}_set", "cmdOk")
        val stored = expectResult(send(Commands.GET_NETWORK_CONFIG), "${step}_read", "networkConfig")
        if (!ServerConfigPlanner.networkConfigOk(stored.body)) throw configFailure("${step}_verify", stored)
    }

    /** `networkConfig` body: every connection through the unreachable SOCKS proxy; unknown relays only proxied. */
    private fun networkLockedOk(body: JSONObject): Boolean {
        val cfg = body.optJSONObject("networkConfig") ?: return false
        val socks = cfg.str("socksProxy") ?: return false
        return (socks == LOCK_SOCKS_ADDR || socks.endsWith("@$LOCK_SOCKS_ADDR")) &&
            cfg.str("socksMode") == "always" &&
            cfg.str("smpProxyMode") == "unknown" &&
            cfg.str("smpProxyFallback") == "prohibit"
    }

    private fun markFirstRunLockdown(): Boolean = try {
        val m = lockdownMarker
        m.exists() || m.createNewFile() || m.exists()
    } catch (e: Exception) {
        false
    }

    private fun clearFirstRunLockdown() {
        val m = lockdownMarker
        // If it can't be deleted, later starts just lock the network again until it can.
        if (!m.delete() && m.exists()) SecuredLog.w(Ev.CONFIG_STEP_FAILED, "lockdown_clear")
    }

    /** The core adds an upstream "team" contact card to every new user. It is not ours: delete it (no network). */
    private fun removePresetContactCards() {
        val r = send(Commands.getChats(userId))
        if (r !is CoreReply.Result || r.type != "apiChats") return
        for (chat in CoreJson.parseChats(r.body)) {
            if (!chat.contact.isContactCard) continue
            if (send(Commands.deleteContactQuietly(chat.contact.contactId)) is CoreReply.Result) {
                SecuredLog.i(Ev.PRESET_CARD_REMOVED)
            }
        }
    }

    private fun stopOnEngine() {
        // A6 first: the network command in flight finishes, and none issued before runs on this store again.
        endNetGeneration()
        stopWatchingNetwork()
        if (ctrl == 0L) {
            if (state != EngineState.NOT_STARTED) setState(EngineState.NOT_STARTED)
            return
        }
        stopReceiver()
        stopChatQuietly()
        stopRunWork()
        media.onStop()
        ctrlGate.close {
            try {
                native.closeStore(ctrl)
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.STOPPED, t)
            }
            ctrl = 0L
        }
        media.afterClose()
        userId = 0L
        chatCache.clear()
        lastItemIds.clear()
        counted.clear()
        timedChats.clear()
        groupCache.clear()
        hiddenChats = emptySet()
        earlierProofs = emptyMap()
        ownSentCache.clear()
        ownHistorySwept.clear()
        joinHistorySwept.clear()
        joinAcceptedAt.clear()
        foreignUnsaved.clear()
        memberIdCache.clear()
        previewCache.clear()
        linkDrops.clear()
        noteFolderId = null
        publishChats()
        publishRequests(emptyList())
        setState(EngineState.NOT_STARTED)
        notifyChatsChanged()
        SecuredLog.i(Ev.STOPPED)
    }

    private fun stopChatQuietly() {
        if (!chatStarted) return
        send(Commands.STOP_CHAT)
        chatStarted = false
    }

    private fun failClosed(f: StartFailure) {
        SecuredLog.e(Ev.START_FAILED, f.logTag)
        lastFailure = f.error
        setState(EngineState.FAILED)
        val e = f.error
        tellListeners { it.onError(e) }
    }

    /** The timers and checks of a run, each generation bumped so one already queued does nothing ([stopOnEngine], [endRun]). */
    private fun stopRunWork() {
        retentionGen++
        relayChecks.clear()
        relayCheckGen++
        noRecipients.clear()
        noRecipientGen++
        refreshWindowOpen = false
        refreshOwed = false
    }

    // =============================================================================================================
    // Plan lock (G3). Decided elsewhere, done here: the transitions by [PlanLock], which calls may run by [EngineGate],
    // the limits by [PlanLimitRules], our addresses with the plan's passwords by [RelayAddresses]. Engine thread.
    // =============================================================================================================

    /** [access]'s listener is set (once, by the first start or reset). Engine thread. */
    private var accessListening = false

    private fun listenToAccess() {
        if (accessListening) return
        accessListening = true
        access.setListener(Runnable {
            try {
                post { onAccessChanged() }
            } catch (e: RejectedExecutionException) {
                // The engine thread has ended: nothing is left to lock or unlock.
            }
        })
    }

    /** The grant may have changed (any thread called the listener): [PlanLock.onGrantChange] decides, this does it. */
    private fun onAccessChanged() {
        when (PlanLock.onGrantChange(state, access.grant() != null)) {
            PlanLock.Action.NONE -> Unit
            PlanLock.Action.UNLOCK -> startOnEngine()
            PlanLock.Action.LOCK -> lockOnEngine()
            PlanLock.Action.REAPPLY -> reapplyServers()
        }
    }

    /**
     * The start's last step, with the store open and the receiver running ([PlanLock.afterOpen]): locked without a
     * grant, NEEDS_PROFILE without a profile, else our servers and RUNNING ([configureAndRun]). Throws [StartFailure].
     */
    private fun afterOpen(user: CoreUser?) {
        val next = PlanLock.afterOpen(access.grant() != null, user != null)
        // An unlock goes on from an open store, whose network watch the lock stopped.
        if (next != PlanLock.Next.LOCKED && !watchingNetwork) watchNetwork()
        when (next) {
            PlanLock.Next.LOCKED -> enterLocked(user)
            PlanLock.Next.NEEDS_PROFILE -> {
                currentProfile = null
                setState(EngineState.NEEDS_PROFILE)
            }
            PlanLock.Next.RUN -> configureAndRun(checkNotNull(user))
        }
    }

    /** No profile on this phone (after a reset, or a restore that failed before its commit): NEEDS_PROFILE, or locked. */
    private fun noProfile() {
        listenToAccess()
        currentProfile = null
        if (access.grant() == null) becomeLocked() else setState(EngineState.NEEDS_PROFILE)
    }

    /**
     * Locked on the way up (a start with no grant, or a grant gone before RUNNING): the chat stopped, the list read from
     * the phone (`/_get chats` needs no started chat), nothing sent. [user] null: no profile yet.
     */
    private fun enterLocked(user: CoreUser?) {
        stopChatForLock()
        if (user != null) {
            userId = user.userId
            currentProfile = SecuredProfile(user.displayName, user.avatar)
            refreshChats(notify = false)
        } else {
            currentProfile = null
        }
        becomeLocked()
    }

    /**
     * The plan's own timer runs on the main thread's postDelayed, which doesn't count deep sleep, so a plan can end while
     * the phone sleeps with nobody calling [access]'s listener, and a phone that mostly sleeps would keep receiving past
     * the end. [RelayAccess.grant] is decided when it is asked (memory only), so each event, each reconnect and each
     * call through the relay gate ([gateRefusal] with [Needs.RELAY]: a send, a connect, any change the core takes to a
     * relay) asks it once and locks when it is gone. Only [PlanLock.onGrantChange]'s LOCK row is acted on here: REAPPLY
     * asks the core, which must not happen per event or call (the listener still brings that). Engine thread; true when
     * it locked.
     */
    private fun lockIfPlanEnded(): Boolean {
        if (!access.fromPlan() || access.grant() != null) return false
        if (PlanLock.onGrantChange(state, granted = false) != PlanLock.Action.LOCK) return false
        lockOnEngine()
        return true
    }

    /** RUNNING or NEEDS_PROFILE, the grant gone ([PlanLock.Action.LOCK]): the run's network work ends, the store stays open. */
    private fun lockOnEngine() {
        endRun()
        stopChatForLock()
        becomeLocked()
    }

    /**
     * Everything of a run that can reach a relay ends: network commands in flight finish and none issued before runs
     * again (A6), the backup timer, the run's checks, prepared files and transfers in hand ([MediaCoordinator.onStop]).
     */
    private fun endRun() {
        endNetGeneration()
        cancelAutoTimer()
        stopRunWork()
        media.onStop()
    }

    /**
     * `/_stop`, after our servers are put back as the build writes them (no password), so the core keeps no relay
     * password while locked. That needs a started chat; best effort: the next start replaces them anyway.
     */
    private fun stopChatForLock() {
        if (chatStarted && access.fromPlan() && userId != 0L) {
            try {
                val current = send(Commands.getUserServers(userId))
                val stripped = (current as? CoreReply.Result)?.takeIf { it.type == "userServers" }?.let {
                    isResult(send(Commands.setUserServers(userId, ServerConfigPlanner.customServersUpdate(it.body, config))), "cmdOk")
                } == true
                if (!stripped) SecuredLog.w(Ev.CONFIG_STEP_FAILED, "servers_strip")
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.CONFIG_STEP_FAILED, t)
            }
        }
        stopChatQuietly()
    }

    /** NEEDS_PLAN: the phone's network isn't watched (no callbacks, no reconnect), and every screen reloads once. */
    private fun becomeLocked() {
        listenToAccess()
        if (watchingNetwork) {
            watchingNetwork = false
            network.stop()
        }
        netInfo = null
        reconnectGen++
        setState(EngineState.NEEDS_PLAN)
        notifyChatsChanged()
    }

    /**
     * RUNNING, the grant changed: our servers are set again when its passwords differ from what the core holds (limits
     * need nothing: each call reads them). Any failure fails closed, like a start's.
     */
    private fun reapplyServers() {
        val grant = access.grant() ?: return lockOnEngine()
        try {
            val relays = RelayAddresses.effective(config, grant) ?: throw StartFailure(ErrorMapper.planAccessInvalid(), "relay_password")
            val stored = expectResult(send(Commands.getUserServers(userId)), "servers_read", "userServers")
            if (ServerConfigPlanner.passwordsApplied(stored.body, relays.smp, relays.xftp)) return
            applyServers(relays)
        } catch (t: Throwable) {
            val f = t as? StartFailure ?: run {
                SecuredLog.crash(Ev.START_FAILED, t)
                StartFailure(ErrorMapper.engine("internal"), "internal")
            }
            endRun()
            failSafe(relock = false)
            failClosed(f)
        }
    }

    /**
     * Engine thread: refuses [callback] when the plan's limits don't allow this ([rule], one of [PlanLimitRules]) and
     * logs [tag]; no grant (it just ended, its listener is queued) counts as locked. True when refused.
     */
    private fun <T> planRefused(callback: SecuredCallback<T>, tag: String, rule: (PlanLimits) -> SecuredError?): Boolean {
        val refusal = planRefusal(rule) ?: return false
        SecuredLog.i(Ev.ACTION_REFUSED, tag)
        err(callback, refusal)
        return true
    }

    /** Any thread: [rule] on the plan's limits now, or NEEDS_PLAN when there is no grant. Null: allowed. */
    private fun planRefusal(rule: (PlanLimits) -> SecuredError?): SecuredError? {
        val grant = access.grant() ?: return ErrorMapper.needsPlan()
        return rule(grant.limits)
    }

    // ---- F10: the plan's relay passwords changed on our servers --------------------------------------------------
    // Every core error the engine maps goes through [coreError], [myLinkError] or [requestError]: the same answers as
    // [ErrorMapper], except a refusal for the relay's password while the passwords come from the plan ([accessRefused]).
    // The new passwords come back through [access]'s listener: [onAccessChanged], REAPPLY, [reapplyServers].

    /** When the plan was last asked to renew the relay access. */
    private val accessRenewal = AccessRenewal()

    /** [auth]: what an SMP AUTH can mean for this call ([AuthCause]); a call that creates nothing on our relay leaves it out. */
    private fun coreError(e: CoreError, op: Op, auth: AuthCause = AuthCause.OTHER_SIDE): SecuredError =
        accessRefused(e, auth) ?: ErrorMapper.fromCore(e, op)

    private fun myLinkError(e: CoreError, auth: AuthCause = AuthCause.OTHER_SIDE): SecuredError =
        accessRefused(e, auth) ?: ErrorMapper.fromMyLink(e)

    private fun requestError(e: CoreError, auth: AuthCause = AuthCause.OTHER_SIDE): SecuredError =
        accessRefused(e, auth) ?: ErrorMapper.fromRequest(e)

    /**
     * F10, one table ([AuthCause]): an SMP AUTH ([ErrorMapper.isRelayAuth]) while the passwords come from the plan.
     *
     * | [auth]         | asks the plan again ([renewAccess]) | the user reads                     |
     * |----------------|-------------------------------------|------------------------------------|
     * | OTHER_SIDE     | no                                  | the call's own error, as before    |
     * | EITHER         | yes                                 | the call's own error, as before    |
     * | OUR_PASSWORD   | yes                                 | [ErrorMapper.ACCESS_RENEWING]      |
     *
     * Null means "the call's own error". Built-in passwords (no plan): always null. Nothing is tried again by itself.
     */
    private fun accessRefused(e: CoreError, auth: AuthCause): SecuredError? {
        if (auth == AuthCause.OTHER_SIDE || !access.fromPlan() || !ErrorMapper.isRelayAuth(e)) return null
        renewAccess()
        return if (auth == AuthCause.OUR_PASSWORD) ErrorMapper.accessRenewing() else null
    }

    /** Asks the plan for the relay access again, only when it comes from the plan and at most once per [AccessRenewal.GAP_MS]. */
    private fun renewAccess() {
        if (!accessRenewal.shouldAsk(access.fromPlan(), elapsedMs())) return
        SecuredLog.i(Ev.CONFIG_STEP_FAILED, "access_renew")
        try {
            access.renew()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.CONFIG_STEP_FAILED, t)
        }
    }

    // =============================================================================================================
    // Receiving and events
    // =============================================================================================================

    private fun startReceiver() {
        val current = receiver
        if (current != null && current.running && current.ctrl == ctrl && current.thread.isAlive) return
        current?.running = false
        val r = Receiver(ctrl)
        r.thread = Thread({ receiveLoop(r) }, "encrogram-secured-recv").apply { isDaemon = true }
        receiver = r
        r.thread.start()
    }

    /** Exits as soon as its own token is stopped or its controller is no longer the current one. */
    private fun receiveLoop(r: Receiver) {
        SecuredLog.i(Ev.RECEIVER_STARTED)
        while (r.running && ctrl == r.ctrl) {
            val raw = try {
                native.recvMsgWait(r.ctrl, RECV_WAIT_MICROS)
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.RECEIVER_ERROR, t)
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    break
                }
                continue
            }
            if (!r.running || ctrl != r.ctrl) break
            if (raw.isEmpty()) continue
            // Before anything else: on a dozing phone the packet's own wake-up may end before the notification posts.
            wake.hold()
            val reply = CoreJson.parseReply(raw)
            if (reply === CoreReply.Invalid) {
                SecuredLog.w(Ev.EVENT_PARSE_FAILED)
                continue
            }
            // Re-checked on the engine thread: an event from a replaced receiver is dropped.
            post { if (receiver === r) handleEvent(reply) }
        }
        SecuredLog.i(Ev.RECEIVER_STOPPED)
    }

    /**
     * Stops the receive thread without waiting out its [RECV_WAIT_MICROS] wait: that wait only reads the old controller's
     * output queue (Mobile.hs:356-365, chatRecvMsgWait), which closing or replacing the store never frees, and whatever
     * it returns is dropped (its token is stopped, and `receiver === r` fails). The official app leaves it the same way.
     */
    private fun stopReceiver() {
        val r = receiver ?: return
        r.running = false
        receiver = null
        try {
            r.thread.join(RECV_STOP_JOIN_MS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun handleEvent(reply: CoreReply) {
        // Our check of a file description, in any state (a pure check and a ledger write); catch-up acts on it later.
        if (reply is CoreReply.Result && reply.type == "rcvFileDescrReady") return media.recordDescription(reply.body)
        if (state != EngineState.RUNNING) return
        if (lockIfPlanEnded()) return
        if (reply is CoreReply.Result) {
            try {
                backupOnEvent(reply)
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.RESTORE_REPAIR, t)
            }
            try {
                relayOnEvent(reply)
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.FOREIGN_RELAY, t)
            }
        }
        when (reply) {
            is CoreReply.Error -> SecuredLog.w(Ev.EVENT_ERROR, reply.error.tag)
            is CoreReply.Result -> when (reply.type) {
                "newChatItems" -> {
                    val parsed = GroupRules.markJoinHistory(CoreJson.parseChatItems(reply.body)) { joinAcceptedAt[it] }
                    // A join's history (G11): read in the core before any list load counts it.
                    markJoinHistoryRead(parsed)
                    // A group row we don't know yet (a join that just came up): load the list first (applyNewItems
                    // would do it anyway), so a rejoin is recognised before its history is mapped.
                    if (parsed.any { it.group && it.chatId !in chatCache }) refreshChats(notify = true)
                    // A member report (from a support scope) reaches moderators and up only ([ReportRows]).
                    val items = withoutHiddenReports(localView(parsed))
                    // Our own earlier messages in a rejoin's history: read in the core before the row counts them.
                    markOwnHistoryRead(items)
                    // A blocked member's message never counts as unread (P11), here or in the core.
                    markBlockedRead(items)
                    // A report never becomes a chat-list row's last message: it isn't part of the main chat.
                    applyNewItems(items.filter { it.report == null })
                    // Incoming messages, and service rows in either direction ("You left" comes from our own command
                    // as an event). Notes are always ours (outgoing) and never notify; the chat id check keeps it so.
                    // Our own earlier messages from a rejoin's history go to an open chat too; being outgoing, they
                    // never notify (SecuredService.notifies).
                    val incoming = items.filter { it.chatId != SAVED_MESSAGES_CHAT_ID && ((it.isMessage && (!it.outgoing || it.earlierOwn)) || it.event != null) }
                        .map { MessageMapper.toMessage(it, roleIn(it.chatId)) }
                    if (incoming.isNotEmpty()) main.post { for (m in incoming) SafeDelivery.each(listeners) { it.onMessageReceived(m) } }
                }
                "chatItemsStatusesUpdated" -> {
                    val items = withoutHiddenReports(CoreJson.parseChatItems(reply.body)).filter { it.isMessage }
                    if (items.isNotEmpty()) {
                        noRecipients.settled(items)
                        main.post { for (i in items) SafeDelivery.each(listeners) { it.onMessageStatusChanged(i.chatId, i.itemId, i.status) } }
                        applyStatuses(items)
                    }
                }
                // An edit, by us on another path or by the contact.
                "chatItemUpdated" -> CoreJson.parseAChatItem(reply.body.optJSONObject("chatItem"))
                    ?.takeIf { withoutHiddenReports(listOf(it)).isNotEmpty() }?.let { applyItemUpdated(it) }
                "chatItemReaction" -> CoreJson.parseReactionItem(reply.body)?.let { emitChanged(listOf(it)) }
                // Deleted by the contact (byUser=false) or a disappearing message that expired (timed=true).
                "chatItemsDeleted" -> {
                    SecuredLog.i(Ev.EVENT, if (reply.body.optBoolean("timed", false)) "chatItemsDeleted.timed" else reply.type)
                    applyDeletions(CoreJson.parseDeletions(reply.body))
                }
                // Reports settled: the message they report was moderated, or moderators archived them (P11).
                "groupChatItemsDeleted" -> SafetyJson.groupItemsDeleted(reply.body)?.let { (chatId, ids) ->
                    SecuredLog.i(Ev.EVENT, reply.type, ids.size)
                    if (ReportRows.visibleTo(roleIn(chatId))) main.post { SafeDelivery.each(listeners) { it.onMessagesRemoved(chatId, ids) } }
                }
                // File states and progress: onMessageChanged / onMediaProgress only, never a new message or notification.
                in MediaCoordinator.EVENTS -> media.onEvent(reply.type, reply.body)
                // P14b: a request arrived, or came again with a new name or photo: the list load reads it. D12: a new
                // one is announced first, while the last list still tells it apart from a repeat.
                "receivedContactRequest" -> {
                    SecuredLog.i(Ev.EVENT, reply.type)
                    announceRequest(AddressJson.receivedRequestId(reply.body))
                    refreshSoon()
                }
                // A chat-list event too; first, a join password that is on makes a phone without the locked link drop its own (K5).
                "groupUpdated" -> {
                    SecuredLog.i(Ev.EVENT, reply.type)
                    dropOwnLinkOnJoinBit(reply.body)
                    refreshSoon()
                }
                in CHAT_LIST_EVENTS -> {
                    SecuredLog.i(Ev.EVENT, reply.type)
                    refreshSoon()
                }
                // The relay finished deleting queues: the personal link's, while "Delete Secured profile" waits for it.
                "agentRcvQueuesDeleted" -> queueDeletions?.offer(AddressJson.queuesDeletedCleanly(reply.body))
                "chatErrors" -> SecuredLog.w(Ev.EVENT_ERROR, "chatErrors", reply.body.optJSONArray("chatErrors")?.length())
                "messageError" -> SecuredLog.w(Ev.EVENT_ERROR, "messageError")
                else -> Unit
            }
            CoreReply.Invalid -> Unit
        }
    }

    // =============================================================================================================
    // The phone's network
    // =============================================================================================================

    /** Starts watching the network (once) and tells a newly opened store what it is now. */
    private fun watchNetwork() {
        if (!watchingNetwork) {
            watchingNetwork = true
            network.start()
        }
        sendNetworkInfo()
    }

    private fun stopWatchingNetwork() {
        if (watchingNetwork) {
            watchingNetwork = false
            network.stop()
        }
        netInfo = null
        setOnline(true)
    }

    /** Any thread: what the watch reports, applied on the engine thread ([applyNetwork]). Tests report through here too. */
    internal fun onNetworkReport(info: NetInfo) = post { applyNetwork(info) }

    /**
     * A real change from the watch (offline already held back a few seconds): tell the core, then the screens. When the
     * phone moves to another network, or a network comes back, relay connections opened on the old one can go silent
     * without an error (seen on device: opened over mobile data a second before Wi-Fi took over), and the agent keeps
     * such a connection until 3 pings time out and 15 minutes pass without a reply (simplexmq Client.hs:660-674, pings
     * every 10 minutes). Meanwhile every send and the subscriptions sit on it. So once the network settles, reconnect.
     */
    private fun applyNetwork(info: NetInfo) {
        if (!watchingNetwork) return
        val previous = netInfo
        netInfo = info
        sendNetworkInfo()
        setOnline(info.usable)
        if (previous != null && info.coreOnline && (!previous.coreOnline || previous.handle != info.handle)) {
            val gen = ++reconnectGen
            main.postDelayed({ post { if (gen == reconnectGen) reconnectAll() } }, RECONNECT_SETTLE_MS)
        }
    }

    private fun sendNetworkInfo() {
        val info = netInfo ?: return
        if (ctrl == 0L) return
        if (!info.coreOnline && !TELL_CORE_OFFLINE) return
        val r = send(Commands.networkInfo(info))
        if (r is CoreReply.Result && r.type == "cmdOk") SecuredLog.i(Ev.NETWORK, if (info.coreOnline) info.type else "offline")
    }

    /** `/reconnect` on the network the phone settled on; only with a running chat and a network. */
    private fun reconnectAll() {
        if (state != EngineState.RUNNING || ctrl == 0L || netInfo?.coreOnline != true) return
        if (lockIfPlanEnded()) return
        val r = send(Commands.RECONNECT_ALL)
        if (r is CoreReply.Result && r.type == "cmdOk") SecuredLog.i(Ev.NETWORK, "reconnect")
    }

    private fun setOnline(value: Boolean) {
        if (online == value) return
        online = value
        tellListeners { it.onConnectionChanged(value) }
    }

    // =============================================================================================================
    // Chat list cache
    // =============================================================================================================

    /**
     * The newest item a row can preview: a message or a service row we show. `apiChats` gives each chat's newest item
     * only (by item time, Store/Messages.hs:895-913), and that is often one we skip: after a link join, the members
     * who were there before connecting to us, a feature or profile change. Then look back through the chat, a few
     * pages at most; [newest] when nothing there is shown. Cached per chat while its newest item stays the same
     * ([previewCache]; [applyNewItems] moves the key along for each new item we skip, so a burst of skipped rows
     * costs one look-back, not one per reload).
     */
    private fun lastShown(chatId: Long, chat: ChatRef, newest: CoreItem?): CoreItem? {
        if (newest == null || newest.shown) {
            previewCache.remove(chatId)
            return newest
        }
        previewCache[chatId]?.let { (seen, found) -> if (seen == newest.itemId) return found ?: newest }
        // Locked (G3): the core reads a chat's items only once started. Not cached: the next reload looks again.
        if (!chatStarted) return newest
        var before: Long? = null
        for (attempt in 1..LOOKBACK_PAGES) {
            val r = send(Commands.getChat(chat, LOOKBACK_COUNT, beforeId = before))
            // Not cached: the next reload tries again.
            if (r !is CoreReply.Result || r.type != "apiChat") return newest
            val page = localView(CoreJson.parseChatItemsOfChat(r.body))
            CoreJson.newestShown(page)?.let {
                previewCache[chatId] = newest.itemId to it
                return it
            }
            val raw = r.body.optJSONObject("chat")?.optJSONArray("chatItems")?.length() ?: 0
            before = page.minWithOrNull(CoreJson.ITEM_ORDER)?.itemId
            if (raw < LOOKBACK_COUNT || before == null) break
        }
        previewCache[chatId] = newest.itemId to null
        return newest
    }

    /**
     * A list reload for an event: at once, then at most one more per [REFRESH_WINDOW_MS] however many events come in
     * meanwhile (joining a big group brings one event per member connecting to us).
     */
    private fun refreshSoon() {
        if (refreshWindowOpen) {
            refreshOwed = true
            return
        }
        refreshWindowOpen = true
        refreshChats(notify = true)
        main.postDelayed({ post { refreshWindowEnded() } }, REFRESH_WINDOW_MS)
    }

    private fun refreshWindowEnded() {
        if (!refreshOwed || state != EngineState.RUNNING) {
            refreshWindowOpen = false
            refreshOwed = false
            return
        }
        refreshOwed = false
        refreshChats(notify = true)
        main.postDelayed({ post { refreshWindowEnded() } }, REFRESH_WINDOW_MS)
    }

    /**
     * Items as this phone shows them, on every path that maps items (a chat page and search, new items, edits and
     * reactions, the list's last item, single-item checks): link joins worded ([withLinkJoins]) and our own earlier
     * messages in a rejoin's history made ours when proven ([GroupRules.markOwnHistory] with [earlierProofs]), and what
     * this phone knows about their files ([MediaCoordinator.annotate]; nothing to do for items without one).
     */
    private fun localView(items: List<CoreItem>): List<CoreItem> =
        noRecipients.apply(media.annotate(GroupRules.markJoinHistory(GroupRules.markOwnHistory(withLinkJoins(items)) { earlierProofs[it] }) { joinAcceptedAt[it] }))

    /**
     * Our own group messages still `sndNew` among items being shown (a chat page, row previews, items just sent): each
     * asked about once ([NoRecipientCheck]), after the page or row has gone out, and young ones only once they are old
     * enough, by when a normal send has long left the clock.
     */
    private fun watchNoRecipients(items: List<CoreItem>) {
        if (state != EngineState.RUNNING) return
        val due = noRecipients.take(items)
        val gen = noRecipientGen
        if (due.now.isNotEmpty()) post { checkNoRecipients(due.now, gen) }
        if (due.later.isNotEmpty()) main.postDelayed({ post { checkNoRecipients(due.later, gen) } }, due.laterDelayMs)
    }

    /** One tick for each message the core confirms had no recipients: the usual status change, in the chat and its row. */
    private fun checkNoRecipients(items: List<CoreItem>, gen: Long) {
        if (gen != noRecipientGen || state != EngineState.RUNNING) return
        val changed = noRecipients.check(items)
        if (changed.isEmpty()) return
        SecuredLog.i(Ev.ITEM_ACTION, "no_recipients", changed.size)
        main.post { for (i in changed) SafeDelivery.each(listeners) { it.onMessageStatusChanged(i.chatId, i.itemId, i.status) } }
        applyStatuses(changed)
    }

    /**
     * Our own sent messages in an ended group row ([GroupRules.ownSent] over its newest [OWN_SENT_READ] items: a rejoin's
     * history is the group's newest 100), read once and kept. Null when the core couldn't give them: nothing from that
     * row is then treated as ours (never memberId alone), and the next list load asks again.
     */
    private fun ownSentOf(g: CoreGroup): Map<String, String>? {
        ownSentCache[g.groupId]?.let { return it }
        if (!chatStarted) return null   // locked (G3): asked again at the next load once started
        val r = send(Commands.getChat(ChatRef.group(g.groupId), OWN_SENT_READ))
        if (r !is CoreReply.Result || r.type != "apiChat") {
            SecuredLog.w(Ev.GROUP_ACTION, "own_sent_unreadable")
            return null
        }
        val sent = GroupRules.ownSent(CoreJson.parseChatItemsOfChat(r.body))
        ownSentCache[g.groupId] = sent
        SecuredLog.i(Ev.GROUP_ACTION, "own_sent_read", sent.size)
        return sent
    }

    /**
     * Marks our own earlier messages from a rejoin's history ([CoreItem.earlierOwn]) read in the core while it still
     * counts them unread (rcvNew), so no unread count, here or in the core, includes them. Returns how many were
     * marked, or null when the core refused one of the commands (the next list load looks again).
     */
    private fun markOwnHistoryRead(items: List<CoreItem>): Int? =
        // A join's history is marked by [markJoinHistoryRead] (our own earlier messages in it too).
        readInCore(items.filter { it.earlierOwn && !it.history && it.statusTag == "rcvNew" }, "own_history_read")

    /** A join's history ([CoreItem.history]) still unread in the core: marked read there (G11). Null when a command failed. */
    private fun markJoinHistoryRead(items: List<CoreItem>): Int? =
        readInCore(items.filter { it.history && it.statusTag == "rcvNew" }, "join_history_read")

    /** A blocked member's messages still unread in the core: marked read there, so no unread count includes them (P11). */
    private fun markBlockedRead(items: List<CoreItem>): Int? =
        readInCore(items.filter { it.blockedSender && it.statusTag == "rcvNew" }, "blocked_read")

    /** [items] without the reports of groups where we are below moderator ([ReportRows.visibleTo]). */
    private fun withoutHiddenReports(items: List<CoreItem>): List<CoreItem> =
        if (items.none { it.report != null }) items else items.filter { it.report == null || ReportRows.visibleTo(roleIn(it.chatId)) }

    /** `/_read chat items` for these group items, per chat. How many were marked, or null when the core refused one. */
    private fun readInCore(toRead: List<CoreItem>, tag: String): Int? {
        val byChat = toRead.groupBy { it.chatId }
        if (byChat.isEmpty()) return 0
        var marked = 0
        var failed = false
        for ((chatId, list) in byChat) {
            val groupId = CoreJson.groupIdFromChatId(chatId) ?: continue
            for (ids in list.map { it.itemId }.distinct().chunked(READ_ITEMS_CHUNK)) {
                if (isResult(send(Commands.readItems(ChatRef.group(groupId), ids)), "itemsReadForChat")) marked += ids.size else failed = true
            }
        }
        SecuredLog.i(Ev.GROUP_ACTION, if (failed) "${tag}_failed" else tag, marked)
        return if (failed) null else marked
    }

    /**
     * While the core counts unread items in a group row, what arrived while no listener ran (before the engine was
     * running, before a rejoin was recognised, or when the app stopped between the core storing an item and the engine
     * hearing of it) is marked read: our own earlier messages from a rejoin's history, once per row and proof, and a
     * recent join's history (G11, [GroupRules.joinHistorySweepDue]), once per row and run. History is at most 100
     * messages, so the newest [OWN_HISTORY_SWEEP] items cover it right after a join. Returns how many it marked, to
     * take off the row's count.
     */
    private fun sweepHistory(g: CoreGroup, unread: Int): Int {
        if (unread <= 0 || !chatStarted) return 0   // locked (G3): nothing is marked read in the core
        val proofs = earlierProofs[g.chatId]
        val ownDue = proofs != null && ownHistorySwept[g.chatId] != proofs
        val joinDue = g.chatId !in joinHistorySwept && GroupRules.joinHistorySweepDue(g.joinedAtMs, System.currentTimeMillis())
        if (!ownDue && !joinDue) return 0
        val r = send(Commands.getChat(ChatRef.group(g.groupId), OWN_HISTORY_SWEEP))
        // Not remembered: the next list load looks again.
        if (r !is CoreReply.Result || r.type != "apiChat") return 0
        val items = GroupRules.markJoinHistory(GroupRules.markOwnHistory(CoreJson.parseChatItemsOfChat(r.body)) { earlierProofs[it] }) { joinAcceptedAt[it] }
        val toRead = items.filter { it.statusTag == "rcvNew" && ((joinDue && it.history) || (ownDue && it.earlierOwn)) }
        val marked = readInCore(toRead, "history_sweep") ?: return 0
        if (joinDue) joinHistorySwept.add(g.chatId)
        if (ownDue) ownHistorySwept[g.chatId] = proofs
        return marked
    }

    /**
     * Remembers who came in through our group links (from their invitedViaGroupLink rows, live or on a page) and words
     * their join rows "joined via invite link". Stored, because the two rows are seconds apart and pages split them.
     */
    private fun withLinkJoins(items: List<CoreItem>): List<CoreItem> {
        for (i in items) {
            val key = CoreJson.linkJoinKey(i.chatId, i.linkJoinOf ?: continue) ?: continue
            if (!linkJoins.set(key, true)) SecuredLog.w(Ev.ARCHIVE_IO_FAILED, "link_joins")
        }
        return CoreJson.markLinkJoins(items) { chatId, memberId ->
            CoreJson.linkJoinKey(chatId, memberId)?.let { linkJoins.isArchived(it) } == true
        }
    }

    private fun refreshChats(notify: Boolean) {
        val r = send(Commands.getChats(userId))
        if (r !is CoreReply.Result || r.type != "apiChats") return
        val chats = CoreJson.parseChats(r.body)
        val groups = CoreJson.parseGroupChats(r.body)
        // Group chat ids are kept too: pruning only by contact ids would un-archive every group.
        val known = chats.mapTo(HashSet()) { it.contact.contactId }.apply { groups.mapTo(this) { it.group.chatId } }
        if (!archive.retainOnly(known)) SecuredLog.w(Ev.ARCHIVE_IO_FAILED, "prune")
        val groupIds = groups.mapTo(HashSet()) { it.group.groupId }
        if (!linkJoins.retainIf { CoreJson.linkJoinGroupId(it) in groupIds }) SecuredLog.w(Ev.ARCHIVE_IO_FAILED, "link_joins_prune")
        // Relay marks (b1): listed contacts, and members of groups we're still in.
        val contactIds = chats.mapTo(HashSet()) { it.contact.contactId }
        val memberGroups = groups.filter { !it.group.invited && !it.group.gone }.mapTo(HashSet()) { it.group.groupId }
        if (!foreignStore.retainIf { ForeignRelays.keep(it, contactIds, memberGroups) }) SecuredLog.w(Ev.ARCHIVE_IO_FAILED, "foreign_prune")
        foreignUnsaved.retainAll { ForeignRelays.keep(it, contactIds, memberGroups) }
        val marks = foreignMarks()
        previewCache.keys.retainAll(known)
        chatCache.clear()
        lastItemIds.clear()
        counted.clear()
        timedChats.clear()
        groupCache.clear()
        for (listed in chats) {
            val c = listed.contact
            if (!c.listed) continue
            val chat = listed.copy(lastItem = lastShown(c.contactId, ChatRef.contact(c.contactId), listed.lastItem))
            chatCache[c.contactId] = MessageMapper.summaryOf(chat, archive.isArchived(c.contactId), ForeignRelays.chatMarked(marks, c.contactId))
            counted.loaded(c.contactId, listed.lastItem?.itemId)
            // Messages and the service rows we show (lastEvent): edits and deletions of either reload the row.
            chat.lastItem?.takeIf { it.shown }?.let { lastItemIds[c.contactId] = it.itemId }
            if (c.timedEnabled) timedChats.add(c.contactId)
        }
        // One row per group, like Telegram: a rejoin's new row replaces the old left or removed one. Worked out before the
        // rows are built, so our own earlier messages in a rejoin's history already read as ours in the preview.
        val replaced = rejoins(groups.map { it.group })
        val hidden = replaced.keys.mapTo(HashSet()) { CoreJson.groupChatId(it) }
        if (hidden != hiddenChats) SecuredLog.i(Ev.GROUP_ACTION, "rejoin_rows_hidden", hidden.size)
        hiddenChats = hidden
        // Proof of what we sent before, from the earlier rows (each read once, ownSentOf).
        val earlierRows = GroupRules.earlierRows(groups.map { it.group }, replaced)
        ownSentCache.keys.retainAll(earlierRows.values.flatMapTo(HashSet()) { rows -> rows.map { it.groupId } })
        earlierProofs = earlierRows.mapValues { (_, rows) -> GroupRules.ownProofs(rows) { ownSentOf(it) } }.filterValues { it.isNotEmpty() }
        ownHistorySwept.keys.retainAll(earlierProofs.keys)
        val previews = ArrayList<CoreItem>()
        for (listed in groups) {
            val id = listed.group.chatId
            groupCache[id] = listed.group
            // A damaged password value keeps the group covered until its owner sets it again: said once per store.
            if (lockSettingsOf(listed.group) == null && damagedLogged.add(id)) SecuredLog.w(Ev.GROUP_ACTION, "group_lock_damaged")
            // Invited: nothing is previewed before joining, so no look-back.
            val newest = listed.lastItem?.let { localView(listOf(it)).single() }
            // The look-back may come from its cache, made before a rejoin was recognised: mapped again (a no-op otherwise).
            val last = if (listed.group.invited) newest else lastShown(id, ChatRef.group(listed.group.groupId), newest)?.let { localView(listOf(it)).single() }
            val unread = listed.unreadCount - sweepHistory(listed.group, listed.unreadCount)
            val chat = listed.copy(lastItem = last, unreadCount = unread.coerceAtLeast(0))
            chatCache[id] = MessageMapper.groupSummary(chat, archive.isArchived(id), ForeignRelays.chatMarked(marks, id))
            if (listed.group.timedTtlSeconds != null) timedChats.add(id)
            counted.loaded(id, listed.lastItem?.itemId)
            chat.lastItem?.takeIf { it.shown }?.let {
                lastItemIds[id] = it.itemId
                previews.add(it)
            }
        }
        watchNoRecipients(previews)
        // Saved Messages: the user's note folder (the core creates one with every user).
        val notes = CoreJson.parseNoteChat(r.body)
        noteFolderId = notes?.folder?.noteFolderId
        if (notes != null) {
            chatCache[SAVED_MESSAGES_CHAT_ID] = MessageMapper.notesSummary(notes)
            counted.loaded(SAVED_MESSAGES_CHAT_ID, notes.lastItem?.itemId)
            notes.lastItem?.takeIf { it.isMessage }?.let { lastItemIds[SAVED_MESSAGES_CHAT_ID] = it.itemId }
        }
        SecuredLog.i(Ev.CHATS_LOADED, count = chatCache.size)
        if (state == EngineState.STARTING) logSinceStarting("chats_loaded")
        publishChats()
        // Requests come with the same list: request contacts (skipped above) and old request rows.
        publishRequests(AddressJson.requests(r.body))
        if (notify) {
            notifyChatsChanged()
            markChanged()
        }
        // K5: no plain link of ours stays live for a group whose join password is on (a missed event, a failed delete).
        if (state == EngineState.RUNNING) dropJoinLockedLinks()
    }

    /**
     * Updates the cached rows for new messages and service rows we show (ChatSummary.lastEvent); reloads the list when
     * an item belongs to a chat we don't know.
     */
    private fun applyNewItems(items: List<CoreItem>) {
        if (items.isNotEmpty()) markChanged()
        watchNoRecipients(items)
        var changed = false
        var unknownChat = false
        // Items a list load already counted (their events waited behind it) change nothing.
        val fresh = counted.fresh(items)
        for (item in fresh) {
            val row = chatCache[item.chatId]
            if (row == null) {
                unknownChat = true
                continue
            }
            if (!item.shown) {
                // The row keeps its preview, and a cached look-back stays right with this item as the chat's newest.
                previewCache[item.chatId]?.let { previewCache[item.chatId] = item.itemId to it.second }
                continue
            }
            previewCache.remove(item.chatId)
            chatCache[item.chatId] = MessageMapper.withNewItem(row, item)
            lastItemIds[item.chatId] = item.itemId
            changed = true
        }
        if (unknownChat) {
            refreshChats(notify = true)
            return
        }
        // Groups: the unread count from the core, never added to (CountedItems: their row item proves nothing).
        for (chatId in counted.recountGroups(fresh)) {
            val n = groupUnreadInCore(chatId) ?: continue
            val row = chatCache[chatId] ?: continue
            if (row.unreadCount != n) {
                chatCache[chatId] = row.copy(unreadCount = n)
                changed = true
            }
        }
        if (changed) {
            publishChats()
            notifyChatsChanged()
        }
    }

    /**
     * The core's unread count of a group row now ([Commands.groupUnread]), or null when it can't say (the row then keeps
     * the `+1` it got). Our own earlier messages and a join's history were marked read in the core before this runs.
     */
    private fun groupUnreadInCore(chatId: Long): Int? {
        val groupId = CoreJson.groupIdFromChatId(chatId) ?: return null
        val r = send(Commands.groupUnread(groupId))
        if (r !is CoreReply.Result || r.type != "apiChat") return null
        return CoreJson.unreadCountOf(r.body)
    }

    /** Delivery ticks of a row's last message. */
    private fun applyStatuses(items: List<CoreItem>) {
        var changed = false
        // A finished upload of a message that had no recipients: one tick in the row too, as in the chat (localView).
        for (item in noRecipients.apply(items)) {
            if (!item.outgoing || lastItemIds[item.chatId] != item.itemId) continue
            previewCache.remove(item.chatId)
            val row = chatCache[item.chatId] ?: continue
            if (row.lastMessageStatus == item.status) continue
            chatCache[item.chatId] = row.copy(lastMessageStatus = item.status)
            changed = true
        }
        if (changed) {
            publishChats()
            notifyChatsChanged()
        }
    }

    /**
     * An edited (or otherwise updated) message or service row: tell the UI. When it is a row's last message, that row is
     * patched in place (A8 phase 1, [patchLastItem]); the list is reloaded only when the patch doesn't cover it.
     */
    private fun applyItemUpdated(item: CoreItem) {
        if (!item.shown) return
        emitChanged(listOf(item))
        if (lastItemIds[item.chatId] == item.itemId) {
            previewCache.remove(item.chatId)
            if (patchLastItem(item)) rowsPatched() else refreshChats(notify = true)
        }
    }

    /**
     * A8 phase 1: the cached row whose last message [item] is (same id), changed in place without `/_get chats`
     * ([MessageMapper.withLastItemChanged], as the chat shows it: [localView]). False when that isn't covered (a service
     * row, the row would move, no row): the caller reloads. Engine thread; the caller publishes.
     */
    private fun patchLastItem(item: CoreItem): Boolean {
        if (lastItemIds[item.chatId] != item.itemId) return false
        val row = chatCache[item.chatId] ?: return false
        val patched = MessageMapper.withLastItemChanged(row, localView(listOf(item)).single()) ?: return false
        chatCache[item.chatId] = patched
        return true
    }

    /** After [patchLastItem]: the list goes out as after a reload (onChatsChanged, due for the backup). */
    private fun rowsPatched() {
        publishChats()
        notifyChatsChanged()
        markChanged()
    }

    /** Fully deleted -> onMessagesRemoved; only marked deleted -> onMessageChanged (deleted=true, text ""). */
    private fun applyDeletions(deletions: List<CoreDeletion>) {
        if (deletions.isEmpty()) return
        markChanged()
        val removed = LinkedHashMap<Long, MutableList<Long>>()
        val marked = ArrayList<CoreItem>()
        for (d in deletions) {
            // A message only marked deleted, or replaced by a "deleted by admin" row, changes in place.
            val now = d.replacement
            if (now == null || !now.shown) removed.getOrPut(d.chatId) { ArrayList() }.add(d.itemId) else marked.add(now)
        }
        // Removed or only marked deleted: their playbacks close and their files' ledger rows go.
        try {
            deletions.groupBy({ it.chatId }, { it.itemId }).forEach { (chatId, ids) -> media.onRemoved(chatId, ids) }
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.MEDIA_IO_FAILED, t)   // the UI must still hear about the deletions below
        }
        if (removed.isNotEmpty()) {
            val gone = removed.mapValues { it.value.toList() }
            main.post { for ((chatId, ids) in gone) SafeDelivery.each(listeners) { it.onMessagesRemoved(chatId, ids) } }
        }
        emitChanged(marked)
        val lastGone = deletions.filter { lastItemIds[it.chatId] == it.itemId }
        if (lastGone.isNotEmpty()) {
            for (d in lastGone) previewCache.remove(d.chatId)
            // A8 phase 1: a last message only marked deleted keeps its place, so its row is patched. One gone for good
            // (the row's last message is now an earlier one) or replaced by a service row: the list is reloaded.
            var reload = false
            for (d in lastGone) {
                val now = d.replacement
                if (now == null || !now.shown || !patchLastItem(now)) reload = true
            }
            if (reload) refreshChats(notify = true) else rowsPatched()
        }
    }

    /** [items] as changed rows, to the open chat. A report only where we may see it ([ReportRows]), whichever path it came by. */
    private fun emitChanged(items: List<CoreItem>) {
        val messages = localView(withoutHiddenReports(items)).filter { it.shown }.map { MessageMapper.toMessage(it, roleIn(it.chatId)) }
        if (messages.isEmpty()) return
        markChanged()
        main.post { for (m in messages) SafeDelivery.each(listeners) { it.onMessageChanged(m) } }
    }

    /**
     * [chats]: the cached rows, rejoin-replaced ones left out, each group with its two password marks ([protectionOf]),
     * and every row the read gate covers blanked ([ReadGate.cover]). [chatCache] keeps the real rows (patches and ticks
     * compare them); only what leaves the engine is covered. The passcode is asked once per publish, and the lock's
     * session listener publishes again whenever it or a group's open mark changes ([onLockSessionChanged]).
     */
    private fun publishChats() {
        // Nothing to cover (a stop, a reset, a wipe): the lock isn't asked.
        if (chatCache.isEmpty()) {
            chatSnapshot = emptyList()
            return
        }
        val hidden = hiddenChats
        val passcodeLocked = lock.contentLocked()
        val rows = ArrayList<ChatSummary>(chatCache.size)
        for (cached in chatCache.values) {
            if (cached.chatId in hidden) continue
            val row = groupCache[cached.chatId]?.let { g ->
                val p = protectionOf(g)
                if (cached.joinPassword == p.joinPassword && cached.openPassword == p.openPassword) cached
                else cached.copy(joinPassword = p.joinPassword, openPassword = p.openPassword)
            } ?: cached
            val group = isGroupChatId(row.chatId)
            val opened = group && row.openPassword && lock.groupOpened(row.chatId)
            rows.add(if (ReadGate.locked(passcodeLocked, group, row.openPassword, opened)) ReadGate.cover(row) else row)
        }
        chatSnapshot = MessageMapper.sortChats(rows)
    }

    /**
     * Old group rows that a rejoin replaced, old groupId -> newer groupId ([GroupRules.successors]). Asks the core for
     * member lists only when an ended membership and a newer row share a name, and again only when that row's member
     * count changes.
     */
    private fun rejoins(groups: List<CoreGroup>): Map<Long, Long> {
        memberIdCache.keys.retainAll(groups.mapTo(HashSet()) { it.groupId })
        return GroupRules.successors(groups) { memberIdsOf(it) }
    }

    private fun memberIdsOf(g: CoreGroup): Set<String>? {
        memberIdCache[g.groupId]?.let { (count, ids) -> if (count == g.memberCount) return ids }
        if (!chatStarted) return null   // locked (G3): `/_members` needs a started chat
        val r = send(Commands.listMembers(g.groupId))
        // Not cached: the next reload asks again.
        if (r !is CoreReply.Result || r.type != "groupMembers") return null
        val ids = CoreJson.otherMemberIds(r.body)
        memberIdCache[g.groupId] = g.memberCount to ids
        return ids
    }

    // =============================================================================================================
    // Plumbing
    // =============================================================================================================

    /**
     * Runs one engine command, on the engine thread (or the network thread, [sendOnNet]). Logs only reply/error type
     * tags; an error whose detail is in [expected] is an answer the caller asked for, not a failure, and isn't logged as
     * CMD_ERROR.
     */
    private fun send(cmd: String, expected: Set<String> = emptySet(), retryNum: Int = 0): CoreReply {
        val c = ctrl
        if (c == 0L) return NO_CHAT
        val raw = try {
            native.sendCmd(c, cmd, retryNum)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.CMD_INVALID_REPLY, t)
            return CoreReply.Invalid
        }
        val reply = CoreJson.parseReply(raw)
        when (reply) {
            is CoreReply.Error -> if (reply.error.detail !in expected) SecuredLog.w(Ev.CMD_ERROR, reply.error.tag)
            CoreReply.Invalid -> SecuredLog.w(Ev.CMD_INVALID_REPLY)
            is CoreReply.Result -> Unit
        }
        return reply
    }

    // ---- A6: commands that reach a relay before the core answers, on the network thread --------------------------
    //
    // Their native call can take the core's interactive TCP timeout (15 s), then once more 1.5x ([NetRetry]); on the
    // engine thread that froze every Secured screen and held back arriving messages. The core runs commands from any
    // thread at once (the official app sends them from Dispatchers.IO, SimpleXAPI.kt:842-851) and locks per entity only
    // (withEntityLock waits just while the chat-wide lock is held, Library/Internal.hs:124-160; APIAddContact and
    // APIConnect take no chat lock, Commands.hs:2066, 2337; addMember, joinGroup and the group link commands only their
    // group's, :2744, 2774, 3241, 3265). So only the native call moves (the CtrlGate pattern of the media code): every
    // check before it and every cache update, callback and listener call after it stay on the engine thread.

    /**
     * The network thread's native calls versus the store's close and the backup's pause: each call holds the read lock
     * and runs only while its [netGen] is the current one; [endNetGeneration] takes the write lock.
     */
    private val netLock = ReentrantReadWriteLock()

    /** The store generation network commands are issued in: bumped before every stop or close of the store. */
    @Volatile private var netGen = 0L

    /**
     * Engine thread, before a stop or a close of the store: waits for the network call in flight (at most one attempt),
     * and no network command issued before this runs its native call or its [sendNetAsync] continuation afterwards.
     */
    private fun endNetGeneration() {
        netLock.write { netGen++ }
    }

    /**
     * Engine thread, RUNNING: [cmd] with [NetRetry]'s one retry on the network thread, then [then] with the reply back
     * on the engine thread. When the store it was issued for was stopped or closed meanwhile, [callback] gets
     * NOT_RUNNING instead and [then] never runs: no cache update, callback or listener call from an old store.
     */
    private fun <T> sendNetAsync(cmd: String, callback: SecuredCallback<T>, then: (CoreReply) -> Unit) =
        onNetThread(listOf(cmd), retry = true, callback) { then(it.single()) }

    /** [sendNetAsync] for several commands, one after the other; [retry] false: one attempt each (no [NetRetry]). */
    private fun <T> onNetThread(cmds: List<String>, retry: Boolean, callback: SecuredCallback<T>, then: (List<CoreReply>) -> Unit) =
        netScript(callback, { net -> cmds.map { net(it, retry) } }, then)

    /**
     * Engine thread, RUNNING: [work] on the network thread, then [then] with its result back on the engine thread, under
     * [sendNetAsync]'s rules (a stopped or closed store: NOT_RUNNING, and [then] never runs). For commands where each
     * depends on the reply before: [work] gets `net(cmd, retry)`, one command with [NetRetry]'s retry when [retry]. It
     * only sends and parses: no engine state. The network thread is a single thread, so scripts and [sendNetAsync]
     * commands run whole, one after the other, in the order the engine thread issued them.
     */
    private fun <T, R> netScript(callback: SecuredCallback<T>, work: (net: (String, Boolean) -> CoreReply) -> R, then: (R) -> Unit) {
        val gen = netGen
        val net: (String, Boolean) -> CoreReply = { cmd, retry ->
            if (retry) NetRetry.run({ retryAllowed(gen) }) { n -> sendOnNet(gen, cmd, n) } else sendOnNet(gen, cmd, 0)
        }
        val task = Runnable {
            try {
                val result = work(net)
                post(callback) {
                    if (gen != netGen || state != EngineState.RUNNING || ctrl == 0L) return@post err(callback, ErrorMapper.notRunning(state))
                    then(result)
                }
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.TASK_CRASHED, t)
                err(callback, ErrorMapper.engine("internal"))
            }
        }
        try {
            netExecutor.execute(task)
        } catch (e: RejectedExecutionException) {
            err(callback, ErrorMapper.engine("internal"))
        }
    }

    /** Network thread: one attempt, under the read lock, and only on the store [gen] was issued for (else [NO_CHAT]). */
    private fun sendOnNet(gen: Long, cmd: String, retryNum: Int): CoreReply = netLock.read {
        if (gen != netGen) NO_CHAT else send(cmd, retryNum = retryNum)
    }

    /**
     * Network thread, between [NetRetry]'s attempts (no lock held, so a stop waiting for the write lock can't deadlock
     * with it): [prepareRetry] on the engine thread, while [gen] is still the current store and the engine runs.
     */
    private fun retryAllowed(gen: Long): Boolean {
        val answer = FutureTask<Boolean> { gen == netGen && state == EngineState.RUNNING && ctrl != 0L && prepareRetry() }
        try {
            executor.execute(answer)
        } catch (e: RejectedExecutionException) {
            return false
        }
        return try {
            answer.get()
        } catch (e: Exception) {
            SecuredLog.crash(Ev.CMD_RETRY, e)
            false
        }
    }

    /**
     * Engine thread, before [NetRetry]'s one retry (review of 4bce1db8, #1). A network change the watch reported may
     * still be queued, and [online] may be what it was, so read the network now: with none usable there is no retry
     * (the core waits for the network anyway). Else take it as the current one here (the queued report then changes
     * nothing) and reconnect at once, so the retry goes out on a fresh connection instead of the one that just timed
     * out. A reconnect a network switch queued is this one (its generation moves on).
     */
    private fun prepareRetry(): Boolean {
        val now = if (watchingNetwork) network.now() else null
        if (now == null) {
            if (!online) return false
        } else {
            if (!now.usable) return false
            if (now != netInfo) {
                netInfo = now
                sendNetworkInfo()
                setOnline(true)
            }
        }
        reconnectGen++
        reconnectAll()
        return true
    }

    private fun expectResult(reply: CoreReply, step: String, vararg types: String): CoreReply.Result {
        if (reply is CoreReply.Result && reply.type in types) return reply
        throw configFailure(step, reply)
    }

    private fun configFailure(step: String, reply: CoreReply?): StartFailure {
        val replyTag = when (reply) {
            is CoreReply.Result -> reply.type
            is CoreReply.Error -> reply.error.tag
            CoreReply.Invalid -> "invalid"
            null -> null
        }
        SecuredLog.e(Ev.CONFIG_STEP_FAILED, step)
        if (replyTag != null) SecuredLog.e(Ev.CMD_UNEXPECTED_REPLY, replyTag)
        return StartFailure(
            SecuredError(
                SecuredError.Kind.ENGINE,
                "Secured stopped for safety: it couldn't confirm that it uses only Encrogram's servers ($step).",
            ),
            step,
        )
    }

    private fun unexpected(r: CoreReply.Result): SecuredError {
        SecuredLog.w(Ev.CMD_UNEXPECTED_REPLY, r.type)
        return ErrorMapper.engine(r.type)
    }

    /** Every call that reaches a relay or changes what the core holds: [gate] with [Needs.RELAY]. */
    private fun <T> ensureRunning(callback: SecuredCallback<T>): Boolean = gate(callback, Needs.RELAY)

    /** The one "may this call run now" check ([gateRefusal]): true to go ahead, else [callback] has the reason. */
    private fun <T> gate(callback: SecuredCallback<T>, needs: Needs): Boolean {
        val refusal = gateRefusal(needs) ?: return true
        err(callback, refusal)
        return false
    }

    /**
     * Engine thread: [EngineGate.refusal] for a call that [needs] this, null to go ahead. A [Needs.RELAY] call first asks
     * whether the plan ended unseen ([lockIfPlanEnded]): the plan's timer doesn't count deep sleep, and a send must not
     * reach a relay with the old password, so after such a sleep the first send locks and is refused as locked. Reads
     * don't ask: they send nothing, and a lock would stop the chat under them.
     */
    private fun gateRefusal(needs: Needs): SecuredError? {
        if (needs == Needs.RELAY) lockIfPlanEnded()
        return EngineGate.refusal(state, ctrl != 0L, needs)
    }

    /** [callback] for a [Needs.STARTED] read: its answer passes [EngineGate.lockedReadAnswer] with the state as it is then. */
    private fun <T> startedRead(callback: SecuredCallback<T>): SecuredCallback<T> =
        SecuredCallback<T> { result -> callback.onResult(EngineGate.lockedReadAnswer(state, result)) }

    private fun setState(s: EngineState) {
        if (state == s) return
        state = s
        if (s != EngineState.FAILED) lastFailure = null
        SecuredLog.i(Ev.STATE, s.name)
        if (s == EngineState.STARTING) startingAtNs = System.nanoTime()
        if (s == EngineState.RUNNING) logSinceStarting("running")
        tellListeners { it.onStateChanged(s) }
        // Events handled while not RUNNING are dropped: every screen reloads once when RUNNING is reached.
        if (s == EngineState.RUNNING) notifyChatsChanged()
    }

    private fun notifyChatsChanged() {
        tellListeners { it.onChatsChanged() }
    }

    /** Start timing (A15): milliseconds since the engine last became STARTING, as a count, never a time of day. */
    private fun logSinceStarting(step: String) {
        val at = startingAtNs
        if (at == 0L) return
        SecuredLog.i(Ev.START_MS, step, ((System.nanoTime() - at) / 1_000_000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    /** Every listener on the main thread, each call guarded ([SafeDelivery]). */
    private fun tellListeners(call: (SecuredListener) -> Unit) {
        main.post { SafeDelivery.each(listeners, call) }
    }

    private fun <T> ok(callback: SecuredCallback<T>, value: T) {
        val result = SecuredResult.Ok(value)
        main.post { SafeDelivery.one { callback.onResult(result) } }
    }

    private fun <T> err(callback: SecuredCallback<T>, error: SecuredError) {
        main.post { SafeDelivery.one { callback.onResult(SecuredResult.Err(error)) } }
    }

    private fun post(task: () -> Unit) {
        executor.execute {
            try {
                task()
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.TASK_CRASHED, t)
            }
        }
    }

    private fun <T> post(callback: SecuredCallback<T>, task: () -> Unit) {
        executor.execute {
            try {
                task()
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.TASK_CRASHED, t)
                err(callback, ErrorMapper.engine("internal"))
            }
        }
    }

    /** Internal (not private) for [DATA_DIR] in the wipe's one table ([app.encrogram.core.wipe.WipeTargets]). */
    internal companion object {
        /** No controller, or a network command whose store was closed meanwhile ([sendOnNet]). */
        val NO_CHAT = CoreReply.Error(CoreError("error", "chatNotStarted", null))

        /** One named daemon thread (the engine thread, the network thread). */
        fun daemonThread(name: String): ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread(r, name).apply { isDaemon = true }
        }

        /** The installed wipe's [WipeState] ([SecuredWipes.current]); IDLE when none is installed. */
        fun installedWipeState(): WipeState = SecuredWipes.current()?.state() ?: WipeState.IDLE

        const val DATA_DIR = "encrogram-secured"
        const val DB_PREFIX = "secured"
        const val LOCKDOWN_MARKER = "first_run_lockdown"
        const val MIGRATION_CONFIRM = "yesUp"
        /** chat_recv_msg_wait's timeout: one empty wake-up per 30 s when idle (the official app waits 300 s). */
        const val RECV_WAIT_MICROS = 30_000_000
        /** [stopReceiver]: a thread just handing over an event finishes in this; one still waiting is left to end alone. */
        const val RECV_STOP_JOIN_MS = 300L
        /** [lastShown]: items per page and pages at most (a link join into a big group adds a row per earlier member). */
        const val LOOKBACK_COUNT = 50
        const val LOOKBACK_PAGES = 3
        /** [refreshSoon]: at most one event-driven list reload per this long. */
        const val REFRESH_WINDOW_MS = 500L
        /** [sweepHistory]: newest items searched (a rejoin's history is at most 100, Library/Internal.hs:1320). */
        const val OWN_HISTORY_SWEEP = 200
        /** [ownSentOf]: newest items of an ended row read for our own sent messages (history: the newest 100). */
        const val OWN_SENT_READ = 200
        /** [markOwnHistoryRead]: item ids per `/_read chat items` command. */
        const val READ_ITEMS_CHUNK = 100
        /** Members who joined through our group links ([withLinkJoins]), next to the databases. */
        const val LINK_JOINS_FILE = "link_joins"
        /** [ForeignRelays] marks, next to the databases. */
        const val FOREIGN_RELAYS_FILE = "foreign_relays"
        const val PENDING_LINK_DELETE_FILE = "my_link_delete_pending"
        /** [DbKeyStore.BusyStreak], next to the databases. */
        const val KEYSTORE_BUSY_FILE = "keystore_busy"
        /** [DbKeyStore.KeyFailure] reasons that mean the existing databases can never be opened again on this phone. */
        val KEY_LOST_REASONS = setOf("key_unreadable", "key_missing")
        /** [applyNetwork]: reconnect once the default network has stayed the same this long. */
        const val RECONNECT_SETTLE_MS = 2_000L
        /** How often a running engine checks whether a day (elapsedRealtime) has passed since the last retention pass. */
        const val RETENTION_CHECK_MS = 60L * 60L * 1000L
        /** Saved Messages is read for its files in pages of this many rows, at most [SAVED_MAX_PAGES] of them. */
        const val SAVED_PAGE = 200
        const val SAVED_MAX_PAGES = 100
        /**
         * Tell the core "offline" when the phone has no network at all (held back 3 s), so it retries at the moment the
         * network is back (RetryInterval.hs:78-85, Client.hs:961-965). False: never tell it; its own back-off runs as
         * before (about 15 s after a short outage, up to 2 min after a long one). The reconnect after a network switch
         * runs either way.
         */
        const val TELL_CORE_OFFLINE = true
        /** Local-only archive flags ([ArchiveStore]), next to the databases. */
        const val ARCHIVE_FILE = "archived_chats"
        /** The `@name` this phone asked for ([RequestedNameStore]), next to the databases. */
        const val REQUESTED_NAME_FILE = "requested_name"

        /** Backup files ([BackupStore], [KeyVault]), next to the databases. */
        const val BACKUP_DIR = "backup"
        const val RESTORE_MARKER = "restore_in_progress"
        /** `/_stop` cancels the agent's threads asynchronously (Commands.hs:353); wait before copying the databases. */
        const val STOP_SETTLE_MS = 500L
        /** The daily backup's timer never fires sooner than this (the app settles first). */
        const val MIN_TIMER_MS = 60_000L
        /** An owed (urgent) upload, e.g. right after a restore, waits at least this long. */
        const val AUTO_MIN_DELAY_MS = 5_000L
        /** A timer that fires this early still counts as due. */
        const val TIMER_SLACK_MS = 2_000L
        /** A new contact: back up after a short pause, so several connections share one backup. */
        const val CONTACT_BACKUP_DELAY_MS = 10_000L
        /** A finished queue switch or repair sync: upload after this pause; each further one in a burst pushes it again... */
        const val SWITCH_BACKUP_DELAY_MS = 30_000L
        /** ...but never later than this after the first request of the burst. */
        const val MAX_COALESCE_MS = 5L * 60 * 1000
        /**
         * A busy server (429/503) gets one more try after this long, without counting a failure (R6.7); nginx refills
         * one request per 10 s.
         */
        const val BUSY_RETRY_MS = 15_000L
        /** "Delete Secured profile": longest wait for the personal-link calls, and the time the core gets to delete the
         *  relay queue it removes in the background (deleteAgentConnectionAsync) before the reset stops it. */
        const val LINK_STEP_TIMEOUT_MS = 30_000L
        /** How long "Delete Secured profile" waits for the relay to confirm the personal link's queue is gone. */
        const val LINK_CONFIRM_TIMEOUT_MS = 20_000L
        /** D8: the time a last question to our relay about the deleted personal link may take ([DeleteLinkStep]). */
        const val LINK_PLAN_TIMEOUT_MS = 10_000L
        /** How long findBackup's download is kept for the restore that follows (sealed bytes only). */
        const val FOUND_CACHE_MS = 10L * 60 * 1000
        /** A restored phone's upload counter starts this far above the restored copy's (R6.2 part B). */
        const val RESTORE_COUNTER_STEP = 1_000_000L
        /** Automatic ratchet re-sync at most this often per connection. */
        const val AUTO_SYNC_GAP_MS = 10L * 60 * 1000
        /** A guard re-check runs this long after the guard ends (R6.6). */
        const val SYNC_RECHECK_SLACK_MS = 2_000L
        /** Store errors of a send whose mentions the core refused (SEInvalidMention; a member gone, SEGroupMemberNotFound). */
        val MENTION_REFUSALS = setOf("invalidMention", "groupMemberNotFound")
        /** `/u` before any profile exists (ChatErrorType CENoActiveUser). */
        val NO_USER_YET = setOf("noActiveUser")
        /** No personal link (StoreError SEUserContactLinkNotFound, Store/Shared.hs:95): an answer, not a failure. */
        val NO_ADDRESS = setOf("userContactLinkNotFound")

        /**
         * `/_info` errors that mean the connection is gone for good: contacts (errorStore contactNotFound, error
         * contactNotActive) and members (StoreError groupMemberNotFound / groupNotFound, Store/Shared.hs:98-101; error
         * groupMemberNotActive / groupMemberNotFound, Controller.hs:1473-1476).
         */
        val GONE_CONNECTION_ERRORS = setOf("contactNotFound", "contactNotActive", "groupMemberNotFound", "groupMemberNotActive", "groupNotFound")

        /** The unreachable SOCKS proxy for the first-run lock (port 9 is privileged: no app can listen on it). */
        const val LOCK_SOCKS_ADDR = "127.0.0.1:9"
        /**
         * SetNetworkConfig (netCfgP, Commands.hs): SOCKS for every host (socks-mode=always) to a closed port, same
         * proxy settings as [Commands.NETWORK_CONFIG]. Replaced by NETWORK_CONFIG once our servers are verified.
         */
        const val NETWORK_LOCKED = "/network socks=$LOCK_SOCKS_ADDR socks-mode=always smp-proxy=unknown smp-proxy-fallback=no"

        /**
         * Events after which the chat list is reloaded from the engine. Groups (Controller.hs:939-1000): an invitation,
         * joins and connections (member counts, our status), roles, removals, leaves, deletes and profile changes.
         */
        val CHAT_LIST_EVENTS = setOf(
            "contactConnecting", "contactConnected", "contactSndReady", "contactUpdated", "contactDeletedByContact",
            "contactAnotherClient", "contactDisabled", "contactRatchetSync", "acceptingContactRequest",
            // receivedContactRequest reloads the list too, from its own branch (it may announce a new request first, D12).
            "chatInfoUpdated", "chatCleared",
            "receivedGroupInvitation", "userJoinedGroup", "joinedGroupMember", "joinedGroupMemberConnecting",
            "connectedToGroupMember", "memberAcceptedByOther", "acceptingGroupJoinRequestMember", "memberRole",
            "memberBlockedForAll", "deletedMember", "deletedMemberUser", "leftMember", "groupDeleted", "groupUpdated",
            "groupMemberUpdated", "groupLinkConnecting",
        )
    }
}

/**
 * A text reply's body budget: the core copies the quoted text (a captionless file: its name) and, for a photo or video,
 * its preview into the reply (Internal.hs:314-335, quoteContent). For a text quote this is plain [InputRules.replyFits].
 */
internal fun textReplyFits(text: String, quoted: CoreItem): Boolean =
    InputRules.replyFits(text, quoted.text.ifEmpty { quoted.file?.name.orEmpty() }, quoted.preview?.length ?: 0)
