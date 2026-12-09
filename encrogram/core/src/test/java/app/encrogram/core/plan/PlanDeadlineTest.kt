package app.encrogram.core.plan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PlanDeadlineTest {

    /** A watchdog fired by hand: keeps the one task it was given and its delay, and counts cancels. */
    private class HandScheduler : PlanDeadline.Scheduler {
        var delayMs = -1L
        var task: Runnable? = null
        val cancels = AtomicInteger()

        override fun after(delayMs: Long, task: Runnable): Runnable {
            this.delayMs = delayMs
            this.task = task
            return Runnable { cancels.incrementAndGet() }
        }

        fun fire() = task!!.run()
    }

    @Test
    fun aRequestThatEndsFirstCancelsTheWatchdogAndKeepsItsAnswer() {
        val watchdog = HandScheduler()
        val cuts = AtomicInteger()
        val deadline = PlanDeadline(HttpsPlanHost.DEADLINE_MS, watchdog) { cuts.incrementAndGet() }
        assertEquals("one deadline for the whole request", 30_000L, watchdog.delayMs)

        assertTrue(deadline.end())
        assertEquals(1, watchdog.cancels.get())
        watchdog.fire()
        assertEquals("a watchdog that fires after the end cuts nothing", 0, cuts.get())
        assertTrue("asked again, the same answer", deadline.end())
        assertEquals("cancelled once", 1, watchdog.cancels.get())
    }

    @Test
    fun aDeadlineThatPassesFirstCutsOnceAndTheRequestCountsAsCut() {
        val watchdog = HandScheduler()
        val cuts = AtomicInteger()
        val deadline = PlanDeadline(HttpsPlanHost.DEADLINE_MS, watchdog) { cuts.incrementAndGet() }

        watchdog.fire()
        assertEquals(1, cuts.get())
        watchdog.fire()
        assertEquals("cut once", 1, cuts.get())
        assertFalse("the request lost: its answer is thrown away", deadline.end())
        assertFalse("asked again, the same answer", deadline.end())
        assertEquals("nothing left to cancel", 0, watchdog.cancels.get())
    }

    @Test
    fun theProductionWatchdogRunsTheCutOnItsOwnThread() {
        val ran = CountDownLatch(1)
        val thread = AtomicReference<String>()
        PlanDeadline(1, PlanDeadline.WATCHDOG) {
            thread.set(Thread.currentThread().name)
            ran.countDown()
        }
        assertTrue(ran.await(5, TimeUnit.SECONDS))
        assertEquals("never the plan thread, which is the one blocked", "encrogram-plan-deadline", thread.get())
    }
}
