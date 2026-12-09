package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.EngineGate.Needs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G3: the one "may this call run now" table ([EngineGate]). Pure. */
class EngineGateTest {

    @Test
    fun outsideTheLockEveryRowAnswersAsTheOldRunningCheck() {
        // The old check: RUNNING with the store open, else ErrorMapper.notRunning(state). The lock adds nothing here.
        for (state in EngineState.values().filter { it != EngineState.NEEDS_PLAN }) {
            for (open in listOf(true, false)) {
                val old = if (state == EngineState.RUNNING && open) null else ErrorMapper.notRunning(state)
                for (needs in Needs.values()) {
                    assertEquals("$state $open $needs", old, EngineGate.refusal(state, open, needs))
                }
            }
        }
    }

    @Test
    fun lockedReadsRunAndEverythingElseAsksForAPlan() {
        assertNull(EngineGate.refusal(EngineState.NEEDS_PLAN, true, Needs.LOCAL))
        // The core decides these; its answer goes through lockedReadAnswer.
        assertNull(EngineGate.refusal(EngineState.NEEDS_PLAN, true, Needs.STARTED))
        val relay = EngineGate.refusal(EngineState.NEEDS_PLAN, true, Needs.RELAY)!!
        assertEquals(SecuredError.Kind.NEEDS_PLAN, relay.kind)
        assertEquals(ErrorMapper.NEEDS_PLAN, relay.message)
        // No store (never expected while locked): nothing runs.
        for (needs in Needs.values()) assertEquals(ErrorMapper.needsPlan(), EngineGate.refusal(EngineState.NEEDS_PLAN, false, needs))
    }

    @Test
    fun aLockedReadTheCoreWontServeAnswersWithTheLockedSentence() {
        val notStarted = SecuredResult.Err(ErrorMapper.notRunning(EngineState.FAILED))
        val locked = EngineGate.lockedReadAnswer(EngineState.NEEDS_PLAN, notStarted) as SecuredResult.Err
        assertEquals(SecuredError.Kind.NEEDS_PLAN, locked.error.kind)
        assertEquals(ErrorMapper.LOCKED_READ, locked.error.message)
        // Any other answer, or any other state, passes unchanged.
        val ok = SecuredResult.Ok(listOf(1))
        assertEquals(ok, EngineGate.lockedReadAnswer(EngineState.NEEDS_PLAN, ok))
        val gone = SecuredResult.Err(ErrorMapper.chatGone())
        assertEquals(gone, EngineGate.lockedReadAnswer(EngineState.NEEDS_PLAN, gone))
        for (state in EngineState.values().filter { it != EngineState.NEEDS_PLAN }) {
            assertEquals(notStarted, EngineGate.lockedReadAnswer(state, notStarted))
        }
    }

    @Test
    fun notRunningWhileLockedIsTheNeedsPlanError() {
        assertEquals(ErrorMapper.needsPlan(), ErrorMapper.notRunning(EngineState.NEEDS_PLAN))
        assertEquals(SecuredError.Kind.NO_PROFILE, ErrorMapper.notRunning(EngineState.NEEDS_PROFILE).kind)
        assertEquals(SecuredError.Kind.ENGINE_NOT_RUNNING, ErrorMapper.notRunning(EngineState.FAILED).kind)
    }
}
