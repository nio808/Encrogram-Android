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
 * "Delete Secured profile" step 0 through the engine on the fake core (review of 28 Nov 2026): the personal link is read
 * locally, goes only after our relay answers, and counts as gone only when our relay says it has no such link any more
 * (D8: AUTH to the plan check, asked after each queue deletion the core reports and once more at the end). A link on a
 * relay we don't run is never asked about: the core's report of a clean queue deletion stands as the proof.
 * Called from the test thread, as the backup worker calls it.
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
        assertEquals(MyLinkRemoval.FAILED, remove())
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
        assertEquals(MyLinkRemoval.FAILED, remove(confirmMs = 300))
        assertTrue("after the event, then once more at the end", core.sent("/_connect plan 1 ").size == 2)
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_still_has_it") })
    }

    @Test
    fun anErrorEventLeavesItToTheRelaysAnswer() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETE_ERROR)
        relaySays(STILL_THERE)
        assertEquals(MyLinkRemoval.FAILED, remove(confirmMs = 300))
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
        assertEquals(MyLinkRemoval.FAILED, remove())
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_unclear") })
    }

    @Test
    fun aLinkOnARelayWeDontRunIsNeverAskedAboutAndTheEventStands() {
        // Made on another relay, and set to accept anyone: myLink shows neither, but delete must still remove it.
        core.exact(
            "/_show_address 1",
            MyLinkSamples.shown(settings = """{"businessAddress":false,"autoAccept":{"acceptIncognito":false}}""", short = FOREIGN_SHORT_ADDRESS),
        )
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.DELETED, remove())
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertTrue("never a question to a relay we don't run", core.sent("/_connect plan").isEmpty())
    }

    @Test
    fun aLinkOnARelayWeDontRunNeedsACleanQueueDeletion() {
        core.exact("/_show_address 1", MyLinkSamples.shown(short = FOREIGN_SHORT_ADDRESS))
        relayAnswers()
        deleteAnswers(QUEUE_DELETE_ERROR)
        assertEquals(MyLinkRemoval.FAILED, remove())
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_not_confirmed") })
        core.exact("/_show_address 1", MyLinkSamples.shown(short = null))
        deleteAnswers(null)
        assertEquals("a link with no short form: the same", MyLinkRemoval.FAILED, remove(confirmMs = 300))
        assertTrue(core.sent("/_connect plan").isEmpty())
    }

    @Test
    fun aLinkThatCannotBeReadDeletesNothing() {
        core.exact("/_show_address 1", """{"error":{"type":"errorStore","storeError":{"type":"userNotFound"}}}""")
        relayAnswers()
        assertEquals(MyLinkRemoval.FAILED, remove())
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
        assertEquals(MyLinkRemoval.FAILED, remove(confirmMs = 300))
        assertTrue("remembered for the next try", pendingFile.isFile)
        assertTrue(logs.none { it.contains(MyLinkSamples.KEY) })

        // The core already removed it from this phone: the second Delete finds no link here, and still may not go on.
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        relaySays(STILL_THERE)
        assertEquals(MyLinkRemoval.FAILED, remove(confirmMs = 300))
        assertTrue(logs.any { it.contains("my_link_not_removed_earlier_relay_still_has_it") })
        assertEquals("never sent twice", 1, core.sent("/_delete_address 1").size)

        // Once our relay says it is gone, Delete goes on and forgets it.
        relaySays(AUTH)
        assertEquals(MyLinkRemoval.DELETED, remove())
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
        assertEquals(MyLinkRemoval.FAILED, remove())
        assertTrue(core.sent("/_connect plan").isEmpty())
        assertTrue(pendingFile.isFile)
    }

    @Test
    fun aRefusedDeleteIsSentAgainNotWaitedOnForever() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        core.exact("/_delete_address 1", storeError("userNotFound"))
        assertEquals(MyLinkRemoval.FAILED, remove())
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
        assertEquals(MyLinkRemoval.FAILED, remove())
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
