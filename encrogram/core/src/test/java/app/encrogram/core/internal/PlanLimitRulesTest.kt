package app.encrogram.core.internal

import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.SecuredError
import app.encrogram.core.internal.media.MediaPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** G3: one rule per plan limit ([PlanLimitRules]). Pure. */
class PlanLimitRulesTest {

    private val cap = MediaPolicy.DEFAULT.capBytes
    private val guest = PlanLimits(false, 0, false, 0, false, 0)
    private val small = PlanLimits(true, 10L * 1024 * 1024, true, 5, true, 0)

    @Test
    fun openAllowsEverythingAsBefore() {
        val l = PlanLimits.OPEN
        assertEquals(cap, PlanLimits.PRODUCT_MAX_FILE_BYTES)
        assertNull(PlanLimitRules.sendFiles(l))
        assertNull(PlanLimitRules.fileSize(l, cap, cap))
        // Above the product cap is the media code's own refusal (MEDIA_TOO_LARGE), never the plan's.
        assertNull(PlanLimitRules.fileSize(l, cap + 1, cap))
        assertNull(PlanLimitRules.createGroup(l))
        assertNull(PlanLimitRules.groupSize(l, 100_000))
        assertNull(PlanLimitRules.groupLink(l, 100_000))
        assertNull(PlanLimitRules.claimName(l))
    }

    @Test
    fun aGuestPassSendsNoFilesMakesNoGroupsAndClaimsNoName() {
        assertEquals(ErrorMapper.planNoFiles(), PlanLimitRules.sendFiles(guest))
        assertEquals(ErrorMapper.planNoFiles(), PlanLimitRules.fileSize(guest, 1, cap))
        assertEquals(ErrorMapper.planNoGroups(), PlanLimitRules.createGroup(guest))
        assertEquals(ErrorMapper.planNoName(), PlanLimitRules.claimName(guest))
        assertEquals(ErrorMapper.PLAN_NO_FILES, "Your guest pass doesn't include sending files.")
        assertEquals(ErrorMapper.PLAN_NO_GROUPS, "Your guest pass doesn't include creating groups.")
        for (e in listOf(PlanLimitRules.sendFiles(guest)!!, PlanLimitRules.createGroup(guest)!!, PlanLimitRules.claimName(guest)!!)) {
            assertEquals(SecuredError.Kind.PLAN_LIMIT, e.kind)
        }
    }

    @Test
    fun aLowerFileCapRefusesOnlyAboveIt() {
        val max = 10L * 1024 * 1024
        assertNull(PlanLimitRules.fileSize(small, max, cap))
        val e = PlanLimitRules.fileSize(small, max + 1, cap)!!
        assertEquals(SecuredError.Kind.PLAN_LIMIT, e.kind)
        assertEquals("This file is too large for your plan. Your plan includes files up to 10 MB.", e.message)
        assertEquals("This file is too large for your plan. Your plan includes files up to 500 KB.", ErrorMapper.planFileSize(500L * 1024).message)
    }

    @Test
    fun groupSizeCountsUsAndTheNewPeople() {
        assertNull(PlanLimitRules.groupSize(small, 5))
        val e = PlanLimitRules.groupSize(small, 6)!!
        assertEquals(SecuredError.Kind.PLAN_LIMIT, e.kind)
        assertEquals("Your plan includes groups of up to 5 people.", e.message)
    }

    @Test
    fun aGroupLinkIsHandedOutOnlyWhileThereIsRoom() {
        assertNull(PlanLimitRules.groupLink(small, 4))
        assertEquals(ErrorMapper.planGroupSize(5), PlanLimitRules.groupLink(small, 5))
    }

    /**
     * Two states, two kinds: "not in your plan" (the plan works; the UI shows the sentence as it is) is never
     * "Secured is locked" (the UI offers the code sheet).
     */
    @Test
    fun aLimitIsPlanLimitAndOnlyTheLockIsNeedsPlan() {
        val limits = listOf(
            ErrorMapper.planNoFiles(),
            ErrorMapper.planNoGroups(),
            ErrorMapper.planNoName(),
            ErrorMapper.planGroupSize(5),
            ErrorMapper.planFileSize(10L * 1024 * 1024),
            ErrorMapper.planFileSize(0),
        )
        for (e in limits) assertEquals(e.message, SecuredError.Kind.PLAN_LIMIT, e.kind)
        for (e in listOf(ErrorMapper.needsPlan(), ErrorMapper.lockedRead(), ErrorMapper.deleteLocked())) {
            assertEquals(e.message, SecuredError.Kind.NEEDS_PLAN, e.kind)
        }
    }
}
