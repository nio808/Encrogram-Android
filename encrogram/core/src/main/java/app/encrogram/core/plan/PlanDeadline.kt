package app.encrogram.core.plan

import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * One plan request's overall deadline ([HttpsPlanHost]). The connection's timeouts count per read, so an answer that
 * drips a byte every few seconds would hold the one plan thread for hours; this cuts the request once [timeoutMs] have
 * passed since it was armed. [cut] is what cuts it (production: `conn.disconnect()`, which makes the blocked call throw).
 * One state, two ways out, and whichever comes first wins once (a compare-and-set):
 *
 * ```
 * ARMED ... the deadline passes first ............ CUT     [cut] runs; the request counts as no answer
 * ARMED ... the request ends first ([end]) ....... ENDED   the watchdog is cancelled; the answer stands
 * ```
 *
 * So an answer that ends in the very instant the deadline passes is kept whole or dropped whole, never half read. A cut
 * request is "no answer" (protocol §5), and a failed call never locks Secured (§1). Pure apart from [schedule], which
 * tests replace.
 */
internal class PlanDeadline(timeoutMs: Long, schedule: Scheduler, private val cut: Runnable) {

    /** Runs a task once after a delay, on a thread other than the one the request blocks; the returned [Runnable] cancels it. */
    fun interface Scheduler {
        fun after(delayMs: Long, task: Runnable): Runnable
    }

    private enum class State { ARMED, CUT, ENDED }

    private val state = AtomicReference(State.ARMED)
    private val cancel: Runnable = schedule.after(timeoutMs) { pass() }

    /** The request is over (it answered, or failed by itself): true when it ended before the deadline, false when cut. Called again, the same answer. */
    fun end(): Boolean {
        if (state.compareAndSet(State.ARMED, State.ENDED)) {
            cancel.run()
            return true
        }
        return state.get() == State.ENDED
    }

    private fun pass() {
        if (state.compareAndSet(State.ARMED, State.CUT)) cut.run()
    }

    override fun toString() = "PlanDeadline"

    companion object {
        /**
         * The production watchdog: one daemon thread, made at the first plan request. Not the plan thread (that is the one
         * blocked), and not the main thread (cutting a connection may touch the socket). Cancelled waits leave its queue.
         */
        val WATCHDOG: Scheduler by lazy {
            val pool = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "encrogram-plan-deadline").apply { isDaemon = true } }
            pool.removeOnCancelPolicy = true
            Scheduler { delayMs, task ->
                val waiting = pool.schedule(task, delayMs, TimeUnit.MILLISECONDS)
                Runnable { waiting.cancel(false) }
            }
        }
    }
}
