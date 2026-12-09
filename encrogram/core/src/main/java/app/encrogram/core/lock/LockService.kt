package app.encrogram.core.lock

import app.encrogram.core.api.LockAccess
import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockListener
import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.LockState
import app.encrogram.core.api.LockStatus
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredLock
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.api.WipeReach
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.SafeDelivery
import app.encrogram.core.plan.PlanClock
import app.encrogram.core.wipe.WipePart
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Secured's passcode, duress code and group-open session: [SecuredLock] for the screens and [LockAccess] for the engine,
 * one object (`SecuredLocks.accessOf` hands the engine this same object). research/locks-and-duress.md is the design.
 *
 * How it is put together:
 * - **What is held** is one named state ([Held]): the file not read yet, a record (or no file), a file that can't be read,
 *   or nothing (a wipe has quiesced the lock). With the [LockSession] it forms one immutable snapshot that readers see
 *   ([status], [contentLocked], [groupOpened], [joinLink]: memory only once the first read is done). [joinLink] answers
 *   only from a record that was read; any other state is "not known" ([IOException]), never "no link".
 * - **One judge.** Every typed secret goes through [LockMachine.attempt]: duress code first, then the count on disk before
 *   the check, then the check. The passcode calls of [SecuredLock] use it too, so a duress code typed as "current
 *   passcode" erases, and waits apply there.
 * - **One writer at a time.** Every change of the record runs under [mutex]: the [SecuredLock] calls on the lock thread
 *   ([LockWiring.thread]), and [LockAccess.attempt] / [setJoinLink] on the engine's thread, which they block. Two attempts
 *   can never both read the same count. The session alone (lock now, background, foreground, close a group) changes
 *   without it, so the main thread never waits behind a key stretch.
 * - **The clock** is [LockClock]: the wall clock only until there is a mark, then elapsedRealtime alone, so a phone
 *   clock set forward or back never shortens a wait. Every write carries the mark, and a read of the file takes the
 *   stored mark stepped to now (never merged with one taken before the read), so a restart never shortens one either.
 *   Answers and [status] carry wall-clock times made when asked, for display only.
 * - **The wipe.** The duress code moves the session to ERASING at once ([LockSession.WIPED]: locked, and nothing moves
 *   it until the file is read again after the wipe), then runs [LockWiring.startWipe] with [WipeReach.EVERYTHING] (the
 *   12-word backup on our server goes too) after [mutex] is released and before the answer returns; that call returns
 *   once the wipe's marker and its note of what is owed on our server are written and synced, without waiting for the
 *   rest. A
 *   build with no wipe installed ([LockWiring.canWipe] false) never answers WIPED ([LockMachine] row 1b). [wipePart]
 *   takes part in the wipe: its quiesce bumps the [epoch] (a call begun before the wipe then changes nothing), waits for
 *   the writer in progress, and drops everything held (ERASING); its reopen reads the (now absent) file again with a
 *   fresh box (OFF). Both repeat safely when the wipe makes several passes: a quiesce always answers, a reopen that a
 *   later quiesce overtook reads nothing, and a quiesce that comes after a later reopen changes nothing, so the last
 *   pass's reopen is what the lock ends with. While the wipe's latch is closed
 *   [LockStore] writes nothing. [contentLocked] is also true whenever
 *   the installed wipe says it is wiping ([LockWiring.wiping]): from an "Erase" in Settings' first step, before this
 *   part's quiesce, until the wipe's end, and while a wipe left unfinished at a start waits (its lock file may already
 *   be gone while other data stayed). [status] stays the session's own; the screens' cover comes from the wipe.
 * - **Codes** are copied in by the [SecuredLock] calls and the caller's arrays overwritten at once (the contract: the
 *   lock overwrites them); the copies are overwritten when the call ends. [LockAccess.attempt] only reads the caller's.
 *
 * Nothing here is logged but fixed words ([LockLog]).
 */
internal class LockService(private val dir: File, private val wiring: LockWiring) : SecuredLock, LockAccess, GroupCloses {

    /** What this phone holds of its lock. Changed only under [mutex]. */
    private sealed class Held {
        /** The file hasn't been read yet: locked (fail closed). */
        object Loading : Held()

        /** The file is there but can't be read: BROKEN. Read again by [unlock] (the Keystore may be back), never overwritten. */
        object Unreadable : Held()

