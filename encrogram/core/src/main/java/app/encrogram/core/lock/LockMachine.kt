package app.encrogram.core.lock

import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.LockState
import app.encrogram.core.plan.PlanClock

/**
 * The one way every secret typed into Secured is judged ([app.encrogram.core.api.LockAccess.attempt]). Pure: the disk
 * and the wipe are effects the caller runs ([attempt]'s `run`), in the order this machine asks for them.
 *
 * Decision table, in this fixed order (`D`: a duress code is set and [attempt]'s `typed` matches it; `W`: a wipe is
 * installed to run it ([attempt]'s `canWipe`); counted: [LockPurpose.PASSCODE] and [LockPurpose.GROUP_OPEN], per group;
 * [LockPurpose.GROUP_LINK] is never counted). `runs`: key stretches (PBKDF2) on a phone WITH a passcode, the same whether
 * or not a duress code is set; with no passcode there is no duress code and no decoy, one fewer:
 *
 * ```
 * row | D   | W   | purpose    | a wait runs | check(typed) | effects, in order              | answer               | record after  | runs
 * ----+-----+-----+------------+-------------+--------------+--------------------------------+----------------------+---------------+-----
 *  1  | yes | yes | any        | any         | not run      | Wipe                           | WIPED                | unchanged     | 1
 *  1b | yes | no  | any        | as below    | as below     | NoWipe, then rows 2 to 7       | as rows 2 to 7       | as rows 2 to 7| as below
 *  2  | no  | -   | counted    | yes         | not run      | none                           | WAIT(next try)       | unchanged     | 1
 *  3  | no  | -   | counted    | no          | right        | Count(failed+1), then Clear    | OPENED               | count cleared | 2
 *  4  | no  | -   | counted    | no          | wrong        | Count(failed+1)                | WRONG(next try|null) | counted       | 2
 *  5  | no  | -   | counted    | no          | not run      | Count fails (run throws)       | (the throw)          | unchanged     | 1
 *  6  | no  | -   | GROUP_LINK | -           | right        | none                           | OPENED               | unchanged     | 2
 *  7  | no  | -   | GROUP_LINK | -           | wrong        | none                           | WRONG                | unchanged     | 2
 * ```
 *
 * - Row 1 comes before any wait: a wait must not shield an attacker from the duress code, and the duress code must work
 *   while a wait runs.
 * - The duress compare always runs first, on a phone with a passcode: against the duress code, or, with none set, against
 *   a decoy of the passcode's cost ([CodeCheck.decoy], its answer ignored). So the time an attempt takes, a wait's
 *   answer included, never tells whether a duress code is set (review rk1, finding 2). The decoy costs what the duress
 *   code would while both were made with the same round count (the build's [CodeCheck.ITERATIONS]). The runs count the
 *   purpose's check as one stretch (the passcode's and a group's are); a typed code that can't be turned into bytes
 *   (empty, broken text) costs none anywhere.
 * - Row 1b: a build with no wipe installed never answers WIPED (nothing would be erased); the attempt goes on as if no
 *   duress code had matched, which for the passcode is a wrong code, counted.
 * - Rows 3 to 5: the count is written and synced BEFORE the check runs ([Effect.Count]); a count that can't be written
 *   stops the attempt unchecked, so killing the app between the check and the write gains nothing.
 * - "next try" is [AttemptPolicy.nextTryAtMs] on the lock's own clock (`now`, [LockClock]); [LockService] turns it into
 *   wall-clock time for display.
 */
internal object LockMachine {

    sealed class Effect {
        /** Write and sync [record] (the attempt counted) BEFORE the check; a failure throws out of [attempt], unchecked. */
        class Count(val record: LockRecord) : Effect()

        /** Write [record] (the count cleared by a right answer). Best effort: a count left on disk only means a wait sooner. */
        class Clear(val record: LockRecord) : Effect()

        /** The duress code: erase Secured on this phone. */
        object Wipe : Effect()

        /** The duress code with no wipe installed (row 1b): log it; the attempt goes on. */
        object NoWipe : Effect()
    }

    /** What one attempt led to: the [answer], the record as it now stands, and the effects that were run, in order. */
    class Outcome(val answer: LockAnswer, val record: LockRecord, val effects: List<Effect>)

    fun counted(purpose: LockPurpose): Boolean = purpose != LockPurpose.GROUP_LINK

