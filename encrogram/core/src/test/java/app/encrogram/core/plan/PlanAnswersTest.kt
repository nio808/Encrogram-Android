package app.encrogram.core.plan

import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.plan.PlanAnswers.Call
import app.encrogram.core.plan.PlanAnswers.Effect
import app.encrogram.core.plan.PlanClient.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Protocol §5 as the app carries it out: one row for every refusal code and every call, nothing left to the caller's mood. */
class PlanAnswersTest {

    private class Row(val error: ServerError, val effect: Effect, val kind: Kind, val message: String)

    private val unusable = Kind.NETWORK to PlanMessages.UNUSABLE

    private fun row(error: ServerError, effect: Effect, outcome: Pair<Kind, String>) = Row(error, effect, outcome.first, outcome.second)

    private val activate = listOf(
        row(ServerError.BAD_REQUEST, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.NOT_VALID),
        row(ServerError.UNKNOWN_CODE, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.NOT_KNOWN),
        row(ServerError.REVOKED, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.CANCELLED),
        row(ServerError.UNKNOWN_DEVICE, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.ON_ANOTHER_PHONE),
        row(ServerError.DEVICE_LIMIT, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.DEVICE_LIMIT),
        row(ServerError.ENDED, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.ENDED),
        row(ServerError.PASS_UNUSED_TOO_LONG, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.PASS_UNUSED),
        row(ServerError.NOT_ALLOWED, Effect.NONE, unusable),
        row(ServerError.NO_PASSES_LEFT, Effect.NONE, unusable),
    )

    private val refresh = listOf(
        row(ServerError.BAD_REQUEST, Effect.NONE, unusable),
        row(ServerError.UNKNOWN_CODE, Effect.REMOVE, Kind.CODE_REFUSED to PlanMessages.NOT_KNOWN),
        row(ServerError.REVOKED, Effect.REMOVE, Kind.CODE_REFUSED to PlanMessages.CANCELLED),
        row(ServerError.UNKNOWN_DEVICE, Effect.REMOVE, Kind.CODE_REFUSED to PlanMessages.ON_ANOTHER_PHONE),
        row(ServerError.DEVICE_LIMIT, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.DEVICE_LIMIT),
        row(ServerError.ENDED, Effect.MARK_ENDED, Kind.CODE_REFUSED to PlanMessages.ENDED),
        row(ServerError.PASS_UNUSED_TOO_LONG, Effect.NONE, Kind.CODE_REFUSED to PlanMessages.PASS_UNUSED),
        row(ServerError.NOT_ALLOWED, Effect.NONE, unusable),
        row(ServerError.NO_PASSES_LEFT, Effect.NONE, unusable),
    )

    /** The passes call follows the refresh column, except that its own two refusals are told apart. */
    private val passes = refresh.map {
        when (it.error) {
            ServerError.NOT_ALLOWED -> row(it.error, Effect.NONE, Kind.NOT_ALLOWED to PlanMessages.NOT_INCLUDED)
            ServerError.NO_PASSES_LEFT -> row(it.error, Effect.NONE, Kind.NOT_ALLOWED to PlanMessages.NONE_LEFT)
            else -> it
        }
    }

    private fun verifyTable(call: Call, table: List<Row>) {
        assertEquals("$call has a row for every error code", ServerError.entries.toSet(), table.map { it.error }.toSet())
        for (r in table) {
            val outcome = PlanAnswers.refused(call, r.error)
            assertEquals("$call ${r.error}", r.effect, outcome.effect)
            assertEquals("$call ${r.error}", SecuredError(r.kind, r.message), outcome.error)
        }
    }

    @Test
    fun anActivationRefusedByTheServerNeverChangesWhatIsStored() = verifyTable(Call.ACTIVATE, activate)

    @Test
    fun aRefreshRefusedByTheServerRemovesMarksEndedOrChangesNothingAsTheProtocolSays() = verifyTable(Call.REFRESH, refresh)

    @Test
    fun aGuestPassCallFollowsTheRefreshColumnAndTellsItsOwnTwoRefusalsApart() = verifyTable(Call.PASSES, passes)

    @Test
    fun onlyARefusalAboutTheStoredCodeFromARefreshOrPassesCallCanChangeThePlan() {
        var changing = 0
        for (call in Call.entries) {
            for (e in ServerError.entries) {
                val effect = PlanAnswers.refused(call, e).effect
                if (effect == Effect.NONE) continue
                changing++
                assertTrue("$call $e", call != Call.ACTIVATE)
                assertTrue("$call $e", e in setOf(ServerError.UNKNOWN_CODE, ServerError.REVOKED, ServerError.UNKNOWN_DEVICE, ServerError.ENDED))
            }
        }
        assertEquals("four codes, two stored-plan calls", 8, changing)
    }

    @Test
    fun everyKindOfNoAnswerIsANetworkErrorWithItsOwnSentence() {
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.NO_CONNECTION), PlanAnswers.noAnswer(Why.NETWORK, 0))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.BUSY), PlanAnswers.noAnswer(Why.BUSY, 429))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.BUSY), PlanAnswers.noAnswer(Why.BUSY, 503))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.serverError(500)), PlanAnswers.noAnswer(Why.SERVER, 500))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.serverError(302)), PlanAnswers.noAnswer(Why.SERVER, 302))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE), PlanAnswers.noAnswer(Why.SERVER, 0))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE), PlanAnswers.noAnswer(Why.TOO_LARGE, 200))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE), PlanAnswers.noAnswer(Why.BAD_ANSWER, 200))
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE), PlanAnswers.unusable())
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.CLOCK_AHEAD), PlanAnswers.clockAhead())
        for (why in Why.entries) assertEquals("$why", Kind.NETWORK, PlanAnswers.noAnswer(why, 0).kind)
    }

    @Test
    fun theSentencesTheProtocolQuotesAreTheOnesTheAppShows() {
        assertEquals("This isn't a valid code.", PlanMessages.NOT_VALID)
        assertEquals("This code is now used on another phone.", PlanMessages.ON_ANOTHER_PHONE)
    }
}
