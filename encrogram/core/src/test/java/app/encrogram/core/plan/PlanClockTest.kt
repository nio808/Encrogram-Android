package app.encrogram.core.plan

import app.encrogram.core.api.PlanState
import app.encrogram.core.plan.PlanClock.Mark
import org.junit.Assert.assertEquals
import org.junit.Test

class PlanClockTest {

    private val up = Fx.UPTIME

    @Test
    fun withNoMarkYetTheWallClockIsTakenAsItIs() {
        assertEquals(Mark(Fx.T0, up), PlanClock.step(null, Fx.T0, up))
    }

    @Test
    fun aClockSetBackNoLongerStopsTrustedTimeWhichKeepsRunningOnElapsedTime() {
        var mark = PlanClock.step(null, Fx.T0 + 10 * Fx.DAY, up)
        mark = PlanClock.step(mark, Fx.T0, up)
        assertEquals("set back by hand: trusted time stays where it was", Mark(Fx.T0 + 10 * Fx.DAY, up), mark)
        mark = PlanClock.step(mark, Fx.T0 + Fx.HOUR, up + Fx.DAY)
        assertEquals("a day really passed: trusted time moved a day", Mark(Fx.T0 + 11 * Fx.DAY, up + Fx.DAY), mark)
    }

    @Test
    fun aWallClockAheadOfTheMarkMovesItForward() {
        val mark = PlanClock.step(Mark(Fx.T0, up), Fx.T0 + 5 * Fx.DAY, up + Fx.HOUR)
        assertEquals(Mark(Fx.T0 + 5 * Fx.DAY, up + Fx.HOUR), mark)
    }

    @Test
    fun afterARestartOfThePhoneAtLeastTheTimeSinceBootIsCounted() {
        val before = Mark(Fx.T0, 30 * Fx.DAY)
        // The phone restarted and has been up two hours; the wall clock was set back meanwhile.
        assertEquals(Mark(Fx.T0 + 2 * Fx.HOUR, 2 * Fx.HOUR), PlanClock.step(before, Fx.T0 - 10 * Fx.DAY, 2 * Fx.HOUR))
        // A wall clock that vouches for more is taken.
        assertEquals(Mark(Fx.T0 + Fx.DAY, 2 * Fx.HOUR), PlanClock.step(before, Fx.T0 + Fx.DAY, 2 * Fx.HOUR))
    }

    @Test
    fun itNeverComesOutBelowTheMarkNorOverflows() {
        val mark = Mark(Fx.T0, Fx.DAY)
        assertEquals("an elapsed time below zero (never on a phone) counts as nothing", Fx.T0, PlanClock.step(mark, 0, -5).trustedMs)
        assertEquals(Long.MAX_VALUE, PlanClock.step(Mark(Long.MAX_VALUE - 10, 0), 0, Fx.DAY).trustedMs)
    }

    @Test
    fun aClockSetBackNeverStretchesAnExpiredPlan() {
        val record = Fx.record(TestSigner(), Fx.device())
        var mark = PlanClock.step(Mark(Fx.T0, up), Fx.EXP + Fx.GRACE + 1, up)
        assertEquals(PlanState.EXPIRED, PlanMachine.decide(true, record, mark.trustedMs).status.state)
        mark = PlanClock.step(mark, Fx.T0, up + Fx.MINUTE)
        assertEquals(PlanState.EXPIRED, PlanMachine.decide(true, record, mark.trustedMs).status.state)
    }

    @Test
    fun aPlanEndsOnTimeWhileTheWallClockStaysSetBack() {
        val record = Fx.record(TestSigner(), Fx.device())
        val start = PlanClock.step(null, Fx.T0, up)
        // The user sets the date back ten days and keeps it there; thirty days really pass.
        val later = PlanClock.step(start, Fx.T0 - 10 * Fx.DAY, up + (Fx.EXP - Fx.T0))
        assertEquals(PlanState.GRACE, PlanMachine.decide(true, record, later.trustedMs).status.state)
        val after = PlanClock.step(later, Fx.T0 - 10 * Fx.DAY, later.elapsedMs + Fx.GRACE + 1)
        assertEquals(PlanState.EXPIRED, PlanMachine.decide(true, record, after.trustedMs).status.state)
    }

    @Test
    fun aClockSetFarForwardIsCorrectedOnlyByTheIatOfANewlySignedGrant() {
        val record = Fx.record(TestSigner(), Fx.device())
        val farAhead = Fx.T0 + 400 * Fx.DAY
        var mark = PlanClock.step(Mark(Fx.T0, up), farAhead, up)
        assertEquals(PlanState.EXPIRED, PlanMachine.decide(true, record, mark.trustedMs).status.state)

        // The user fixes the clock: the wall clock alone can't bring the mark back.
        mark = PlanClock.step(mark, Fx.T0 + Fx.HOUR, up)
        assertEquals(farAhead, mark.trustedMs)

        // The next grant, signed by the server at its own time, does.
        val iat = Fx.T0 + Fx.HOUR
        mark = PlanClock.adopt(iat, Fx.T0 + Fx.HOUR, up)
        assertEquals(Mark(iat, up), mark)
        assertEquals(PlanState.ACTIVE, PlanMachine.decide(true, record, mark.trustedMs).status.state)
    }

    @Test
    fun aNewGrantNeverPullsTheMarkBehindTheWallClock() {
        assertEquals(Mark(Fx.T0 + Fx.DAY, up), PlanClock.adopt(Fx.T0, Fx.T0 + Fx.DAY, up))
    }

    @Test
    fun aStoredMarkJoinsTheLiveOneSteppedToNowAndNeverMovesTrustedTimeBack() {
        val stored = Mark(Fx.T0 + 5 * Fx.DAY, up)
        // No live mark yet: the stored one, moved on by the time that passed since it was written.
        assertEquals(Mark(Fx.T0 + 5 * Fx.DAY + Fx.HOUR, up + Fx.HOUR), PlanClock.merge(null, stored, Fx.T0, up + Fx.HOUR))
        // A live mark behind it (taken from a wall clock set back) loses.
        assertEquals(Mark(Fx.T0 + 5 * Fx.DAY + Fx.HOUR, up + Fx.HOUR), PlanClock.merge(Mark(Fx.T0, up), stored, Fx.T0, up + Fx.HOUR))
        // A live mark ahead of it wins: a stored mark never moves trusted time back.
        val ahead = Mark(Fx.T0 + 9 * Fx.DAY, up)
        assertEquals(Mark(Fx.T0 + 9 * Fx.DAY + Fx.HOUR, up + Fx.HOUR), PlanClock.merge(ahead, stored, Fx.T0, up + Fx.HOUR))
    }
}
