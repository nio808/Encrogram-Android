package app.encrogram.core.internal

import app.encrogram.core.internal.FakeCore.Companion.result
import app.encrogram.core.internal.FakeCore.Companion.storeError
import app.encrogram.core.internal.MyLinkSamples.FOREIGN_SHORT_ADDRESS
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Delete Secured profile" step 0 through the engine on the fake core (review of 28 Nov 2026): the personal link is read
 * locally, goes only after our relay answers, and counts as gone only when the core says the relay deleted its queue.
 * Called from the test thread, as the backup worker calls it.
 */
class MyLinkDeleteEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private val core get() = h.core
    private val logs = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { logs.add(it) }
        h = EngineHarness(tmp.newFolder("nobackup"))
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
    fun theRelayConfirmingTheQueueIsGoneIsDeleted() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        assertEquals(MyLinkRemoval.DELETED, remove())
        assertEquals(1, core.sent("/_delete_address 1").size)
        assertTrue(core.indexOf("/_server test") < core.indexOf("/_delete_address"))
    }

    @Test
    fun anErrorFromTheRelayIsNotGone() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(QUEUE_DELETE_ERROR)
        assertEquals(MyLinkRemoval.FAILED, remove())
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_not_confirmed") })
    }

    @Test
    fun noWordFromTheRelayInTimeIsNotGone() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        relayAnswers()
        deleteAnswers(null)
        assertEquals(MyLinkRemoval.FAILED, remove(confirmMs = 300))
        assertTrue(logs.any { it.contains("my_link_not_removed_relay_not_confirmed") })
    }

    @Test
    fun aLinkMyLinkWouldNotShowStillGoes() {
        // Made on another relay, and set to accept anyone: myLink shows neither, but delete must still remove it.
        core.exact(
            "/_show_address 1",
            MyLinkSamples.shown(settings = """{"businessAddress":false,"autoAccept":{"acceptIncognito":false}}""", short = FOREIGN_SHORT_ADDRESS),
        )
        relayAnswers()
        deleteAnswers(QUEUE_DELETED)
        assertEquals(MyLinkRemoval.DELETED, remove())
        assertEquals(1, core.sent("/_delete_address 1").size)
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

    private companion object {
        private const val QUEUE = """"agentConnId":"YWJj","server":"smp://fp@encrogram.nytmanager.com:5223","agentQueueId":"cXVl""""
        const val QUEUE_DELETED = """{"result":{"type":"agentRcvQueuesDeleted","deletedRcvQueues":[{$QUEUE}]}}"""
        const val QUEUE_DELETE_ERROR =
            """{"result":{"type":"agentRcvQueuesDeleted","deletedRcvQueues":[{$QUEUE,"agentError_":{"type":"BROKER","brokerErr":{"type":"NETWORK"}}}]}}"""
    }
}
