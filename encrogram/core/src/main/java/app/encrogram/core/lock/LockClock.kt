package app.encrogram.core.lock

import app.encrogram.core.plan.PlanClock

/**
 * The lock's own clock, which the waits after wrong answers run on ([AttemptPolicy]). A small copy of `PlanClock.step`
 * (its [PlanClock.Mark] reused as it is) with one rule changed: once there is a mark, the phone's wall clock never moves
 * this clock, forward or back. The plan lets the wall clock move trusted time forward (a plan that ends early harms no
 * one); here a date set forward by hand would end every wait at once (review rk1, finding 1, 7 December 2026). Only
 * `SystemClock.elapsedRealtime`, which nobody can set, moves it on.
 *
 * | Case                                             | Lock time now ([step])            | A wait running                               |
 * |--------------------------------------------------|-----------------------------------|----------------------------------------------|
 * | no mark yet (no lock file read, nothing counted) | the wall clock as it is           | - (none: nothing was counted)                |
 * | same boot (elapsedRealtime at or past the mark's)| mark + elapsedRealtime since it   | ends on time                                 |
 * | the phone restarted (elapsedRealtime below)      | mark + elapsedRealtime since boot | longer by the time between the last write and the restart, and the time off; never shorter |
 * | wall clock set forward                           | as if it hadn't moved             | ends on time                                 |
 * | wall clock set back                              | as if it hadn't moved             | ends on time                                 |
 *
 * Every write of the lock record carries the mark ([LockRecord.clock]). A read of the file takes the stored mark and
 * steps it; it is never merged with a mark this process took before the read (one taken from the wall clock while the
 * file was still being read would win). A phone that restarted after being up longer than the stored mark's
 * elapsedRealtime counts only the difference: less than really passed, never more.
 *
 * What a screen shows ([app.encrogram.core.api.LockStatus.waitUntilMs], [app.encrogram.core.api.LockAnswer.waitUntilMs])
 * is wall-clock time made at the moment it is asked ([wallFor]): the wall clock now plus what is left of the wait on the
 * lock clock. So it reads right on the phone's clock whatever the date says, and only the lock clock decides. Pure.
 */
internal object LockClock {

    /** The lock time now, as a new mark taken at [elapsedMs] (the table above). */
    fun step(mark: PlanClock.Mark?, wallMs: Long, elapsedMs: Long): PlanClock.Mark {
        if (mark == null) return PlanClock.Mark(wallMs, elapsedMs)
        // Same boot: what passed since the mark. Restarted (elapsedRealtime began again at zero): the time since boot.
        val passed = if (elapsedMs >= mark.elapsedMs) elapsedMs - mark.elapsedMs else elapsedMs
        return PlanClock.Mark(plus(mark.trustedMs, maxOf(0L, passed)), elapsedMs)
    }

    /** [lockMs] on the lock clock as wall-clock time, for display: [wallNowMs] plus what is left until it from [now]. */
    fun wallFor(lockMs: Long, now: PlanClock.Mark, wallNowMs: Long): Long {
        val left = lockMs - now.trustedMs
        return if (left >= 0) plus(wallNowMs, left) else wallNowMs + left
    }

    /** [a] + [b] for [b] >= 0, saturating instead of overflowing. */
    private fun plus(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