    /**
     * Judges [typed] for [purpose] at [now] (the lock clock's mark) by the table above. [check] is the purpose's own check;
     * [run] runs each effect at once, in order (it throws to stop the attempt). [typed] is only read.
     *
     * @param groupChatId the group for [LockPurpose.GROUP_OPEN] (required there); ignored otherwise.
     * @param canWipe a wipe is installed to run the duress code's [Effect.Wipe] (`W` in the table).
     * @param matches checks [typed] against a stored value or the decoy: the one key stretch of the duress compare. A seam
     *   for tests that count the stretches.
     */
    fun attempt(
        record: LockRecord,
        now: PlanClock.Mark,
        purpose: LockPurpose,
        groupChatId: Long?,
        typed: CharArray,
        check: (CharArray) -> Boolean,
        run: (Effect) -> Unit,
        canWipe: Boolean = true,
        matches: (CodeCheck.Value, CharArray) -> Boolean = { value, code -> value.matches(code) },
    ): Outcome {
        require(purpose != LockPurpose.GROUP_OPEN || groupChatId != null) { "group" }
        val effects = ArrayList<Effect>(2)
        fun runEffect(effect: Effect) {
            run(effect)
            effects.add(effect)
        }

        // Rows 1 and 1b.
        if (duressTyped(record, typed, matches)) {
            if (canWipe) {
                runEffect(Effect.Wipe)
                return Outcome(LockAnswer.WIPED, record, effects)
            }
            runEffect(Effect.NoWipe)
        }

        // Rows 6 and 7.
        if (!counted(purpose)) {
            val answer = if (check(typed)) LockAnswer.OPENED else LockAnswer(LockAnswer.Result.WRONG)
            return Outcome(answer, record, effects)
        }

        // Row 2.
        val before = record.attempts(purpose, groupChatId)
        val waitUntil = AttemptPolicy.nextTryAtMs(before)
        if (waitUntil != null && now.trustedMs < waitUntil) {
            return Outcome(LockAnswer(LockAnswer.Result.WAIT, waitUntil), record, effects)
        }

        // Row 5 when this throws.
        val failed = if (before.failed == Int.MAX_VALUE) before.failed else before.failed + 1
        val counted = record.withAttempts(purpose, groupChatId, Attempts(failed, now.trustedMs)).copy(clock = now)
        runEffect(Effect.Count(counted))

        // Rows 3 and 4.
        if (check(typed)) {
            val cleared = counted.withAttempts(purpose, groupChatId, Attempts.NONE)
            runEffect(Effect.Clear(cleared))
            return Outcome(LockAnswer.OPENED, cleared, effects)
        }
        val next = AttemptPolicy.nextTryAtMs(Attempts(failed, now.trustedMs))
        return Outcome(LockAnswer(LockAnswer.Result.WRONG, next), counted, effects)
    }

    /**
     * `D` in the table: [typed] is the duress code. With a passcode and no duress code, the same stretch on a decoy, its
     * answer ignored; with no passcode there can be no duress code, and nothing runs.
     */
    private fun duressTyped(record: LockRecord, typed: CharArray, matches: (CodeCheck.Value, CharArray) -> Boolean): Boolean {
        record.duress?.let { return matches(it, typed) }
        val passcode = record.passcode ?: return false
        matches(CodeCheck.decoy(passcode.iterations), typed)
        return false
    }
}

