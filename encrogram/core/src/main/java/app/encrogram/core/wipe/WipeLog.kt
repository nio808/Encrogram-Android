package app.encrogram.core.wipe

import app.encrogram.core.internal.SecuredLog

/**
 * The wipe's only way into [SecuredLog]: fixed words, each prefixed `wipe_`, and at most a count. Never a code, a
 * password, a link, a name, a chat id or a path. Callers pass literals and part names ("engine", "plan", "lock") only.
 *
 * [SecuredLog.Ev] has no wipe event and `internal/SecuredLog.kt` isn't this module's file, so the lines go out under
 * [SecuredLog.Ev.RESET] (the nearest: "Reset Secured"). When the lead adds `Ev.WIPE`, [EV] is the only change.
 */
internal object WipeLog {
    private val EV = SecuredLog.Ev.RESET

    fun i(word: String, count: Int? = null) = SecuredLog.i(EV, PREFIX + word, count)

    fun w(word: String, count: Int? = null) = SecuredLog.w(EV, PREFIX + word, count)

    fun e(word: String, count: Int? = null) = SecuredLog.e(EV, PREFIX + word, count)

    /** The exception's class name only, never its message. */
    fun crash(t: Throwable) = SecuredLog.crash(EV, t)

    private const val PREFIX = "wipe_"
}
