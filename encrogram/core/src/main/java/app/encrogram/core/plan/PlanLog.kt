package app.encrogram.core.plan

import app.encrogram.core.internal.SecuredLog

/**
 * The plan module's only way into [SecuredLog]: fixed words, each prefixed `plan_`, and at most a count (an HTTP status).
 * Never a code, a device token, a password, a grant, a server answer or an address. Callers pass literals and enum
 * names only, as the names code does.
 *
 * [SecuredLog.Ev] has no plan event yet and `internal/` belongs to the engine work, so for now the lines go out under
 * [SecuredLog.Ev.STATE] (and Keystore failures under [SecuredLog.Ev.VAULT_FAILED]). When the lead adds `Ev.PLAN`, the two
 * constants below are the only change.
 */
internal object PlanLog {
    private val EV = SecuredLog.Ev.STATE
    private val CRASH_EV = SecuredLog.Ev.VAULT_FAILED

    fun i(word: String, count: Int? = null) = SecuredLog.i(EV, PREFIX + word, count)

    fun w(word: String, count: Int? = null) = SecuredLog.w(EV, PREFIX + word, count)

    /** The exception's class name only, never its message. */
    fun crash(t: Throwable) = SecuredLog.crash(CRASH_EV, t)

    private const val PREFIX = "plan_"
}
