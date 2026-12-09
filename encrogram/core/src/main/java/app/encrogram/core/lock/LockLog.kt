package app.encrogram.core.lock

import app.encrogram.core.internal.SecuredLog

/**
 * The lock module's only way into [SecuredLog], the same shape as `PlanLog`: fixed words, each prefixed `lock_`, and at
 * most a count. Never a code, a check value, a salt, a link, a name or a chat id. Callers pass literals only.
 *
 * Nothing here says that a duress code was typed: the wipe logs its own steps, and a line naming the duress code would
 * outlive the wipe in a debug log.
 *
 * [SecuredLog.Ev] has no lock event yet and `internal/` belongs to the engine work, so the lines go out under
 * [SecuredLog.Ev.STATE] (and Keystore failures under [SecuredLog.Ev.VAULT_FAILED]), as the plan's do. When the lead adds
 * `Ev.LOCK`, the two constants below are the only change.
 */
internal object LockLog {
    private val EV = SecuredLog.Ev.STATE
    private val CRASH_EV = SecuredLog.Ev.VAULT_FAILED

    fun i(word: String, count: Int? = null) = SecuredLog.i(EV, PREFIX + word, count)

    fun w(word: String, count: Int? = null) = SecuredLog.w(EV, PREFIX + word, count)

    /** The exception's class name only, never its message. */
    fun crash(t: Throwable) = SecuredLog.crash(CRASH_EV, t)

    private const val PREFIX = "lock_"
}
