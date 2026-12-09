package app.encrogram.core.plan

/**
 * The time a plan's end is judged against (docs/plan-protocol.md §4; research/monetization.md §13 "Clock"). The phone's
 * wall clock alone can't be trusted with that: set back by hand, it would stretch a plan for as long as it stays back.
 *
 * So trusted time is a [Mark] of two numbers, the way `RetentionClock` keeps its own: the trusted time, and
 * `SystemClock.elapsedRealtime` when it was taken. elapsedRealtime counts deep sleep and nobody can set it, so it says
 * how much time really passed since the mark. The rules ([step]), nothing else:
 * - no mark yet: the wall clock as it is;
 * - same boot (elapsedRealtime at or past the mark's): the mark plus the time that passed since it, or the wall clock
 *   when that is later. A wall clock set back changes nothing: trusted time keeps running, so the plan still ends;
 * - the phone restarted (elapsedRealtime below the mark's, it started again from zero): the mark plus the time since
 *   boot (at least that much has passed), or the wall clock when that is later. The time between the last mark written
 *   to disk and the restart, and the time the phone was off, are not counted;
 * - it never comes out below the mark;
 * - a newly verified grant's `iat` (the server's time when it signed) is the only thing that may move it back
 *   ([adopt]), which is how a phone whose clock was once set far ahead recovers: the user fixes the clock, the next
 *   grant brings trusted time back to the server's time (never behind the wall clock).
 *
 * A phone whose clock is still set far ahead stays ahead (its plan ends early) until the clock is fixed: the wall clock
 * may always move trusted time forward. A phone that restarted after its elapsedRealtime passed the stored mark's (up
 * longer than the process that wrote it) counts only the difference, which is less than really passed, never more.
 *
 * The mark lives in [PlanRecord.clockMs] and [PlanRecord.clockElapsedMs]; [PlanService] keeps the live one and writes it
 * back every few minutes while something reads the plan, and at once when the plan's state changes. Within one boot a
 * restart of the app loses nothing (the elapsed part bridges the gap); a restart of the phone loses what passed since
 * the last write (which may be long: deep sleep with nothing reading the plan writes nothing) and the time it was off.
 * Pure.
 */
internal object PlanClock {

    /**
     * Trusted time [trustedMs], taken when `SystemClock.elapsedRealtime` read [elapsedMs]. Two numbers that only mean
     * something together: never compare marks taken at different elapsed times without [step]ping both to the same one.
     */
    data class Mark(val trustedMs: Long, val elapsedMs: Long)

    /** The trusted time now, as a new mark taken at [elapsedMs]: never earlier than [mark], moved on by the rules above. */
    fun step(mark: Mark?, wallMs: Long, elapsedMs: Long): Mark {
        if (mark == null) return Mark(wallMs, elapsedMs)
        // Same boot: what passed since the mark. Restarted: at least the time since boot.
        val passed = if (elapsedMs >= mark.elapsedMs) elapsedMs - mark.elapsedMs else elapsedMs
        val byElapsed = plus(mark.trustedMs, maxOf(0L, passed))
        return Mark(maxOf(byElapsed, wallMs, mark.trustedMs), elapsedMs)
    }

    /**
     * The mark after a newly verified grant signed at [iatMs]: the server's time, earlier or later than the old mark, but
     * never behind the wall clock (a clock that is right, or ahead, keeps counting from itself).
     */
    fun adopt(iatMs: Long, wallMs: Long, elapsedMs: Long): Mark = Mark(maxOf(iatMs, wallMs), elapsedMs)

    /**
     * [stored] (read from disk) joined with the [live] mark this process already holds (null: none yet): both stepped to
     * now, and the later one kept. A stored mark never moves trusted time back; only [adopt] may.
     */
    fun merge(live: Mark?, stored: Mark, wallMs: Long, elapsedMs: Long): Mark {
        val fromStored = step(stored, wallMs, elapsedMs)
        val fromLive = live?.let { step(it, wallMs, elapsedMs) } ?: return fromStored
        return if (fromLive.trustedMs >= fromStored.trustedMs) fromLive else fromStored
    }

    /** [a] + [b] for [b] >= 0, saturating instead of overflowing. */
    private fun plus(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