        /** A wipe quiesced the lock: nothing held, nothing written, ERASING until [WipePart.reopen]. */
        object Wiped : Held()

        /** The record; null: no lock file (no passcode). */
        class Ready(val record: LockRecord?) : Held()
    }

    /** What readers see. Replaced whole, under [stateLock]. */
    private class Snap(val held: Held, val session: LockSession)

    /** A [SecuredLock] call refused with [error]; never leaves this class. */
    private class Refused(val error: SecuredError) : Exception()

    private val worker: Executor = wiring.thread()
    private val main: MainThread = wiring.main()

    /** Replaced after a wipe (its box saw the key the wipe destroyed). Under [mutex]. */
    private var store = newStore()

    /** Serialises every change of the record and every key stretch that leads to one. */
    private val mutex = ReentrantLock()

    /** Guards the swap of [snap] and the order of announcements. Never held across disk or key work. */
    private val stateLock = Any()

    @Volatile
    private var snap = Snap(Held.Loading, LockSession.LOADING)

    /** The status last told to listeners. Under [stateLock]. */
    private var announced: LockStatus? = null

    /** The lock clock's live mark ([LockClock]); null before the first reading of it. */
    private val mark = AtomicReference<PlanClock.Mark?>(null)

    private val loaded = CountDownLatch(1)

    @Volatile
    private var loadWaitOver = false

    /** Moves on at each wipe's quiesce: a call that began before it changes nothing after it. */
    private val epoch = AtomicInteger()

    /**
     * The [epoch] the last reopen that read the file was asked at. Under [mutex]. The wipe may make several passes
     * (quiesce, reopen, quiesce, reopen); a quiesce asked at or before this is older than that reopen and changes nothing.
     */
    private var reopenedAt = 0

    /** Set by the duress code's effect under [mutex]; the wipe starts once the mutex is released ([serialised]). */
    private val wipeWanted = AtomicBoolean(false)

    private val listeners = CopyOnWriteArrayList<LockListener>()

    @Volatile
    private var sessionListener: (() -> Unit)? = null

    /**
     * Per group, how many times [closeGroup] was called. A [LockPurpose.GROUP_OPEN] attempt marks its group open only when
     * this hasn't moved since its baseline: the screen closed during the key stretch wins (review rk3, finding 2). The
     * baseline is read when the attempt begins, or earlier by a caller that queues it ([GroupCloses]: the engine reads it
     * when `openGroup` is called, so a close before the attempt begins wins too; review rk5, finding 2).
     */
    private val closes = ConcurrentHashMap<Long, Long>()

    /** The lock's part in "Erase Secured on this phone", registered with the wipe machine when this is built. */
    val wipePart: WipePart = object : WipePart {
        override val name = "lock"

        /**
         * Runs on the caller's thread: waits for a writer in progress (at most one key stretch), never for the lock thread.
         * A quiesce that only gets the mutex after a later pass's reopen has run changes nothing ([reopenedAt]).
         */
        override fun quiesce(done: () -> Unit) {
            val at = epoch.incrementAndGet()
            try {
                mutex.withLock { if (reopenedAt < at) update { Snap(Held.Wiped, LockSession.WIPED) } }
            } catch (e: Exception) {
                LockLog.crash(e)
            } finally {
                done()
            }
        }

        /**
         * On the lock thread, in turn. A reopen that a later quiesce has overtaken (another pass of the wipe, whose files
         * are not deleted yet) reads nothing and answers ERASING: that pass's own reopen reads the file.
         */
        override fun reopen(done: (SecuredError?) -> Unit) {
            val at = epoch.get()
            worker.execute {
                var error: SecuredError? = null
                try {
                    mutex.withLock {
                        if (epoch.get() != at) {
                            error = SecuredError(Kind.STORAGE, LockMessages.ERASING)
                        } else {
                            store = newStore()
                            load()
                            reopenedAt = at
                            if (snap.held !is Held.Ready) error = SecuredError(Kind.STORAGE, LockMessages.UNREADABLE)
                        }
                    }
                } catch (e: Exception) {
                    LockLog.crash(e)
                    error = SecuredError(Kind.STORAGE, LockMessages.UNREADABLE)
                } finally {
                    done(error)
                }
            }
        }

        override fun toString() = "LockService.wipePart"
    }

