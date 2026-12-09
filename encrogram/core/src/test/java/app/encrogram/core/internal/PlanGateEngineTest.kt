package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.MediaInput
import app.encrogram.core.api.MediaKind
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.PreparedMedia
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.RelayGrant
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredInvite
import app.encrogram.core.api.SecuredMessage
import app.encrogram.core.api.SecuredProfile
import app.encrogram.core.api.VoiceRecording
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.internal.FakeCore.Companion.chatsReply
import app.encrogram.core.internal.FakeCore.Companion.contact
import app.encrogram.core.internal.FakeCore.Companion.group
import app.encrogram.core.internal.FakeCore.Companion.groupInfo
import app.encrogram.core.internal.FakeCore.Companion.newItems
import app.encrogram.core.internal.FakeCore.Companion.rcv
import app.encrogram.core.internal.FakeCore.Companion.result
import app.encrogram.core.internal.FakeCore.Companion.storeError
import app.encrogram.core.internal.media.MediaSamples
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * G3 through the engine on the fake core: the relay passwords come from the plan's grant, a missing grant locks the
 * engine (NEEDS_PLAN: the store open, the chat never started, nothing sent), the grant's changes move it between the
 * states ([PlanLock]), and the plan's limits refuse what they don't include ([PlanLimitRules]).
 */
class PlanGateEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private lateinit var access: FakeRelayAccess
    private val core get() = h.core

    /** The custom group last sent with `/_servers 1 [...]`; `/_servers 1` reads it back, as the core stores it. */
    @Volatile private var stored: JSONObject? = null

    @Before
    fun setUp() {
        SecuredLog.enabled = false
    }

    @After
    fun tearDown() {
        if (::h.isInitialized) h.close()
    }

    private fun harness(grant: RelayGrant?, plan: Boolean = true, config: RelayConfig = PlanTestData.PLAN_CONFIG): EngineHarness {
        access = FakeRelayAccess(plan, grant)
        h = EngineHarness(tmp.newFolder(), backup = BackupWiring({ null }, { PlainBox() }), config = config, access = access)
        core.prefix("/_servers 1 [") { c ->
            stored = JSONArray(c.cmd.removePrefix("/_servers 1 ")).getJSONObject(0)
            FakeCore.OK
        }
        core.exact("/_servers 1") {
            val custom = stored?.toString() ?: """{"operator":null,"smpServers":[],"xftpServers":[],"chatRelays":[]}"""
            """{"result":{"type":"userServers","user":${FakeCore.USER},"userServers":[$OP_DISABLED,$custom]}}"""
        }
        return h
    }

    private fun locked(grant: RelayGrant? = null): EngineHarness = harness(grant).also {
        it.listen()
        it.engine.start()
        it.awaitIdle()
        assertEquals(EngineState.NEEDS_PLAN, it.engine.state())
    }

    private fun running(grant: RelayGrant = GRANT): EngineHarness = harness(grant).also { it.startRunning() }

    private fun change(grant: RelayGrant?) {
        access.change(grant)
        h.awaitIdle()
    }

    /** The passwords of the servers in the last `/_servers 1 [...]` sent: (smp, xftp). */
    private fun lastSetPasswords(): Pair<String?, String?> {
        val set = JSONArray(core.sent("/_servers 1 [").last().cmd.removePrefix("/_servers 1 ")).getJSONObject(0)
        fun pw(key: String) = RelayAddresses.passwordOf(set.getJSONArray(key).getJSONObject(0).getString("server"))
        return pw("smpServers") to pw("xftpServers")
    }

    private fun <T> answer(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        h.waitFor("the answer", 10_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    // ---- the lock ---------------------------------------------------------------------------------------------------

    @Test
    fun noGrantAtStartLocksWithTheListReadAndNothingSent() {
        locked()
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
        assertTrue(core.sent(Commands.STOP_CHAT).isEmpty())
        // Only local commands: the store's setup, the profile and the chat list.
        val local = listOf("/set file paths ", Commands.ENCRYPT_LOCAL_FILES, Commands.SHOW_ACTIVE_USER, "/_get chats ")
        assertEquals(emptyList<String>(), core.calls.map { it.cmd }.filter { c -> local.none { c.startsWith(it) } })
        assertEquals("Alice", h.engine.profile()?.displayName)
        assertTrue(h.engine.chats().any { it.chatId == 5L })
        assertFalse(h.engine.isOnline())
        assertTrue(core.closed.isEmpty())
        assertEquals(listOf(EngineState.NOT_STARTED, EngineState.STARTING, EngineState.NEEDS_PLAN), h.listener.states)
        assertTrue(h.listener.errors.isEmpty())
        assertTrue(access.listening)
    }

    @Test
    fun whileLockedLocalReadsRunAndEverythingElseAsksForAPlan() {
        locked()
        core.exact("/_ttl 1", result("chatItemTTL", """"chatItemTTL":604800"""))
        assertEquals(7, answer<Int?> { h.engine.messageRetentionDays(it) }.value())
        val send = answer<SecuredMessage> { h.engine.sendText(5, "hi", it) }.error()
        assertEquals(SecuredError(SecuredError.Kind.NEEDS_PLAN, ErrorMapper.NEEDS_PLAN), send)
        assertEquals(ErrorMapper.needsPlan(), answer<SecuredInvite> { h.engine.createInvite(it) }.error())
        assertEquals(1, core.sent("/_ttl").size)
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
    }

    @Test
    fun whileLockedAChatsMessagesAreAsTheCoreAnswers() {
        locked()
        // The list load while locked never asks for a chat's items (a 7.0 core reads them only once started).
        assertTrue(core.sent("/_get chat ").isEmpty())
        // A core that reads them with the chat stopped: the messages come back.
        assertEquals(emptyList<SecuredMessage>(), answer<List<SecuredMessage>> { h.engine.messages(5, 20, it) }.value())
        // A core that doesn't (simplex-chat 7.0's withUser): "chat not started" becomes the locked-read sentence.
        core.prefix("/_get chat ", NOT_STARTED)
        assertEquals(ErrorMapper.lockedRead(), answer<List<SecuredMessage>> { h.engine.messages(5, 20, it) }.error())
        assertEquals(ErrorMapper.lockedRead(), answer<ByteArray> { h.engine.readMediaBytes(5, 9, it) }.error())
        // Reads only: nothing reached a relay or started the chat.
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
        assertTrue(core.sent("/_servers").isEmpty())
    }

    @Test
    fun aGrantArrivingStartsTheChatWithThePlansPasswords() {
        locked()
        change(GRANT)
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertEquals("s3cret" to "f1les", lastSetPasswords())
        assertTrue(core.indexOf(Commands.START_CHAT) < core.indexOf("/_servers 1 ["))
        assertTrue(h.engine.isOnline())
        assertEquals(EngineState.RUNNING, h.listener.states.last())
    }

    @Test
    fun aStartWhileLockedGoesOnOnlyWithAGrant() {
        locked()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        // The grant came back without its listener firing: a start picks it up.
        access.current = GRANT
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.RUNNING, h.engine.state())
    }

    @Test
    fun theGrantGoingAwayWhileRunningStopsTheChatAndLocks() {
        running()
        val before = core.calls.size
        change(null)
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        val after = core.calls.drop(before).map { it.cmd }
        val stop = after.indexOf(Commands.STOP_CHAT)
        assertTrue(stop >= 0)
        // Our servers go back as the build writes them (no password) before the chat stops.
        val strip = after.indexOfFirst { it.startsWith("/_servers 1 [") }
        assertTrue(strip in 0 until stop)
        assertEquals(null to null, lastSetPasswords())
        assertTrue("the store stays open", core.closed.isEmpty())
        assertFalse(h.engine.isOnline())
        assertTrue(h.engine.chats().any { it.chatId == 5L })
        assertEquals(ErrorMapper.needsPlan(), answer<SecuredMessage> { h.engine.sendText(5, "hi", it) }.error())
        assertEquals(EngineState.NEEDS_PLAN, h.listener.states.last())
    }

    @Test
    fun aPlanThatEndedWhileThePhoneSleptLocksOnTheNextEvent() {
        running()
        // The plan's timer slept through the end: the grant is gone and nobody told the engine.
        access.current = null
        assertEquals(EngineState.RUNNING, h.engine.state())
        core.push(newItems(5, 41))
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertTrue(core.sent(Commands.STOP_CHAT).isNotEmpty())
        assertEquals(null to null, lastSetPasswords())
        assertFalse(h.engine.isOnline())
        assertEquals(EngineState.NEEDS_PLAN, h.listener.states.last())
    }

    @Test
    fun aPlanThatEndedWhileThePhoneSleptLocksOnTheNextReconnect() {
        running()
        // A network switch settles: its reconnect reaches the relays.
        h.engine.onNetworkReport(NetInfo("wifi", true, 1))
        h.engine.onNetworkReport(NetInfo("cellular", true, 2))
        h.awaitIdle()
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(1, core.sent(Commands.RECONNECT_ALL).size)

        // The plan's timer slept through the end and no event comes: the next switch's reconnect asks the grant first.
        h.engine.onNetworkReport(NetInfo("wifi", true, 3))
        h.awaitIdle()
        access.current = null
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertEquals("locked instead of reconnecting", 1, core.sent(Commands.RECONNECT_ALL).size)
        assertTrue(core.sent(Commands.STOP_CHAT).isNotEmpty())
        assertEquals(null to null, lastSetPasswords())
        assertFalse(h.engine.isOnline())
    }

    @Test
    fun aPlanThatEndedWhileThePhoneSleptLocksOnTheNextSend() {
        running()
        val sends = core.sent("/_send").size
        // The plan's timer slept through the end, and no event or reconnect came: the user's send asks the grant first.
        access.current = null
        assertEquals(EngineState.RUNNING, h.engine.state())
        val send = answer<SecuredMessage> { h.engine.sendText(5, "hi", it) }.error()
        assertEquals(SecuredError(SecuredError.Kind.NEEDS_PLAN, ErrorMapper.NEEDS_PLAN), send)
        assertEquals("nothing reached a relay with the old password", sends, core.sent("/_send").size)
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertTrue(core.sent(Commands.STOP_CHAT).isNotEmpty())
        assertEquals(null to null, lastSetPasswords())
        assertFalse(h.engine.isOnline())
        assertEquals(EngineState.NEEDS_PLAN, h.listener.states.last())
    }

    @Test
    fun aPlanThatEndedWhileThePhoneSleptIsNotLockedByAReadAlone() {
        running()
        access.current = null
        core.exact("/_ttl 1", result("chatItemTTL", """"chatItemTTL":604800"""))
        // A Needs.LOCAL read through the gate (the chat list itself is the engine's cache and has no gate).
        assertEquals(7, answer<Int?> { h.engine.messageRetentionDays(it) }.value())
        assertTrue(h.engine.chats().any { it.chatId == 5L })
        // A Needs.STARTED read: answered (Ok) by the core, nothing sent to a relay.
        answer<List<SecuredMessage>> { h.engine.messages(5, 20, it) }.value()
        // Reads send nothing, so they don't ask the grant: the next event, reconnect or send locks.
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertTrue(core.sent(Commands.STOP_CHAT).isEmpty())
    }

    @Test
    fun withNoPlanGateAnEventNeverLocksWhateverTheGrantReads() {
        harness(RelayGrant(null, null, PlanLimits.OPEN), plan = false, config = EngineHarness.CONFIG)
        h.startRunning()
        // What a plan past its end would answer; without a gate it means nothing.
        access.current = null
        core.push(newItems(5, 41))
        h.awaitIdle()
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertTrue(core.sent(Commands.STOP_CHAT).isEmpty())
        assertEquals(listOf(41L), h.listener.received.map { it.messageId })
    }

    @Test
    fun lockedAndUnlockedAgainRunsWithTheNewPasswords() {
        running()
        change(null)
        change(RelayGrant("an0ther", "f1les", PlanLimits.OPEN))
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertEquals("an0ther" to "f1les", lastSetPasswords())
        assertEquals(2, core.sent(Commands.START_CHAT).size)
    }

    @Test
    fun aPasswordChangeWhileRunningReappliesTheServersAndALimitsChangeDoesNot() {
        running()
        val sets = core.sent("/_servers 1 [").size
        change(RelayGrant("s3cret", "f1les", SMALL))
        assertEquals(sets, core.sent("/_servers 1 [").size)
        assertEquals(EngineState.RUNNING, h.engine.state())
        change(RelayGrant("n3w", "f1les", PlanLimits.OPEN))
        assertEquals(sets + 1, core.sent("/_servers 1 [").size)
        assertEquals("n3w" to "f1les", lastSetPasswords())
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertEquals(1, core.sent(Commands.START_CHAT).size)
    }

    @Test
    fun serversThatDontReadBackWithThePlansPasswordFailClosed() {
        harness(GRANT)
        // A core that drops the password it was given.
        core.exact("/_servers 1") {
            val custom = stored?.toString()?.replace(":s3cret@", "@") ?: """{"operator":null,"smpServers":[],"xftpServers":[],"chatRelays":[]}"""
            """{"result":{"type":"userServers","user":${FakeCore.USER},"userServers":[$OP_DISABLED,$custom]}}"""
        }
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.FAILED, h.engine.state())
        assertTrue(h.engine.failure()!!.message.contains("(servers_password)"))
        assertTrue(core.sent(Commands.STOP_CHAT).isNotEmpty())
    }

    @Test
    fun aPasswordTheCoreCantReadFailsTheStart() {
        harness(RelayGrant("has space", "f1les", PlanLimits.OPEN))
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.FAILED, h.engine.state())
        assertEquals(ErrorMapper.planAccessInvalid(), h.engine.failure())
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
    }

    @Test
    fun aGateOnBuildWithAPasswordInItNeverStarts() {
        harness(GRANT, plan = true, config = EngineHarness.CONFIG)
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.FAILED, h.engine.state())
        assertEquals("Secured's servers aren't set up correctly in this build (password_in_build).", h.engine.failure()!!.message)
        assertTrue(core.calls.isEmpty())
    }

    @Test
    fun withNoPlanGateTheBuildsPasswordsAreUsedAsWritten() {
        harness(RelayGrant(null, null, PlanLimits.OPEN), plan = false, config = EngineHarness.CONFIG)
        h.startRunning()
        assertEquals("secretpass" to "secretpass", lastSetPasswords())
    }

    @Test
    fun theGrantGoingAwayWithoutAProfileLocksAndComingBackAsksForOne() {
        harness(GRANT)
        core.exact(Commands.SHOW_ACTIVE_USER, Samples.NO_ACTIVE_USER)
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
        change(null)
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertEquals(ErrorMapper.needsPlan(), answer<SecuredProfile> { h.engine.createProfile("Alice", it) }.error())
        change(GRANT)
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
    }

    // ---- quiet while locked -----------------------------------------------------------------------------------------

    @Test
    fun aLockedEngineSendsNothingForTheNetworkOrItsTimers() {
        running()
        change(null)
        val before = core.calls.size
        h.engine.onNetworkReport(NetInfo("wifi", true, 7))
        h.awaitIdle()
        h.main.fireTimers()
        h.awaitIdle()
        h.main.fireTimers()
        h.awaitIdle()
        assertEquals(emptyList<String>(), core.calls.drop(before).map { it.cmd })
        assertFalse(h.engine.isOnline())
        val log = h.listener.log
        assertFalse("no connection news while locked", log.subList(log.lastIndexOf("state:NEEDS_PLAN"), log.size).any { it.startsWith("online:") })
    }

    // ---- limits -----------------------------------------------------------------------------------------------------

    @Test
    fun aGuestPassRefusesFilesAndNewGroupsButStillJoins() {
        harness(RelayGrant("s3cret", null, GUEST))
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(groupInfo(id = 4, myRole = "member", myStatus = "invited")))
        core.exact("/_join #4", result("userAcceptedGroupSent"))
        h.startRunning()
        assertEquals(ErrorMapper.planNoFiles(), answer<PreparedMedia> { h.engine.prepareMedia(MediaInput.Picked("content://picker/1"), it) }.error())
        assertEquals(ErrorMapper.planNoFiles(), answer<VoiceRecording> { h.engine.startVoiceRecording(it) }.error())
        assertEquals(ErrorMapper.planNoFiles(), answer<SecuredMessage> { h.engine.sendMedia(5, prepared(10), "", null, it) }.error())
        assertEquals(ErrorMapper.planNoGroups(), answer<Long> { h.engine.createGroup("Team", false, it) }.error())
        assertTrue(core.sent("/_group ").isEmpty())
        answer<Unit> { h.engine.joinGroup(CoreJson.groupChatId(4), it) }.value()
        assertEquals(1, core.sent("/_join #4").size)
    }

    @Test
    fun aPlanFileCapRefusesOnlyLargerFiles() {
        running(RelayGrant("s3cret", "f1les", SMALL))
        val big = answer<SecuredMessage> { h.engine.sendMedia(5, prepared(SMALL.maxFileBytes + 1), "", null, it) }.error()
        assertEquals(ErrorMapper.planFileSize(SMALL.maxFileBytes), big)
        assertEquals("This file is too large for your plan. Your plan includes files up to 1 MB.", big.message)
        // Within the cap the plan lets it through (this token was never prepared, so the media code answers).
        val ok = answer<SecuredMessage> { h.engine.sendMedia(5, prepared(SMALL.maxFileBytes), "", null, it) }.error()
        assertNotEquals(SecuredError.Kind.PLAN_LIMIT, ok.kind)
        assertNotEquals(SecuredError.Kind.NEEDS_PLAN, ok.kind)
    }

    @Test
    fun groupsAreCappedAtThePlansSize() {
        harness(RelayGrant("s3cret", "f1les", SMALL))
        // Three of us in the group already (groupSummary.currentMembers); the plan's size is three.
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(groupInfo(id = 3)))
        h.startRunning()
        val add = answer<Unit> { h.engine.addMembers(CoreJson.groupChatId(3), listOf(5L), it) }.error()
        assertEquals("Your plan includes groups of up to 3 people.", add.message)
        assertEquals(SecuredError.Kind.PLAN_LIMIT, add.kind)
        assertEquals(ErrorMapper.planGroupSize(3), answer<SecuredInvite> { h.engine.groupLink(CoreJson.groupChatId(3), it) }.error())
        assertTrue(core.sent("/_add #3").isEmpty())
        assertTrue(core.sent("/_get link #3").isEmpty())
    }

    @Test
    fun aPlanWithoutAnAtNameRefusesTheClaimAndStillForgets() {
        val names = PlanTestData.PLAN_CONFIG.let {
            RelayConfig(it.smpServers, it.xftpServers, it.allowedHosts, null, NamesEngineTest.BASE, NamesEngineTest.SFX)
        }
        harness(RelayGrant("s3cret", "f1les", SMALL.copy(canClaimName = false)), config = names)
        h.startRunning()
        assertEquals(ErrorMapper.planNoName(), answer<Unit> { h.engine.setRequestedName("alice", it) }.error())
        answer<Unit> { h.engine.setRequestedName(null, it) }.value()
    }

    @Test
    fun withTheOpenPlanNothingIsLimited() {
        harness(RelayGrant(null, null, PlanLimits.OPEN), plan = false, config = EngineHarness.CONFIG)
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(groupInfo(id = 3)))
        core.prefix("/_add #3 ", result("sentGroupInvitation"))
        h.startRunning()
        answer<Unit> { h.engine.addMembers(CoreJson.groupChatId(3), listOf(5L), it) }.value()
        val big = answer<SecuredMessage> { h.engine.sendMedia(5, prepared(PlanLimits.PRODUCT_MAX_FILE_BYTES), "", null, it) }.error()
        assertNotEquals(SecuredError.Kind.PLAN_LIMIT, big.kind)
        assertNotEquals(SecuredError.Kind.NEEDS_PLAN, big.kind)
    }

    // ---- reset and delete while locked ------------------------------------------------------------------------------

    @Test
    fun resetWorksWhileLockedAndStaysLocked() {
        locked()
        val a = answer<Unit> { h.engine.resetSecured(it) }
        a.value()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertNull(h.engine.profile())
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
        // A grant now asks for a profile: nothing is left to run.
        core.exact(Commands.SHOW_ACTIVE_USER, Samples.NO_ACTIVE_USER)
        change(GRANT)
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    @Test
    fun deleteWhileLockedWithNoLinkDeletesEverythingLocally() {
        locked()
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        answer<Unit> { h.engine.deleteSecured(false, it) }.value()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertNull(h.engine.profile())
        assertTrue(core.sent("/_server test").isEmpty())
        assertTrue(core.sent("/_delete_address").isEmpty())
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
    }

    @Test
    fun deleteWhileLockedWithALinkStopsAndNamesTheWayOn() {
        locked()
        core.exact("/_show_address 1", MyLinkSamples.shown())
        val e = answer<Unit> { h.engine.deleteSecured(false, it) }.error()
        assertEquals(SecuredError(SecuredError.Kind.NEEDS_PLAN, ErrorMapper.DELETE_LOCKED), e)
        // Nothing deleted: the profile and the store are as they were.
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertEquals("Alice", h.engine.profile()?.displayName)
        assertTrue(core.closed.isEmpty())
        assertTrue(core.sent("/_delete_address").isEmpty())
    }

    @Test
    fun deleteAnywayWhileLockedDeletesAndSaysTheLinkMayStay() {
        locked()
        core.exact("/_show_address 1", MyLinkSamples.shown())
        val e = answer<Unit> { h.engine.deleteSecured(true, it) }.error()
        assertEquals(SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.MY_LINK_STAYED), e)
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        assertNull(h.engine.profile())
        assertTrue(core.sent("/_server test").isEmpty())
        assertTrue(core.sent(Commands.START_CHAT).isEmpty())
    }

    // ---- F10: the relay passwords changed on our servers ----------------------------------------------------------

    @Test
    fun aCreateRefusedForTheRelaysPasswordAsksThePlanAtMostOnceIn10MinutesAndSaysSecuredIsRenewing() {
        running()
        core.exact(Commands.addContact(1), Samples.AGENT_SMP_AUTH)
        val renewing = answer<SecuredInvite> { h.engine.createInvite(it) }.error()
        assertEquals(SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.ACCESS_RENEWING), renewing)
        assertEquals(1, access.renewals.get())

        h.elapsed.addAndGet(AccessRenewal.GAP_MS - 1)
        assertEquals(renewing, answer<SecuredInvite> { h.engine.createInvite(it) }.error())
        assertEquals("one ask per 10 minutes, whatever is tapped meanwhile", 1, access.renewals.get())
        h.elapsed.addAndGet(1)
        assertEquals(renewing, answer<SecuredInvite> { h.engine.createInvite(it) }.error())
        assertEquals(2, access.renewals.get())
        assertEquals("nothing is tried again by itself", 3, core.sent(Commands.addContact(1)).size)
    }

    @Test
    fun renewedPasswordsAreSetAgainThroughTheListener() {
        running()
        core.exact(Commands.addContact(1), Samples.AGENT_SMP_AUTH)
        answer<SecuredInvite> { h.engine.createInvite(it) }
        assertEquals(1, access.renewals.get())
        change(RelayGrant("r0tated", "f1les", PlanLimits.OPEN))
        assertEquals("r0tated" to "f1les", lastSetPasswords())
        assertEquals(EngineState.RUNNING, h.engine.state())
    }

    @Test
    fun aConnectRefusedWithAuthStillMeansAUsedLinkAndAsksNothing() {
        running()
        core.prefix("/_connect plan 1 ", Samples.AGENT_SMP_AUTH)
        assertEquals(ErrorMapper.LINK_USED, answer<Unit> { h.engine.connect(FakeCore.SHORT_INVITE, it) }.error().message)
        assertEquals(0, access.renewals.get())
    }

    @Test
    fun anAuthOnACallThatCreatesNothingIsTheOtherSideGoneAsksNothingAndSaysNothingAboutAccess() {
        harness(GRANT)
        core.chats = chatsReply(group(groupInfo(id = 3, myRole = "member")))
        core.exact(Commands.leaveGroup(3), Samples.AGENT_SMP_AUTH)
        h.startRunning()
        val e = answer<Unit> { h.engine.leaveGroup(CoreJson.groupChatId(3), it) }.error()
        assertEquals(ErrorMapper.fromCore(CoreError("errorAgent", "SMP", "AUTH"), ErrorMapper.Op.CHAT), e)
        assertEquals(0, access.renewals.get())
    }

    @Test
    fun aJoinRefusedWithAuthAsksThePlanQuietlyButShowsItsOwnError() {
        harness(GRANT)
        core.chats = chatsReply(group(groupInfo(id = 4, myRole = "member", myStatus = "invited")))
        core.exact("/_join #4", Samples.AGENT_SMP_AUTH)
        h.startRunning()
        val e = answer<Unit> { h.engine.joinGroup(CoreJson.groupChatId(4), it) }.error()
        assertEquals("a dead invitation or an old password: the sentence can't promise a retry", ErrorMapper.fromCore(CoreError("errorAgent", "SMP", "AUTH"), ErrorMapper.Op.CHAT), e)
        assertEquals(1, access.renewals.get())
    }

    @Test
    fun withNoPlanGateARefusedCreateIsTheEngineErrorAsBeforeAndAsksNothing() {
        harness(RelayGrant(null, null, PlanLimits.OPEN), plan = false, config = EngineHarness.CONFIG)
        h.startRunning()
        core.exact(Commands.addContact(1), Samples.AGENT_SMP_AUTH)
        assertEquals(ErrorMapper.engine("errorAgent.SMP.AUTH"), answer<SecuredInvite> { h.engine.createInvite(it) }.error())
        assertEquals(0, access.renewals.get())
        core.push(uploadRefusedForThePassword())
        h.awaitIdle()
        assertEquals("an upload's XFTP AUTH asks nothing either", 0, access.renewals.get())
    }

    @Test
    fun anUploadRefusedForTheFileServersPasswordAsksThePlanOnceIn10Minutes() {
        running()
        core.push(uploadRefusedForThePassword())
        h.awaitIdle()
        assertEquals(1, access.renewals.get())
        core.push(uploadRefusedForThePassword())
        h.awaitIdle()
        assertEquals(1, access.renewals.get())
        assertEquals(EngineState.RUNNING, h.engine.state())
    }

    /** The core's event for an upload our file server refused with XFTP AUTH (file error `auth`, Subscriber.hs:309). */
    private fun uploadRefusedForThePassword(): String {
        val item = MediaSamples.item(
            41, "directSnd", MediaSamples.content("file"),
            MediaSamples.file(7, "report.pdf", 1000, MediaSamples.status("sndError", """"sndFileError":{"type":"auth"}"""), "xftp"),
            "sndSent",
        )
        return """{"result":{"type":"sndFileError","user":${FakeCore.USER},"chatItem_":${Samples.aChatItem(5, item)}}}"""
    }

    private fun prepared(size: Long) = PreparedMedia(MediaKind.FILE, "report.pdf", size, "application/pdf", null, null, true, 424242L)

    private companion object {
        val GRANT = RelayGrant("s3cret", "f1les", PlanLimits.OPEN)
        val GUEST = PlanLimits(canSendFiles = false, maxFileBytes = 0, canCreateGroups = false, maxGroupMembers = null, canClaimName = false, guestPassesPerPeriod = 0)
        val SMALL = PlanLimits(canSendFiles = true, maxFileBytes = 1024L * 1024, canCreateGroups = true, maxGroupMembers = 3, canClaimName = true, guestPassesPerPeriod = 0)
        /** The core's answer to a read it serves only once the chat is started (simplex-chat 7.0, `withUser`). */
        const val NOT_STARTED = """{"error":{"type":"error","errorType":{"type":"chatNotStarted"}}}"""
        const val OP_DISABLED = """{"operator":{"operatorId":1,"tradeName":"Op1","serverDomains":["simplex.im"],
            "conditionsAcceptance":{"type":"accepted","acceptedAt":null,"autoAccepted":true},"enabled":false,
            "smpRoles":{"storage":true,"proxy":true,"names":false},"xftpRoles":{"storage":true,"proxy":true,"names":false}},
            "smpServers":[],"xftpServers":[],"chatRelays":[]}"""
    }
}

/** A plan's [RelayAccess] for tests: the grant is set by the test, and [change] fires the listener as the plan service does. */
internal class FakeRelayAccess(private val plan: Boolean = true, @Volatile var current: RelayGrant? = null) : RelayAccess {
    @Volatile private var listener: Runnable? = null

    val listening: Boolean get() = listener != null

    override fun fromPlan() = plan
    override fun grant() = current
    override fun setListener(onChange: Runnable?) {
        listener = onChange
    }

    /** How often the engine asked for the access again (F10). */
    val renewals = java.util.concurrent.atomic.AtomicInteger()

    override fun renew() {
        renewals.incrementAndGet()
    }

    /** A new grant (null: the plan ended), then the listener, from the calling thread. */
    fun change(grant: RelayGrant?) {
        current = grant
        listener?.run()
    }
}
