package app.encrogram.core.background

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.RelayGrant
import app.encrogram.core.internal.Commands
import app.encrogram.core.internal.EngineHarness
import app.encrogram.core.internal.FakeRelayAccess
import app.encrogram.core.internal.SecuredLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.atomic.AtomicInteger

/**
 * G3: background receiving pauses while Secured is locked ([PlanPause]). The service is wanted in every state but
 * NEEDS_PLAN, and a pause resumes once, when the engine is up again, through one engine listener (no timer, no loop).
 */
class PlanPauseTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private lateinit var access: FakeRelayAccess

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        PlanPause.cancel()
    }

    @After
    fun tearDown() {
        PlanPause.cancel()
        if (::h.isInitialized) h.close()
    }

    /** A locked engine on the build's relays (no plan gate on the addresses, so the default fake core runs it). */
    private fun locked(): EngineHarness {
        access = FakeRelayAccess(plan = false, current = null)
        h = EngineHarness(tmp.newFolder(), access = access)
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        return h
    }

    private fun change(grant: RelayGrant?) {
        access.change(grant)
        h.awaitIdle()
    }

    @Test
    fun theServiceIsWantedInEveryStateButTheLock() {
        for (state in EngineState.values()) {
            assertEquals("$state", state != EngineState.NEEDS_PLAN, PlanPause.serviceWanted(state))
        }
        assertEquals(setOf(EngineState.RUNNING, EngineState.NEEDS_PROFILE), EngineState.values().filter { PlanPause.resumes(it) }.toSet())
    }

    @Test
    fun aPauseWaitsQuietlyAndResumesOnceWhenTheEngineIsUnlocked() {
        locked()
        val resumed = AtomicInteger()
        PlanPause.watchFor(h.engine) { resumed.incrementAndGet() }
        h.awaitIdle()
        // Locked: the first state heard is NEEDS_PLAN, so nothing starts; SecuredBackground.start would wait.
        assertEquals(0, resumed.get())
        assertTrue(PlanPause.paused())
        assertTrue(h.core.sent(Commands.START_CHAT).isEmpty())

        change(GRANT)
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertEquals(1, resumed.get())
        assertFalse(PlanPause.paused())

        // The watch ended with its one resume: a later lock and unlock don't start anything from here.
        change(null)
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        change(GRANT)
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertEquals(1, resumed.get())
    }

    @Test
    fun aSecondWatchForTheSameEngineIsIgnoredAndCancelEndsIt() {
        locked()
        val first = AtomicInteger()
        val second = AtomicInteger()
        PlanPause.watchFor(h.engine) { first.incrementAndGet() }
        PlanPause.watchFor(h.engine) { second.incrementAndGet() }
        h.awaitIdle()
        change(GRANT)
        assertEquals(1, first.get())
        assertEquals(0, second.get())

        change(null)
        val cancelled = AtomicInteger()
        PlanPause.watchFor(h.engine) { cancelled.incrementAndGet() }
        h.awaitIdle()
        assertTrue(PlanPause.paused())
        PlanPause.cancel()
        assertFalse(PlanPause.paused())
        change(GRANT)
        assertEquals(0, cancelled.get())
    }

    @Test
    fun aWatchAddedWhileTheEngineIsAlreadyUpResumesAtOnce() {
        locked()
        change(GRANT)
        val resumed = AtomicInteger()
        PlanPause.watchFor(h.engine) { resumed.incrementAndGet() }
        h.awaitIdle()
        assertEquals(1, resumed.get())
        assertFalse(PlanPause.paused())
    }

    private companion object {
        /** No passwords: the build's relays as written, with the plan's (open) limits. */
        val GRANT = RelayGrant(null, null, PlanLimits.OPEN)
    }
}