/**
 * The passcode session and the groups opened in it, as one immutable value. Memory only: a new process starts from the
 * file ([started]). Pure; [LockService] holds the current one and swaps it whole.
 *
 * Transitions (`marks`: the groups opened with their "password to open"; `away`: the lock clock when the app left the
 * screen):
 *
 * ```
 * event                       | OFF                | LOCKED               | UNLOCKED                                        | BROKEN
 * ----------------------------+--------------------+----------------------+-------------------------------------------------+--------
 * started(no file/no passcode)| -> OFF             |                      |                                                 |
 * started(passcode)           | -> LOCKED          |                      |                                                 |
 * started(unreadable)         | -> BROKEN          |                      |                                                 |
 * opened(PASSCODE)            | OFF                | UNLOCKED             | UNLOCKED                                        | BROKEN
 * opened(GROUP_OPEN, g)       | OFF, marks + g     | LOCKED (no mark)     | UNLOCKED, marks + g                             | BROKEN (no mark)
 * opened(GROUP_LINK)          | unchanged          | unchanged            | unchanged                                       | unchanged
 * lockNow                     | OFF (nothing)      | LOCKED, marks none   | LOCKED, marks none                              | BROKEN
 * background(t)               | away = t           | away = t             | lockAfter 0: LOCKED, marks none; else away = t  | away = t
 * foreground(t2)              | away none          | away none            | t2 >= away + lockAfter: LOCKED, marks none;     | away none
 *                             |                    |                      | else UNLOCKED; away none                        |
 * closeGroup(g)               | marks - g          | marks - g            | marks - g                                       | marks - g
 * passcodeSet                 | -> UNLOCKED        | -> UNLOCKED          | UNLOCKED                                        | (refused before)
 * passcodeRemoved             | OFF                | -> OFF               | -> OFF                                          | (refused before)
 * wiped                       | -> ERASING: LOCKED, marks none, away none (every state)
 * ```
 *
 * ERASING ([WIPED], [erasing] true) is LOCKED for everyone who reads it ([contentLocked]) and every event above leaves
 * it as it is: from the duress code's answer, and from the wipe's quiesce, until the lock reads its file again after the
 * wipe ([started]: OFF on a phone erased). So the engine hands out no content while a wipe runs (review rk1).
 *
 * A second background before a foreground keeps the first time (the app has been away since then). With no passcode the
 * marks live until [closeGroup] or the process ends. A group isn't marked open while the session is locked: the
 * passcode comes first, and the group asks again after it.
 */
internal data class LockSession(
    val state: LockState,
    val openGroups: Set<Long> = emptySet(),
    val awayAtMs: Long? = null,
    /** A wipe has begun: locked, and no event changes it until [started] (see the class). */
    val erasing: Boolean = false,
) {
    /** The engine hands out no content and the screens show the lock view. */
    val contentLocked: Boolean get() = state == LockState.LOCKED || state == LockState.BROKEN

    fun opened(purpose: LockPurpose, groupChatId: Long?): LockSession = when {
        erasing -> this
        purpose == LockPurpose.PASSCODE -> if (state == LockState.LOCKED || state == LockState.UNLOCKED) copy(state = LockState.UNLOCKED) else this
        purpose == LockPurpose.GROUP_OPEN -> if (!contentLocked && groupChatId != null) copy(openGroups = openGroups + groupChatId) else this
        else -> this
    }

    fun lockNow(): LockSession =
        if (!erasing && (state == LockState.LOCKED || state == LockState.UNLOCKED)) copy(state = LockState.LOCKED, openGroups = emptySet()) else this

    fun background(nowMs: Long, lockAfterSeconds: Int): LockSession {
        if (erasing) return this
        val away = if (awayAtMs == null) copy(awayAtMs = nowMs) else this
        return if (state == LockState.UNLOCKED && lockAfterSeconds == 0) away.lockNow() else away
    }

    fun foreground(nowMs: Long, lockAfterSeconds: Int): LockSession {
        if (erasing) return this
        val since = awayAtMs
        val back = copy(awayAtMs = null)
        val ended = state == LockState.UNLOCKED && since != null && nowMs - since >= lockAfterSeconds * 1_000L
        return if (ended) back.lockNow() else back
    }

    fun closeGroup(groupChatId: Long): LockSession = if (erasing) this else copy(openGroups = openGroups - groupChatId)

    fun passcodeSet(): LockSession = if (erasing) this else copy(state = LockState.UNLOCKED)

    fun passcodeRemoved(): LockSession = if (erasing) this else copy(state = LockState.OFF)

    companion object {
        /** Before the file is read: locked (fail closed). A phone with no file reads it at once, with no Keystore. */
        val LOADING = LockSession(LockState.LOCKED)

        val BROKEN = LockSession(LockState.BROKEN)

        /** A wipe has begun (the duress code's answer, or the wipe's quiesce): ERASING, locked until [started]. */
        val WIPED = LockSession(LockState.LOCKED, erasing = true)

        /** A process start (or a read again) with [record] on disk; null: no file. */
        fun started(record: LockRecord?): LockSession =
            LockSession(if (record?.passcode != null) LockState.LOCKED else LockState.OFF)
    }
}