    init {
        wiring.registerWipePart(wipePart)
        worker.execute {
            try {
                mutex.withLock { load() }
            } finally {
                loaded.countDown()
            }
        }
    }

    // ---- SecuredLock ----

    override fun status(): LockStatus {
        awaitLoad()
        return statusOf(snap)
    }

    override fun addListener(listener: LockListener) {
        listeners.addIfAbsent(listener)
        main.post { if (listeners.contains(listener)) SafeDelivery.one { listener.onLockChanged(status()) } }
    }

    override fun removeListener(listener: LockListener) {
        listeners.remove(listener)
    }

    override fun unlock(typed: CharArray, callback: SecuredCallback<LockAnswer>) {
        val code = take(typed)
        op(callback, listOf(code)) { at ->
            if (epoch.get() == at && snap.held === Held.Unreadable) load()
            val record = recordFor(at) ?: return@op LockAnswer.OPENED
            // No passcode: nothing to unlock.
            val passcode = record.passcode ?: return@op LockAnswer.OPENED
            try {
                attemptHeld(record, LockPurpose.PASSCODE, null, code, at) { passcode.matches(it) }
            } catch (e: IOException) {
                refuse(Kind.STORAGE, LockMessages.NOT_COUNTED)
            }
        }
    }

    override fun lockNow() = updateSession { it.session.lockNow() }

    override fun onAppBackground() {
        val now = clockNow().trustedMs
        updateSession { it.session.background(now, lockAfterOf(it)) }
    }

    override fun onAppForeground() {
        val now = clockNow().trustedMs
        updateSession { it.session.foreground(now, lockAfterOf(it)) }
    }

    override fun setPasscode(current: CharArray?, newCode: CharArray, callback: SecuredCallback<LockStatus>) {
        val typed = current?.let { take(it) }
        val next = take(newCode)
        op(callback, listOfNotNull(typed, next)) { at ->
            val record = recordFor(at)
            if (record != null && record.passcode != null) {
                passcodeRight(record, typed ?: refuse(Kind.NOT_ALLOWED, LockMessages.NEEDS_CURRENT), at)
            }
            checkNewCode(next)
            val latest = recordFor(at) ?: LockRecord.empty(clockNow())
            // Only check values are stored, so the new passcode is tried against the duress code's.
            if (latest.duress?.matches(next) == true) refuse(Kind.NOT_ALLOWED, LockMessages.SAME_AS_DURESS)
            val check = CodeCheck.make(next, wiring.random, wiring.iterations)
            save(latest.copy(passcode = check, clock = clockNow()), at)
            updateSession { it.session.passcodeSet() }
            statusOf(snap)
        }
    }

    override fun removePasscode(current: CharArray, callback: SecuredCallback<LockStatus>) {
        val typed = take(current)
        op(callback, listOf(typed)) { at ->
            val record = recordFor(at)
            if (record == null || record.passcode == null) return@op statusOf(snap)
            passcodeRight(record, typed, at)
            val latest = recordFor(at) ?: refuse(Kind.STORAGE, LockMessages.UNREADABLE)
            // The duress code needs a passcode: it goes with it.
            save(latest.copy(passcode = null, duress = null, passcodeAttempts = Attempts.NONE, clock = clockNow()), at)
            updateSession { it.session.passcodeRemoved() }
            statusOf(snap)
        }
    }

    override fun setLockAfter(seconds: Int, callback: SecuredCallback<LockStatus>) {
        op(callback, emptyList()) { at ->
            if (seconds !in SecuredLock.LOCK_AFTER_CHOICES) refuse(Kind.NOT_ALLOWED, LockMessages.NOT_A_CHOICE)
            val record = recordFor(at)
            if (record == null || record.passcode == null) refuse(Kind.NOT_ALLOWED, LockMessages.NEEDS_PASSCODE)
            if (snap.session.state != LockState.UNLOCKED) refuse(Kind.NOT_ALLOWED, LockMessages.NOT_UNLOCKED)
            if (record.lockAfterSeconds != seconds) save(record.copy(lockAfterSeconds = seconds, clock = clockNow()), at)
            statusOf(snap)
        }
    }

