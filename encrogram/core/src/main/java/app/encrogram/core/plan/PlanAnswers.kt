package app.encrogram.core.plan

import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind

/**
 * Protocol §5 as one pure table: for each call and each refusal from the server, what happens to the plan stored on this
 * phone ([Effect]) and what the caller is told. [PlanService] only carries it out.
 *
 * | code                   | activate                 | refresh, passes                        |
 * |------------------------|--------------------------|----------------------------------------|
 * | `bad_request`          | "not a valid code"       | nothing; "couldn't be checked"         |
 * | `unknown_code`         | refused, nothing changes | [Effect.REMOVE] (NO_PLAN)              |
 * | `revoked`              | refused, nothing changes | [Effect.REMOVE] (NO_PLAN)              |
 * | `unknown_device`       | refused, nothing changes | [Effect.REMOVE], "now used on another phone" |
 * | `device_limit`         | refused, nothing changes | nothing                                |
 * | `ended`                | refused, nothing changes | [Effect.MARK_ENDED] (EXPIRED)          |
 * | `pass_unused_too_long` | refused, nothing changes | nothing                                |
 * | `not_allowed`          | no answer                | passes: "not included"; refresh: no answer |
 * | `no_passes_left`       | no answer                | passes: "none left"; refresh: no answer |
 *
 * - `activate` never changes what is stored on a refusal, also when the typed code is the stored one: the contract says
 *   "nothing changed" for [Kind.CODE_REFUSED]. The next refresh then carries the server's answer.
 * - A passes call sends the stored code and token just as a refresh does, so the server's answer about that pair applies
 *   the same way. The protocol names `passes` only for `unknown_device`; `unknown_code`, `revoked` and `ended` follow the
 *   refresh column by this table's choice.
 * - A stored file whose grant no longer verifies (`PlanStore.Load.Stale`) is asked about again with its code and token by
 *   the refresh column too: [Effect.REMOVE] deletes it; [Effect.MARK_ENDED] leaves it as it is (there is no grant to
 *   mark), so it is asked again later.
 * - A code that doesn't belong to the call (`not_allowed` from `activate`) is treated as no answer: it can't be about
 *   what was asked.
 * - No answer ([noAnswer]) never changes anything (§5, the last line). So do a grant that fails a check ([unusable]) and a
 *   good grant that this phone's clock reads as already over ([clockAhead]).
 *
 * Kinds: a refusal of the code is [Kind.CODE_REFUSED] for every call; `not_allowed` and `no_passes_left` are
 * [Kind.NOT_ALLOWED]; no answer, and an answer that can't be used, are [Kind.NETWORK] ("nothing changed").
 */
internal object PlanAnswers {

    enum class Call { ACTIVATE, REFRESH, PASSES }

    /** What happens to the stored plan. [REMOVE] and [MARK_ENDED] apply only when the answer is about the stored code and token. */
    enum class Effect { NONE, REMOVE, MARK_ENDED }

    data class Outcome(val effect: Effect, val error: SecuredError)

    fun refused(call: Call, error: ServerError): Outcome {
        val stored = call != Call.ACTIVATE
        return when (error) {
            ServerError.BAD_REQUEST ->
                if (stored) none(Kind.NETWORK, PlanMessages.UNUSABLE) else none(Kind.CODE_REFUSED, PlanMessages.NOT_VALID)
            ServerError.UNKNOWN_CODE -> refusal(stored, Effect.REMOVE, PlanMessages.NOT_KNOWN)
            ServerError.REVOKED -> refusal(stored, Effect.REMOVE, PlanMessages.CANCELLED)
            ServerError.UNKNOWN_DEVICE -> refusal(stored, Effect.REMOVE, PlanMessages.ON_ANOTHER_PHONE)
            ServerError.DEVICE_LIMIT -> none(Kind.CODE_REFUSED, PlanMessages.DEVICE_LIMIT)
            ServerError.ENDED -> refusal(stored, Effect.MARK_ENDED, PlanMessages.ENDED)
            ServerError.PASS_UNUSED_TOO_LONG -> none(Kind.CODE_REFUSED, PlanMessages.PASS_UNUSED)
            ServerError.NOT_ALLOWED ->
                if (call == Call.PASSES) none(Kind.NOT_ALLOWED, PlanMessages.NOT_INCLUDED) else none(Kind.NETWORK, PlanMessages.UNUSABLE)
            ServerError.NO_PASSES_LEFT ->
                if (call == Call.PASSES) none(Kind.NOT_ALLOWED, PlanMessages.NONE_LEFT) else none(Kind.NETWORK, PlanMessages.UNUSABLE)
        }
    }

    /** No usable answer ([PlanClient.Answer.NoAnswer]): nothing changes, whatever the call. */
    fun noAnswer(why: PlanClient.Why, status: Int): SecuredError = when (why) {
        PlanClient.Why.NETWORK -> SecuredError(Kind.NETWORK, PlanMessages.NO_CONNECTION)
        PlanClient.Why.BUSY -> SecuredError(Kind.NETWORK, PlanMessages.BUSY)
        PlanClient.Why.SERVER -> SecuredError(Kind.NETWORK, PlanMessages.serverError(status))
        PlanClient.Why.TOO_LARGE, PlanClient.Why.BAD_ANSWER -> unusable()
    }

    /** A `200` whose grant failed a check of §4: no answer, with its own sentence (a build with the wrong keys shows this). */
    fun unusable(): SecuredError = SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE)

    /**
     * A `200` with a good grant that this phone's clock reads as already over. Our server only sends a live grant (§8),
     * so the phone's date is ahead: nothing changes, and the sentence says what to fix.
     */
    fun clockAhead(): SecuredError = SecuredError(Kind.NETWORK, PlanMessages.CLOCK_AHEAD)

    private fun refusal(stored: Boolean, effect: Effect, message: String) =
        Outcome(if (stored) effect else Effect.NONE, SecuredError(Kind.CODE_REFUSED, message))

    private fun none(kind: Kind, message: String) = Outcome(Effect.NONE, SecuredError(kind, message))
}
