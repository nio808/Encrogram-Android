package app.encrogram.core.internal

import app.encrogram.core.api.SecuredError
import app.encrogram.core.internal.ErrorMapper.Op
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F10: the gate on asking the plan for the relay access again, and which errors are a refusal for the relay's password. */
class AccessRenewalTest {

    private val auth = CoreError("errorAgent", "SMP", "AUTH")

    @Test
    fun builtInPasswordsAreNeverRenewed() {
        val gate = AccessRenewal()
        assertFalse(gate.shouldAsk(fromPlan = false, nowMs = 0))
        assertFalse(gate.shouldAsk(fromPlan = false, nowMs = 10 * AccessRenewal.GAP_MS))
    }

    @Test
    fun thePlanIsAskedAtMostOncePer10Minutes() {
        assertEquals(10L * 60 * 1000, AccessRenewal.GAP_MS)
        val gate = AccessRenewal()
        val t0 = 3_600_000L
        assertTrue("the first refusal asks", gate.shouldAsk(true, t0))
        assertFalse(gate.shouldAsk(true, t0))
        assertFalse(gate.shouldAsk(true, t0 + AccessRenewal.GAP_MS - 1))
        assertTrue(gate.shouldAsk(true, t0 + AccessRenewal.GAP_MS))
        assertFalse("measured from the last ask", gate.shouldAsk(true, t0 + AccessRenewal.GAP_MS + 1))
        assertTrue(gate.shouldAsk(true, t0 + 2 * AccessRenewal.GAP_MS))
    }

    @Test
    fun aRefusalWithNoPlanDoesNotUseUpTheGap() {
        val gate = AccessRenewal()
        assertFalse(gate.shouldAsk(false, 0))
        assertTrue(gate.shouldAsk(true, 1))
    }

    @Test
    fun aClockBehindTheLastAskAsksAgainRatherThanNeverAgain() {
        val gate = AccessRenewal()
        assertTrue(gate.shouldAsk(true, 5_000_000))
        assertTrue(gate.shouldAsk(true, 1_000))
    }

    @Test
    fun onlySmpAuthIsARelayAuthAndTheCallDecidesWhatItMeans() {
        assertTrue(ErrorMapper.isRelayAuth(auth))
        for (e in listOf(
            CoreError("errorAgent", "SMP", "QUOTA"),
            CoreError("errorAgent", "SMP", "NO_MSG"),
            CoreError("errorAgent", "BROKER", "TIMEOUT"),
            CoreError("errorAgent", "XFTP", "AUTH"),
            CoreError("errorAgent", "CONN", "NOT_FOUND"),
            CoreError("error", "commandError", null),
        )) {
            assertFalse(e.tag, ErrorMapper.isRelayAuth(e))
        }
    }

    @Test
    fun theMapperItselfIsUnchangedAndTheRenewingSentenceIsRetryable() {
        assertEquals(ErrorMapper.LINK_USED, ErrorMapper.fromCore(auth, Op.CONNECT).message)
        assertEquals(SecuredError.Kind.INVALID_LINK, ErrorMapper.fromCore(auth, Op.CONNECT).kind)
        assertEquals(ErrorMapper.engine("errorAgent.SMP.AUTH"), ErrorMapper.fromCore(auth, Op.INVITE))
        val renewing = ErrorMapper.accessRenewing()
        assertEquals(SecuredError.Kind.NETWORK, renewing.kind)
        assertEquals(ErrorMapper.ACCESS_RENEWING, renewing.message)
        assertFalse("no raw error tag on screen", renewing.message.contains("errorAgent"))
    }
}
