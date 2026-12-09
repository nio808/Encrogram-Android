package app.encrogram.core.lock

import app.encrogram.core.plan.PlanClock
import org.junit.Assert.assertEquals
import org.junit.Test

/** Every row of [LockClock]'s table. */
class LockClockTest {

    private val mark = Lx.mark(Lx.T0, Lx.UPTIME)

    @Test
    fun withNoMarkYetItIsTheWallClock() {
        assertEquals(PlanClock.Mark(Lx.T0 + 5, Lx.UPTIME), LockClock.step(null, Lx.T0 + 5, Lx.UPTIME))
    }

    @Test
    fun theSameBootMovesItByElapsedRealtime() {
        assertEquals(PlanClock.Mark(Lx.T0 + Lx.MINUTE, Lx.UPTIME + Lx.MINUTE), LockClock.step(mark, Lx.T0 + Lx.MINUTE, Lx.UPTIME + Lx.MINUTE))
    }

    @Test
    fun aWallClockSetForwardOrBackMovesNothing() {
        for (wall in listOf(Lx.T0 + Lx.DAY, Lx.T0 + 365 * Lx.DAY, Lx.T0 - Lx.DAY, 0L)) {
            assertEquals("wall $wall", PlanClock.Mark(Lx.T0 + Lx.SECOND, Lx.UPTIME + Lx.SECOND), LockClock.step(mark, wall, Lx.UPTIME + Lx.SECOND))
        }
    }

    @Test
    fun afterARestartItGoesOnFromTheMarkByTheTimeSinceBoot() {
        // Off for a day, up 30 s since: only the 30 s count (waits get longer, never shorter), whatever the date says.
        assertEquals(PlanClock.Mark(Lx.T0 + 30 * Lx.SECOND, 30 * Lx.SECOND), LockClock.step(mark, Lx.T0 + Lx.DAY, 30 * Lx.SECOND))
        assertEquals(PlanClock.Mark(Lx.T0 + 30 * Lx.SECOND, 30 * Lx.SECOND), LockClock.step(mark, Lx.T0 - Lx.DAY, 30 * Lx.SECOND))
    }

    @Test
    fun itNeverOverflows() {
        assertEquals(Long.MAX_VALUE, LockClock.step(PlanClock.Mark(Long.MAX_VALUE - 5, 0), 0L, Lx.HOUR).trustedMs)
    }

    @Test
    fun aWaitIsShownOnTheWallClockAsWhatIsLeftOfItFromNow() {
        val now = Lx.mark(Lx.T0, Lx.UPTIME)
        assertEquals(Lx.T0 + 2 * Lx.HOUR + Lx.MINUTE, LockClock.wallFor(Lx.T0 + Lx.MINUTE, now, Lx.T0 + 2 * Lx.HOUR))
        assertEquals(Lx.T0 - Lx.DAY + Lx.MINUTE, LockClock.wallFor(Lx.T0 + Lx.MINUTE, now, Lx.T0 - Lx.DAY))
        assertEquals("a wait already over", Lx.T0 - Lx.MINUTE, LockClock.wallFor(Lx.T0 - Lx.MINUTE, now, Lx.T0))
        assertEquals(Long.MAX_VALUE, LockClock.wallFor(Long.MAX_VALUE, now, Lx.T0 + Lx.DAY))
    }
}
