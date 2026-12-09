package app.encrogram.core.plan

import app.encrogram.core.api.PlanKind
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.PlanState
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayGrant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanMachineTest {

    private val signer = TestSigner()
    private val device = Fx.device()
    private val record = Fx.record(signer, device)
    private val serverLimits = PlanLimits(true, 104_857_600, true, 20, true, 3)

    @Test
    fun theStateFollowsTrustedTimeThroughActiveGraceAndExpiredWithBothEndsOfTheGracePeriodInGrace() {
        val table = listOf(
            Long.MIN_VALUE to PlanState.ACTIVE,
            Fx.T0 to PlanState.ACTIVE,
            Fx.EXP - 1 to PlanState.ACTIVE,
            Fx.EXP to PlanState.GRACE,
            Fx.EXP + 1 to PlanState.GRACE,
            Fx.EXP + Fx.GRACE to PlanState.GRACE,
            Fx.EXP + Fx.GRACE + 1 to PlanState.EXPIRED,
            Long.MAX_VALUE to PlanState.EXPIRED,
        )
        for ((now, state) in table) assertEquals("at $now", state, PlanMachine.decide(true, record, now).status.state)
    }

    @Test
    fun anActivePlanCarriesTheServerLimitsThePasswordsAndChangesNextAtItsEnd() {
        val d = PlanMachine.decide(true, record, Fx.T0)
        assertEquals(PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", Fx.EXP, Fx.EXP + Fx.GRACE, serverLimits), d.status)
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), d.grant)
        assertEquals(Fx.EXP, d.nextChangeAtMs)
        assertTrue(d.status.unlocked)
    }

    @Test
    fun graceKeepsTheSameGrantAsActiveAndChangesNextOneMillisecondAfterTheGraceEnds() {
        val active = PlanMachine.decide(true, record, Fx.EXP - 1)
        val grace = PlanMachine.decide(true, record, Fx.EXP)
        assertEquals(PlanState.GRACE, grace.status.state)
        assertEquals("ACTIVE to GRACE leaves the engine's grant alone", active.grant, grace.grant)
        assertEquals(Fx.EXP + Fx.GRACE + 1, grace.nextChangeAtMs)
        assertTrue(grace.status.unlocked)
    }

    @Test
    fun anExpiredPlanHasNoGrantNoLimitsAndNoNextChangeButStillNamesThePlanAndItsDates() {
        val d = PlanMachine.decide(true, record, Fx.EXP + Fx.GRACE + 1)
        assertEquals(PlanStatus(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", Fx.EXP, Fx.EXP + Fx.GRACE, PlanLimits.NONE), d.status)
        assertNull(d.grant)
        assertNull(d.nextChangeAtMs)
        assertFalse(d.status.unlocked)
    }

    @Test
    fun aPlanTheServerEndedIsExpiredEvenBeforeItsOwnEnd() {
        val d = PlanMachine.decide(true, record.markedEnded(), Fx.T0)
        assertEquals(PlanState.EXPIRED, d.status.state)
        assertNull(d.grant)
        assertNull(d.nextChangeAtMs)
        assertEquals(PlanLimits.NONE, d.status.limits)
    }

    @Test
    fun noRecordIsNoPlanAndABuildWithoutTheGateIsNotRequiredWithTheOpenGrantWhateverTheRecord() {
        assertEquals(PlanMachine.NO_PLAN, PlanMachine.decide(true, null, Fx.T0))
        assertEquals(PlanStatus.NO_PLAN, PlanMachine.NO_PLAN.status)
        assertNull(PlanMachine.NO_PLAN.grant)

        for (r in listOf(null, record, record.markedEnded())) {
            val d = PlanMachine.decide(false, r, Long.MAX_VALUE)
            assertEquals(PlanStatus.NOT_REQUIRED, d.status)
            assertEquals(RelayAccess.OPEN.grant(), d.grant)
            assertNull(d.nextChangeAtMs)
        }
    }

    @Test
    fun aRecordWhoseGrantWasMadeForAnotherDeviceIsNoPlan() {
        val other = Fx.device(fill = 9)
        val grantForOther = Fx.record(signer, other)
        val mixed = PlanRecord(Fx.CODE, device, grantForOther.grantBytes, grantForOther.sig, signer.kid, Fx.SMP, Fx.XFTP, Fx.T0, Fx.T0, Fx.UPTIME, false, grantForOther.grant)
        assertEquals(PlanMachine.NO_PLAN, PlanMachine.decide(true, mixed, Fx.T0))
    }

    @Test
    fun withoutAFileRelayPasswordFilesAreOffWhateverTheServerLimitsSay() {
        val noXftp = Fx.record(signer, device, xftp = null)
        val d = PlanMachine.decide(true, noXftp, Fx.T0)
        assertFalse(d.status.limits.canSendFiles)
        assertEquals(RelayGrant(Fx.SMP, null, serverLimits.copy(canSendFiles = false)), d.grant)
    }

    @Test
    fun theLargestFileIsCappedAtTheProductLimitAndOtherLimitsPassThrough() {
        val big = """{"files":true,"maxFileBytes":9000000000,"groups":false,"maxGroupMembers":null,"names":false,"passes":0}"""
        val r = Fx.record(signer, device, grant = Fx.grantJson(Fx.tag(device), limits = big))
        val limits = PlanMachine.decide(true, r, Fx.T0).status.limits
        assertEquals(PlanLimits(true, PlanLimits.PRODUCT_MAX_FILE_BYTES, false, null, false, 0), limits)

        val small = """{"files":true,"maxFileBytes":1000,"groups":true,"maxGroupMembers":5,"names":true,"passes":1}"""
        val r2 = Fx.record(signer, device, grant = Fx.grantJson(Fx.tag(device), limits = small))
        assertEquals(PlanLimits(true, 1000, true, 5, true, 1), PlanMachine.decide(true, r2, Fx.T0).status.limits)
    }

    @Test
    fun aGuestPassIsReportedAsAGuestKindWithItsOwnLimits() {
        val r = Fx.record(signer, device, grant = Fx.grantJson(Fx.tag(device), kind = "guest", plan = "guest-14", limits = Fx.GUEST_LIMITS), xftp = null)
        val d = PlanMachine.decide(true, r, Fx.T0)
        assertEquals(PlanKind.GUEST, d.status.kind)
        assertEquals("guest-14", d.status.planId)
        assertEquals(PlanLimits(false, 0, false, null, false, 0), d.status.limits)
        assertEquals(RelayGrant(Fx.SMP, null, PlanLimits(false, 0, false, null, false, 0)), d.grant)
    }

    @Test
    fun aGraceEndAtTheLargestTimeNeverOverflowsAndHasNoNextChange() {
        val r = Fx.record(signer, device, grant = Fx.grantJson(Fx.tag(device), exp = Long.MAX_VALUE - 10, grace = 1_000))
        assertEquals(Long.MAX_VALUE, r.grant.graceEndMs)
        val d = PlanMachine.decide(true, r, Long.MAX_VALUE)
        assertEquals(PlanState.GRACE, d.status.state)
        assertNull(d.nextChangeAtMs)
    }

    @Test
    fun aZeroGracePeriodLocksOneMillisecondAfterTheEnd() {
        val r = Fx.record(signer, device, grant = Fx.grantJson(Fx.tag(device), grace = 0))
        assertEquals(PlanState.GRACE, PlanMachine.decide(true, r, Fx.EXP).status.state)
        assertEquals(PlanState.EXPIRED, PlanMachine.decide(true, r, Fx.EXP + 1).status.state)
    }

    @Test
    fun aRefreshIsDueOnceTheGrantIsAsOldAsItsRefreshPeriod() {
        val r = Fx.record(signer, device, fetchedAt = Fx.T0)
        assertFalse(PlanMachine.refreshDue(r, Fx.T0))
        assertFalse(PlanMachine.refreshDue(r, Fx.T0 + Fx.DAY - 1))
        assertTrue(PlanMachine.refreshDue(r, Fx.T0 + Fx.DAY))
        assertTrue(PlanMachine.refreshDue(r, Fx.EXP + Fx.GRACE + 1))
    }

    @Test
    fun anAskIsWantedOnceTheGrantIsAsOldAsItsRefreshPeriodOrWheneverThePlanHasEnded() {
        val fresh = Fx.record(signer, device, fetchedAt = Fx.T0)
        val table = listOf(
            Triple(fresh, Fx.T0, false),
            Triple(fresh, Fx.T0 + Fx.DAY - 1, false),
            Triple(fresh, Fx.T0 + Fx.DAY, true),
            Triple(fresh, Fx.EXP, true),
            // Ended by the server a minute after a fresh grant: a renewal can only come by asking.
            Triple(fresh.markedEnded(), Fx.T0 + Fx.MINUTE, true),
        )
        for ((r, now, wanted) in table) {
            val state = PlanMachine.decide(true, r, now).status.state
            assertEquals("at $now, $state", wanted, PlanMachine.refreshWanted(r, state, now))
            // refreshAtMs is the same rule as a time: wanted exactly from then on.
            assertEquals("at $now, $state", wanted, now >= PlanMachine.refreshAtMs(r, state, now))
        }
        assertEquals(Fx.T0 + Fx.DAY, PlanMachine.refreshAtMs(fresh, PlanState.ACTIVE, Fx.T0))
        assertEquals(Fx.T0 + 5, PlanMachine.refreshAtMs(fresh, PlanState.EXPIRED, Fx.T0 + 5))
        val forever = Fx.record(signer, device, grant = Fx.grantJson(Fx.tag(device), refresh = Long.MAX_VALUE - 1))
        assertEquals("saturates instead of overflowing", Long.MAX_VALUE, PlanMachine.refreshAtMs(forever, PlanState.ACTIVE, Fx.T0))
    }

    @Test
    fun theTimerWaitsForTheFirstOfTheNextChangeAndTheNextAllowedAskButNeverLongerThanItsMaximum() {
        val now = Fx.T0
        val max = PlanService.MAX_TIMER_MS
        val gap = PlanService.AUTO_ASK_GAP_MS
        val h = Fx.HOUR
        data class Row(val name: String, val changeAt: Long?, val askAt: Long?, val gapLeft: Long, val delay: Long)
        val table = listOf(
            Row("nothing coming", null, null, 0, max),
            Row("a change soon", now + Fx.MINUTE, null, 0, Fx.MINUTE),
            Row("a change far off", now + 30 * Fx.DAY, null, 0, max),
            Row("an ask due later", null, now + 20 * Fx.MINUTE, 0, 20 * Fx.MINUTE),
            Row("an ask due now, never asked", null, now, 0, 0),
            Row("an ask due now, asked a minute ago", null, now, gap - Fx.MINUTE, gap - Fx.MINUTE),
            Row("an overdue ask that keeps failing waits the whole gap", null, now - Fx.DAY, gap, gap),
            Row("a change comes before the gap ends", now + Fx.MINUTE, now, gap, Fx.MINUTE),
            Row("the gap ends before the change", now + h, now, gap, gap),
            Row("a late change", now - 5, null, 0, 0),
            Row("the farthest times never overflow", Long.MAX_VALUE, Long.MAX_VALUE, 0, max),
        )
        for (r in table) assertEquals(r.name, r.delay, PlanMachine.timerDelayMs(now, r.changeAt, r.askAt, r.gapLeft, max))
        assertEquals("from far in the past, still capped", max, PlanMachine.timerDelayMs(Long.MIN_VALUE + 1, Long.MAX_VALUE, null, 0, max))
    }
}
