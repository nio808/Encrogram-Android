package app.encrogram.core.wipe

import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.WipeReach
import app.encrogram.core.api.WipeState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * "Erase Secured on this phone" as one explicit machine ([app.encrogram.core.api.SecuredWipe] is the rule). Pure: the
 * thread it runs on and the steps that touch the disk are passed in ([WipeService] in production, fakes in tests); the
 * parts ([WipePart]) are asked for again at each step that uses them, so a part registered while a wipe runs (the
 * engine is built lazily) is still stopped and reopened.
 *
 * | State      | Entered once                                  | Next                                                          |
 * |------------|-----------------------------------------------|---------------------------------------------------------------|
 * | IDLE       | -                                             | [wipe], ON THE CALLER'S THREAD: [WipeLatch] closes, the marker is written and synced with the wipe's reach, and with [WipeReach.EVERYTHING] the note of what is owed on our server ([Steps.noteOwed]); the rest goes to the machine's thread |
 * | UNFINISHED | a marker is on disk that no wipe has finished: one a dead process left that the start couldn't finish ([unfinishedAtStart]), or a wipe of this process whose last pass didn't get everything | as IDLE. [wipeState] stays UNFINISHED, so the screens keep their cover |
 * | MARKED     | the marker step ran (first pass), or the latch closed again and the marker was found or written (a later pass) | first pass only: [Steps.started] (the screens); then every key destroyed, once no note is being written (a join with EVERYTHING that came first writes its marker and note before the keys go) |
 * | KEYS_GONE  | the keys step ran                             | each part quiesced in turn, each waited for at most [partWaitMs]; then any part registered meanwhile |
 * | QUIET      | every part answered (or its wait ran out)     | the folders and preferences deleted, the keys once more       |
 * | FILES_GONE | the files step ran                            | the marker removed only if keys, files and every quiesce all went; [WipeLatch] opens; each part reopened in turn (a part registered since the quiesce is quiesced first) |
 * | REOPENED   | every part answered (or its wait ran out)     | the pass got everything: IDLE. Not, and fewer than [MAX_PASSES] passes ran: MARKED again (the next pass). Else UNFINISHED. On IDLE or UNFINISHED: [Steps.ended], every joined callback, then each [WipePart.AfterWipe] |
 *
 * [wipeState] reads this table for the screens: RUNNING from [wipe] until the end is decided (every pass included),
 * then IDLE or UNFINISHED (set before [Steps.ended] and the callbacks, so whoever hears the end reads it).
 *
 * Rules:
 * - [wipe] returns only once the marker is written and synced, so an answer given after it (the duress code's WIPED)
 *   never comes before the marker: a process killed right after the answer still finishes the wipe at its next start.
 * - A step that fails is logged and the machine goes on, so a state says the step ran, not that it worked. Keys or files
 *   that didn't all go, a part that didn't answer its quiesce in time (an upload still in flight may write after the
 *   latch opens again), or a marker that couldn't be removed make the pass incomplete; the marker stays.
 * - Passes: the machine is the one owner of trying again. An incomplete pass is followed by another, at most
 *   [MAX_PASSES] in all, each the whole run from MARKED: the latch closes again ([WipeLatch.close] moves its generation
 *   on each time, so late writes begun before or during the earlier pass are dropped), the marker is written again (with
 *   the wipe's reach) only if it is missing, the keys and the files are tried again, and every part, reopened at the end
 *   of the last pass, is quiesced again. The screens hear [Steps.started] once (first pass) and [Steps.ended] once (after the last); joined
 *   callbacks and [WipePart.AfterWipe] come once, at the end. Each wait has its own latch, so a late answer to an earlier
 *   pass's quiesce or reopen never counts as a later pass's.
 * - After the last pass, still incomplete: [SecuredError.Kind.STORAGE] [INCOMPLETE], UNFINISHED. A later [wipe] (the
 *   screens offer it) runs the passes again; the next start tries too ([app.encrogram.core.api.SecuredWipes.install]).
 * - [WipeLatch] is closed before the marker is written and opened only after the files step of each pass, whatever
 *   happened in between: no store writes a Secured file or makes a key meanwhile.
 * - A [wipe] while one runs (any pass) joins it: its callback comes at the same end, with the same answer.
 * - [WipePart.AfterWipe.afterWipe] comes last, once per wipe, after the callbacks (it may go to the network: the plan's
 *   release, and the engine asking for a round of what [Steps.noteOwed] noted).
 * - [WipeReach.EVERYTHING] (the duress code): the marker says EVERYTHING (review rk6 S1: a start that finishes the wipe
 *   notes first), then the note of what is owed on our server ([Steps.noteOwed], [OwedErase]) is written on the caller's
 *   thread, before [wipe] returns, so the duress code's WIPED never comes before either. A note that fails is logged and
 *   the wipe goes on: it never waits for the network and never fails for this. [WipeReach.THIS_PHONE] writes none, and
 *   nothing here ever removes one. The marker's reach only widens ([WipeMarker]).
 * - Join rule (F7, F9): a [wipe] with EVERYTHING that joins a running wipe of either reach, as long as that wipe's first
 *   keys step hasn't begun, makes it EVERYTHING on its own thread before it returns: the marker says so first, then the
 *   note; the keys step waits for both ([owedLock], which the first call's marker step holds too, so neither narrows the
 *   other's marker). Once the keys step has begun the ids can't be read any more (their keys go first): the join logs
 *   `wipe_owed_too_late`, writes nothing (not the marker either: the pass may already have removed it), and joins as any
 *   other. What an earlier note owes stays either way.
 */
internal class WipeMachine(
    private val onWorker: (() -> Unit) -> Unit,
    private val steps: Steps,
    private val parts: () -> List<WipePart>,
    private val partWaitMs: Long = PART_WAIT_MS,
    unfinishedAtStart: Boolean = false,
) {
    /** What touches the disk and the screens. Any thread (the machine's); each may throw (logged as failed). */
    interface Steps {
        /**
         * Writes and syncs the marker with [reach] (one that says EVERYTHING stays so: [WipeMarker]); false when it
         * couldn't be. Runs on the thread that called [wipe] (a later pass's on the machine's).
         */
        fun writeMarker(reach: WipeReach): Boolean

        /**
         * [WipeReach.EVERYTHING] only, before any key is destroyed: reads the 12-word backup's server ids and adds them to
         * the note of what is owed on our server ([OwedErase]), synced. False when they couldn't all be read or written
         * (logged; the wipe goes on). Runs on the thread that called [wipe].
         */
        fun noteOwed(): Boolean

        /** True when the marker is on disk (a later pass writes it only when it is missing). */
        fun hasMarker(): Boolean

        /** The screens hear that a wipe started. */
        fun started()

        fun destroyKeys(): Boolean

        fun deleteFiles(): Boolean

        /** True when no marker is left. */
        fun removeMarker(): Boolean

        /** The screens hear that the wipe ended: null, or why not everything went. */
        fun ended(error: SecuredError?)
    }

    enum class State { IDLE, UNFINISHED, MARKED, KEYS_GONE, QUIET, FILES_GONE, REOPENED }

    /** What one pass got; [parts]: those it reopened. */
    private class Pass(val complete: Boolean, val parts: List<WipePart>, val reopenError: SecuredError?)

    @Volatile
    var state: State = if (unfinishedAtStart) State.UNFINISHED else State.IDLE
        private set

    // ---- guarded by this ----
    private var running = false
    private val joined = ArrayList<(SecuredError?) -> Unit>()
    /** Counts wipes begun (a join takes the running one's number): which wipe a join's note belongs to. */
    private var wipeCount = 0L

    /**
     * The note and the keys step's start, one at a time (the join rule in the class comment). Its own lock, not this
     * machine's: [wipeState] takes that one from the main thread, and a note may wait for the Keystore.
     */
    private val owedLock = Any()

    /** The wipe whose first keys step has begun: a note for it comes too late. Guarded by [owedLock]. */
    private var keysBegunIn = 0L

    /** The wipe that reaches EVERYTHING (its first call asked, or a join made it so): its marker says so. Guarded by [owedLock]. */
    private var everythingIn = 0L

    /** The table at [WipeState]: RUNNING from [wipe] until the end is decided, UNFINISHED after one that didn't get everything. */
    val wipeState: WipeState
        get() = synchronized(this) {
            when {
                running -> WipeState.RUNNING
                state == State.UNFINISHED -> WipeState.UNFINISHED
                else -> WipeState.IDLE
            }
        }

    /** [wipeState] is not IDLE. */
    val wiping: Boolean get() = wipeState != WipeState.IDLE

    /**
     * Starts a wipe, or joins the one running. Before it returns, the latch is closed and the marker written with [reach]
     * (on this thread), and with [WipeReach.EVERYTHING] the note of what is owed on our server (a join's too, after it
     * made the marker say EVERYTHING, unless it came too late: the class comment); the rest runs on the machine's. [done]
     * gets null or the error, on the machine's thread.
     */
    fun wipe(reach: WipeReach = WipeReach.THIS_PHONE, done: (SecuredError?) -> Unit) {
        val (first, number) = synchronized(this) {
            joined.add(done)
            if (running) {
                false to wipeCount
            } else {
                running = true
                wipeCount++
                true to wipeCount
            }
        }
        if (!first) {
            WipeLog.i("joined")
            if (reach == WipeReach.EVERYTHING) joinEverything(number)
            return
        }
        WipeLatch.close()
        mark(number, reach)
        move(State.MARKED)
        val began = AtomicBoolean(false)
        val rest = { if (began.compareAndSet(false, true)) run(number) }
        try {
            onWorker(rest)
        } catch (t: Throwable) {
            if (t !is RejectedExecutionException) WipeLog.crash(t)
            // The wipe thread is gone (never in production): run here rather than leave the latch closed.
            rest()
        }
    }

    /** The machine's thread, from MARKED on: the passes of wipe [wipe] (its [wipeCount]), then the end. */
    private fun run(wipe: Long) {
        var number = 1
        var pass = pass(number, wipe)
        while (!pass.complete && number < MAX_PASSES) {
            number++
            again(number, wipe)
            pass = pass(number, wipe)
        }
        end(pass)
    }

    /**
     * The first call's step on its own thread: the marker with the reach of wipe [wipe] (EVERYTHING when [reach] is, or a
     * join already made it so), then with EVERYTHING the note. Under [owedLock], like a join's ([joinEverything]).
     */
    private fun mark(wipe: Long, reach: WipeReach) {
        synchronized(owedLock) {
            if (reach == WipeReach.EVERYTHING) everythingIn = wipe
            attempt("marker") { steps.writeMarker(reachOf(wipe)) }
            if (reach == WipeReach.EVERYTHING) attempt("owed") { steps.noteOwed() }
        }
    }

    /**
     * A join with EVERYTHING (the join rule in the class comment): unless the first keys step of wipe [wipe] has begun, the
     * marker says EVERYTHING, then [Steps.noteOwed]. Under [owedLock], so that keys step waits for both.
     */
    private fun joinEverything(wipe: Long) {
        synchronized(owedLock) {
            if (keysBegunIn == wipe) {
                WipeLog.w("owed_too_late")
                return
            }
            if (everythingIn != wipe) {
                everythingIn = wipe
                attempt("marker") { steps.writeMarker(WipeReach.EVERYTHING) }
            }
            attempt("owed") { steps.noteOwed() }
        }
    }

    /** What wipe [wipe]'s marker says. */
    private fun reachOf(wipe: Long): WipeReach =
        synchronized(owedLock) { if (everythingIn == wipe) WipeReach.EVERYTHING else WipeReach.THIS_PHONE }

    /** Right before a keys step of wipe [wipe]: from now on a note for it comes too late. Waits for one being written. */
    private fun keysBegin(wipe: Long) {
        synchronized(owedLock) { keysBegunIn = wipe }
    }

    /** Pass [number] of wipe [wipe] at MARKED: the latch closed again, and the marker written (its reach) only if it went missing. */
    private fun again(number: Int, wipe: Long) {
        WipeLog.w("pass_$number")
        WipeLatch.close()
        if (!attempt("marker_missing") { steps.hasMarker() }) attempt("marker") { steps.writeMarker(reachOf(wipe)) }
        move(State.MARKED)
    }

    /** One pass ([number]) of wipe [wipe] from MARKED to REOPENED. */
    private fun pass(number: Int, wipe: Long): Pass {
        var keys = false
        var files = false
        var quiet = false
        var markerGone = false
        val quiesced = ArrayList<WipePart>()
        try {
            if (number == 1) {
                WipeLog.w("start", partsNow().size)
                attempt("started") { steps.started(); true }
            }
            keysBegin(wipe)
            keys = attempt("keys") { steps.destroyKeys() }
            move(State.KEYS_GONE)
            quiet = quiesceAll(quiesced)
            move(State.QUIET)
            files = attempt("files") { steps.deleteFiles() }
            move(State.FILES_GONE)
            if (keys && files && quiet) markerGone = attempt("marker_remove") { steps.removeMarker() } else WipeLog.e("marker_kept")
        } finally {
            WipeLatch.open()
        }
        val parts = partsNow()
        var reopenError: SecuredError? = null
        for (part in parts) {
            // Registered after the quiesce step: stopped first, so it too comes back as after a first install.
            if (quiesced.none { it === part }) quiesce(part)
            val e = reopen(part)
            if (reopenError == null) reopenError = e
        }
        move(State.REOPENED)
        return Pass(keys && files && quiet && markerGone, parts, reopenError)
    }

    /** After the last pass: IDLE or UNFINISHED, then the screens, the callbacks and the after-wipe calls, once each. */
    private fun end(pass: Pass) {
        val error = if (pass.complete) pass.reopenError else SecuredError(SecuredError.Kind.STORAGE, INCOMPLETE)
        val callbacks = synchronized(this) {
            state = if (pass.complete) State.IDLE else State.UNFINISHED
            running = false
            ArrayList(joined).also { joined.clear() }
        }
        WipeLog.w(if (error == null) "done" else "done_with_error")
        attempt("ended") { steps.ended(error); true }
        for (done in callbacks) attempt("callback") { done(error); true }
        for (part in pass.parts) if (part is WipePart.AfterWipe) attempt("after_wipe") { part.afterWipe(); true }
    }

    /** The parts registered now; none when asking throws. */
    private fun partsNow(): List<WipePart> = try {
        parts()
    } catch (t: Throwable) {
        WipeLog.crash(t)
        emptyList()
    }

    /**
     * Quiesces every part in turn, then once more any part registered while the first ones stopped. Adds each to
     * [quiesced]; true when every one answered in time.
     */
    private fun quiesceAll(quiesced: MutableList<WipePart>): Boolean {
        var quiet = true
        repeat(2) {
            for (part in partsNow()) {
                if (quiesced.any { it === part }) continue
                quiesced.add(part)
                if (!quiesce(part)) quiet = false
            }
        }
        return quiet
    }

    private fun move(next: State) {
        state = next
        WipeLog.i("state_" + next.name.lowercase())
    }

    /** True when [part] said it is quiet within [partWaitMs]. Its own latch: an earlier pass's late answer doesn't count. */
    private fun quiesce(part: WipePart): Boolean {
        val quiet = CountDownLatch(1)
        if (!attempt("quiesce_" + part.name) { part.quiesce { quiet.countDown() }; true }) return false
        if (await(quiet)) return true
        WipeLog.e("quiesce_timeout_" + part.name)
        return false
    }

    /** Null when [part] says it is back; its error, or [NOT_REOPENED] when it threw or didn't answer in time. */
    private fun reopen(part: WipePart): SecuredError? {
        val back = CountDownLatch(1)
        val answer = AtomicReference<SecuredError?>(null)
        val asked = attempt("reopen_" + part.name) {
            part.reopen { e ->
                answer.set(e)
                back.countDown()
            }
            true
        }
        if (!asked) return SecuredError(SecuredError.Kind.ENGINE, NOT_REOPENED)
        if (!await(back)) {
            WipeLog.e("reopen_timeout_" + part.name)
            return SecuredError(SecuredError.Kind.ENGINE, NOT_REOPENED)
        }
        return answer.get()
    }

    private fun await(latch: CountDownLatch): Boolean = try {
        latch.await(partWaitMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }

    private inline fun attempt(tag: String, block: () -> Boolean): Boolean {
        val ok = try {
            block()
        } catch (t: Throwable) {
            WipeLog.crash(t)
            false
        }
        if (!ok) WipeLog.e(tag)
        return ok
    }

    companion object {
        /** How long one part gets to quiesce, and to reopen, before the machine goes on without it. */
        const val PART_WAIT_MS = 20_000L

        /** Passes one wipe makes at most before it ends UNFINISHED (the first included). */
        const val MAX_PASSES = 3

        /**
         * Keys or files that couldn't all be erased, or a part that didn't stop in time, after every pass
         * ([SecuredError.Kind.STORAGE]). The marker stays for the next start.
         */
        const val INCOMPLETE = "Some Secured data couldn't be erased on this phone. Encrogram tries again the next time it starts."

        /** A part that didn't come back after the wipe (the engine's own start error comes through instead when it has one). */
        const val NOT_REOPENED = "Secured was erased but couldn't start again. Close Encrogram and open it again."
    }
}
