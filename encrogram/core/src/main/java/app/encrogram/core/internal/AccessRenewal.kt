package app.encrogram.core.internal

/**
 * F10: whether the engine asks the plan for its relay access again ([app.encrogram.core.api.RelayAccess.renew]) after
 * an SMP AUTH on a call that creates on our relay ([AuthCause]), or an upload's XFTP AUTH. The passwords
 * were changed on our servers (runbook §16.5) and this phone holds the old ones until its daily refresh; one ask brings
 * the new ones. Pure but for the one time it remembers; the caller passes the clock (elapsedRealtime: nobody can set it).
 *
 * | access              | last ask                              | answer                  |
 * |---------------------|---------------------------------------|-------------------------|
 * | built in (no plan)  | any                                   | no: nothing to renew    |
 * | from the plan       | none yet                              | ask, and remember now   |
 * | from the plan       | less than [gapMs] ago                 | no                      |
 * | from the plan       | [gapMs] or more ago, or after now     | ask, and remember now   |
 *
 * Thread-safe (errors are mapped on the engine thread, but nothing here relies on it).
 */
internal class AccessRenewal(private val gapMs: Long = GAP_MS) {

    private var lastAskMs: Long? = null

    /** True when the plan should be asked now ([fromPlan]: `RelayAccess.fromPlan()`); then [nowMs] counts as the last ask. */
    @Synchronized
    fun shouldAsk(fromPlan: Boolean, nowMs: Long): Boolean {
        if (!fromPlan) return false
        val last = lastAskMs
        if (last != null && nowMs >= last && nowMs - last < gapMs) return false
        lastAskMs = nowMs
        return true
    }

    companion object {
        /** At most one ask per 10 minutes: a relay that keeps refusing can't turn every tap into a request to our server. */
        const val GAP_MS = 10L * 60 * 1000
    }
}

/**
 * F10: what an SMP AUTH ([ErrorMapper.isRelayAuth]) can mean for one engine call. Only the call knows whether it creates a
 * queue on our relay (where an old password is refused with AUTH) or reaches a queue on the other side (where AUTH means
 * that queue is gone). The engine's table is at `SimplexSecuredEngine.accessRefused`.
 */
internal enum class AuthCause {
    /** The call creates nothing on our relay (send, delete, leave, verify, reading a link...): AUTH is the other side. */
    OTHER_SIDE,

    /** The call creates our queue and reaches the other side's (connect, accept a request, join a group): either one. */
    EITHER,

    /** The call only creates on our relay (an invite, a group link, My link): AUTH can only be the password. */
    OUR_PASSWORD,
}