    override fun setDuressCode(passcode: CharArray, duress: CharArray, callback: SecuredCallback<LockStatus>) {
        val typed = take(passcode)
        val next = take(duress)
        op(callback, listOf(typed, next)) { at ->
            val record = recordFor(at)
            if (record == null || record.passcode == null) refuse(Kind.NOT_ALLOWED, LockMessages.NEEDS_PASSCODE)
            passcodeRight(record, typed, at)
            checkNewCode(next)
            val latest = recordFor(at) ?: refuse(Kind.STORAGE, LockMessages.UNREADABLE)
            val passcodeCheck = latest.passcode ?: refuse(Kind.NOT_ALLOWED, LockMessages.NEEDS_PASSCODE)
            // Only check values are stored, so the new duress code is tried against the passcode's.
            if (passcodeCheck.matches(next)) refuse(Kind.NOT_ALLOWED, LockMessages.SAME_AS_PASSCODE)
            val check = CodeCheck.make(next, wiring.random, wiring.iterations)
            save(latest.copy(duress = check, clock = clockNow()), at)
            statusOf(snap)
        }
    }

    override fun removeDuressCode(passcode: CharArray, callback: SecuredCallback<LockStatus>) {
        val typed = take(passcode)
        op(callback, listOf(typed)) { at ->
            val record = recordFor(at)
            if (record == null || record.passcode == null) return@op statusOf(snap)
            passcodeRight(record, typed, at)
            val latest = recordFor(at) ?: refuse(Kind.STORAGE, LockMessages.UNREADABLE)
            if (latest.duress != null) save(latest.copy(duress = null, clock = clockNow()), at)
            statusOf(snap)
        }
    }

    // ---- LockAccess ----

    /** The session's, or true while a wipe runs or waits to be finished ([LockWiring.wiping]), whatever the session. */
    override fun contentLocked(): Boolean {
        awaitLoad()
        return snap.session.contentLocked || wipeRunning()
    }

    override fun groupOpened(groupChatId: Long): Boolean {
        awaitLoad()
        return groupChatId in snap.session.openGroups
    }

    /** Counted before the mark goes, so an attempt that marks after this still sees the close ([closes]). */
    override fun closeGroup(groupChatId: Long) {
        closes.merge(groupChatId, 1L) { a, b -> a + b }
        updateSession { it.session.closeGroup(groupChatId) }
    }

    /** Called with no baseline: read here, before the wait for the mutex and the key stretch. */
    override fun attempt(purpose: LockPurpose, groupChatId: Long?, typed: CharArray, check: (CharArray) -> Boolean): LockAnswer =
        attemptSince(purpose, groupChatId, groupChatId?.let { closesOf(it) }, typed, check)

    // ---- GroupCloses ----

    override fun closesOf(groupChatId: Long): Long = closes[groupChatId] ?: 0L

    override fun attemptGroupOpen(groupChatId: Long, typed: CharArray, closedAt: Long, check: (CharArray) -> Boolean): LockAnswer =
        attemptSince(LockPurpose.GROUP_OPEN, groupChatId, closedAt, typed, check)

    /** [attempt] with the group's close count [closedAt] read when the caller asked: a close from then on keeps it closed. */
    private fun attemptSince(
        purpose: LockPurpose,
        groupChatId: Long?,
        closedAt: Long?,
        typed: CharArray,
        check: (CharArray) -> Boolean,
    ): LockAnswer {
        require(purpose != LockPurpose.GROUP_OPEN || groupChatId != null) { "group" }
        val at = epoch.get()
        awaitLoadForAccess()
        return serialised {
            // No lock file yet: a group's count is the first thing written (no passcode, still OFF).
            val record = recordForAccess(at) ?: LockRecord.empty(clockNow())
            attemptHeld(record, purpose, groupChatId, typed, at, closedAt, check)
        }
    }

    /**
     * Memory only, like [contentLocked]. Only a read record answers: still loading (the first read not done, or its wait
     * already ran out once), [Held.Unreadable] or [Held.Wiped] is "not known" ([IOException]), never "none", so the
     * engine deletes, replaces and hands out no link on it (review rk4, finding 1).
     */
    override fun joinLink(groupChatId: Long): String? {
        awaitLoad()
        val held = snap.held as? Held.Ready ?: throw IOException("lock_not_ready")
        return held.record?.joinLinks?.get(groupChatId)
    }

