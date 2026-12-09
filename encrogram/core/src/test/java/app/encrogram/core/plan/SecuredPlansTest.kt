package app.encrogram.core.plan

import app.encrogram.core.api.GuestPasses
import app.encrogram.core.api.PlanConfig
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredPlan
import app.encrogram.core.api.SecuredPlans
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SecuredPlansTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: PlanHarness

    @Before
    fun setUp() {
        h = PlanHarness(tmp.root)
    }

    @After
    fun tearDown() = h.shutdown()

    private fun build(base: String?, keys: Map<String, String> = h.signer.keys): SecuredPlan =
        SecuredPlans.build(tmp.root, PlanConfig(base, keys), h.wiring)

    @Test
    fun aBuildWithNoPlanAddressIsNeverRequiredAndOpensTheRelaysAsBefore() {
        for (base in listOf(null, "", "   ")) {
            val plan = build(base)
            assertTrue("$base", plan is NotRequiredPlan)
            assertFalse(plan.required())
            assertEquals(PlanStatus.NOT_REQUIRED, plan.status())
            assertSame(RelayAccess.OPEN, SecuredPlans.accessOf(plan))
            SecuredPlans.refreshIfDue(plan)
        }
        h.awaitIdle()
        assertTrue(h.bases.isEmpty())
        assertTrue(h.host.requests.isEmpty())
        assertEquals(0, h.box.opens.get())
        assertFalse(h.planDir.exists())
    }

    @Test
    fun theNotRequiredPlanAnswersOnTheMainThreadAndRefusesOnlyWhatNeedsAPlan() {
        val plan = build(null)
        val notUsed = SecuredError(Kind.NOT_ALLOWED, PlanMessages.NOT_USED)
        assertEquals(notUsed, h.call<PlanStatus> { plan.activate(Fx.CODE, it) }.error())
        assertEquals(notUsed, h.call<GuestPasses> { plan.guestPasses(it) }.error())
        assertEquals(notUsed, h.call<GuestPasses> { plan.createGuestPass(it) }.error())
        val refreshed = h.call<PlanStatus> { plan.refresh(it) }
        assertEquals(PlanStatus.NOT_REQUIRED, refreshed.value())
        assertEquals(listOf("test-main"), refreshed.threads)
        assertEquals(Unit, h.call<Unit> { plan.removeFromThisPhone(it) }.value())

        val recorder = PlanRecorder()
        plan.addListener(recorder)
        h.awaitIdle()
        assertEquals(listOf(PlanStatus.NOT_REQUIRED), recorder.statuses)
        assertEquals(listOf("test-main"), recorder.threads)
        assertTrue(h.host.requests.isEmpty())
    }

    @Test
    fun aBuildWithAPlanAddressGetsOneObjectAsBothThePlanAndTheEnginesAccess() {
        val plan = build(" ${Fx.BASE} ")
        assertTrue(plan is PlanService)
        assertTrue(plan.required())
        val access = SecuredPlans.accessOf(plan)
        assertSame(plan, access)
        assertTrue(access.fromPlan())
        assertEquals(listOf(Fx.BASE), h.bases)
        assertEquals(PlanStatus.NO_PLAN, plan.status())
        assertNull(access.grant())

        h.call<PlanStatus> { plan.activate(Fx.CODE, it) }
        assertTrue("stored under noBackupFilesDir/encrogram_plan", h.file.isFile)
        assertNotNull(access.grant())
    }

    @Test
    fun aPlanAddressOrKeysThatCannotBeUsedLockSecuredInsteadOfOpeningIt() {
        val badBases = listOf(
            "http://chat.example.com/v1/plan/",
            "https://chat.example.com/v1/plan",
            "https://u@chat.example.com/v1/plan/",
            "https://chat.example.com/v1/pl an/",
            "not a url",
            "https://chat..example.com/v1/plan/",
        )
        val badKeys = listOf(
            emptyMap<String, String>(),
            mapOf("k1" to "not-a-key"),
            mapOf("k1" to TestSigner(curve = "secp384r1").publicB64),
        )
        val cases = badBases.map { it to h.signer.keys } + badKeys.map { Fx.BASE to it }
        for ((base, keys) in cases) {
            val name = "$base, ${keys.size} keys"
            val plan = build(base, keys)
            assertTrue(name, plan is MisconfiguredPlan)
            assertTrue(name, plan.required())
            assertEquals(name, PlanStatus.NO_PLAN, plan.status())
            val access = SecuredPlans.accessOf(plan)
            assertNotSame(name, RelayAccess.OPEN, access)
            assertTrue(name, access.fromPlan())
            assertNull(name, access.grant())
            SecuredPlans.refreshIfDue(plan)
        }
        h.awaitIdle()
        assertTrue(h.bases.isEmpty())
        assertTrue(h.host.requests.isEmpty())
        assertEquals(0, h.box.opens.get())
        assertFalse(h.planDir.exists())
    }

    @Test
    fun aMisconfiguredPlanAnswersOnTheMainThreadThatTheAppNeedsAnUpdate() {
        val plan = build(Fx.BASE, keys = emptyMap())
        val cantCheck = SecuredError(Kind.NOT_ALLOWED, PlanMessages.CANT_CHECK)
        val activated = h.call<PlanStatus> { plan.activate(Fx.CODE, it) }
        assertEquals(cantCheck, activated.error())
        assertEquals(listOf("test-main"), activated.threads)
        assertEquals(cantCheck, h.call<PlanStatus> { plan.refresh(it) }.error())
        assertEquals(cantCheck, h.call<GuestPasses> { plan.guestPasses(it) }.error())
        assertEquals(cantCheck, h.call<GuestPasses> { plan.createGuestPass(it) }.error())
        assertEquals(Unit, h.call<Unit> { plan.removeFromThisPhone(it) }.value())
        assertEquals(PlanStatus.NO_PLAN, plan.status())
        assertNull(SecuredPlans.accessOf(plan).grant())

        val recorder = PlanRecorder()
        plan.addListener(recorder)
        h.awaitIdle()
        assertEquals(listOf(PlanStatus.NO_PLAN), recorder.statuses)
        assertEquals(listOf("test-main"), recorder.threads)
        assertTrue(h.host.requests.isEmpty())
        assertFalse(h.planDir.exists())
        assertEquals("MisconfiguredPlan", plan.toString())
    }

    @Test
    fun aPlanFromSomewhereElseIsRefusedRatherThanOpened() {
        val foreign: SecuredPlan = object : SecuredPlan by NotRequiredPlan(h.main) {}
        try {
            SecuredPlans.accessOf(foreign)
            fail("a foreign plan was given relay access")
        } catch (e: IllegalArgumentException) {
            // expected
        }
    }
}
