package app.encrogram.core.lock

/**
 * How long a counted secret ([app.encrogram.core.api.LockPurpose.PASSCODE], `GROUP_OPEN`) waits after wrong answers in a
 * row (research/locks-and-duress.md §3.1). Pure; times are on the lock's own clock ([LockService]), which a phone clock
 * set back cannot move back.
 *
 * | wrong answers in a row | wait before the next check |
 * |---|---|
 * | 0 to 4 | none |
 * | 5 | 30 s |
 * | 6 | 1 min |
 * | 7 | 5 min |
 * | 8 | 15 min |
 * | 9 and more | 1 h after each |
 *
 * The wait runs from the last wrong answer. A right answer clears the count ([LockMachine]); the duress code is never
 * held back by a wait.
 */
internal object AttemptPolicy {

    private const val SECOND = 1_000L
    private const val MINUTE = 60 * SECOND

    /** The wait after the [failed]-th wrong answer in a row; 0: none. */
    fun waitMs(failed: Int): Long = when {
        failed <= 4 -> 0L
        failed == 5 -> 30 * SECOND
        failed == 6 -> MINUTE
        failed == 7 -> 5 * MINUTE
        failed == 8 -> 15 * MINUTE
        else -> 60 * MINUTE
    }

    /** The earliest time the next check may run after [attempts]; null: at once. */
    fun nextTryAtMs(attempts: Attempts): Long? {
        val wait = waitMs(attempts.failed)
        if (wait == 0L) return null
        val last = attempts.lastFailAtMs
        return if (last > Long.MAX_VALUE - wait) Long.MAX_VALUE else last + wait
    }
}
