package app.encrogram.core.plan

import app.encrogram.core.api.GuestPasses
import app.encrogram.core.api.PlanCodes
import app.encrogram.core.api.PlanKind
import app.encrogram.core.api.PlanListener
import app.encrogram.core.api.PlanState
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayGrant
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredPlan
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.SafeDelivery
import app.encrogram.core.wipe.WipeLatch
import app.encrogram.core.wipe.WipePart
import java.io.File
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * The paid plan of a build with an activation server: [SecuredPlan] for the screens and [RelayAccess] for the engine, one
 * object (`SecuredPlans.accessOf` hands the engine this same object). docs/plan-protocol.md is the wire format.
 *
 * How it is put together:
 * - **One writer.** Every request, load and write runs on the one plan thread ([PlanWiring.thread]), in order, so two
 *   answers can never interleave. Readers ([status], [grant]) see one immutable snapshot (what is held and what was
 *   last announced) and never block anything but the very first read, which waits for the load (one small file), not
 *   for the write after it, and at most [LOAD_WAIT_MS] once: after that, reads answer "no plan" at once until it ends.
 * - **What is held** is one named state ([Held]): nothing yet, a file the Keystore can't open just now, no plan, a plan
 *   record, a stale one (its grant no longer verifies, its code and token kept), or a removed plan whose file could be
 *   neither deleted nor emptied yet. Only a record unlocks anything.
 * - **No state flag.** The plan's state is always [PlanMachine.decide] of the held record and the trusted clock
 *   ([PlanClock]), computed on every read, so [status] and [grant] are right even when the timer is late. (The timer
 *   runs on the main thread's `postDelayed`, which doesn't count deep sleep.) When a read sees an answer other than the
 *   last one announced, it asks the plan thread to announce it; when it sees trusted time a step past the mark last
 *   written, to write it (see Clock).
 * - **Announcing** is the difference between two snapshots ([announce]). Plan listeners hear every status change.
 *   [RelayAccess]'s listener hears every change of [grant] (activated, ended, a new password or limits; not ACTIVE to
 *   GRACE, which leaves the grant as it was), and every newly held record even when its grant reads the same (a renewal,
 *   a refresh): a read can see the old record run out before the plan thread does, the engine locks itself on such a
 *   read (each event, each reconnect, its start), and only an announcement unlocks it. The engine's listener is
 *   idempotent. All on the main thread, after the snapshot changed, so a listener that reads gets the new value.
 * - **One timer** while anything is held that can change or be asked about ([PlanMachine.timerDelayMs]): the next change
 *   by itself, or the next ask that is both wanted ([PlanMachine.refreshWanted]: the grant is `refreshMs` old, the plan
 *   has ended, the grant is stale) and allowed ([AUTO_ASK_GAP_MS] since the last ask), at most [MAX_TIMER_MS] ahead. So a
 *   process the background service keeps alive for days still picks up a renewal, a revocation, another phone taking
 *   the place or a relay password change. The main thread has no cancel, so each timer carries a generation and a stale
 *   one does nothing.
 * - **Server answers** are [PlanAnswers]'s table, nothing more: a failed call never locks; only our server's own refusal
 *   or the grant's end does.
 * - **Renewal** ([renew]): the engine asks, after our relay refused a create for its password (changed on the server
 *   since this grant), and one refresh goes out at once, outside the timer's gap.
 * - **Device token**: made once per code on this phone. A token made for a code that no answer has settled yet is kept
 *   (in memory) and sent again, so a retry after a lost answer never takes a second place on the code (§8). A stale
 *   file's token is used again the same way, and a code typed while the file can't be read just now is refused until
 *   the reload schedule is used up ([RELOAD_DELAYS_MS]).
 * - **Clock**: the live mark is [mark] (two numbers, [PlanClock.Mark]). It is written into the record with every new
 *   grant, at once when the plan's state changes by time (ACTIVE to GRACE to EXPIRED: [keepMarkOnDisk]), and again by
 *   the first evaluate once trusted time is [PERSIST_STEP_MS] past the last write: the timer's, or one a read asks for
 *   ([markDueAtMs]), since the timer doesn't count deep sleep. A restart of the phone loses the time since the last
 *   write (at most that step while the app runs and something reads the plan; more when nothing does, as in deep sleep
 *   with no reads, or the app isn't running) and the time it was off. A change of state is written as soon as a read or
 *   the timer sees it, so a restart with the date set back can't undo it.
 *
 * - **Wipe** ("Erase Secured on this phone", [wipePart]): from its quiesce until it ends nothing is written, no timer is
 *   set and nothing is asked by itself; the plan reads NO_PLAN, and the one release goes after the wipe, from memory.
 *
 * Nothing here is logged but fixed words ([PlanLog]).
 */
internal class PlanService(
    dir: File,
    baseUrl: String,
    keys: Map<String, String>,
    private val wiring: PlanWiring,
) : SecuredPlan, RelayAccess {

    /** A plan code and this phone's token for it (protocol §3): what every request about a plan is made with. Holds both: never printed. */
    private class Claim(val code: String, device: ByteArray) {
        private val token = device.copyOf()

        val device: ByteArray get() = token.copyOf()

        /** True when a server answer about [code] and [device] is about this claim. */
        fun isFor(code: String, device: ByteArray): Boolean = this.code == code && token.contentEquals(device)

        override fun toString() = "Claim"
    }

    /**
     * What this phone holds of its plan, as one named state. Only [Plan] unlocks anything (its record goes to
     * [PlanMachine.decide]); every other state reads as NO_PLAN (fail closed). Plan thread changes it ([hold]).
     *
     * ```
     * Loading ............. the first read ............ Empty | Plan | Stale | UnreadableRetrying
     * UnreadableRetrying .. a reload or a read on demand  Empty | Plan | Stale    (the last reload fails: UnreadableGaveUp)
     * UnreadableGaveUp .... a read on demand ........... Empty | Plan | Stale
     * any ................. a good grant ............... Plan                 (its record can't be written: a Leaving or another code's file is removed)
     * any ................. removed, or REMOVE (§5) ..... Empty                (its file deleted, or emptied when it can't be; neither: Leaving)
     * Leaving ............. any evaluate ............... Empty once its file is deleted or emptied
     * any ................. a wipe's quiesce ........... Empty                (nothing written: the wipe deletes the file, [wipePart])
     * Plan ................ `ended` (§5) ............... Plan, marked ended   (already marked: stays as it is, nothing written or announced)
     * ```
     *
     * "Removed" is [PlanStore.remove]: an emptied file reads as no plan at the next start ([PlanStore.Load.Wiped]), so
     * only [Leaving] can bring a removed plan back, and only through a restart of the app before an evaluate succeeds.
     */
    private sealed class Held {
        /** The record [PlanMachine.decide] judges; null unless [Plan]. */
        open val record: PlanRecord? get() = null

        /** The code and token a request about what is held is made with; null when nothing usable is held. */
        open val claim: Claim? get() = null

        /** The file hasn't been read yet: the first [status] or [grant] waits for it. */
        object Loading : Held()

        /** The Keystore couldn't open the file just now: it is kept and read again after each of [RELOAD_DELAYS_MS]. */
        object UnreadableRetrying : Held()

        /** Every scheduled read failed too: the file is kept, read again only on demand, and a code typed now goes ahead. */
        object UnreadableGaveUp : Held()

        /** No plan on this phone. */
        object Empty : Held()

        /**
         * The plan left this phone ([removeLocal]) but its file could be neither deleted nor emptied ([PlanStore.Removal.KEPT],
         * a read-only file system): no plan here (fail closed), and every evaluate tries again (the timer's at least every
         * [MAX_TIMER_MS]). A restart of the app before that would read the file back.
         */
        object Leaving : Held()

        /** A record that read and verified. */
        class Plan(override val record: PlanRecord) : Held() {
            override val claim = Claim(record.code, record.device)
        }

        /** The file read exactly, but its grant no longer verifies ([PlanStore.Load.Stale]): kept, locked, asked again with [claim]. */
        class Stale(override val claim: Claim) : Held()
    }

    /** What readers see. Replaced whole, only on the plan thread. */
    private class Snapshot(val held: Held, val published: PlanMachine.Decision)

    private val client = PlanClient(wiring.host(baseUrl))
    private val verifier = GrantVerifier(keys)
    private val store = PlanStore(File(dir, FILE), wiring.box())
    private val worker: Executor = wiring.thread()
    private val main: MainThread = wiring.main()

    @Volatile
    private var snap = Snapshot(Held.Loading, PlanMachine.NO_PLAN)

    /** Trusted time's live mark ([PlanClock]); readers step it forward, a new grant may move it back. Null before the first read. */
    private val mark = AtomicReference<PlanClock.Mark?>(null)

    /** Counted down once the loaded snapshot is set ([evaluate]), before the file is written; the start-up task's `finally` too. */
    private val loaded = CountDownLatch(1)

    /** The first read's wait for [loaded] ran out: no read waits again ([awaitLoad]). */
    @Volatile
    private var loadWaitOver = false
    private val listeners = CopyOnWriteArrayList<PlanListener>()

    @Volatile
    private var onChange: Runnable? = null
    private val evaluateQueued = AtomicBoolean(false)
    private val timerGen = AtomicInteger()

    /**
     * Trusted time from which a read asks the plan thread to write the clock's mark ([keepMarkOnDisk]): one step after
     * the last write or attempt, so a write that keeps failing is tried once a step, never once a read. [Long.MAX_VALUE]
     * while no record is held. Written on the plan thread only.
     */
    @Volatile
    private var markDueAtMs = Long.MAX_VALUE

    // ---- plan thread only ----

    /** The trusted time of the mark the file is known to hold; null: it may not hold what is held (a failed write, or none yet). */
    private var persistedMarkMs: Long? = null

    /** A token made for a code that no answer has settled yet (memory only). */
    private var pending: Claim? = null

    /** How many of [RELOAD_DELAYS_MS] have been posted. Only the first read and those reloads move it on. */
    private var reloads = 0

    /** elapsedRealtime when this process last asked the server again about what it holds (a refresh, the user's or automatic); null: not yet. */
    private var lastAskElapsedMs: Long? = null

    // ---- "Erase Secured on this phone" ([wipePart]); declared before `init`, whose load may already read them ----

    /** Bumped by each wipe's quiesce, on its caller's thread; [wipeSettled] catches up on the plan thread ([quietForWipe]). */
    private val wipeAsked = AtomicInteger()

    @Volatile
    private var wipeSettled = 0

    /** What the wipe's one release call needs, taken from memory by [quietForWipe], sent and dropped after the wipe. Plan thread. */
    private var toRelease: List<Claim> = emptyList()

    init {
        worker.execute {
            try {
                read { reloadLater() }
            } finally {
                loaded.countDown()
            }
        }
    }

    // ---- SecuredPlan ----

    override fun required(): Boolean = true

    override fun status(): PlanStatus = current().status

    override fun addListener(listener: PlanListener) {
        listeners.addIfAbsent(listener)
        main.post { if (listeners.contains(listener)) SafeDelivery.one { listener.onPlanChanged(status()) } }
    }

    override fun removeListener(listener: PlanListener) {
        listeners.remove(listener)
    }

    override fun activate(code: String, callback: SecuredCallback<PlanStatus>) {
        val normalized = PlanCodes.normalize(code)
        if (normalized == null) {
            reply(callback, SecuredResult.Err(SecuredError(Kind.CODE_REFUSED, PlanMessages.NOT_VALID)))
            return
        }
        worker.execute {
            readAgainIfUnreadable()
            // The plan saved here can't be read just now, so its token is out of reach: a code sent now could take a second
            // place on that code. Refused while the reload schedule runs; once it is used up, the user is never stuck.
            if (snap.held === Held.UnreadableRetrying) {
                PlanLog.w("activate_record_busy")
                reply(callback, SecuredResult.Err(SecuredError(Kind.STORAGE, PlanMessages.RECORD_BUSY)))
                return@execute
            }
            val before = snap.held.claim
            val device = deviceFor(normalized)
            PlanLog.i("activate")
            val result = onGrantAnswer(PlanAnswers.Call.ACTIVATE, normalized, device, client.activate(normalized, device))
            reply(callback, result)
            // Another code took this phone's plan (a record or a stale one): the old code's place is freed, best effort, after the answer.
            if (result is SecuredResult.Ok && before != null && before.code != normalized) release(before)
        }
    }

    override fun refresh(callback: SecuredCallback<PlanStatus>) {
        worker.execute { reply(callback, refreshNow()) }
    }

    override fun guestPasses(callback: SecuredCallback<GuestPasses>) {
        worker.execute { reply(callback, passesNow(create = false)) }
    }

    override fun createGuestPass(callback: SecuredCallback<GuestPasses>) {
        worker.execute { reply(callback, passesNow(create = true)) }
    }

    override fun removeFromThisPhone(callback: SecuredCallback<Unit>) {
        worker.execute {
            // As activate and refresh do: a file the Keystore couldn't open is read again first, because its code and
            // token are what frees the place on the code below. (Read now, it is held and announced, then leaves.)
            readAgainIfUnreadable()
            val held = snap.held
            val claim = held.claim
            pending = null
            // Whatever is held goes, also a stale file or one the Keystore couldn't open just now: the user asked for the
            // plan to leave this phone.
            if (held !== Held.Empty) removeLocal()
            PlanLog.i("removed")
            reply(callback, SecuredResult.Ok(Unit))
            // Best effort, after the answer: the place on the code is freed if the server can be reached now.
            if (claim != null) release(claim)
        }
    }

    // ---- RelayAccess ----

    override fun fromPlan(): Boolean = true

    override fun grant(): RelayGrant? = current().grant

    override fun setListener(onChange: Runnable?) {
        this.onChange = onChange
    }

    /**
     * The engine's relay refused a create for its password ([RelayAccess.renew]): asks the server again at once with what
     * is held, the same call as "Check again" ([refreshNow]). New passwords come back as a new record, announced to the
     * engine ([announce]), which sets its servers again. Only for a plan record, never while a wipe runs; how often is the
     * engine's gate's to decide, so this skips [AUTO_ASK_GAP_MS] (a daily refresh just before a password change must not
     * hold it back). A failure changes nothing and is only logged.
     */
    override fun renew() {
        worker.execute {
            if (wiping() || snap.held !is Held.Plan) return@execute
            val result = refreshNow()
            PlanLog.i(if (result is SecuredResult.Ok) "renew_ok" else "renew_failed")
            scheduleTimer()
        }
    }

    /**
     * The app's start (via `SecuredPlans.refreshIfDue`): reads again a file the Keystore couldn't open, then asks the
     * server again when it is worth it, by the timer's own rule and gap ([autoAsk]). Nothing to do with no plan. Never
     * locks on a failure.
     */
    fun refreshIfDue() {
        worker.execute {
            readAgainIfUnreadable()
            autoAsk()
            scheduleTimer()
        }
    }

    override fun toString() = "PlanService"

    // ---- "Erase Secured on this phone" ----

    /**
     * This plan's part in a wipe ([app.encrogram.core.api.SecuredWipe]; registered by `SecuredPlans.create`):
     * - [WipePart.quiesce]: the timer is cancelled at once, and from then on nothing is written or asked ([wiping]); on
     *   the plan thread, behind any request in flight, what one release call needs (the code and this phone's token) is
     *   taken from memory, and the plan reads NO_PLAN, announced to the screens and the engine ([quietForWipe]). Memory
     *   only: the keys are already gone, so a file the Keystore couldn't open gives nothing to release. Asked again
     *   (the wipe's next pass) before the first one's step ran: one more step queues behind it, [wiping] holds until
     *   the last has run ([wipeSettled] catches up in order: one plan thread), and each step adds to what is kept aside.
     * - [WipePart.reopen]: nothing; the file went with the wipe, and memory is already as after a first install.
     * - [WipePart.AfterWipe.afterWipe]: the one release, on the plan thread, best effort, never retried; then the values
     *   go. The same call as [removeFromThisPhone]'s.
     */
    internal val wipePart: WipePart = object : WipePart, WipePart.AfterWipe {
        override val name = "plan"

        override fun quiesce(done: () -> Unit) {
            val asked = wipeAsked.incrementAndGet()
            timerGen.incrementAndGet()
            val settle = {
                wipeSettled = asked
                done()
            }
            try {
                worker.execute {
                    try {
                        quietForWipe()
                    } finally {
                        settle()
                    }
                }
            } catch (e: RejectedExecutionException) {
                settle()
            }
        }

        override fun reopen(done: (SecuredError?) -> Unit) = done(null)

        override fun afterWipe() {
            worker.execute {
                val claims = toRelease
                toRelease = emptyList()
                for (claim in claims) release(claim)
            }
        }
    }

    /**
     * True while a wipe runs: from its quiesce until the plan thread has emptied memory, and while its latch is closed
     * ([WipeLatch]). Then nothing is written, no timer is set and nothing is asked automatically.
     */
    private fun wiping(): Boolean = WipeLatch.closed || wipeAsked.get() != wipeSettled

    /**
     * Plan thread, a wipe's quiesce ([wipePart]): keeps aside the claims a release frees (what is held, and a token made
     * for a code no answer has settled yet, when it is another one), then holds nothing, as after a first install.
     *
     * Added to what is already kept aside, never replacing it: a wipe's later pass quiesces again
     * ([app.encrogram.core.wipe.WipeMachine.MAX_PASSES]), and its step finds memory already empty, so replacing would
     * lose the first pass's claims before the one release ([WipePart.AfterWipe.afterWipe] empties the list).
     */
    private fun quietForWipe() {
        val held = snap.held.claim
        val unsettled = pending?.takeIf { p -> held == null || !held.isFor(p.code, p.device) }
        val kept = toRelease
        toRelease = kept + listOfNotNull(held, unsettled).filter { c -> kept.none { it.isFor(c.code, c.device) } }
        pending = null
        persistedMarkMs = null
        lastAskElapsedMs = null
        PlanLog.i("wipe_quiet")
        hold(Held.Empty)
    }

    // ---- reading ----

    private fun current(): PlanMachine.Decision {
        awaitLoad()
        val s = snap
        val m = clockNow()
        val d = PlanMachine.decide(true, s.held.record, m.trustedMs)
        // The timer that would announce this and write the mark doesn't count deep sleep, so a read asks for both. Only
        // the plan thread writes; [markDueAtMs] moves on with each write, so this asks once a step, not once a read.
        if (d != s.published || m.trustedMs >= markDueAtMs) requestEvaluate()
        return d
    }

    /**
     * Steps the live mark to now and returns it. Both clocks are read inside the update, after the mark it steps: a mark
     * another thread wrote before was taken at an elapsed time no later than this read, so a race between readers can
     * never look like a restart of the phone (which would add the whole time since boot).
     */
    private fun clockNow(): PlanClock.Mark =
        checkNotNull(mark.updateAndGet { PlanClock.step(it, wiring.wallMs(), wiring.elapsedMs()) })

    private fun trustedNow(): Long = clockNow().trustedMs

    /**
     * The first read waits for the load, at most [PlanWiring.loadWaitMs] ([LOAD_WAIT_MS] in production), so a normal start
     * shows no lock screen for a moment. A load slower than that answers "no plan" (fail closed) until it ends, and once
     * that wait has run out no read waits again: reads come in a burst on the main thread at start, and each one waiting
     * its own 2.5 s behind a slow Keystore would risk an ANR. The load's own announcement tells the listeners and the
     * engine when it ends.
     */
    private fun awaitLoad() {
        if (loaded.count == 0L || loadWaitOver) return
        try {
            if (!loaded.await(wiring.loadWaitMs, TimeUnit.MILLISECONDS)) {
                loadWaitOver = true
                PlanLog.w("load_wait_timeout")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun requestEvaluate() {
        if (evaluateQueued.compareAndSet(false, true)) {
            worker.execute {
                evaluateQueued.set(false)
                evaluate()
            }
        }
    }

    // ---- plan thread ----

    /**
     * Reads the file and holds what it says ([PlanStore.Load]). When the Keystore can't open it just now, [onBusy] says
     * what is held: the reload schedule's next state for the first read and the scheduled reloads ([reloadLater]), what
     * was held before for a read on demand ([readAgainIfUnreadable]), so a user's taps never use the schedule up.
     */
    private fun read(onBusy: () -> Held) {
        val result = try {
            store.load(verifier)
        } catch (t: Throwable) {
            PlanLog.crash(t)
            PlanStore.Load.Busy
        }
        when (result) {
            is PlanStore.Load.Found -> {
                val r = result.record
                // A stored mark never moves trusted time back: only a new grant may.
                mark.updateAndGet { PlanClock.merge(it, r.clockMark, wiring.wallMs(), wiring.elapsedMs()) }
                persistedMarkMs = r.clockMs
                PlanLog.i("loaded")
                hold(Held.Plan(r))
            }
            is PlanStore.Load.Stale -> {
                PlanLog.w("record_stale")
                hold(Held.Stale(Claim(result.code, result.device)))
            }
            PlanStore.Load.Absent -> hold(Held.Empty)
            PlanStore.Load.Wiped -> {
                PlanLog.i("record_wiped")
                hold(Held.Empty)
            }
            PlanStore.Load.Lost -> {
                PlanLog.w("record_lost")
                hold(Held.Empty)
            }
            PlanStore.Load.Busy -> {
                PlanLog.w("record_busy")
                hold(onBusy())
            }
        }
    }

    /**
     * Posts the next read of [RELOAD_DELAYS_MS] (the Keystore may come back) and answers [Held.UnreadableRetrying]; once
     * they are all used, [Held.UnreadableGaveUp]. A reload does nothing once something else settled the file (the user
     * removed the plan, a code was activated, a read on demand opened it).
     */
    private fun reloadLater(): Held {
        val delay = RELOAD_DELAYS_MS.getOrNull(reloads++) ?: return Held.UnreadableGaveUp
        main.postDelayed({ worker.execute { if (snap.held === Held.UnreadableRetrying) read { reloadLater() } } }, delay)
        return Held.UnreadableRetrying
    }

    /** A read on demand (a user's call, the app's start) of a file the Keystore couldn't open; the reload schedule stays as it was. */
    private fun readAgainIfUnreadable() {
        val held = snap.held
        if (held === Held.UnreadableRetrying || held === Held.UnreadableGaveUp) read { held }
    }

    /** Holds [held] from now on: decides, announces and sets the timer for it ([evaluate]). */
    private fun hold(held: Held) = evaluate(held)

    /**
     * Decides [next] (what is held from now on; the same by default) again at the trusted time now, announces what changed
     * ([announce]), keeps the file in step (a [Held.Leaving] file removed: deleted or emptied, [PlanStore.remove]; the
     * clock's mark written: [keepMarkOnDisk], at once when the state changed by time), and sets the one timer (unless
     * [schedule] is false: the timer's own tick sets it once, at its end). Readers see the held state and its decision
     * change together, and the first read is let go as soon as they do, not after the file is written.
     */
    private fun evaluate(next: Held = snap.held, schedule: Boolean = true) {
        val held = if (next === Held.Leaving && store.remove() != PlanStore.Removal.KEPT) Held.Empty else next
        val m = clockNow()
        val before = snap
        val after = Snapshot(held, PlanMachine.decide(true, held.record, m.trustedMs))
        snap = after
        loaded.countDown()
        announce(before, after)
        keepMarkOnDisk(held.record, after.published.status.state, m)
        if (schedule) scheduleTimer()
    }

    /**
     * Tells what changed from [before] to [after]. Plan listeners: a new status. The engine: a new grant, or a new record
     * held at all. That second event is its own because a read is ahead of the announcements: while a refresh is out,
     * trusted time can pass the old grant's end and the engine's own read lock it (`lockIfPlanEnded`, its start); a
     * renewal with the same passwords and limits then reads as the grant last announced, and only this unlocks the engine.
     * Its listener is idempotent ([app.encrogram.core.internal.PlanLock.onGrantChange]).
     */
    private fun announce(before: Snapshot, after: Snapshot) {
        val old = before.published
        val new = after.published
        val newStatus = old.status != new.status
        val newRecord = after.held.record.let { it != null && it !== before.held.record }
        val tellEngine = old.grant != new.grant || newRecord
        if (!newStatus && !tellEngine) return
        PlanLog.i("state_" + new.status.state.name.lowercase(Locale.ROOT))
        main.post {
            if (newStatus) SafeDelivery.each(listeners) { it.onPlanChanged(new.status) }
            if (tellEngine) onChange?.let { engine -> SafeDelivery.one { engine.run() } }
        }
    }

    /**
     * Writes the clock's mark into [record]'s file, and sets [markDueAtMs] for readers: one step after this write or
     * attempt. Nothing to write without a record. Written:
     * - at once when the file may not hold the record ([persistedMarkMs] null);
     * - at once when the mark it holds would decide an earlier state than [published] (ACTIVE to GRACE to EXPIRED by time),
     *   so a restart of the phone with the date set back and our server out of reach can't bring an ended plan back. A
     *   mark just written with a new grant or an `ended` answer already decides its own state, so neither is written twice;
     * - else once trusted time is [PERSIST_STEP_MS] past the mark last written.
     */
    private fun keepMarkOnDisk(record: PlanRecord?, published: PlanState, m: PlanClock.Mark) {
        if (record == null) {
            markDueAtMs = Long.MAX_VALUE
            return
        }
        // A wipe runs: nothing is written (the record goes with it), and the next evaluate after it holds none.
        if (wiping()) return
        val persisted = persistedMarkMs
        if (persisted != null && m.trustedMs - persisted < PERSIST_STEP_MS &&
            PlanMachine.decide(true, record, persisted).status.state == published
        ) {
            markDueAtMs = stepAfter(persisted)
            return
        }
        write(record.withClock(m))
        markDueAtMs = stepAfter(m.trustedMs)
    }

    /**
     * Writes [record] (its mark included); false when it couldn't be. What the file is known to hold follows the outcome:
     * after a failed write it may hold nothing of it, so the next evaluate writes it again, not once trusted time is a
     * step past the old mark (which a grant that moved time back would leave far ahead).
     */
    private fun write(record: PlanRecord): Boolean {
        if (wiping()) {
            persistedMarkMs = null
            PlanLog.w("save_refused_wiping")
            return false
        }
        if (store.save(record)) {
            persistedMarkMs = record.clockMs
            return true
        }
        persistedMarkMs = null
        PlanLog.w("save_failed")
        return false
    }

    /** [ms] + [PERSIST_STEP_MS], saturating instead of overflowing. */
    private fun stepAfter(ms: Long): Long = if (ms > Long.MAX_VALUE - PERSIST_STEP_MS) Long.MAX_VALUE else ms + PERSIST_STEP_MS

    /**
     * The one timer, for what is held now: a [Held.Plan] always has one, locked or not (the next change by itself, or the
     * next ask that is wanted and allowed: [PlanMachine.timerDelayMs]); a [Held.Stale] one for its next ask; a
     * [Held.Leaving] one to delete its file again; anything else none. Each call replaces the timer before (its generation
     * moves on).
     */
    private fun scheduleTimer() {
        val gen = timerGen.incrementAndGet()
        // A wipe runs: no timer (what is held goes with it; afterwards nothing is held that needs one).
        if (wiping()) return
        val delay = timerDelayMs() ?: return
        main.postDelayed({
            if (timerGen.get() == gen) worker.execute { if (timerGen.get() == gen) onTimer() }
        }, delay)
    }

    /** [scheduleTimer]'s wait; null: no timer. */
    private fun timerDelayMs(): Long? {
        val now = trustedNow()
        val changeAt: Long?
        val askAt: Long?
        when (val held = snap.held) {
            is Held.Plan -> {
                val d = PlanMachine.decide(true, held.record, now)
                changeAt = d.nextChangeAtMs
                askAt = PlanMachine.refreshAtMs(held.record, d.status.state, now)
            }
            is Held.Stale -> {
                changeAt = null
                askAt = now
            }
            // Nothing changes or is asked; the timer's evaluate tries the removal again ([MAX_TIMER_MS]).
            Held.Leaving -> {
                changeAt = null
                askAt = null
            }
            else -> return null
        }
        return PlanMachine.timerDelayMs(now, changeAt, askAt, askGapLeftMs(), MAX_TIMER_MS)
    }

    /** The timer fired: a change by time is announced first (before any wait on the network), then an ask when it is worth it, then the next timer. */
    private fun onTimer() {
        evaluate(schedule = false)
        autoAsk()
        scheduleTimer()
    }

    /**
     * Asks the server again about what is held when it is worth it ([PlanMachine.refreshWanted]; a stale claim: always)
     * and nothing was asked in the last [AUTO_ASK_GAP_MS]. The timer and the app's start both come here. A failure
     * changes nothing and is only logged.
     */
    private fun autoAsk() {
        if (wiping()) return
        val wanted = when (val held = snap.held) {
            is Held.Plan -> {
                val now = trustedNow()
                PlanMachine.refreshWanted(held.record, PlanMachine.decide(true, held.record, now).status.state, now)
            }
            is Held.Stale -> true
            else -> false
        }
        if (!wanted || askGapLeftMs() > 0) return
        val result = refreshNow()
        PlanLog.i(if (result is SecuredResult.Ok) "auto_refresh_ok" else "auto_refresh_failed")
    }

    /**
     * What is left of [AUTO_ASK_GAP_MS] since the last ask; 0: an automatic ask may go now. Measured on elapsedRealtime,
     * which a new grant can't move back the way it can trusted time.
     */
    private fun askGapLeftMs(): Long {
        val last = lastAskElapsedMs ?: return 0L
        val since = wiring.elapsedMs() - last
        return if (since < 0) 0L else (AUTO_ASK_GAP_MS - since).coerceAtLeast(0L)
    }

    private fun deviceFor(code: String): ByteArray {
        snap.held.claim?.takeIf { it.code == code }?.let { return it.device }
        pending?.takeIf { it.code == code }?.let { return it.device }
        val fresh = ByteArray(PlanRecord.DEVICE_BYTES).also(wiring.random)
        pending = Claim(code, fresh)
        return fresh
    }

    /** Asks the server again about what is held (a record, or a stale claim), answered by the REFRESH column of [PlanAnswers]. */
    private fun refreshNow(): SecuredResult<PlanStatus> {
        readAgainIfUnreadable()
        val claim = snap.held.claim ?: return SecuredResult.Err(SecuredError(Kind.NEEDS_PLAN, PlanMessages.NEEDS_PLAN))
        lastAskElapsedMs = wiring.elapsedMs()
        PlanLog.i("refresh")
        val device = claim.device
        return onGrantAnswer(PlanAnswers.Call.REFRESH, claim.code, device, client.activate(claim.code, device))
    }

    private fun passesNow(create: Boolean): SecuredResult<GuestPasses> {
        val r = snap.held.record ?: return SecuredResult.Err(SecuredError(Kind.NEEDS_PLAN, PlanMessages.NEEDS_PLAN))
        if (r.grant.kind == PlanKind.GUEST) return SecuredResult.Err(SecuredError(Kind.NOT_ALLOWED, PlanMessages.NOT_ON_GUEST))
        if (create) {
            val status = PlanMachine.decide(true, r, trustedNow()).status
            if (!status.unlocked) {
                val message = if (status.state == PlanState.EXPIRED) PlanMessages.ENDED else PlanMessages.NEEDS_PLAN
                return SecuredResult.Err(SecuredError(Kind.NEEDS_PLAN, message))
            }
        }
        return when (val answer = client.passes(r.code, r.device, create)) {
            is PlanClient.Answer.Ok -> SecuredResult.Ok(answer.value)
            is PlanClient.Answer.Refused -> refused(PlanAnswers.Call.PASSES, r.code, r.device, answer.error)
            is PlanClient.Answer.NoAnswer -> noAnswer(answer)
        }
    }

    private fun onGrantAnswer(
        call: PlanAnswers.Call,
        code: String,
        device: ByteArray,
        answer: PlanClient.Answer<SignedGrant>,
    ): SecuredResult<PlanStatus> = when (answer) {
        is PlanClient.Answer.Ok -> adopt(code, device, answer.value)
        is PlanClient.Answer.Refused -> refused(call, code, device, answer.error)
        is PlanClient.Answer.NoAnswer -> noAnswer(answer)
    }

    /** A `200` with a grant: kept only when every check of §4 passes; otherwise it counts as no answer. */
    private fun adopt(code: String, device: ByteArray, answer: SignedGrant): SecuredResult<PlanStatus> {
        // A wipe began while this answer was out: nothing of it is held or written. Its token stays pending, so the
        // wipe's quiesce (queued behind this call) frees the place it may now take ([quietForWipe]).
        if (wiping()) {
            PlanLog.w("answer_during_wipe")
            return SecuredResult.Err(PlanAnswers.unusable())
        }
        val ok = when (val checked = verifier.verify(answer, PlanRecord.deviceTag(device))) {
            is GrantVerifier.Result.Ok -> checked
            is GrantVerifier.Result.Refused -> {
                PlanLog.w("grant_refused_" + checked.reason.name.lowercase(Locale.ROOT))
                return SecuredResult.Err(PlanAnswers.unusable())
            }
        }
        // A grant signed before the one this phone already holds for the same code and token is an old answer played
        // again: it could bring back an earlier end or move trusted time back, so it counts as no answer. (A stale
        // record's grant can't be read, so there is nothing to compare with.)
        val heldRecord = snap.held.record?.takeIf { it.isFor(code, device) }
        if (heldRecord != null && ok.grant.iatMs < heldRecord.grant.iatMs) {
            PlanLog.w("grant_older")
            return SecuredResult.Err(PlanAnswers.unusable())
        }
        // Our server sends a grant only while the plan is live (§8), so a phone that reads this one as already over has
        // its clock set ahead. Nothing is kept (the token stays pending, so a second try takes no second place), and the
        // user is told what to fix instead of "ended".
        val wall = wiring.wallMs()
        if (wall > ok.grant.graceEndMs) {
            PlanLog.w("clock_ahead")
            return SecuredResult.Err(PlanAnswers.clockAhead())
        }
        // A newly verified grant is the one thing that may move trusted time back (to the server's time).
        val m = PlanClock.adopt(ok.grant.iatMs, wall, wiring.elapsedMs())
        mark.set(m)
        val record = PlanRecord(code, device, ok.grantBytes, ok.sig, ok.kid, ok.smp, ok.xftp, m.trustedMs, m.trustedMs, m.elapsedMs, false, ok.grant)
        pending = null
        // The file must never keep a plan this phone let go of. When the new record can't be written, a file this phone
        // let go of is removed instead, so a restart finds no plan rather than that one: a removed plan waiting to go
        // ([Held.Leaving]), or another code's record or stale file (activate frees its place after this answer). A file
        // of this same code and token stays (the same plan, older), and so does one that couldn't be read: it may be
        // this phone's own plan, which a restart with the Keystore back should still find.
        val before = snap.held
        val letGo = before === Held.Leaving || before.claim?.isFor(code, device) == false
        if (!write(record) && letGo) store.remove()
        hold(Held.Plan(record))
        return SecuredResult.Ok(snap.published.status)
    }

    private fun <T> refused(call: PlanAnswers.Call, code: String, device: ByteArray, error: ServerError): SecuredResult<T> {
        val outcome = PlanAnswers.refused(call, error)
        PlanLog.w("refused_" + error.name.lowercase(Locale.ROOT))
        val held = snap.held
        if (held.claim?.isFor(code, device) == true) {
            when (outcome.effect) {
                PlanAnswers.Effect.REMOVE -> removeLocal()
                // A stale claim has no grant to mark: it stays as it is and is asked again later.
                PlanAnswers.Effect.MARK_ENDED -> held.record?.let { markEnded(it) }
                PlanAnswers.Effect.NONE -> Unit
            }
        }
        return SecuredResult.Err(outcome.error)
    }

    private fun <T> noAnswer(answer: PlanClient.Answer.NoAnswer): SecuredResult<T> {
        PlanLog.w("no_answer_" + answer.why.name.lowercase(Locale.ROOT), answer.status.takeIf { it > 0 })
        return SecuredResult.Err(PlanAnswers.noAnswer(answer.why, answer.status))
    }

    /** Frees [claim]'s place on its code if the server can be reached now. Best effort: an unanswered call is only logged. */
    private fun release(claim: Claim) {
        val released = client.release(claim.code, claim.device)
        PlanLog.i(if (released is PlanClient.Answer.Ok) "released" else "release_no_answer")
    }

    /**
     * The plan leaves this phone: [evaluate] removes its file ([PlanStore.remove]: deleted, or emptied when it can't be),
     * and keeps [Held.Leaving] while both fail.
     */
    private fun removeLocal() {
        persistedMarkMs = null
        hold(Held.Leaving)
    }

    /**
     * The server said `ended` (§5): [r] marked so is written and held. A record already marked stays exactly as it is:
     * an EXPIRED plan is asked about every [AUTO_ASK_GAP_MS], and each `ended` after the first changes nothing, so it
     * writes, holds and announces nothing either.
     */
    private fun markEnded(r: PlanRecord) {
        if (r.endedByServer) return
        val ended = r.markedEnded().withClock(clockNow())
        write(ended)
        hold(Held.Plan(ended))
    }

    private fun <T> reply(callback: SecuredCallback<T>, result: SecuredResult<T>) {
        main.post { SafeDelivery.one { callback.onResult(result) } }
    }

    companion object {
        /** `noBackupFilesDir/encrogram_plan/`: outside the Secured folder that Reset and Delete wipe ([PlanStore]). */
        const val DIR = "encrogram_plan"
        const val FILE = "plan.bin"

        /**
         * How long the first read waits for the load (Keystore retries can take about 3 s; this stays clear of an ANR). Only
         * once: after a wait that ran out, reads answer at once until the load ends ([awaitLoad]). Tests pass a shorter one
         * ([PlanWiring.loadWaitMs]).
         */
        const val LOAD_WAIT_MS = 2_500L

        /** The timer never waits longer than this, so a late timer or a clock change is caught within the hour. */
        const val MAX_TIMER_MS = 60L * 60 * 1000

        /**
         * An automatic ask (the timer's, the app start's) goes out at least this long after the last ask, automatic or the
         * user's refresh: an ask that keeps failing can't spin, and one phone asks at most four times an hour by itself
         * (plus the engine's [renew], which its own gate holds to once per 10 minutes).
         */
        const val AUTO_ASK_GAP_MS = 15L * 60 * 1000

        /**
         * The clock's mark is written to disk by the first evaluate (the timer's, or one a read asks for) once it has moved
         * this much since the last write, and at once when the plan's state changes ([keepMarkOnDisk]). Short, because the
         * write is one small sealed file and the step is what a restart of the phone can lose.
         */
        const val PERSIST_STEP_MS = 5L * 60 * 1000

        /** Reading a record the Keystore couldn't open just now is tried again after these pauses; then a typed code goes ahead. */
        internal val RELOAD_DELAYS_MS = longArrayOf(5_000, 30_000, 120_000)
    }
}
