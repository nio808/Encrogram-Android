package app.encrogram.core.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AttemptPolicyTest {

    /** The table in [AttemptPolicy]'s KDoc, row by row. */
    @Test
    fun theWaitTableIsPinned() {
        val table = listOf(
            0 to 0L, 1 to 0L, 2 to 0L, 3 to 0L, 4 to 0L,
            5 to 30 * Lx.SECOND,
            6 to Lx.MINUTE,
            7 to 5 * Lx.MINUTE,
            8 to 15 * Lx.MINUTE,
            9 to Lx.HOUR, 10 to Lx.HOUR, 50 to Lx.HOUR, Int.MAX_VALUE to Lx.HOUR,
        )
        for ((failed, wait) in table) assertEquals("after $failed wrong", wait, AttemptPolicy.waitMs(failed))
    }

    @Test
    fun theNextTryRunsFromTheLastWrongAnswer() {
        for (failed in 0..4) assertNull(AttemptPolicy.nextTryAtMs(Attempts(failed, Lx.T0)))
        assertEquals(Lx.T0 + 30 * Lx.SECOND, AttemptPolicy.nextTryAtMs(Attempts(5, Lx.T0)))
        assertEquals(Lx.T0 + Lx.MINUTE, AttemptPolicy.nextTryAtMs(Attempts(6, Lx.T0)))
        assertEquals(Lx.T0 + 5 * Lx.MINUTE, AttemptPolicy.nextTryAtMs(Attempts(7, Lx.T0)))
        assertEquals(Lx.T0 + 15 * Lx.MINUTE, AttemptPolicy.nextTryAtMs(Attempts(8, Lx.T0)))
        assertEquals(Lx.T0 + Lx.HOUR, AttemptPolicy.nextTryAtMs(Attempts(9, Lx.T0)))
        assertEquals(Lx.T0 + Lx.HOUR, AttemptPolicy.nextTryAtMs(Attempts(12, Lx.T0)))
        assertEquals("saturates", Long.MAX_VALUE, AttemptPolicy.nextTryAtMs(Attempts(9, Long.MAX_VALUE - 5)))
    }
}