    override fun setJoinLink(groupChatId: Long, lockedLink: String?) {
        require(lockedLink == null || LockRecord.validLink(lockedLink)) { "link" }
        val at = epoch.get()
        awaitLoadForAccess()
        serialised {
            val record = recordForAccess(at)
            // No lock file yet and nothing to store: nothing to write. Otherwise a file with no passcode is made.
            val base = record ?: if (lockedLink == null) return else LockRecord.empty(clockNow())
            val next = base.withJoinLink(groupChatId, lockedLink)
            if (record != null && next == record) return
            if (!persist(next.copy(clock = clockNow()), at)) throw IOException("lock_not_saved")
        }
    }

    override fun setSessionListener(listener: (() -> Unit)?) {
        sessionListener = listener
    }

    override fun toString() = "LockService"

    // ---- judging (caller holds [mutex]) ----

    /**
     * Runs [LockMachine.attempt] on [record] with its effects: a count written before the check (or [IOException], nothing
     * checked), a clear written best effort, the duress code's ERASING session at once and its wipe started once [mutex]
     * is released. A right answer moves the session ([LockSession.opened]), except a group's when its chat closed since
     * [closedAt] ([closes]; read in the same snapshot swap as the mark, so a later close removes it). The answer's wait is
     * turned into wall-clock time.
     */
    private fun attemptHeld(
        record: LockRecord,
        purpose: LockPurpose,
        groupChatId: Long?,
        typed: CharArray,
        at: Int,
        closedAt: Long? = null,
        check: (CharArray) -> Boolean,
    ): LockAnswer {
        val now = clockNow()
        val outcome = LockMachine.attempt(
            record, now, purpose, groupChatId, typed, check,
            run = { effect ->
                when (effect) {
                    is LockMachine.Effect.Count -> if (!persist(effect.record, at)) throw IOException("lock_count_not_saved")
                    // Memory keeps what the disk holds: a count left there only means a wait sooner.
                    is LockMachine.Effect.Clear -> if (!persist(effect.record, at)) LockLog.w("clear_not_saved")
                    LockMachine.Effect.Wipe -> {
                        // Locked from this answer on, whatever the session was (a group's password typed while unlocked).
                        updateSession { LockSession.WIPED }
                        wipeWanted.set(true)
                    }
                    LockMachine.Effect.NoWipe -> LockLog.w("no_wipe_installed")
                }
            },
            canWipe = wiring.canWipe(),
        )
        if (outcome.answer.result == LockAnswer.Result.OPENED) {
            updateSession { s ->
                val closedSince = groupChatId != null && closedAt != null && closesOf(groupChatId) != closedAt
                if (closedSince) s.session else s.session.opened(purpose, groupChatId)
            }
        }
        return forDisplay(outcome.answer, now)
    }

    /** The passcode typed for a change is right, or the call is refused with why (a duress code: ERASING). */
    private fun passcodeRight(record: LockRecord, typed: CharArray, at: Int) {
        val passcode = record.passcode ?: return
        val answer = try {
            attemptHeld(record, LockPurpose.PASSCODE, null, typed, at) { passcode.matches(it) }
        } catch (e: IOException) {
            refuse(Kind.STORAGE, LockMessages.NOT_COUNTED)
        }
        when (answer.result) {
            LockAnswer.Result.OPENED -> Unit
            LockAnswer.Result.WRONG -> refuse(Kind.NOT_ALLOWED, LockMessages.WRONG_CODE)
            LockAnswer.Result.WAIT -> refuse(Kind.NOT_ALLOWED, LockMessages.WAIT)
            LockAnswer.Result.WIPED -> refuse(Kind.NOT_ALLOWED, LockMessages.ERASING)
        }
    }

    private fun checkNewCode(code: CharArray) {
        val length = Character.codePointCount(code, 0, code.size)
        if (length < SecuredLock.MIN_PASSCODE_LENGTH) refuse(Kind.NOT_ALLOWED, LockMessages.TOO_SHORT)
        if (length > SecuredLock.MAX_CODE_LENGTH) refuse(Kind.NOT_ALLOWED, LockMessages.TOO_LONG)
        if (!CodeCheck.usable(code)) refuse(Kind.NOT_ALLOWED, LockMessages.NOT_USABLE)
    }

    // ---- the record (caller holds [mutex]) ----

