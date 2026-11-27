package app.encrogram.core.internal

import app.encrogram.core.internal.FakeCore.Companion.result
import app.encrogram.core.internal.FakeCore.Companion.storeError
import app.encrogram.core.internal.MyLinkSamples.FOREIGN_SHORT_ADDRESS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * "Delete Secured profile" step 1 through the engine on the fake core ([DeleteLinkStep], reviews of 28 Nov 2026): the
 * personal link is read locally, goes only after our relay answers, and counts as gone only when our relay says it has no
 * such link any more (D8: AUTH to the plan check, asked after each queue deletion the core reports and once more at the
 * end). A link this phone can't ask about (another relay's, no short form) is deleted and remembered, never proven: the
 * core's queue-deletion event names no address, so it is no proof. Called from the test thread, as the backup worker
 * calls it.
 */
class MyLinkDeleteEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private lateinit var nobackup: java.io.File
    private val pendingFile get() = java.io.File(java.io.File(nobackup, "encrogram-secured"), "my_link_delete_pending")
    private val core get() = h.core
    private val logs = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { logs.add(it) }
        nobackup = tmp.newFolder("nobackup")
        h = EngineHarness(nobackup)
        h.startRunning()
    }

    @After
    fun tearDown() {
        SecuredLog.testSink = null
        h.close()
    }

    private fun relayAnswers() = core.prefix("/_server test 1 ", result("serverTestResult"))

    private fun relayFails() = core.prefix(
        "/_server test 1 ",
        result("serverTestResult", """"testFailure":{"testStep":"connect","testError":{"type":"BROKER","brokerErr":{"type":"TIMEOUT"}}}"""),
    )

    /** `/_delete_address 1` answers deleted, and the core then reports the queue deletion (or doesn't, when [event] is null). */
    private fun deleteAnswers(event: String?) = core.exact("/_delete_address 1") {
        if (event != null) core.push(event)
        result("userContactLinkDeleted")
    }

    /** Our relay's answers to the plan check of the deleted link, in turn (the last one for good). */
    private fun relaySays(vararg answers: String) = core.replies("/_connect plan 1 ", *answers)

    private fun remove(confirmMs: Long = 3_000): MyLinkRemoval {
        val r = h.engine.removeMyLinkForDelete(confirmMs)
        h.awaitIdle()
        return r
    }

    @Test
    fun noLinkIsNothingToRemoveAndTouchesNoRelay() {
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        assertEquals(MyLinkRemoval.NONE, remove())
        // A local read on the engine thread: it never waits behind a network call.
        assertEquals("test-engine", core.sent("/_show_address 1").last().thread)
        assertTrue(core.sent("/_server test").isEmpty())
        assertTrue(core.sent("/_delete_address").isEmpty())
    }

    @Test
    fun aRelayThatDoesNotAnswerDeletesNothing() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayFails()
        deleteAnswers(QUEUE_DELETED)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue("the link stays until the relay answers", core.sent("/_delete_address").isEmpty())
        assertEquals("test-net", core.sent("/_server test 1 ").single().thread)
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_unreachable") })
    }

    @Test
    fun ourRelaySayingTheLinkIsGoneIsDeleted() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.DELETED, remove())
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertTrue(core.indexOf("/_server test") < core.indexOf("/_delete_address"))
        // The short link itself, asked after the delete, on the network thread; never logged.
        val asked = core.sent("/_connect plan 1 ").single()
        assertTrue(asked.cmd.contains(MyLinkSamples.KEY))
        assertEquals("test-net", asked.thread)
        assertTrue(core.indexOf("/_delete_address") < core.indexOf("/_connect plan"))
        assertTrue(logs.none { it.contains(MyLinkSamples.KEY) })
    }

    @Test
    fun anEventFromAnotherDeletionIsNotProofButTheNextOneCanBe() {
        // D8: the first event was an earlier deletion's (the relay still has the link); the second is ours.
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(STILL_THERE, AUTH)
        val worker = Executors.newSingleThreadExecutor()
        try {
            val result = worker.submit<MyLinkRemoval> { h.engine.removeMyLinkForDelete(5_000) }
            h.waitFor("the first question") { core.sent("/_connect plan 1 ").size == 1 }
            core.push(QUEUE_DELETED)
            assertEquals(MyLinkRemoval.DELETED, result.get(10, TimeUnit.SECONDS))
        } finally {
            worker.shutdownNow()
        }
        assertEquals(2, core.sent("/_connect plan 1 ").size)
    }

    @Test
    fun aLinkOurRelayStillHasIsNotGone() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(STILL_THERE)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove(confirmMs = 300))
        assertTrue("after the event, then once more at the end", core.sent("/_connect plan 1 ").size == 2)
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_still_has_it") })
    }

    @Test
    fun anErrorEventLeavesItToTheRelaysAnswer() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETE_ERROR)
        relaySays(STILL_THERE)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove(confirmMs = 300))
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_still_has_it") })
    }

    @Test
    fun noEventInTimeButTheRelaySaysGoneIsDeleted() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(null)
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.DELETED, remove(confirmMs = 300))
        assertEquals("asked once, when the wait was over", 1, core.sent("/_connect plan 1 ").size)
    }

    @Test
    fun anyOtherAnswerFromTheRelayIsNotProof() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(NETWORK_ERROR)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_unclear") })
    }

    @Test
    fun aLinkOnARelayWeDontRunIsDeletedAndRememberedButNeverAskedAboutNorProven() {
        // Changed on purpose (28 Nov 2026): the clean queue-deletion event used to stand as proof, but it names no address.
        // Made on another relay, and set to accept anyone: myLink shows neither, but delete must still remove it.
        core.exact(
            "/_show_address 1",
            MyLinkSamples.shown(settings = """{"businessAddress":false,"autoAccept":{"acceptIncognito":false}}""", short = FOREIGN_SHORT_ADDRESS),
        )
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertTrue("never a question to a relay we don't run", core.sent("/_connect plan").isEmpty())
        assertEquals("remembered for the next Delete", FOREIGN_SHORT_ADDRESS, pendingFile.readText())
        assertTrue(logs.any { it.contains("my_link_not_removed_not_askable") })
    }

    @Test
    fun aLinkWithNoShortFormIsTheSame() {
        core.exact("/_show_address 1", MyLinkSamples.shown(short = null))
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove(confirmMs = 300))
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertTrue(core.sent("/_connect plan").isEmpty())
        assertEquals(MyLinkSamples.FULL_ADDRESS, pendingFile.readText())
    }

    @Test
    fun aLinkThatCantBeAskedAboutIsNotConfirmedOnTheRetryToo() {
        // First try: deleted and remembered, not proven.
        core.exact("/_show_address 1", MyLinkSamples.shown(short = FOREIGN_SHORT_ADDRESS))
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        // The retry finds no link here, only the marker: still not confirmed, and nothing sent or asked (before: NONE, and
        // Delete wiped the phone while the relay could still hold the link).
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        val tests = core.sent("/_server test").size
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertEquals("no relay contacted", tests, core.sent("/_server test").size)
        assertTrue(core.sent("/_connect plan").isEmpty())
        assertTrue(pendingFile.isFile)
        assertTrue(logs.any { it.contains("my_link_not_removed_earlier_not_askable") })
    }

    @Test
    fun aRememberedLinkOnARelayNoLongerInTheConfigIsNeverAskedAbout() {
        // The link was made on a relay of ours that the current config no longer lists: judged when read, not when written.
        pendingFile.parentFile!!.mkdirs()
        pendingFile.writeText("https://old-relay.example.com/a#${MyLinkSamples.KEY}")
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        relayAnswers()
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue(core.sent("/_server test").isEmpty())
        assertTrue(core.sent("/_connect plan").isEmpty())
        assertTrue(pendingFile.isFile)
    }

    @Test
    fun aProfileThatCantBeReadIsNotConfirmedAndNothingIsRead() {
        val failed = EngineHarness(tmp.newFolder("failed"))
        try {
            // A start that fails after the profile was found: the engine is FAILED, and the profile is still there.
            failed.core.exact(Commands.GET_NETWORK_CONFIG, Samples.NETWORK_CONFIG_DEFAULT)
            failed.engine.start()
            failed.awaitIdle()
            assertEquals(app.encrogram.core.api.EngineState.FAILED, failed.engine.state())
            assertEquals(MyLinkRemoval.NOT_CONFIRMED, failed.engine.removeMyLinkForDelete(300))
            assertTrue(failed.core.sent("/_show_address").isEmpty())
            assertTrue(failed.core.sent("/_server test").isEmpty())
            assertTrue(logs.any { it.contains("my_link_not_removed_engine_not_running") })
        } finally {
            failed.close()
        }
    }

    @Test
    fun aLinkThatCannotBeReadDeletesNothing() {
        core.exact("/_show_address 1", """{"error":{"type":"errorStore","storeError":{"type":"userNotFound"}}}""")
        relayAnswers()
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue(core.sent("/_server test").isEmpty())
        assertTrue(core.sent("/_delete_address").isEmpty())
    }

    @Test
    fun aQueueEventWithNoDeleteWaitingIsIgnored() {
        core.push(QUEUE_DELETED)
        h.awaitIdle()
        assertTrue(core.sent("/_delete_address").isEmpty())
    }

    // ---- a second Delete after a delete that wasn't proven (review of the D batch, 28 Nov 2026) ----

    @Test
    fun aDeleteNotProvenIsAskedAboutAgainBeforeASecondDeleteGoesOn() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(STILL_THERE)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove(confirmMs = 300))
        assertTrue("remembered for the next try", pendingFile.isFile)
        assertTrue(logs.none { it.contains(MyLinkSamples.KEY) })

        // The core already removed it from this phone: the second Delete finds no link here, and still may not go on.
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        relaySays(STILL_THERE)
        var asked = core.sent("/_connect plan 1 ").size
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove(confirmMs = 300))
        assertTrue(logs.any { it.contains("my_link_not_removed_earlier_relay_still_has_it") })
        assertEquals("never sent twice", 1, core.sent("/_delete_address 1").size)
        assertEquals("asked first, then once more after the wait", asked + 2, core.sent("/_connect plan 1 ").size)

        // Once our relay says it is gone, Delete goes on and forgets it: asked at once, no wait first.
        relaySays(AUTH)
        asked = core.sent("/_connect plan 1 ").size
        val started = System.nanoTime()
        assertEquals(MyLinkRemoval.DELETED, remove(confirmMs = 5_000))
        assertTrue("no wait before the first question", System.nanoTime() - started < 4_000_000_000L)
        assertEquals(asked + 1, core.sent("/_connect plan 1 ").size)
        assertFalse(pendingFile.exists())
        assertEquals(1, core.sent("/_delete_address 1").size)
    }

    @Test
    fun aRememberedLinkIsOnlyAskedAboutWhenOurRelayAnswers() {
        pendingFile.parentFile!!.mkdirs()
        pendingFile.writeText(MyLinkSamples.SHORT_ADDRESS)
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        relayFails()
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue(core.sent("/_connect plan").isEmpty())
        assertTrue(pendingFile.isFile)
    }

    @Test
    fun aRefusedDeleteIsSentAgainNotWaitedOnForever() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        core.exact("/_delete_address 1", storeError("userNotFound"))
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue(logs.any { it.contains("my_link_not_removed_delete_refused") })
        assertTrue(pendingFile.isFile)

        // Still here, so the next try deletes it again instead of waiting for the relay to drop a link nobody deleted.
        deleteAnswers(QUEUE_DELETED)
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.DELETED, remove())
        assertEquals(2, core.sent("/_delete_address 1").size)
        assertEquals("asked once, after the second delete", 1, core.sent("/_connect plan 1 ").size)
        assertFalse(pendingFile.exists())
    }

    @Test
    fun aMemoryThatCannotBeReadStopsDelete() {
        pendingFile.mkdirs()   // a folder where the file should be: unreadable
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        relayAnswers()
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, remove())
        assertTrue(logs.any { it.contains("my_link_not_removed_earlier_unreadable") })
    }

    @Test
    fun aDeleteThatIsProvenLeavesNothingRemembered() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.DELETED, remove())
        assertFalse(pendingFile.exists())
    }

    // ---- the whole Delete: stopped, or "Delete anyway" (linkMayStay) ----

    private fun deleteProfile(linkMayStay: Boolean): Answer<Unit> {
        val a = Answer<Unit>()
        h.engine.deleteSecured(linkMayStay, a)
        h.waitFor("the delete's answer", 10_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    private fun goOffline() {
        h.engine.onNetworkReport(NetInfo.NONE)
        h.awaitIdle()
        assertFalse(h.engine.isOnline())
    }

    private fun assertNoRelayContacted() {
        assertTrue(core.sent("/_server test").isEmpty())
        assertTrue(core.sent("/_delete_address").isEmpty())
        assertTrue(core.sent("/_connect plan").isEmpty())
    }

    @Test
    fun offlineWithALinkTheDeleteStopsWithNothingDeleted() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        goOffline()
        val error = deleteProfile(linkMayStay = false).error()
        assertEquals(ErrorMapper.linkNotConfirmed(), error)
        assertEquals(app.encrogram.core.api.EngineState.RUNNING, h.engine.state())
        assertTrue(core.sent(Commands.STOP_CHAT).isEmpty())
        assertNoRelayContacted()
    }

    @Test
    fun deleteAnywayWithTheNetworkOffWipesThePhoneAndSaysTheLinkMayStay() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        goOffline()
        val error = deleteProfile(linkMayStay = true).error()
        assertEquals(ErrorMapper.MY_LINK_STAYED, error.message)
        assertEquals(app.encrogram.core.api.SecuredError.Kind.ENGINE, error.kind)
        assertEquals("the phone is wiped", app.encrogram.core.api.EngineState.NEEDS_PROFILE, h.engine.state())
        assertNoRelayContacted()
        assertFalse(pendingFile.exists())
    }

    @Test
    fun deleteAnywayStillDeletesALinkItCanProve() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(AUTH)
        deleteProfile(linkMayStay = true).value()
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertEquals(app.encrogram.core.api.EngineState.NEEDS_PROFILE, h.engine.state())
    }

    private companion object {
        private const val QUEUE = """"agentConnId":"YWJj","server":"smp://fp@encrogram.nytmanager.com:5223","agentQueueId":"cXVl""""
        const val QUEUE_DELETED = """{"result":{"type":"agentRcvQueuesDeleted","deletedRcvQueues":[{$QUEUE}]}}"""
        const val QUEUE_DELETE_ERROR =
            """{"result":{"type":"agentRcvQueuesDeleted","deletedRcvQueues":[{$QUEUE,"agentError_":{"type":"BROKER","brokerErr":{"type":"NETWORK"}}}]}}"""

        /** Our relay has no queue for the link (as on the emulator after a delete). */
        const val AUTH = """{"error":{"type":"errorAgent","agentError":{"type":"SMP","serverAddress":"smp://fp@encrogram.nytmanager.com:5223","smpErr":{"type":"AUTH"}}}}"""
        const val NETWORK_ERROR = """{"error":{"type":"errorAgent","agentError":{"type":"BROKER","brokerAddress":"smp://fp@encrogram.nytmanager.com:5223","brokerErr":{"type":"NETWORK"}}}}"""
        val STILL_THERE = """{"result":{"type":"connectionPlan","user":${FakeCore.USER},
            "connLink":{"connFullLink":"${MyLinkSamples.FULL_ADDRESS}","connShortLink":"${MyLinkSamples.SHORT_ADDRESS}"},
            "connectionPlan":{"type":"contactAddress","contactAddressPlan":{"type":"ok"}}}}"""
    }
}
