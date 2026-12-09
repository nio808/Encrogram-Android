package app.encrogram.core.plan

import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.PlanState
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayGrant

/**
 * The plan's state machine as one pure function (research/monetization.md §12): what the phone's plan is at trusted time
 * `now`, what the engine may use of our relays because of it, when that next changes by itself, and whether asking the
 * server again is worth it ([refreshWanted]).
 *
 * ```
 * gate off ........................................ NOT_REQUIRED   grant = RelayAccess.OPEN's
 * no record, or a record for another device ....... NO_PLAN        grant = null
 * the server said `ended` ......................... EXPIRED        grant = null                                                ask again
 * now <  exp ...................................... ACTIVE         grant = passwords + limits   next change at exp              ask again once the grant is refreshMs old
 * exp <= now <= exp + graceMs ..................... GRACE          grant = passwords + limits   next change at exp + graceMs + 1  ask again once the grant is refreshMs old
 * now >  exp + graceMs ............................ EXPIRED        grant = null                                                ask again
 * ```
 *
 * The bounds: the contract says the grace period starts at the plan's end (`endsAtMs`), so `now == exp` is GRACE; the
 * protocol accepts a grant signed at exactly `exp + graceMs` (§4 check 3) and the server sends one while
 * `now <= exp + graceMs` (§8), so that instant is still GRACE, and EXPIRED starts one millisecond later.
 *
 * Asking again: an EXPIRED plan always wants it, whatever the grant's age, because a renewal moves `exp` later for the
 * same code (§8) and only an ask brings it. How often an ask may actually go out is [PlanService]'s minimum gap;
 * [timerDelayMs] puts the change and the ask together into the one timer's wait.
 *
 * Moving between states is only ever this function with another `now` or another record: activation, a refresh, an
 * answer from the server or the clock. [PlanService] keeps no state flag of its own.
 */
internal object PlanMachine {

    /**
     * @param grant what [RelayAccess.grant] answers; null while locked.
     * @param nextChangeAtMs trusted time at which [decide] answers differently with the same record; null: never by itself.
     */
    data class Decision(val status: PlanStatus, val grant: RelayGrant?, val nextChangeAtMs: Long?)

    val NOT_REQUIRED = Decision(PlanStatus.NOT_REQUIRED, RelayAccess.OPEN.grant(), null)
    val NO_PLAN = Decision(PlanStatus.NO_PLAN, null, null)

    fun decide(required: Boolean, record: PlanRecord?, nowMs: Long): Decision {
        if (!required) return NOT_REQUIRED
        val r = record ?: return NO_PLAN
        val g = r.grant
        if (g.deviceTag != r.deviceTag) return NO_PLAN
        val graceEnd = g.graceEndMs
        val state = when {
            r.endedByServer -> PlanState.EXPIRED
            nowMs < g.expMs -> PlanState.ACTIVE
            nowMs <= graceEnd -> PlanState.GRACE
            else -> PlanState.EXPIRED
        }
        val unlocked = state != PlanState.EXPIRED
        val limits = if (unlocked) limitsOf(r) else PlanLimits.NONE
        val status = PlanStatus(state, g.kind, g.planId, g.expMs, graceEnd, limits)
        val grant = if (unlocked) RelayGrant(r.smpPassword, r.xftpPassword, limits) else null
        val next = when (state) {
            PlanState.ACTIVE -> g.expMs
            PlanState.GRACE -> if (graceEnd == Long.MAX_VALUE) null else graceEnd + 1
            else -> null
        }
        return Decision(status, grant, next)
    }

    /**
     * What the phone may do on this record's grant: the server's limits, with two rules of the phone's own. With no file
     * relay password the relay refuses uploads (protocol §4), so files can't be sent whatever `limits.files` says; and no
     * file may be larger than the product's own limit ([PlanLimits.PRODUCT_MAX_FILE_BYTES]).
     */
    fun limitsOf(record: PlanRecord): PlanLimits {
        val l = record.grant.limits
        return l.copy(
            canSendFiles = l.canSendFiles && record.xftpPassword != null,
            maxFileBytes = minOf(l.maxFileBytes, PlanLimits.PRODUCT_MAX_FILE_BYTES),
        )
    }

    /** True when [record]'s grant is as old as its `refreshMs` at trusted time [nowMs]. */
    fun refreshDue(record: PlanRecord, nowMs: Long): Boolean = nowMs - record.fetchedAtMs >= record.grant.refreshMs

    /**
     * True when asking the server again about [record] is worth it at trusted time [nowMs], [state] being [decide]'s
     * answer then: the grant is as old as its `refreshMs` ([refreshDue]), or the plan is EXPIRED (by time or by the
     * server's `ended`; see the class comment).
     */
    fun refreshWanted(record: PlanRecord, state: PlanState, nowMs: Long): Boolean =
        state == PlanState.EXPIRED || refreshDue(record, nowMs)

    /**
     * The trusted time from which [refreshWanted] holds while [record] and [state] stay as they are: [nowMs] when
     * EXPIRED, else when the grant is `refreshMs` old (saturating, never overflowing).
     */
    fun refreshAtMs(record: PlanRecord, state: PlanState, nowMs: Long): Long =
        if (state == PlanState.EXPIRED) nowMs else plus(record.fetchedAtMs, record.grant.refreshMs)

    /**
     * How long [PlanService]'s one timer waits, from trusted time [nowMs]: until the next change by itself ([changeAtMs]),
     * or until an ask is both wanted ([askAtMs], trusted time) and allowed ([askGapLeftMs], what is left of the minimum
     * gap since the last ask), whichever comes first; at most [maxMs], never negative. Null times: nothing of that kind
     * is coming. Because the ask's part is never shorter than the gap left, an ask that keeps failing can't make the
     * timer spin.
     */
    fun timerDelayMs(nowMs: Long, changeAtMs: Long?, askAtMs: Long?, askGapLeftMs: Long, maxMs: Long): Long {
        var delay = maxMs
        if (changeAtMs != null) delay = minOf(delay, until(nowMs, changeAtMs))
        if (askAtMs != null) delay = minOf(delay, maxOf(until(nowMs, askAtMs), askGapLeftMs))
        return delay.coerceAtLeast(0L)
    }

    /** Milliseconds from [nowMs] to [atMs]: 0 when it is not later, [Long.MAX_VALUE] when the difference overflows. */
    private fun until(nowMs: Long, atMs: Long): Long {
        if (atMs <= nowMs) return 0L
        val d = atMs - nowMs
        return if (d < 0) Long.MAX_VALUE else d
    }

    /** [a] + [b] for [b] >= 0, saturating instead of overflowing. */
    private fun plus(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