    /** The record a change starts from (null: no lock file yet), or refused: a wipe came since the call, or none is readable. */
    private fun recordFor(at: Int): LockRecord? {
        if (epoch.get() != at) refuse(Kind.STORAGE, LockMessages.ERASED)
        return when (val held = snap.held) {
            is Held.Ready -> held.record
            else -> refuse(Kind.STORAGE, LockMessages.UNREADABLE)
        }
    }

    /** [recordFor] for [LockAccess], whose contract says [IOException]. */
    private fun recordForAccess(at: Int): LockRecord? = try {
        recordFor(at)
    } catch (e: Refused) {
        throw IOException("lock_not_ready")
    }

    /** Writes [record] and holds it; false (nothing held) when a wipe came since [at] or it couldn't be written. */
    private fun persist(record: LockRecord, at: Int): Boolean {
        if (epoch.get() != at) return false
        if (!store.save(record)) {
            LockLog.w("save_failed")
            return false
        }
        update { Snap(Held.Ready(record), it.session) }
        return true
    }

    private fun save(record: LockRecord, at: Int) {
        if (!persist(record, at)) refuse(Kind.STORAGE, LockMessages.NOT_SAVED)
    }

    /** Reads the file and holds what it says, with the session a process start would have. */
    private fun load() {
        val result = try {
            store.load()
        } catch (e: Exception) {
            LockLog.crash(e)
            LockStore.Load.Unreadable
        }
        when (result) {
            LockStore.Load.Absent -> update { Snap(Held.Ready(null), LockSession.started(null)) }
            is LockStore.Load.Loaded -> {
                val r = result.record
                // The stored mark, stepped to now; never merged with one taken before the read (from the wall clock).
                mark.set(LockClock.step(r.clock, wiring.wallMs(), wiring.elapsedMs()))
                update { Snap(Held.Ready(r), LockSession.started(r)) }
            }
            LockStore.Load.Unreadable -> {
                LockLog.w("unreadable")
                update { Snap(Held.Unreadable, LockSession.BROKEN) }
            }
        }
    }

    private fun newStore() = LockStore(File(dir, FILE), wiring.box())

    // ---- threads ----

    /**
     * Runs [body] for a [SecuredLock] call on the lock thread under [mutex], then answers on the main thread. [at] is the
     * [epoch] when the call was made. [codes] (the call's own copies) are overwritten when it ends, whatever happened.
     */
    private fun <T> op(callback: SecuredCallback<T>, codes: List<CharArray>, body: (at: Int) -> T) {
        val at = epoch.get()
        worker.execute {
            val result: SecuredResult<T> = try {
                SecuredResult.Ok(serialised { body(at) })
            } catch (e: Refused) {
                SecuredResult.Err(e.error)
            } catch (e: Exception) {
                LockLog.crash(e)
                SecuredResult.Err(SecuredError(Kind.STORAGE, LockMessages.NOT_SAVED))
            } finally {
                for (c in codes) c.fill(ZERO)
            }
            reply(callback, result)
        }
    }

    /** [block] under [mutex]; a wipe the duress code asked for starts once the mutex is released, before this returns. */
    private inline fun <T> serialised(block: () -> T): T {
        try {
            return mutex.withLock(block)
        } finally {
            if (!mutex.isHeldByCurrentThread && wipeWanted.compareAndSet(true, false)) startWipe()
        }
    }

    /**
     * The duress code's erase, whatever the purpose it was typed for: [WipeReach.EVERYTHING], so the 12-word backup on our
     * server goes too (owner, 8 December 2026). "Forgot passcode" is not here: the screens call the wipe themselves with
     * [WipeReach.THIS_PHONE], as their text promises the recovery phrase still restores.
     */
    private fun startWipe() {
        try {
            wiring.startWipe(WipeReach.EVERYTHING)
        } catch (e: Exception) {
            LockLog.crash(e)
        }
    }

    /** [LockWiring.wiping]; a probe that throws counts as a wipe running (fail closed). */
    private fun wipeRunning(): Boolean = try {
        wiring.wiping()
    } catch (e: Exception) {
        LockLog.crash(e)
        true
    }

