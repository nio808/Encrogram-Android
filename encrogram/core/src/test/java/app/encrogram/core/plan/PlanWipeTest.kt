package app.encrogram.core.plan

import app.encrogram.core.api.PlanState
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.WipeReach
import app.encrogram.core.internal.Answer
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.wipe.WipeLatch
import app.encrogram.core.wipe.WipeMachine
import app.encrogram.core.wipe.WipePart
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The plan's part in "Erase Secured on this phone": NO_PLAN at once, nothing written or asked meanwhile, one release after. */
class PlanWipeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: PlanHarness
    private val pool: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "test-wipe").apply { isDaemon = true } }
    private val log = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        h = PlanHarness(tmp.root)
    }

    @After
    fun tearDown() {
        pool.shutdownNow()
        h.shutdown()
        WipeLatch.open()
    }

    private fun releases(): Int = h.host.requests.count { it.path == PlanPath.RELEASE }

    private class Running {
        val ended = CountDownLatch(1)
        @Volatile var answer: SecuredError? = null
    }

    /** The machine with steps that note how many releases had gone out at each, and delete the plan's folder as the files step. */
    private fun startWipe(p: PlanService): Running {
        val steps = object : WipeMachine.Steps {
            override fun writeMarker(reach: WipeReach) = true.also { log.add("marker") }
            override fun noteOwed() = true
            override fun hasMarker() = true
            override fun started() {}
            override fun destroyKeys() = true.also { log.add("keys releases=${releases()}") }
            override fun deleteFiles() = (!h.planDir.exists() || h.planDir.deleteRecursively()).also { log.add("files releases=${releases()}") }
            override fun removeMarker() = true
            override fun ended(error: SecuredError?) {}
        }
        val running = Running()
        WipeMachine({ pool.execute(it) }, steps, { listOf(p.wipePart) }).wipe { e ->
            running.answer = e
            running.ended.countDown()
        }
        return running
    }

    private fun finish(running: Running): SecuredError? {
        assertTrue(running.ended.await(10, TimeUnit.SECONDS))
        pool.submit {}.get(5, TimeUnit.SECONDS)
        h.awaitIdle()
        return running.answer
    }

    private fun wipe(p: PlanService): SecuredError? = finish(startWipe(p))

    @Test
    fun anActivatedPlanReadsNoPlanAndItsPlaceIsFreedOnceAfterTheFiles() {
        val p = h.service()
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().state)
        val heard = PlanRecorder()
        p.addListener(heard)
        h.awaitIdle()
        val engine = EngineHook()
        p.setListener(engine)

        assertNull(wipe(p))

        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertEquals(PlanState.NO_PLAN, heard.states().last())
        assertTrue("the engine heard the grant go", engine.calls.get() >= 1)
        assertEquals(listOf("marker", "keys releases=0", "files releases=0"), log.toList())
        val released = h.host.requests.filter { it.path == PlanPath.RELEASE }
        assertEquals(1, released.size)
        assertEquals(Fx.CODE, released.single().json.getString("code"))
        assertEquals("on the plan thread", "test-plan", released.single().thread)
        assertFalse("nothing written back", h.planDir.exists())

        // Afterwards: no timer asks about a plan that is gone, and nothing is released again.
        val before = h.host.requests.size
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(before, h.host.requests.size)
        assertFalse(h.planDir.exists())
    }

    @Test
    fun aPhoneWithNoPlanReleasesNothing() {
        val p = h.service()
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(wipe(p))
        assertEquals(0, releases())
        assertTrue(h.host.requests.isEmpty())
    }

    @Test
    fun aTokenMadeForACodeWithNoAnswerYetIsReleasedToo() {
        val p = h.service()
        h.server.down = true
        h.call<PlanStatus> { p.activate(Fx.CODE2, it) }
        h.server.down = false
        assertNull(wipe(p))
        val released = h.host.requests.filter { it.path == PlanPath.RELEASE }
        assertEquals(listOf(Fx.CODE2), released.map { it.json.getString("code") })
    }

    @Test
    fun betweenTheQuiesceAndTheEndNothingIsWrittenAndNoTimerIsSet() {
        val p = h.service()
        h.call<PlanStatus> { p.activate(Fx.CODE, it) }
        val quiet = CountDownLatch(1)
        WipeLatch.close()
        p.wipePart.quiesce { quiet.countDown() }
        assertTrue(quiet.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
        assertTrue(h.planDir.deleteRecursively())

        // Time passes and the screens read the plan: still nothing on disk, nothing asked.
        h.pass(Fx.DAY)
        assertEquals(PlanStatus.NO_PLAN, p.status())
        h.main.fireTimers()
        h.awaitIdle()
        assertFalse(h.planDir.exists())
        assertEquals("only the activation", 1, h.host.requests.size)
    }

    @Test
    fun anAnswerThatArrivesDuringTheWipeIsNotKeptAndItsTokenIsReleasedAfter() {
        val p = h.service()
        h.awaitIdle()
        val asked = CountDownLatch(1)
        val gate = CountDownLatch(1)
        h.host.answer = { r ->
            if (r.path == PlanPath.ACTIVATE) {
                asked.countDown()
                gate.await(10, TimeUnit.SECONDS)
            }
            h.server.reply(r)
        }
        val a = Answer<PlanStatus>()
        p.activate(Fx.CODE, a)
        assertTrue(asked.await(5, TimeUnit.SECONDS))
        // The wipe starts while the answer is out: the plan's quiesce waits behind it on the plan thread.
        val running = startWipe(p)
        // The plan thread holds the activation and, queued behind it, the quiesce's own step.
        val end = System.nanoTime() + 5_000_000_000L
        while (h.worker.pending.get() < 2) {
            check(System.nanoTime() < end) { "the quiesce never reached the plan thread" }
            Thread.sleep(2)
        }
        gate.countDown()
        assertNull(finish(running))

        assertEquals(PlanAnswers.unusable(), a.error())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertFalse("the answer wrote nothing", h.planDir.exists())
        val released = h.host.requests.filter { it.path == PlanPath.RELEASE }
        assertEquals("the token the server may now count is freed", listOf(Fx.CODE), released.map { it.json.getString("code") })
    }

    /**
     * Review rk4, finding 2: a wipe's next pass quiesces the plan again, maybe before the first quiesce's step ran (the
     * plan thread busy with a request). The second step finds memory already empty; the first's claims must survive it.
     */
    @Test
    fun aQuiesceAskedAgainBeforeTheFirstAnsweredStillFreesThePlaceOnceAndEndsClean() {
        val p = h.service()
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().state)
        // The plan thread is busy: the first quiesce's own step waits behind it.
        val busy = CountDownLatch(1)
        h.worker.execute { busy.await(10, TimeUnit.SECONDS) }

        WipeLatch.close()
        val first = CountDownLatch(1)
        p.wipePart.quiesce { first.countDown() }
        assertFalse("not answered yet", first.await(50, TimeUnit.MILLISECONDS))
        WipeLatch.open()
        val reopened = CopyOnWriteArrayList<SecuredError?>()
        p.wipePart.reopen { reopened.add(it) }

        // The wipe's next pass.
        WipeLatch.close()
        val second = CountDownLatch(1)
        p.wipePart.quiesce { second.countDown() }
        busy.countDown()
        assertTrue(first.await(5, TimeUnit.SECONDS))
        assertTrue(second.await(5, TimeUnit.SECONDS))
        WipeLatch.open()
        p.wipePart.reopen { reopened.add(it) }
        (p.wipePart as WipePart.AfterWipe).afterWipe()
        h.awaitIdle()

        assertEquals(listOf<SecuredError?>(null, null), reopened.toList())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        val released = h.host.requests.filter { it.path == PlanPath.RELEASE }
        assertEquals("the first quiesce's place is freed, once", listOf(Fx.CODE), released.map { it.json.getString("code") })

        // Clean: nothing is asked by itself afterwards, and a code is kept again (the plan no longer reads a wipe).
        val before = h.host.requests.size
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(before, h.host.requests.size)
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        assertEquals("nothing else released", 1, releases())
    }
}
