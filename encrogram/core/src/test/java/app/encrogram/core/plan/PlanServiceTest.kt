package app.encrogram.core.plan

import app.encrogram.core.api.GuestPass
import app.encrogram.core.api.GuestPasses
import app.encrogram.core.api.PlanKind
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.PlanState
import app.encrogram.core.api.PlanStatus
import app.encrogram.core.api.RelayGrant
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredPlans
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.jsonKeys
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

class PlanServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: PlanHarness
    private val logs = CopyOnWriteArrayList<String>()

    private val serverLimits = PlanLimits(true, 104_857_600, true, 20, true, 3)
    private val active = PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", Fx.EXP, Fx.EXP + Fx.GRACE, serverLimits)
    private val unusable = SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE)

    @Before
    fun setUp() {
        h = PlanHarness(tmp.root)
        SecuredLog.testSink = { logs.add(it) }
    }

    /** Every test is also a canary: nothing secret in any log line, and every line is fixed words and a number. */
    @After
    fun tearDown() {
        SecuredLog.testSink = null
        h.shutdown()
        val secrets = listOf(
            Fx.CODE, Fx.CODE2, "7K2M9", Fx.SMP, Fx.XFTP, "smpPassword2", "example.com", "https", "eyJ2Ijox",
            Fx.url(Fx.device(1)), Fx.url(Fx.device(2)), Fx.tag(Fx.device(1)), Fx.tag(Fx.device(2)),
        )
        val shape = Regex("^[A-Z_]+( kind=[A-Za-z0-9_.-]+)?( n=-?[0-9]+)?$")
        for (line in logs) {
            assertTrue("log line shape: $line", shape.matches(line))
            for (s in secrets) assertFalse("log line carries a secret: $line", line.contains(s))
        }
    }

    private fun activated(): PlanService {
        val p = h.service()
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        return p
    }

    private fun grantFor(r: FakePlanHost.Request): ByteArray = Fx.grantJson(Fx.tag(Fx.deviceOf(r))).toByteArray(Charsets.UTF_8)

    // ---- a fresh phone ----

    @Test
    fun aFreshPhoneHasNoPlanAndTouchesNeitherTheNetworkNorTheKeystore() {
        val p = h.service()
        assertTrue(p.required())
        assertTrue(p.fromPlan())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        h.awaitIdle()
        assertTrue(h.host.requests.isEmpty())
        assertEquals(0, h.box.opens.get())
        assertFalse(h.planDir.exists())
        assertEquals(listOf(Fx.BASE), h.bases)
        assertEquals("PlanService", p.toString())
    }

    @Test
    fun aCodeThatIsNotACodeIsRefusedOnThePhoneWithoutAsking() {
        val p = h.service()
        for (c in listOf("", "hello", "ENCRO-7K2M9-ABCD", "ENCRO-7K2M9-ABCDE-FGHJU")) {
            val a = h.call<PlanStatus> { p.activate(c, it) }
            assertEquals(c, SecuredError(Kind.CODE_REFUSED, PlanMessages.NOT_VALID), a.error())
            assertEquals(listOf("test-main"), a.threads)
        }
        assertTrue(h.host.requests.isEmpty())
    }

    @Test
    fun withNoPlanRefreshAndGuestPassesAskForACodeAndSendNothing() {
        val p = h.service()
        val needsPlan = SecuredError(Kind.NEEDS_PLAN, PlanMessages.NEEDS_PLAN)
        assertEquals(needsPlan, h.call<PlanStatus> { p.refresh(it) }.error())
        assertEquals(needsPlan, h.call<GuestPasses> { p.guestPasses(it) }.error())
        assertEquals(needsPlan, h.call<GuestPasses> { p.createGuestPass(it) }.error())
        p.refreshIfDue()
        h.awaitIdle()
        assertTrue(h.host.requests.isEmpty())
    }

    // ---- activation ----

    @Test
    fun activatingACodeAsTypedStoresThePlanUnlocksTheRelaysAndAnswersOnTheMainThread() {
        val p = h.service()
        val hook = EngineHook()
        p.setListener(hook)
        val a = h.call<PlanStatus> { p.activate("encro 7k2m9 abcde fghjk", it) }

        assertEquals(active, a.value())
        assertEquals(listOf("test-main"), a.threads)
        assertEquals(active, p.status())
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
        assertEquals(1, hook.calls.get())
        assertEquals(listOf("test-main"), hook.threads)

        val request = h.host.requests.single()
        assertEquals(PlanPath.ACTIVATE, request.path)
        assertEquals("test-plan", request.thread)
        assertEquals("only the code and a token made for it", setOf("v", "code", "device"), jsonKeys(request.json))
        assertEquals(Fx.CODE, request.json.get("code"))
        assertArrayEquals(Fx.device(1), Fx.deviceOf(request))
        assertTrue(h.file.isFile)
    }

    @Test
    fun aStoredPlanWorksAfterARestartWithNoNetwork() {
        activated()
        h.server.down = true
        val again = h.service()
        assertEquals(active, again.status())
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), again.grant())
        h.awaitIdle()
        assertEquals(1, h.host.requests.size)
    }

    @Test
    fun theFirstReadWaitsForASlowKeystoreInsteadOfAnsweringNoPlan() {
        activated()
        h.box.openDelayMs = 300
        val again = h.service()
        assertNotNull("the first grant() waited for the load", again.grant())
    }

    private fun loadWaitTimeouts(): Int = logs.count { it == "STATE kind=plan_load_wait_timeout" }

    @Test
    fun aLoadSlowerThanTheFirstWaitIsWaitedForOnceAndLaterReadsAnswerAtOnceUntilItEnds() {
        storedPlan()
        val gate = CountDownLatch(1)
        h.box.openGate = gate
        val wait = 200L
        val p = h.service(loadWaitMs = wait)
        val hook = EngineHook()
        p.setListener(hook)
        try {
            val start = System.nanoTime()
            assertEquals("fail closed while it loads", PlanStatus.NO_PLAN, p.status())
            assertTrue("the first read waited", System.nanoTime() - start >= wait * 1_000_000)
            assertEquals(1, loadWaitTimeouts())

            // The burst of reads at start: with the load still held, any read that waited would run out and say so.
            repeat(5) {
                assertNull(p.grant())
                assertEquals(PlanStatus.NO_PLAN, p.status())
            }
            assertEquals("no later read waited", 1, loadWaitTimeouts())
        } finally {
            gate.countDown()
        }
        h.awaitIdle()
        assertEquals("the load's own announcement tells the engine", 1, hook.calls.get())
        assertEquals(active, p.status())
        assertEquals(1, loadWaitTimeouts())
    }

    @Test
    fun theFirstReadWaitsForTheLoadButNotForTheWriteAfterIt() {
        storedPlan()
        // A step of trusted time has passed since the file's mark, so the load writes it again: through a held seal.
        h.elapsed.addAndGet(PlanService.PERSIST_STEP_MS)
        val gate = CountDownLatch(1)
        h.box.sealGate = gate
        val p = h.service()
        try {
            assertEquals("the read was let go before the write", active, p.status())
            assertEquals(0, loadWaitTimeouts())
        } finally {
            gate.countDown()
        }
        h.awaitIdle()
        assertEquals("and the write still happened", Fx.T0 + PlanService.PERSIST_STEP_MS, savedClock())
    }

    @Test
    fun aRetryAfterALostAnswerSendsTheSameTokenAndANewCodeGetsANewOne() {
        val p = h.service()
        h.server.down = true
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.NO_CONNECTION), h.call<PlanStatus> { p.activate(Fx.CODE, it) }.error())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        h.call<PlanStatus> { p.activate(Fx.CODE, it) }
        h.server.down = false
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        for (r in h.host.requests) assertArrayEquals("one place on the code, never three", Fx.device(1), Fx.deviceOf(r))

        h.server.down = true
        h.call<PlanStatus> { p.activate(Fx.CODE2, it) }
        assertArrayEquals(Fx.device(2), Fx.deviceOf(h.host.requests[3]))
        assertEquals("a failed other code leaves the plan alone", active, p.status())
        h.call<PlanStatus> { p.activate(Fx.CODE, it) }
        assertArrayEquals("the stored code keeps its token", Fx.device(1), Fx.deviceOf(h.host.requests[4]))
    }

    @Test
    fun anActivationRefusedForTheStoredCodeChangesNothingOnThePhone() {
        val p = activated()
        val table = listOf(
            Triple(403, "unknown_device", PlanMessages.ON_ANOTHER_PHONE),
            Triple(410, "ended", PlanMessages.ENDED),
            Triple(404, "unknown_code", PlanMessages.NOT_KNOWN),
            Triple(403, "revoked", PlanMessages.CANCELLED),
            Triple(409, "device_limit", PlanMessages.DEVICE_LIMIT),
            Triple(410, "pass_unused_too_long", PlanMessages.PASS_UNUSED),
            Triple(400, "bad_request", PlanMessages.NOT_VALID),
        )
        for ((status, code, message) in table) {
            h.server.error = status to code
            assertEquals(code, SecuredError(Kind.CODE_REFUSED, message), h.call<PlanStatus> { p.activate(Fx.CODE, it) }.error())
            assertEquals(code, active, p.status())
            assertTrue(code, h.file.isFile)
        }
    }

    @Test
    fun aBuildWhoseKeysDoNotMatchTheServerNeverUnlocks() {
        val p = h.service(keys = TestSigner("k1").keys)
        assertEquals(unusable, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.error())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertFalse(h.file.exists())
    }

    @Test
    fun aPlanThatCannotBeWrittenStillWorksUntilTheAppCloses() {
        h.box.sealFailure = RuntimeException("keystore")
        val p = h.service()
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        assertEquals(PlanState.ACTIVE, p.status().state)
        assertFalse(h.file.exists())
    }

    // ---- refresh ----

    private class Case(val name: String, val reply: (FakePlanHost.Request) -> FakePlanHost.Reply?, val error: SecuredError)

    /** The answers that are "no answer" whatever the call (§5, §4): nothing may change on the phone for any of them. */
    private fun noAnswerCases(): List<Case> = listOf(
        Case("no answer", { null }, SecuredError(Kind.NETWORK, PlanMessages.NO_CONNECTION)),
        Case("503 busy", { FakePlanHost.Reply(503, """{"error":"busy"}""") }, SecuredError(Kind.NETWORK, PlanMessages.BUSY)),
        Case("429", { FakePlanHost.Reply(429, """{"error":"slow_down"}""") }, SecuredError(Kind.NETWORK, PlanMessages.BUSY)),
        Case("500", { FakePlanHost.Reply(500, "oops") }, SecuredError(Kind.NETWORK, PlanMessages.serverError(500))),
        Case("404 proxy page", { FakePlanHost.Reply(404, "<html>Not Found</html>") }, SecuredError(Kind.NETWORK, PlanMessages.serverError(404))),
        Case("403 empty", { FakePlanHost.Reply(403, "") }, SecuredError(Kind.NETWORK, PlanMessages.serverError(403))),
        Case("302 with a code", { FakePlanHost.Reply(302, """{"error":"unknown_device"}""") }, SecuredError(Kind.NETWORK, PlanMessages.serverError(302))),
        Case("200 not json", { FakePlanHost.Reply(200, "<html>") }, unusable),
        Case("too large", { FakePlanHost.Reply(200, " ".repeat(PlanClient.MAX_ANSWER_BYTES + 1)) }, unusable),
        Case("another key", { r -> FakePlanHost.Reply(200, Fx.answer(TestSigner("k1"), grantFor(r))) }, unusable),
        Case("unknown key id", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grantFor(r), kid = "k7")) }, unusable),
        Case("for another phone", { FakePlanHost.Reply(200, Fx.answer(h.signer, Fx.grantJson(Fx.tag(Fx.device(9))).toByteArray())) }, unusable),
        Case("bad password", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grantFor(r), smp = "\"a@b\"")) }, unusable),
    )

    /** A `200` grant that fails one check of §4: refused whole, so it counts as no answer. */
    private fun failedChecks(): List<Case> {
        fun grant(r: FakePlanHost.Request, kind: String = "plan", iat: Long = Fx.T0) =
            Fx.grantJson(Fx.tag(Fx.deviceOf(r)), iat = iat, kind = kind)
        return listOf(
            Case("wrong version", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).replace("\"v\":1", "\"v\":2").toByteArray())) }, unusable),
            Case("unknown kind", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r, kind = "trial").toByteArray())) }, unusable),
            Case("signed after the end of grace", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r, iat = Fx.EXP + Fx.GRACE + 1).toByteArray())) }, unusable),
            Case("empty smp", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), smp = "\"\"")) }, unusable),
            Case("smp with a colon", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), smp = "\"a:b\"")) }, unusable),
            Case("smp null", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), smp = "null")) }, unusable),
            Case("empty xftp", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), xftp = "\"\"")) }, unusable),
            Case("xftp with a space", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), xftp = "\"a b\"")) }, unusable),
            Case("xftp a number", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), xftp = "5")) }, unusable),
            Case("unknown key id", { r -> FakePlanHost.Reply(200, Fx.answer(h.signer, grant(r).toByteArray(), kid = "k7")) }, unusable),
            Case("another key", { r -> FakePlanHost.Reply(200, Fx.answer(TestSigner("k1"), grant(r).toByteArray())) }, unusable),
            Case("for another phone", { FakePlanHost.Reply(200, Fx.answer(h.signer, Fx.grantJson(Fx.tag(Fx.device(9))).toByteArray())) }, unusable),
        )
    }

    @Test
    fun aRefreshWithoutAUsableAnswerKeepsThePlanExactlyAsItWasAndAProxyPageNeverRemovesIt() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val fileBefore = h.file.readBytes()
        val grantBefore = p.grant()
        val cases = noAnswerCases() + listOf(
            Case("bad_request", { FakePlanHost.Reply(400, """{"error":"bad_request"}""") }, unusable),
            Case("not_allowed", { FakePlanHost.Reply(403, """{"error":"not_allowed"}""") }, unusable),
            Case("no_passes_left", { FakePlanHost.Reply(409, """{"error":"no_passes_left"}""") }, unusable),
            Case("device_limit", { FakePlanHost.Reply(409, """{"error":"device_limit"}""") }, SecuredError(Kind.CODE_REFUSED, PlanMessages.DEVICE_LIMIT)),
            Case("pass_unused_too_long", { FakePlanHost.Reply(410, """{"error":"pass_unused_too_long"}""") }, SecuredError(Kind.CODE_REFUSED, PlanMessages.PASS_UNUSED)),
        )
        for (c in cases) {
            h.host.answer = c.reply
            assertEquals(c.name, c.error, h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(c.name, active, p.status())
            assertEquals(c.name, grantBefore, p.grant())
            assertArrayEquals(c.name, fileBefore, h.file.readBytes())
        }
        assertEquals(0, hook.calls.get())
    }

    @Test
    fun aGrantThatFailsAnyCheckOfSection4IsRefusedWholeOnActivationAndOnRefresh() {
        val p = h.service()
        val hook = EngineHook()
        p.setListener(hook)
        for (c in failedChecks()) {
            h.host.answer = c.reply
            assertEquals(c.name, c.error, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.error())
            assertEquals(c.name, PlanStatus.NO_PLAN, p.status())
            assertNull(c.name, p.grant())
            assertFalse(c.name, h.file.exists())
        }
        assertEquals(0, hook.calls.get())

        h.host.answer = { h.server.reply(it) }
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        val fileBefore = h.file.readBytes()
        val grantBefore = p.grant()
        hook.calls.set(0)
        for (c in failedChecks()) {
            h.host.answer = c.reply
            assertEquals(c.name, c.error, h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(c.name, active, p.status())
            assertEquals(c.name, grantBefore, p.grant())
            assertArrayEquals(c.name, fileBefore, h.file.readBytes())
        }
        assertEquals(0, hook.calls.get())
    }

    @Test
    fun anActivationWithNoUsableAnswerLeavesTheStoredPlanAndItsFileExactlyAsTheyWere() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val fileBefore = h.file.readBytes()
        val grantBefore = p.grant()
        for (code in listOf(Fx.CODE, Fx.CODE2)) {
            for (c in noAnswerCases()) {
                h.host.answer = c.reply
                assertEquals("$code ${c.name}", c.error, h.call<PlanStatus> { p.activate(code, it) }.error())
                assertEquals("$code ${c.name}", active, p.status())
                assertEquals("$code ${c.name}", grantBefore, p.grant())
                assertArrayEquals("$code ${c.name}", fileBefore, h.file.readBytes())
            }
        }
        assertEquals(0, hook.calls.get())
        assertTrue("nothing is released when nothing was activated", h.host.requests.none { it.path == PlanPath.RELEASE })
    }

    @Test
    fun everyRefusalOfAnActivationOnAFreshPhoneIsItsOwnMessageAndLeavesNoPlanAndNoFile() {
        val p = h.service()
        val hook = EngineHook()
        p.setListener(hook)
        val table = listOf(
            Triple(400, "bad_request", SecuredError(Kind.CODE_REFUSED, PlanMessages.NOT_VALID)),
            Triple(404, "unknown_code", SecuredError(Kind.CODE_REFUSED, PlanMessages.NOT_KNOWN)),
            Triple(403, "revoked", SecuredError(Kind.CODE_REFUSED, PlanMessages.CANCELLED)),
            Triple(403, "unknown_device", SecuredError(Kind.CODE_REFUSED, PlanMessages.ON_ANOTHER_PHONE)),
            Triple(409, "device_limit", SecuredError(Kind.CODE_REFUSED, PlanMessages.DEVICE_LIMIT)),
            Triple(410, "ended", SecuredError(Kind.CODE_REFUSED, PlanMessages.ENDED)),
            Triple(410, "pass_unused_too_long", SecuredError(Kind.CODE_REFUSED, PlanMessages.PASS_UNUSED)),
            Triple(403, "not_allowed", unusable),
            Triple(409, "no_passes_left", unusable),
        )
        for ((status, code, error) in table) {
            h.server.error = status to code
            assertEquals(code, error, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.error())
            assertEquals(code, PlanStatus.NO_PLAN, p.status())
            assertNull(code, p.grant())
            assertFalse(code, h.file.exists())
        }
        assertEquals(0, hook.calls.get())
        assertTrue(h.host.requests.all { it.path == PlanPath.ACTIVATE })
    }

    @Test
    fun aRefusalForAnotherCodeNeverTouchesTheStoredPlanWhateverTheCode() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val before = h.file.readBytes()
        val errors = listOf(
            400 to "bad_request", 404 to "unknown_code", 403 to "revoked", 403 to "unknown_device", 409 to "device_limit",
            410 to "ended", 410 to "pass_unused_too_long", 403 to "not_allowed", 409 to "no_passes_left",
        )
        for ((status, code) in errors) {
            h.server.error = status to code
            h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.error()
            assertEquals(code, active, p.status())
            assertNotNull(code, p.grant())
            assertArrayEquals(code, before, h.file.readBytes())
        }
        assertEquals(0, hook.calls.get())
        assertTrue(h.host.requests.none { it.path == PlanPath.RELEASE })
    }

    @Test
    fun aPlanTheServerEndedStaysEndedWhateverANoAnswerSays() {
        val p = activated()
        h.server.error = 410 to "ended"
        h.call<PlanStatus> { p.refresh(it) }
        val ended = p.status()
        assertEquals(PlanState.EXPIRED, ended.state)
        val hook = EngineHook()
        p.setListener(hook)
        val fileBefore = h.file.readBytes()
        for (c in noAnswerCases()) {
            h.host.answer = c.reply
            assertEquals(c.name, c.error, h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(c.name, ended, p.status())
            assertNull(c.name, p.grant())
            assertArrayEquals(c.name, fileBefore, h.file.readBytes())
        }
        assertEquals(0, hook.calls.get())
        assertEquals(PlanState.EXPIRED, h.service().status().state)
    }

    @Test
    fun aSecondEndedAnswerChangesNothingWritesNothingAndTellsNobody() {
        val p = activated()
        h.server.error = 410 to "ended"
        h.call<PlanStatus> { p.refresh(it) }
        val ended = p.status()
        assertEquals(PlanState.EXPIRED, ended.state)
        val hook = EngineHook()
        p.setListener(hook)
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()

        // A gap later the clock's mark has moved more than a step: a read has it written first, so what follows is only
        // about the two `ended` answers.
        h.pass(PlanService.AUTO_ASK_GAP_MS)
        assertEquals(ended, p.status())
        h.awaitIdle()
        val fileBefore = h.file.readBytes()
        val seals = h.box.seals.get()
        val asks = h.host.requests.size

        // The timer asks again, and so does the user: the server says `ended` both times.
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals("the timer asked again", asks + 1, h.host.requests.size)
        assertEquals(SecuredError(Kind.CODE_REFUSED, PlanMessages.ENDED), h.call<PlanStatus> { p.refresh(it) }.error())
        assertEquals("and so did the user", asks + 2, h.host.requests.size)

        assertEquals("nothing sealed or written", seals, h.box.seals.get())
        assertArrayEquals(fileBefore, h.file.readBytes())
        assertEquals("the engine hears nothing", 0, hook.calls.get())
        assertEquals("the plan screens hear only addListener's first status", listOf(ended), recorder.statuses)
        assertEquals(ended, p.status())
        assertEquals(PlanState.EXPIRED, h.service().status().state)
    }

    @Test
    fun aStaleRecordTheServerSaysEndedForIsKeptAsItIsBecauseThereIsNoGrantToMark() {
        storedByAnEarlierBuild()
        val before = h.file.readBytes()
        h.server.error = 410 to "ended"
        val p = h.service(keys = TestSigner("k2").keys)
        p.refreshIfDue()
        h.awaitIdle()
        val ask = h.host.requests.single()
        assertEquals(Fx.CODE, ask.json.get("code"))
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertArrayEquals(before, h.file.readBytes())
    }

    @Test
    fun theTokenKeptWithTheGrantIsTheOneEveryLaterAskUsesAfterARestart() {
        activated()
        val again = h.service()
        assertEquals(active, h.call<PlanStatus> { again.refresh(it) }.value())
        val ask = h.host.requests.last()
        assertEquals(PlanPath.ACTIVATE, ask.path)
        assertEquals("a refresh is the activate request again", Fx.CODE, ask.json.get("code"))
        assertEquals(32, Fx.deviceOf(ask).size)
        assertArrayEquals(Fx.device(1), Fx.deviceOf(ask))
        assertEquals("never a second token for the code", 2, h.host.requests.size)
    }

    @Test
    fun throughTheServiceThePlanIsActiveGraceAndExpiredExactlyAtTheEdgesOfItsEndAndGrace() {
        val p = activated()
        val steps = listOf(
            Fx.EXP - 1 to PlanState.ACTIVE,
            Fx.EXP to PlanState.GRACE,
            Fx.EXP + 1 to PlanState.GRACE,
            Fx.EXP + Fx.GRACE to PlanState.GRACE,
            Fx.EXP + Fx.GRACE + 1 to PlanState.EXPIRED,
        )
        for ((now, state) in steps) {
            h.wall.set(now)
            val status = p.status()
            assertEquals("at $now", state, status.state)
            assertEquals("at $now", state != PlanState.EXPIRED, status.unlocked)
            assertEquals("at $now", state != PlanState.EXPIRED, p.grant() != null)
            assertEquals("at $now", Fx.EXP, status.endsAtMs)
            assertEquals("at $now", Fx.EXP + Fx.GRACE, status.graceEndsAtMs)
        }
    }

    @Test
    fun aFailedOrRefusedReleaseNeverChangesWhatThisPhoneHoldsOrKeeps() {
        val p = h.service()
        val answers = listOf(403 to "unknown_device", 404 to "unknown_code", 410 to "ended", 429 to "slow_down", 503 to "busy")
        for ((status, code) in answers) {
            h.host.answer = { h.server.reply(it) }
            assertEquals(code, PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().state)
            h.host.answer = { r -> if (r.path == PlanPath.RELEASE) FakePlanHost.Reply(status, """{"error":"$code"}""") else h.server.reply(r) }
            assertEquals(code, Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
            assertEquals(code, PlanStatus.NO_PLAN, p.status())
            assertFalse(code, h.file.exists())
            assertEquals(code, PlanPath.RELEASE, h.host.requests.last().path)
        }
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
    }

    @Test
    fun aNewCodeStaysActiveWhenTheOldCodesReleaseIsRefused() {
        val p = activated()
        h.host.answer = { r -> if (r.path == PlanPath.RELEASE) FakePlanHost.Reply(403, """{"error":"unknown_device"}""") else h.server.reply(r) }
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        assertEquals(PlanPath.RELEASE, h.host.requests.last().path)
        assertEquals(Fx.CODE, h.host.requests.last().json.get("code"))
        assertEquals(PlanState.ACTIVE, p.status().state)
        assertNotNull(p.grant())
        assertEquals(PlanState.ACTIVE, h.service().status().state)
    }

    @Test
    fun refreshEndedLocksTheRelaysAndARenewalUnlocksThemAgain() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()

        h.server.error = 410 to "ended"
        assertEquals(SecuredError(Kind.CODE_REFUSED, PlanMessages.ENDED), h.call<PlanStatus> { p.refresh(it) }.error())
        assertEquals(PlanStatus(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", Fx.EXP, Fx.EXP + Fx.GRACE, PlanLimits.NONE), p.status())
        assertNull(p.grant())
        assertEquals(1, hook.calls.get())
        assertEquals(listOf(PlanState.ACTIVE, PlanState.EXPIRED), recorder.states())
        assertEquals("still ended after a restart", PlanState.EXPIRED, h.service().status().state)

        h.server.error = null
        h.server.iat = Fx.T0 + Fx.DAY
        h.server.exp = Fx.EXP + 30 * Fx.DAY
        val renewed = h.call<PlanStatus> { p.refresh(it) }.value()
        assertEquals(PlanState.ACTIVE, renewed.state)
        assertEquals(Fx.EXP + 30 * Fx.DAY, renewed.endsAtMs)
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
        assertEquals(2, hook.calls.get())
        assertEquals(listOf(PlanState.ACTIVE, PlanState.EXPIRED, PlanState.ACTIVE), recorder.states())
        assertTrue(recorder.threads.all { it == "test-main" })
    }

    @Test
    fun refreshRefusalsAboutTheStoredCodeRemoveThePlanWithTheirOwnMessage() {
        val p = h.service()
        val hook = EngineHook()
        p.setListener(hook)
        val table = listOf(
            Triple(403, "unknown_device", PlanMessages.ON_ANOTHER_PHONE),
            Triple(404, "unknown_code", PlanMessages.NOT_KNOWN),
            Triple(403, "revoked", PlanMessages.CANCELLED),
        )
        for ((i, row) in table.withIndex()) {
            val (status, code, message) = row
            h.server.error = null
            assertEquals(code, PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().state)
            h.server.error = status to code
            assertEquals(code, SecuredError(Kind.CODE_REFUSED, message), h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(code, PlanStatus.NO_PLAN, p.status())
            assertNull(code, p.grant())
            assertFalse(code, h.file.exists())
            assertEquals(code, 2 * (i + 1), hook.calls.get())
        }
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
    }

    @Test
    fun aRelayPasswordChangeTellsTheEngineButNotThePlanScreens() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()

        h.server.smp = "smpPassword2"
        assertEquals(active, h.call<PlanStatus> { p.refresh(it) }.value())
        assertEquals(1, hook.calls.get())
        assertEquals(listOf(PlanState.ACTIVE), recorder.states())
        assertEquals(RelayGrant("smpPassword2", Fx.XFTP, serverLimits), p.grant())

        h.call<PlanStatus> { p.refresh(it) }
        // A grant adopted again is a newly held record: the engine hears it (and, the passwords as they were, changes nothing).
        assertEquals("the same grant again reaches the engine", 2, hook.calls.get())
        assertEquals("but changes nothing for the plan screens", 1, recorder.statuses.size)
    }

    @Test
    fun theEnginesRenewAsksAtOnceEvenJustAfterARefreshAndANewPasswordReachesTheEngine() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        h.call<PlanStatus> { p.refresh(it) }
        assertEquals(2, h.host.requests.size)
        val heard = hook.calls.get()

        // The passwords change on the server a moment after that refresh: the automatic gap doesn't hold the renewal back.
        h.server.smp = "smpPassword2"
        p.renew()
        h.awaitIdle()
        assertEquals(3, h.host.requests.size)
        assertEquals(RelayGrant("smpPassword2", Fx.XFTP, serverLimits), p.grant())
        assertEquals(heard + 1, hook.calls.get())
        assertEquals(PlanState.ACTIVE, p.status().state)
    }

    @Test
    fun renewWithNoPlanSendsNothing() {
        val p = h.service()
        p.renew()
        h.awaitIdle()
        assertTrue(h.host.requests.isEmpty())
        assertEquals(PlanStatus.NO_PLAN, p.status())
    }

    @Test
    fun aRenewThatGetsNoAnswerChangesNothing() {
        val p = activated()
        h.server.down = true
        p.renew()
        h.awaitIdle()
        assertEquals(2, h.host.requests.size)
        assertEquals(active, p.status())
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
    }

    @Test
    fun aRenewalWithTheSameGrantReachesAnEngineThatLockedItselfWhileTheCallWasOut() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        h.wall.set(Fx.EXP)
        assertEquals(PlanState.GRACE, p.status().state)
        h.awaitIdle()
        assertEquals(0, hook.calls.get())

        // While the refresh is out, trusted time passes the grace end and an engine event reads the grant: none, so the
        // engine locks itself. The answer is a renewal with the same passwords and limits, signed at the server's time.
        val seenMeanwhile = CopyOnWriteArrayList<RelayGrant?>()
        h.host.answer = { r ->
            h.pass(Fx.GRACE + 1)
            seenMeanwhile.add(p.grant())
            h.server.iat = h.wall.get()
            h.server.exp = Fx.EXP + 30 * Fx.DAY
            h.server.reply(r)
        }
        val renewed = h.call<PlanStatus> { p.refresh(it) }.value()
        assertEquals("the engine's own read found the plan over", listOf<RelayGrant?>(null), seenMeanwhile)
        assertEquals(PlanState.ACTIVE, renewed.state)
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
        assertEquals("the renewal reaches the engine though its grant reads as before", 1, hook.calls.get())
    }

    @Test
    fun refreshIfDueAsksOnlyOnceTheGrantIsOlderThanItsRefreshPeriodAndNeverLocksOnAFailure() {
        val p = activated()
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals(1, h.host.requests.size)

        h.wall.set(Fx.T0 + Fx.DAY - 1)
        SecuredPlans.refreshIfDue(p)
        h.awaitIdle()
        assertEquals(1, h.host.requests.size)

        h.wall.set(Fx.T0 + Fx.DAY)
        h.server.down = true
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals(2, h.host.requests.size)
        assertEquals(PlanState.ACTIVE, p.status().state)

        h.server.down = false
        h.server.iat = Fx.T0 + Fx.DAY
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals("the failed ask was a moment ago: the gap holds the next one back", 2, h.host.requests.size)

        h.pass(PlanService.AUTO_ASK_GAP_MS)
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals(3, h.host.requests.size)
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals("fresh again", 3, h.host.requests.size)
    }

    @Test
    fun theTimerAsksAgainOnceTheGrantIsAsOldAsItsRefreshPeriodAndPicksUpARenewal() {
        h.server.refresh = 30 * Fx.MINUTE
        val p = activated()
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()
        assertEquals("the timer waits for the refresh, not the whole hour", 30 * Fx.MINUTE, h.main.lastDelay())

        // The user extends the plan on the website: the server's next answer ends later.
        h.server.iat = Fx.T0 + 30 * Fx.MINUTE
        h.server.exp = Fx.EXP + 30 * Fx.DAY
        h.pass(30 * Fx.MINUTE)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(2, h.host.requests.size)
        assertEquals(Fx.EXP + 30 * Fx.DAY, p.status().endsAtMs)
        assertEquals(listOf(Fx.EXP, Fx.EXP + 30 * Fx.DAY), recorder.statuses.map { it.endsAtMs })
    }

    @Test
    fun anEndedPlanIsAskedAboutAgainByTheTimerAndUnlocksWhenItIsRenewed() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        h.server.error = 410 to "ended"
        h.call<PlanStatus> { p.refresh(it) }
        assertEquals(PlanState.EXPIRED, p.status().state)
        assertEquals(1, hook.calls.get())
        assertEquals("asked a moment ago: the next ask waits for the gap", PlanService.AUTO_ASK_GAP_MS, h.main.lastDelay())

        // The user renews on the website; nobody opens the plan screen.
        h.server.error = null
        h.server.iat = Fx.T0 + PlanService.AUTO_ASK_GAP_MS
        h.server.exp = Fx.EXP + 30 * Fx.DAY
        h.pass(PlanService.AUTO_ASK_GAP_MS)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(PlanState.ACTIVE, p.status().state)
        assertEquals(Fx.EXP + 30 * Fx.DAY, p.status().endsAtMs)
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
        assertEquals(2, hook.calls.get())
    }

    @Test
    fun aRevocationReachesAProcessThatKeepsRunningAndLocksIt() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        h.server.error = 403 to "revoked"
        h.pass(Fx.DAY)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertFalse(h.file.exists())
        assertEquals(1, hook.calls.get())
        assertEquals("nothing left to change or ask about: no timer", 0, h.main.pendingTimers())
    }

    @Test
    fun automaticAsksThatKeepFailingAreSpacedByTheGapAndNeverLock() {
        val p = activated()
        h.server.down = true
        h.pass(Fx.DAY)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(2, h.host.requests.size)
        assertEquals(PlanService.AUTO_ASK_GAP_MS, h.main.lastDelay())

        // An early timer or the app's start inside the gap asks nothing.
        h.main.fireTimers()
        h.awaitIdle()
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals(2, h.host.requests.size)

        h.pass(PlanService.AUTO_ASK_GAP_MS)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(3, h.host.requests.size)
        assertEquals(PlanState.ACTIVE, p.status().state)
    }

    @Test
    fun withNoPlanThereIsNoTimer() {
        val p = h.service()
        assertEquals(PlanStatus.NO_PLAN, p.status())
        h.awaitIdle()
        assertEquals(0, h.main.pendingTimers())
    }

    @Test
    fun aReplacedTimerDoesNothingWhenItFires() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        // The app's start replaces the activation's timer with a new one (and asks nothing: the grant is fresh).
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals("the activation's timer and the one that replaced it", 2, h.main.pendingTimers())

        // A day passes: a live timer would now write the moved clock mark and ask the server.
        h.pass(Fx.DAY)
        val seals = h.box.seals.get()
        val asks = h.host.requests.size
        h.main.fireFirst()
        h.awaitIdle()
        assertEquals("the replaced timer asked nothing", asks, h.host.requests.size)
        assertEquals("and wrote nothing", seals, h.box.seals.get())
        assertEquals(0, hook.calls.get())
        assertEquals("nor set a timer of its own", 1, h.main.pendingTimers())

        // The live one does both, so it was the generation that held the replaced one back.
        h.main.fireFirst()
        h.awaitIdle()
        assertEquals(asks + 1, h.host.requests.size)
        assertTrue(h.box.seals.get() > seals)
    }

    // ---- time ----

    @Test
    fun theTimerMovesThePlanIntoGraceWithoutTouchingTheEngineAndThenLocksIt() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()
        // Only time moves the plan here: the timer's own ask gets no answer, so it holds no new record (which the engine
        // would hear).
        h.server.down = true

        h.wall.set(Fx.EXP)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(listOf(PlanState.ACTIVE, PlanState.GRACE), recorder.states())
        assertEquals("ACTIVE to GRACE keeps the grant", 0, hook.calls.get())
        assertEquals(PlanState.GRACE, p.status().state)
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())

        h.wall.set(Fx.EXP + Fx.GRACE + 1)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(listOf(PlanState.ACTIVE, PlanState.GRACE, PlanState.EXPIRED), recorder.states())
        assertEquals(1, hook.calls.get())
        assertNull(p.grant())
        assertTrue(recorder.threads.all { it == "test-main" })
        assertEquals(listOf("test-main"), hook.threads)
    }

    @Test
    fun aLateTimerNeverLeavesTheStatusWrongAndTheChangeIsStillAnnounced() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()

        h.wall.set(Fx.EXP + Fx.GRACE + 1)
        assertEquals(PlanState.EXPIRED, p.status().state)
        assertNull(p.grant())
        h.awaitIdle()
        assertEquals(listOf(PlanState.ACTIVE, PlanState.EXPIRED), recorder.states())
        assertEquals(1, hook.calls.get())
    }

    @Test
    fun settingTheClockBackNeverStretchesThePlanNotEvenAcrossARestart() {
        val p = activated()
        h.wall.set(Fx.EXP + Fx.GRACE + 1)
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()

        h.wall.set(Fx.T0)
        assertEquals(PlanState.EXPIRED, p.status().state)
        assertNull(p.grant())
        assertEquals(PlanState.EXPIRED, h.service().status().state)
    }

    @Test
    fun aClockSetFarAheadIsCorrectedByTheIatOfTheNextSignedGrant() {
        val p = activated()
        h.wall.set(Fx.T0 + 400 * Fx.DAY)
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()

        h.wall.set(Fx.T0 + Fx.HOUR)
        assertEquals("fixing the clock alone doesn't bring the mark back", PlanState.EXPIRED, p.status().state)

        h.server.iat = Fx.T0 + Fx.HOUR
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.refresh(it) }.value().state)
        assertEquals(PlanState.ACTIVE, p.status().state)
        assertEquals(PlanState.ACTIVE, h.service().status().state)
    }

    @Test
    fun aPlanEndsOnTimeWhenTheDateIsSetBackAndKeptThere() {
        val p = activated()
        h.setDate(Fx.T0 - 10 * Fx.DAY)
        assertEquals(PlanState.ACTIVE, p.status().state)
        h.pass(Fx.EXP - Fx.T0)
        assertEquals("thirty days really passed", PlanState.GRACE, p.status().state)
        h.pass(Fx.GRACE + 1)
        assertEquals(PlanState.EXPIRED, p.status().state)
        assertNull(p.grant())
    }

    @Test
    fun aDateSetBackNeverStretchesThePlanAcrossARestartOfTheApp() {
        activated()
        h.setDate(Fx.T0 - 10 * Fx.DAY)
        h.pass(Fx.EXP - Fx.T0)
        val again = h.service()
        assertEquals(PlanState.GRACE, again.status().state)
        h.pass(Fx.GRACE + 1)
        assertEquals(PlanState.EXPIRED, again.status().state)
        assertEquals(PlanState.EXPIRED, h.service().status().state)
    }

    @Test
    fun afterARestartOfThePhoneTheSavedClockAndTheTimeSinceBootStillCount() {
        val p = activated()
        h.server.down = true
        h.pass(Fx.EXP - Fx.T0 - Fx.HOUR)
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(PlanState.ACTIVE, p.status().state)
        assertEquals("the timer wrote the moved mark", Fx.EXP - Fx.HOUR, savedClock())

        // The phone restarts (elapsedRealtime starts again from zero); two hours later the date has been set back.
        h.elapsed.set(2 * Fx.HOUR)
        h.setDate(Fx.T0)
        assertEquals(PlanState.GRACE, h.service().status().state)
    }

    @Test
    fun anEndSeenInMemoryIsWrittenAtOnceSoARestartWithTheDateSetBackStaysLocked() {
        val p = activated()
        h.server.down = true
        // Two minutes before the grace end a read sees GRACE and has the mark written.
        h.pass(Fx.EXP + Fx.GRACE - Fx.T0 - 2 * Fx.MINUTE)
        assertEquals(PlanState.GRACE, p.status().state)
        h.awaitIdle()
        assertEquals(Fx.EXP + Fx.GRACE - 2 * Fx.MINUTE, savedClock())

        // Three minutes later, less than a step after that write, the grace ends in memory.
        h.pass(3 * Fx.MINUTE)
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()
        assertEquals("written at once, not a step later", Fx.EXP + Fx.GRACE + Fx.MINUTE, savedClock())

        // The phone restarts (elapsedRealtime from zero); a minute later the date is set back and our server is out of
        // reach. From the mark before the end, that minute since boot would read GRACE, unlocked, again.
        h.elapsed.set(Fx.MINUTE)
        h.setDate(Fx.T0)
        val again = h.service()
        assertEquals(PlanState.EXPIRED, again.status().state)
        assertNull(again.grant())
    }

    @Test
    fun theClockMarkIsWrittenAgainOnceFiveMinutesOfTrustedTimeHavePassed() {
        assertEquals(5 * Fx.MINUTE, PlanService.PERSIST_STEP_MS)
        val p = activated()
        val writes = h.box.seals.get()
        // The date held back: only elapsedRealtime moves, and the plan stays ACTIVE throughout.
        h.elapsed.addAndGet(PlanService.PERSIST_STEP_MS - 1)
        assertEquals(PlanState.ACTIVE, p.status().state)
        h.awaitIdle()
        assertEquals("not yet a step: nothing written", writes, h.box.seals.get())
        assertEquals(Fx.T0, savedClock())

        h.elapsed.addAndGet(1)
        assertEquals(PlanState.ACTIVE, p.status().state)
        h.awaitIdle()
        assertEquals(writes + 1, h.box.seals.get())
        assertEquals(Fx.T0 + PlanService.PERSIST_STEP_MS, savedClock())
    }

    @Test
    fun aNewGrantOrAnEndedAnswerIsWrittenOnceNotAgainForItsChangeOfState() {
        val p = h.service()
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        assertEquals("NO_PLAN to ACTIVE: the grant's own write only", 1, h.box.seals.get())
        h.server.error = 410 to "ended"
        h.call<PlanStatus> { p.refresh(it) }
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()
        assertEquals("ACTIVE to EXPIRED: the ended record's own write only", 2, h.box.seals.get())
    }

    @Test
    fun aRefreshComesDueByTimeThatReallyPassedEvenWithTheDateFrozen() {
        val p = activated()
        // A day passes; the user keeps the date where it was. The server's own clock moves on.
        h.elapsed.addAndGet(Fx.DAY)
        h.server.iat = Fx.T0 + Fx.DAY
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(2, h.host.requests.size)
        assertEquals(PlanState.ACTIVE, p.status().state)
    }

    @Test
    fun aReadWritesTheMovedClockMarkWhenTheTimerSleptThroughTheHour() {
        val p = activated()
        val writes = h.box.seals.get()
        // The phone sleeps two hours with the date held back: elapsedRealtime moves, no timer fires (it doesn't count deep
        // sleep), nothing writes.
        h.elapsed.addAndGet(2 * Fx.HOUR)
        assertEquals(Fx.T0, savedClock())

        assertEquals(PlanState.ACTIVE, p.status().state)
        h.awaitIdle()
        assertEquals("the read had the plan thread write the moved mark", Fx.T0 + 2 * Fx.HOUR, savedClock())
        assertEquals(writes + 1, h.box.seals.get())

        repeat(5) { p.grant() }
        h.awaitIdle()
        assertEquals("one write a step, not one a read", writes + 1, h.box.seals.get())

        // The phone restarts an hour later (elapsedRealtime from zero) with the date still back: the written mark counts.
        h.elapsed.set(Fx.HOUR)
        val again = h.service()
        assertEquals(PlanState.ACTIVE, again.status().state)
        h.awaitIdle()
        assertEquals(Fx.T0 + 3 * Fx.HOUR, savedClock())
    }

    @Test
    fun aMarkThatCannotBeWrittenIsTriedAgainOnceAStepNeverOnEveryRead() {
        h.box.sealFailure = RuntimeException("keystore")
        val p = h.service()
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        val tries = h.box.seals.get()
        repeat(5) { p.grant() }
        h.awaitIdle()
        assertEquals("a failed write isn't tried again on every read", tries, h.box.seals.get())

        h.elapsed.addAndGet(Fx.HOUR)
        p.grant()
        h.awaitIdle()
        assertEquals("a step later, one more try", tries + 1, h.box.seals.get())
        repeat(5) { p.grant() }
        h.awaitIdle()
        assertEquals(tries + 1, h.box.seals.get())
        assertEquals(PlanState.ACTIVE, p.status().state)
    }

    @Test
    fun aRefreshAnswerWhoseSignatureFailsNeverMovesAFarAheadClockBack() {
        val p = activated()
        h.wall.set(Fx.T0 + 400 * Fx.DAY)
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()
        val ahead = savedClock()
        assertEquals(Fx.T0 + 400 * Fx.DAY, ahead)

        // The date is fixed. The answer is right in every way (this phone's token, signed at the corrected date) but its
        // signature, which is over other bytes.
        h.wall.set(Fx.T0 + Fx.HOUR)
        h.host.answer = { r ->
            val grant = Fx.grantJson(Fx.tag(Fx.deviceOf(r)), iat = Fx.T0 + Fx.HOUR).toByteArray(Charsets.UTF_8)
            FakePlanHost.Reply(200, Fx.answer(h.signer, grant, sig = h.signer.sign("another grant".toByteArray(Charsets.UTF_8))))
        }
        assertEquals(unusable, h.call<PlanStatus> { p.refresh(it) }.error())
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()
        assertEquals("the mark on disk is still the far-ahead one", ahead, savedClock())
        assertEquals(PlanState.EXPIRED, h.service().status().state)

        // The same grant, signed: only now does trusted time come back.
        h.host.answer = { h.server.reply(it) }
        h.server.iat = Fx.T0 + Fx.HOUR
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.refresh(it) }.value().state)
    }

    @Test
    fun aGrantThatMovedTheClockBackIsWrittenAgainAtOnceWhenItsFirstWriteFails() {
        val p = activated()
        h.wall.set(Fx.T0 + 400 * Fx.DAY)
        assertEquals(PlanState.EXPIRED, p.status().state)
        h.awaitIdle()
        assertEquals(Fx.T0 + 400 * Fx.DAY, savedClock())

        // The date fixed, the next grant brings trusted time back, and the Keystore fails its first write once.
        h.wall.set(Fx.T0 + Fx.HOUR)
        h.server.iat = Fx.T0 + Fx.HOUR
        h.box.sealFailuresLeft.set(1)
        val tries = h.box.seals.get()
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.refresh(it) }.value().state)
        assertEquals("the failed write was tried again", tries + 2, h.box.seals.get())
        assertEquals("not left until trusted time catches up with the old mark", Fx.T0 + Fx.HOUR, savedClock())
        assertEquals("the recovery outlives a restart", PlanState.ACTIVE, h.service().status().state)
    }

    /** The record in the plan file, read back with the build's own key. */
    private fun saved(): PlanRecord =
        (PlanStore(h.file, h.box).load(GrantVerifier(h.signer.keys)) as PlanStore.Load.Found).record

    /** The trusted time written into the plan file. */
    private fun savedClock(): Long = saved().clockMs

    @Test
    fun activatingWhileThePhonesClockIsFarAheadKeepsNothingAndSaysToFixTheDate() {
        h.wall.set(Fx.T0 + 400 * Fx.DAY)
        val p = h.service()
        val clock = SecuredError(Kind.NETWORK, PlanMessages.CLOCK_AHEAD)
        assertEquals(clock, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.error())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertFalse(h.file.exists())

        // The date fixed, the second try works and sends the same token: no second place on the code.
        h.wall.set(Fx.T0)
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().state)
        val sent = h.host.requests.filter { it.path == PlanPath.ACTIVATE }.map { Fx.deviceOf(it).toList() }
        assertEquals(2, sent.size)
        assertEquals(sent[0], sent[1])
    }

    @Test
    fun theLastInstantOfTheGraceIsStillAccepted() {
        h.wall.set(Fx.EXP + Fx.GRACE)
        h.server.iat = Fx.EXP + Fx.GRACE
        val p = h.service()
        assertEquals(PlanState.GRACE, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().state)
    }

    @Test
    fun aGrantSignedBeforeTheOneHeldIsAnOldAnswerAndChangesNothing() {
        val p = activated()
        h.wall.set(Fx.T0 + Fx.DAY)
        h.server.iat = Fx.T0 + Fx.DAY
        h.server.exp = Fx.EXP + 30 * Fx.DAY
        val renewed = h.call<PlanStatus> { p.refresh(it) }.value()
        assertEquals(Fx.EXP + 30 * Fx.DAY, renewed.endsAtMs)

        // The first answer played again: an earlier end and an earlier server time.
        h.server.iat = Fx.T0
        h.server.exp = Fx.EXP
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.UNUSABLE), h.call<PlanStatus> { p.refresh(it) }.error())
        assertEquals(renewed, p.status())
        assertEquals(renewed, h.service().status())
    }

    @Test
    fun activatingAnotherCodeFreesTheOldCodesPlace() {
        val p = activated()
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)

        val release = h.host.requests.last()
        assertEquals(PlanPath.RELEASE, release.path)
        assertEquals(Fx.CODE, release.json.get("code"))
        assertArrayEquals(Fx.device(1), Fx.deviceOf(release))
    }

    @Test
    fun aSecondCodeWhoseRecordCannotBeWrittenRemovesTheFirstCodesFileAsItFreesItsPlace() {
        val p = activated()
        h.box.sealFailure = RuntimeException("keystore")
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        assertNotNull("the new plan works until the app closes", p.grant())
        val release = h.host.requests.last()
        assertEquals(PlanPath.RELEASE, release.path)
        assertEquals(Fx.CODE, release.json.get("code"))
        assertFalse("the first code's file went with its place", h.file.exists())
        assertEquals("a restart finds no plan, never the first code's", PlanStatus.NO_PLAN, h.service().status())
    }

    @Test
    fun aCodeTypedAfterTheReloadsGaveUpWhoseRecordCannotBeWrittenLeavesTheUnreadFileAlone() {
        storedPlan()
        val before = h.file.readBytes()
        val p = unreadable(gaveUp = true)
        h.box.sealFailure = RuntimeException("keystore")
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        assertArrayEquals("perhaps this phone's own plan, never let go: kept", before, h.file.readBytes())
    }

    @Test
    fun aRefusedSecondCodeLeavesTheFirstInPlaceAndFreesNothing() {
        val p = activated()
        val before = h.file.readBytes()
        h.server.error = 404 to "unknown_code"
        assertEquals(SecuredError(Kind.CODE_REFUSED, PlanMessages.NOT_KNOWN), h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.error())
        assertEquals(active, p.status())
        assertArrayEquals("the first code's record as it was", before, h.file.readBytes())
        assertTrue(h.host.requests.none { it.path == PlanPath.RELEASE })
    }

    // ---- the stored record ----

    @Test
    fun aRecordTheKeystoreCannotOpenRightNowIsReadAgainLater() {
        activated()
        h.box.openFailure = RuntimeException("keystore restarting")
        val p = h.service()
        assertEquals("fail closed while it can't be read", PlanStatus.NO_PLAN, p.status())
        h.awaitIdle()
        assertTrue(h.file.isFile)

        h.box.openFailure = null
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(PlanState.ACTIVE, p.status().state)
    }

    @Test
    fun aRefreshWhileTheRecordCouldNotBeReadReadsItAgainFirstAndKeepsItsToken() {
        activated()
        h.box.openFailure = RuntimeException("keystore restarting")
        val p = h.service()
        assertEquals(PlanStatus.NO_PLAN, p.status())
        h.box.openFailure = null
        assertEquals(active, h.call<PlanStatus> { p.refresh(it) }.value())
        assertArrayEquals(Fx.device(1), Fx.deviceOf(h.host.requests.last()))
    }

    @Test
    fun aRecordTheKeystoreLostIsRemovedAndThePhoneHasNoPlan() {
        activated()
        h.box.openFailure = IllegalStateException("key_missing")
        val p = h.service()
        assertEquals(PlanStatus.NO_PLAN, p.status())
        h.awaitIdle()
        assertFalse(h.file.exists())
    }

    @Test
    fun aCodeTypedWhileTheSavedPlanCannotBeReadIsRefusedUntilTheReloadsAreUsedUp() {
        activated()
        val before = h.file.readBytes()
        h.box.openFailure = RuntimeException("keystore restarting")
        val p = h.service()
        val busy = SecuredError(Kind.STORAGE, PlanMessages.RECORD_BUSY)
        assertEquals(busy, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.error())
        assertEquals("nothing sent: the saved token is out of reach", 1, h.host.requests.size)
        assertArrayEquals(before, h.file.readBytes())

        // Every scheduled reload fails too: now a typed code goes ahead, so the user is never stuck.
        repeat(PlanService.RELOAD_DELAYS_MS.size) {
            h.main.fireTimers()
            h.awaitIdle()
        }
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        val sent = h.host.requests.last()
        assertEquals(PlanPath.ACTIVATE, sent.path)
        assertEquals(Fx.CODE2, sent.json.get("code"))
        assertArrayEquals(Fx.device(2), Fx.deviceOf(sent))
    }

    @Test
    fun aCodeTypedOnceTheKeystoreIsBackReadsTheSavedPlanFirstAndKeepsItsToken() {
        activated()
        h.box.openFailure = RuntimeException("keystore restarting")
        val p = h.service()
        assertEquals(PlanStatus.NO_PLAN, p.status())
        h.box.openFailure = null
        assertEquals(active, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value())
        assertArrayEquals("the saved token, not a new one", Fx.device(1), Fx.deviceOf(h.host.requests.last()))
    }

    /** A plan file as an activation on this phone wrote it ([Fx.CODE], token 1, the harness's key), with no service running. */
    private fun storedPlan() {
        assertTrue(PlanStore(h.file, h.box).save(Fx.record(h.signer, Fx.device(1))))
    }

    /** A service whose Keystore can't open the plan file: still on the reload schedule, or past it when [gaveUp]. */
    private fun unreadable(gaveUp: Boolean): PlanService {
        h.box.openFailure = RuntimeException("keystore restarting")
        val p = h.service()
        assertEquals("fail closed while it can't be read", PlanStatus.NO_PLAN, p.status())
        h.awaitIdle()
        if (gaveUp) {
            repeat(PlanService.RELOAD_DELAYS_MS.size) {
                h.main.fireTimers()
                h.awaitIdle()
            }
        }
        return p
    }

    @Test
    fun afterTheScheduledReloadsGaveUpTheAppsStartReadsThePlanOnceTheKeystoreIsBackAndTellsTheEngine() {
        storedPlan()
        val p = unreadable(gaveUp = true)
        val hook = EngineHook()
        p.setListener(hook)
        assertEquals("the reloads are used up: nothing left waiting", 0, h.main.pendingTimers())
        val opens = h.box.opens.get()
        repeat(3) { assertEquals(PlanStatus.NO_PLAN, p.status()) }
        assertNull(p.grant())
        h.awaitIdle()
        assertEquals("reads alone never open the file again", opens, h.box.opens.get())

        h.box.openFailure = null
        p.refreshIfDue()
        h.awaitIdle()
        assertEquals(active, p.status())
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
        assertEquals("the engine is told", 1, hook.calls.get())
        assertTrue("a fresh grant: nothing asked", h.host.requests.isEmpty())
    }

    @Test
    fun aStoredGrantUnderAKeyTheBuildDroppedIsKeptLockedWithItsCodeAndToken() {
        activated()
        val before = h.file.readBytes()
        val p = h.service(keys = TestSigner("k2").keys)
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        h.awaitIdle()
        assertArrayEquals("kept as it was, to be asked about again", before, h.file.readBytes())
        assertEquals("nothing asked before the timer or the app's start", 1, h.host.requests.size)
    }

    /** A plan file an earlier build wrote: its grant is signed with the harness's key and made for token 9. */
    private fun storedByAnEarlierBuild() {
        assertTrue(PlanStore(h.file, h.box).save(Fx.record(h.signer, Fx.device(9))))
    }

    @Test
    fun aStaleRecordIsActivatedAgainWithItsOwnCodeAndToken() {
        storedByAnEarlierBuild()
        val k2 = TestSigner("k2")
        h.server.signer = k2
        val p = h.service(keys = k2.keys)
        val hook = EngineHook()
        p.setListener(hook)
        assertEquals(PlanStatus.NO_PLAN, p.status())

        p.refreshIfDue()
        h.awaitIdle()
        val ask = h.host.requests.single()
        assertEquals(PlanPath.ACTIVATE, ask.path)
        assertEquals(Fx.CODE, ask.json.get("code"))
        assertArrayEquals("the same token: no second place on the code", Fx.device(9), Fx.deviceOf(ask))
        assertEquals(active, p.status())
        assertEquals(RelayGrant(Fx.SMP, Fx.XFTP, serverLimits), p.grant())
        assertEquals(1, hook.calls.get())
        assertEquals(active, h.service(keys = k2.keys).status())
    }

    @Test
    fun typingTheCodeOfAStaleRecordSendsItsTokenAndAnotherCodeFreesItsPlace() {
        storedByAnEarlierBuild()
        val k2 = TestSigner("k2")
        h.server.signer = k2
        val p = h.service(keys = k2.keys)
        h.server.down = true
        h.call<PlanStatus> { p.activate(Fx.CODE, it) }
        assertArrayEquals(Fx.device(9), Fx.deviceOf(h.host.requests.single()))

        h.server.down = false
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        val release = h.host.requests.last()
        assertEquals(PlanPath.RELEASE, release.path)
        assertEquals(Fx.CODE, release.json.get("code"))
        assertArrayEquals(Fx.device(9), Fx.deviceOf(release))
    }

    @Test
    fun aStaleRecordTheServerRevokedIsRemovedByTheTimer() {
        storedByAnEarlierBuild()
        val p = h.service(keys = TestSigner("k2").keys)
        h.awaitIdle()
        h.server.error = 403 to "revoked"
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(1, h.host.requests.size)
        assertFalse(h.file.exists())
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertEquals("nothing left to ask about: no timer", 0, h.main.pendingTimers())
    }

    @Test
    fun aStaleRecordStaysLockedAndKeptWhileTheServerCannotBeReached() {
        storedByAnEarlierBuild()
        val before = h.file.readBytes()
        h.server.down = true
        val p = h.service(keys = TestSigner("k2").keys)
        h.awaitIdle()
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(1, h.host.requests.size)
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertArrayEquals(before, h.file.readBytes())
        assertEquals("the next ask waits the whole gap", PlanService.AUTO_ASK_GAP_MS, h.main.lastDelay())
    }

    @Test
    fun removingAStaleRecordDeletesItAndFreesItsPlace() {
        storedByAnEarlierBuild()
        val p = h.service(keys = TestSigner("k2").keys)
        assertEquals(Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
        assertFalse(h.file.exists())
        val release = h.host.requests.single()
        assertEquals(PlanPath.RELEASE, release.path)
        assertEquals(Fx.CODE, release.json.get("code"))
        assertArrayEquals(Fx.device(9), Fx.deviceOf(release))
        assertEquals(PlanStatus.NO_PLAN, p.status())
    }

    // ---- removing ----

    @Test
    fun removingThePlanWhileOfflineAlwaysRemovesItHereAndTriesToFreeThePlace() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        h.server.down = true

        val a = h.call<Unit> { p.removeFromThisPhone(it) }
        assertEquals(Unit, a.value())
        assertEquals(listOf("test-main"), a.threads)
        assertEquals(PlanStatus.NO_PLAN, p.status())
        assertNull(p.grant())
        assertFalse(h.file.exists())
        assertEquals(1, hook.calls.get())

        val release = h.host.requests.last()
        assertEquals(PlanPath.RELEASE, release.path)
        assertEquals(Fx.CODE, release.json.get("code"))
        assertArrayEquals(Fx.device(1), Fx.deviceOf(release))
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
    }

    /**
     * Runs [block] with the plan folder read-only, so the file can't be deleted; with [fileToo] the file is read-only as
     * well, so it can't be emptied in place either. Skipped for a user that writes anyway (root). Both writable after.
     */
    private fun readOnly(fileToo: Boolean, block: () -> Unit) {
        if (fileToo) h.file.setWritable(false)
        h.planDir.setWritable(false)
        try {
            assumeFalse("this user writes to read-only files and folders anyway (root)", h.planDir.canWrite() || (fileToo && h.file.canWrite()))
            block()
        } finally {
            h.planDir.setWritable(true)
            h.file.setWritable(true)
        }
    }

    @Test
    fun aPlanFileThatCannotBeDeletedIsEmptiedSoARestartFindsNoPlanAndDeletesIt() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        h.server.down = true
        readOnly(fileToo = false) {
            assertEquals(Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
            assertTrue("the file is still there", h.file.isFile)
            assertEquals("but nothing is left in it", 0L, h.file.length())
            assertEquals(PlanStatus.NO_PLAN, p.status())
            assertNull(p.grant())
            assertEquals(1, hook.calls.get())
            assertTrue(logs.toString(), logs.contains("STATE kind=plan_delete_failed"))
            assertTrue(logs.toString(), logs.contains("STATE kind=plan_wiped"))
            h.main.fireTimers()
            h.awaitIdle()
            assertEquals("nothing left to try again: no timer", 0, h.main.pendingTimers())

            // The app restarts offline with the folder still read-only: no plan, and the Keystore isn't asked.
            val opens = h.box.opens.get()
            val again = h.service()
            assertEquals(PlanStatus.NO_PLAN, again.status())
            assertNull(again.grant())
            h.awaitIdle()
            assertEquals(opens, h.box.opens.get())
        }
        val opens = h.box.opens.get()
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
        h.awaitIdle()
        assertFalse("the restart deleted the leftover file", h.file.exists())
        assertEquals(opens, h.box.opens.get())
        assertTrue(logs.toString(), logs.contains("STATE kind=plan_record_wiped"))
    }

    @Test
    fun aPlanFileThatCanBeNeitherDeletedNorEmptiedLocksAtOnceAndIsDeletedByTheNextEvaluate() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val before = h.file.readBytes()
        readOnly(fileToo = true) {
            assertEquals(Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
            assertArrayEquals("the file is still there, as it was", before, h.file.readBytes())
            assertEquals(PlanStatus.NO_PLAN, p.status())
            assertNull(p.grant())
            assertEquals(1, hook.calls.get())
            assertTrue(logs.toString(), logs.contains("STATE kind=plan_delete_failed"))
            assertTrue(logs.toString(), logs.contains("STATE kind=plan_wipe_failed"))
            h.main.fireTimers()
            h.awaitIdle()
            assertArrayEquals("tried again, still there", before, h.file.readBytes())
            assertEquals("one timer, to try again", 1, h.main.pendingTimers())
        }

        h.main.fireTimers()
        h.awaitIdle()
        assertFalse("the timer's evaluate deleted it", h.file.exists())
        assertEquals("nothing left to do: no timer", 0, h.main.pendingTimers())
        assertEquals("a restart finds nothing", PlanStatus.NO_PLAN, h.service().status())
        assertEquals(1, hook.calls.get())
    }

    @Test
    fun aNewCodeActivatedWhileTheOldFileWaitsToBeRemovedIsWrittenOverIt() {
        val p = activated()
        readOnly(fileToo = true) {
            h.call<Unit> { p.removeFromThisPhone(it) }
            assertTrue("waiting to be removed", h.file.isFile)
        }
        // Writing works again before any evaluate removed the old file: the new code's record replaces it.
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        assertEquals(Fx.CODE2, saved().code)
        assertArrayEquals(Fx.device(2), saved().device)
        val released = h.host.requests.filter { it.path == PlanPath.RELEASE }.map { it.json.get("code") }
        assertEquals("only the removal freed a place", listOf<Any>(Fx.CODE), released)
        assertEquals(PlanState.ACTIVE, h.service().status().state)
    }

    @Test
    fun aNewCodeWhoseRecordCannotBeWrittenWhileTheOldFileWaitsToBeRemovedRemovesTheOldFileInstead() {
        val p = activated()
        readOnly(fileToo = true) {
            h.call<Unit> { p.removeFromThisPhone(it) }
            assertTrue("waiting to be removed", h.file.isFile)
        }
        // The folder is writable again, but the Keystore can't seal the new code's record.
        h.box.sealFailure = RuntimeException("keystore")
        assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
        assertNotNull("the new plan works until the app closes", p.grant())
        assertFalse("the removed plan's file went, instead of staying behind", h.file.exists())
        assertEquals("a restart finds no plan, never the removed one", PlanStatus.NO_PLAN, h.service().status())
    }

    @Test
    fun aNewCodeActivatedWhileNothingInThePlanFolderCanBeWrittenIsWrittenOnceItCanBe() {
        val p = activated()
        readOnly(fileToo = true) {
            val old = h.file.readBytes()
            h.call<Unit> { p.removeFromThisPhone(it) }
            assertEquals(PlanState.ACTIVE, h.call<PlanStatus> { p.activate(Fx.CODE2, it) }.value().state)
            assertNotNull(p.grant())
            assertArrayEquals("neither written over nor removed: the old file as it was", old, h.file.readBytes())
        }
        // Writing works again: the next evaluate writes the new record over the old one.
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(Fx.CODE2, saved().code)
        assertEquals(PlanState.ACTIVE, h.service().status().state)
    }

    @Test
    fun aPlanTheServerRevokedWhoseFileCanBeNeitherDeletedNorEmptiedLocksAndIsDeletedByTheTimer() {
        val p = activated()
        val hook = EngineHook()
        p.setListener(hook)
        val before = h.file.readBytes()
        h.server.error = 403 to "revoked"
        readOnly(fileToo = true) {
            assertEquals(SecuredError(Kind.CODE_REFUSED, PlanMessages.CANCELLED), h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(PlanStatus.NO_PLAN, p.status())
            assertNull(p.grant())
            assertEquals(1, hook.calls.get())
            assertArrayEquals("waiting to be removed", before, h.file.readBytes())

            // Nothing is held to ask about: a refresh meanwhile sends nothing.
            val sent = h.host.requests.size
            assertEquals(SecuredError(Kind.NEEDS_PLAN, PlanMessages.NEEDS_PLAN), h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(sent, h.host.requests.size)
            h.main.fireTimers()
            h.awaitIdle()
            assertEquals("one timer, to try the removal again", 1, h.main.pendingTimers())
            assertArrayEquals(before, h.file.readBytes())
        }

        h.main.fireTimers()
        h.awaitIdle()
        assertFalse("the timer's evaluate deleted it", h.file.exists())
        assertEquals(0, h.main.pendingTimers())
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
        assertEquals(1, hook.calls.get())
        assertTrue("a removal by the server frees no place", h.host.requests.none { it.path == PlanPath.RELEASE })
    }

    @Test
    fun aPlanTheServerRevokedWhoseFileCannotBeDeletedIsEmptiedSoAnOfflineRestartFindsNoPlan() {
        val p = activated()
        h.server.error = 403 to "revoked"
        readOnly(fileToo = false) {
            assertEquals(SecuredError(Kind.CODE_REFUSED, PlanMessages.CANCELLED), h.call<PlanStatus> { p.refresh(it) }.error())
            assertEquals(PlanStatus.NO_PLAN, p.status())
            assertEquals("nothing is left in the file", 0L, h.file.length())
            h.server.error = null
            h.server.down = true
            assertEquals(PlanStatus.NO_PLAN, h.service().status())
        }
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
        h.awaitIdle()
        assertFalse("the restart deleted the leftover file", h.file.exists())
    }

    @Test
    fun removingWithNoPlanAnswersOkAndSendsNothing() {
        val p = h.service()
        assertEquals(Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
        assertTrue(h.host.requests.isEmpty())
    }

    @Test
    fun removingThePlanWhileTheRecordCannotBeReadDeletesTheFile() {
        activated()
        h.box.openFailure = RuntimeException("keystore restarting")
        val p = h.service()
        assertEquals(Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
        assertFalse(h.file.exists())
        h.box.openFailure = null
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals("a later read finds nothing", PlanStatus.NO_PLAN, p.status())
    }

    @Test
    fun removingWhileTheRecordCouldNotBeReadReadsItAgainFirstAndFreesItsPlace() {
        for (gaveUp in listOf(false, true)) {
            storedPlan()
            val p = unreadable(gaveUp)
            val sent = h.host.requests.size
            h.box.openFailure = null
            assertEquals("gave up $gaveUp", Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
            assertFalse("gave up $gaveUp", h.file.exists())
            assertEquals("gave up $gaveUp", PlanStatus.NO_PLAN, p.status())
            assertNull("gave up $gaveUp", p.grant())
            val release = h.host.requests.drop(sent).single()
            assertEquals("gave up $gaveUp", PlanPath.RELEASE, release.path)
            assertEquals("gave up $gaveUp", Fx.CODE, release.json.get("code"))
            assertArrayEquals("gave up $gaveUp", Fx.device(1), Fx.deviceOf(release))
        }
        assertEquals(PlanStatus.NO_PLAN, h.service().status())
    }

    @Test
    fun removingWhileTheRecordStillCannotBeReadDeletesItLocksAndSendsNothing() {
        for (gaveUp in listOf(false, true)) {
            storedPlan()
            val p = unreadable(gaveUp)
            val hook = EngineHook()
            p.setListener(hook)
            assertEquals("gave up $gaveUp", Unit, h.call<Unit> { p.removeFromThisPhone(it) }.value())
            assertFalse("gave up $gaveUp", h.file.exists())
            assertEquals("gave up $gaveUp", PlanStatus.NO_PLAN, p.status())
            assertNull("gave up $gaveUp", p.grant())
            assertEquals("gave up $gaveUp", 0, hook.calls.get())
            h.box.openFailure = null
            h.main.fireTimers()
            h.awaitIdle()
            assertEquals("gave up $gaveUp: a later reload finds nothing", PlanStatus.NO_PLAN, p.status())
        }
        assertTrue("no code or token to free a place with: nothing sent", h.host.requests.isEmpty())
    }

    // ---- guest passes ----

    @Test
    fun guestPassesListAndCreateSendTheStoredCodeAndToken() {
        val p = activated()
        h.server.passes = """{"passes":[{"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"unused","exp":1799000000000}],"left":2,"per":3,"guestDays":14}"""
        val expected = GuestPasses(listOf(GuestPass(Fx.CODE2, GuestPass.State.UNUSED, 1_799_000_000_000)), 2, 3, 14)
        val list = h.call<GuestPasses> { p.guestPasses(it) }
        assertEquals(expected, list.value())
        assertEquals(listOf("test-main"), list.threads)
        assertEquals(expected, h.call<GuestPasses> { p.createGuestPass(it) }.value())

        val requests = h.host.requests.filter { it.path == PlanPath.PASSES }
        assertEquals(listOf<Any>("list", "create"), requests.map { it.json.get("action") })
        for (r in requests) {
            assertEquals(Fx.CODE, r.json.get("code"))
            assertArrayEquals(Fx.device(1), Fx.deviceOf(r))
        }
    }

    @Test
    fun guestPassRefusalsFromTheServerFollowTheTable() {
        val p = activated()
        h.server.error = 409 to "no_passes_left"
        assertEquals(SecuredError(Kind.NOT_ALLOWED, PlanMessages.NONE_LEFT), h.call<GuestPasses> { p.createGuestPass(it) }.error())
        h.server.error = 403 to "not_allowed"
        assertEquals(SecuredError(Kind.NOT_ALLOWED, PlanMessages.NOT_INCLUDED), h.call<GuestPasses> { p.guestPasses(it) }.error())
        h.server.down = true
        assertEquals(SecuredError(Kind.NETWORK, PlanMessages.NO_CONNECTION), h.call<GuestPasses> { p.guestPasses(it) }.error())
        assertEquals(active, p.status())

        h.server.down = false
        h.server.error = 403 to "unknown_device"
        assertEquals(SecuredError(Kind.CODE_REFUSED, PlanMessages.ON_ANOTHER_PHONE), h.call<GuestPasses> { p.guestPasses(it) }.error())
        assertEquals(PlanStatus.NO_PLAN, p.status())
    }

    @Test
    fun aGuestPassCannotMakePassesAndAskingSendsNothing() {
        h.server.kind = "guest"
        h.server.limits = Fx.GUEST_LIMITS
        h.server.xftp = null
        val p = h.service()
        assertEquals(PlanKind.GUEST, h.call<PlanStatus> { p.activate(Fx.CODE, it) }.value().kind)
        val grant = p.grant()!!
        assertNull(grant.xftpPassword)
        assertFalse(grant.limits.canSendFiles)

        val sent = h.host.requests.size
        val onGuest = SecuredError(Kind.NOT_ALLOWED, PlanMessages.NOT_ON_GUEST)
        assertEquals(onGuest, h.call<GuestPasses> { p.guestPasses(it) }.error())
        assertEquals(onGuest, h.call<GuestPasses> { p.createGuestPass(it) }.error())
        assertEquals(sent, h.host.requests.size)
    }

    @Test
    fun makingAGuestPassAfterThePlanEndedIsRefusedOnThePhoneButTheListStillLoads() {
        val p = activated()
        h.wall.set(Fx.EXP + Fx.GRACE + 1)
        assertEquals(SecuredError(Kind.NEEDS_PLAN, PlanMessages.ENDED), h.call<GuestPasses> { p.createGuestPass(it) }.error())
        assertTrue(h.host.requests.none { it.path == PlanPath.PASSES })
        assertTrue(h.call<GuestPasses> { p.guestPasses(it) }.results.single() is SecuredResult.Ok)
    }

    // ---- listeners ----

    @Test
    fun addListenerTellsTheCurrentStatusOnTheMainThreadAndRemoveListenerStopsIt() {
        val p = h.service()
        val recorder = PlanRecorder()
        p.addListener(recorder)
        h.awaitIdle()
        assertEquals(listOf(PlanStatus.NO_PLAN), recorder.statuses)
        assertEquals(listOf("test-main"), recorder.threads)

        p.removeListener(recorder)
        h.call<PlanStatus> { p.activate(Fx.CODE, it) }
        assertEquals(1, recorder.statuses.size)
    }

    @Test
    fun theLogsSayWhatHappenedInFixedWords() {
        val p = activated()
        h.server.error = 403 to "unknown_device"
        h.call<PlanStatus> { p.refresh(it) }
        h.server.error = null
        h.call<PlanStatus> { p.activate(Fx.CODE2, it) }
        h.server.down = true
        h.call<Unit> { p.removeFromThisPhone(it) }
        assertTrue(logs.toString(), logs.contains("STATE kind=plan_activate"))
        assertTrue(logs.toString(), logs.contains("STATE kind=plan_refused_unknown_device"))
        assertTrue(logs.toString(), logs.contains("STATE kind=plan_release_no_answer"))
    }
}