    /**
     * The first read waits for the load, at most [LockWiring.loadWaitMs], and only once (as the plan's does: reads come in
     * a burst on the main thread at start). A load slower than that reads as locked until it ends.
     */
    private fun awaitLoad() {
        if (loaded.count == 0L || loadWaitOver) return
        try {
            if (!loaded.await(wiring.loadWaitMs, TimeUnit.MILLISECONDS)) {
                loadWaitOver = true
                LockLog.w("load_wait_timeout")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** [LockAccess]'s blocking calls wait for the load itself (never on the main thread); still loading after that: IOException. */
    private fun awaitLoadForAccess() {
        try {
            loaded.await(ACCESS_LOAD_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    // ---- snapshot ----

    private fun update(change: (Snap) -> Snap) {
        synchronized(stateLock) {
            val before = snap
            val after = change(before)
            if (after === before) return
            snap = after
            announce(before, after)
        }
    }

    private fun updateSession(change: (Snap) -> LockSession) = update { s ->
        val next = change(s)
        if (next == s.session) s else Snap(s.held, next)
    }

    /**
     * Under [stateLock], so announcements leave in the order the snapshots changed. Listeners: a new status. The engine's
     * session listener: [LockSession.contentLocked] or the open groups changed. Both on the main thread.
     */
    private fun announce(before: Snap, after: Snap) {
        val status = statusOf(after)
        if (status != announced) {
            announced = status
            main.post { SafeDelivery.each(listeners) { it.onLockChanged(status) } }
        }
        val was = before.session
        val now = after.session
        if (was.contentLocked != now.contentLocked || was.openGroups != now.openGroups) {
            val listener = sessionListener
            if (listener != null) main.post { SafeDelivery.one { listener() } }
        }
    }

    private fun statusOf(s: Snap): LockStatus {
        val record = (s.held as? Held.Ready)?.record ?: return LockStatus(s.session.state)
        return LockStatus(s.session.state, record.duress != null, record.lockAfterSeconds, passcodeWaitUntil(record))
    }

    private fun lockAfterOf(s: Snap): Int = (s.held as? Held.Ready)?.record?.lockAfterSeconds ?: SecuredLock.LOCK_AFTER_DEFAULT

    // ---- clock ----

    /** Steps the live mark to now ([LockClock.step]) and returns it. */
    private fun clockNow(): PlanClock.Mark =
        checkNotNull(mark.updateAndGet { LockClock.step(it, wiring.wallMs(), wiring.elapsedMs()) })

    /** The wall-clock time before which no passcode is checked, while a wait runs; else null. */
    private fun passcodeWaitUntil(record: LockRecord): Long? {
        if (record.passcode == null) return null
        val until = AttemptPolicy.nextTryAtMs(record.passcodeAttempts) ?: return null
        val now = clockNow()
        return if (now.trustedMs >= until) null else wallFor(until, now)
    }

    private fun forDisplay(answer: LockAnswer, now: PlanClock.Mark): LockAnswer {
        val until = answer.waitUntilMs ?: return answer
        return answer.copy(waitUntilMs = wallFor(until, now))
    }

    /** [lockMs] on the lock's clock as wall-clock time, for display: as far from the wall clock now as from the lock's now. */
    private fun wallFor(lockMs: Long, now: PlanClock.Mark): Long = LockClock.wallFor(lockMs, now, wiring.wallMs())

    // ---- small helpers ----

    /** A copy of [code] for the call; the caller's array is overwritten now (the contract: the lock overwrites codes). */
    private fun take(code: CharArray): CharArray = code.copyOf().also { code.fill(ZERO) }

    private fun refuse(kind: Kind, message: String): Nothing = throw Refused(SecuredError(kind, message))

    private fun <T> reply(callback: SecuredCallback<T>, result: SecuredResult<T>) {
        main.post { SafeDelivery.one { callback.onResult(result) } }
    }

    companion object {
        /** `noBackupFilesDir/encrogram_lock/`: outside the Secured folder; the wipe deletes it by this name. */
        const val DIR = "encrogram_lock"
        const val FILE = "lock.bin"

        /** How long the first [status] waits for the first read (Keystore retries take about 3 s; clear of an ANR). */
        const val LOAD_WAIT_MS = 2_500L

        /** How long a [LockAccess] call (off the main thread) waits for the first read before it answers IOException. */
        const val ACCESS_LOAD_WAIT_MS = 10_000L

        private const val ZERO = '\u0000'
    }
}
