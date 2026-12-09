package app.encrogram.core.plan

import app.encrogram.core.api.PlanKind
import app.encrogram.core.api.PlanLimits

/**
 * A grant as the activation server signed it (docs/plan-protocol.md §4), after [GrantVerifier] checked it. Only
 * [GrantVerifier] makes one, from the exact bytes the signature covers, so a stored grant and a fresh one are read by
 * the same rules.
 *
 * @param deviceTag the first 16 lower-case hex characters of SHA-256 of the device token it was made for.
 * @param limits as the server sent them; [PlanMachine.limitsOf] derives what the phone uses from them.
 */
internal class Grant(
    val kind: PlanKind,
    val planId: String,
    val deviceTag: String,
    val iatMs: Long,
    val expMs: Long,
    val graceMs: Long,
    val refreshMs: Long,
    val limits: PlanLimits,
) {
    /** When Secured locks: `exp + graceMs`, saturating instead of overflowing. */
    val graceEndMs: Long get() = if (expMs > Long.MAX_VALUE - graceMs) Long.MAX_VALUE else expMs + graceMs

    /** Nothing secret is in a grant, but its times and device tag are still kept out of logs. */
    override fun toString() = "Grant($kind)"
}

/**
 * A `200` answer to `activate` as it came (protocol §4), nothing checked yet: [grant] and [sig] are the base64url
 * strings, [smp] and [xftp] the raw JSON values (null when missing; `JSONObject.NULL` for JSON null). [GrantVerifier]
 * checks all of it, in the protocol's order.
 */
internal class SignedGrant(val grant: String, val sig: String, val kid: String, val smp: Any?, val xftp: Any?) {
    /** Holds the relay passwords: never printed. */
    override fun toString() = "SignedGrant"
}
