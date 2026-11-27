package app.encrogram.core.internal

import app.encrogram.core.api.LinkCheck
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredInvite
import app.encrogram.core.api.SecuredListener
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.FakeCore.Companion.USER
import app.encrogram.core.internal.FakeCore.Companion.rcv
import app.encrogram.core.internal.FakeCore.Companion.result
import app.encrogram.core.internal.FakeCore.Companion.storeError
import app.encrogram.core.internal.MyLinkSamples.COMPACT_ADDRESS
import app.encrogram.core.internal.MyLinkSamples.FOREIGN_SHORT_ADDRESS
import app.encrogram.core.internal.MyLinkSamples.FULL_ADDRESS
import app.encrogram.core.internal.MyLinkSamples.HOSTILE_NAME
import app.encrogram.core.internal.MyLinkSamples.SHORT_ADDRESS
import app.encrogram.core.internal.MyLinkSamples.chats
import app.encrogram.core.internal.MyLinkSamples.legacyRequestRow
import app.encrogram.core.internal.MyLinkSamples.requestContact
import app.encrogram.core.internal.MyLinkSamples.row
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * P14b through the engine on the fake core (A11 harness): the personal link made, shown and deleted on the network
 * thread and only ever on our relay; never accepting on its own; requests read with the chat list (never as chats),
 * accepted and rejected; and someone else's personal link through [SimplexSecuredEngine.connect].
 */
class MyLinkEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private val core get() = h.core
    private val logs = CopyOnWriteArrayList<String>()

    /** Counts onContactRequestsChanged, with the thread each came on, and the requests announced as new (D12). */
    private class Requests : SecuredListener {
        val changes = AtomicInteger()
        val threads = CopyOnWriteArrayList<String>()
        val announced = CopyOnWriteArrayList<Long>()
        override fun onContactRequestsChanged() {
            threads.add(Thread.currentThread().name)
            changes.incrementAndGet()
        }
        override fun onContactRequestReceived(requestId: Long) {
            threads.add(Thread.currentThread().name)
            announced.add(requestId)
        }
    }

    private val requests = Requests()

    private val bob = row(Samples.contact(5, "Bob", "ready"))

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { logs.add(it) }
        h = EngineHarness(tmp.newFolder("nobackup"))
    }

    @After
    fun tearDown() {
        SecuredLog.testSink = null
        h.close()
    }

    private fun start() {
        h.engine.addListener(requests)
        h.startRunning()
    }

    private fun <T> answer(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        h.awaitIdle()
        return a
    }

    private fun threads(prefix: String) = core.sent(prefix).map { it.thread }.toSet()

    // ---- the personal link -----------------------------------------------------------------------------------------------

    @Test
    fun noLinkYetIsNull() {
        start()
        core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        val a = answer<SecuredInvite?> { h.engine.myLink(it) }
        assertNull(a.value())
        // The start's own look (engine thread) came first; myLink's runs on the network thread, in order with a create.
        assertEquals("test-net", core.sent("/_show_address 1").last().thread)
        assertEquals(listOf("test-main"), a.threads)
    }

    @Test
    fun aNewLinkIsMadeOnOurRelayAndHandedOutShort() {
        start()
        core.exact("/_address 1", MyLinkSamples.created())
        val a = answer<SecuredInvite> { h.engine.createMyLink(it) }
        assertEquals(COMPACT_ADDRESS, a.value().link)
        assertEquals(LinkCheck.Approved, h.engine.checkLink(a.value().link))
        assertEquals(setOf("test-net"), threads("/_address 1"))
        assertTrue("never an automatic setting", core.sent("/_address_settings").isEmpty())

        // The same link again from myLink.
        core.exact("/_show_address 1", MyLinkSamples.shown())
        val shown = answer<SecuredInvite?> { h.engine.myLink(it) }
        assertEquals(COMPACT_ADDRESS, shown.value()!!.link)
    }

    @Test
    fun aSecondLinkIsNotAllowed() {
        start()
        core.exact("/_address 1", storeError("duplicateContactLink"))
        val a = answer<SecuredInvite> { h.engine.createMyLink(it) }
        assertEquals(Kind.NOT_ALLOWED, a.error().kind)
        assertEquals(ErrorMapper.MY_LINK_EXISTS, a.error().message)
        assertTrue(core.sent("/_delete_address").isEmpty())
    }

    @Test
    fun aLinkMadeElsewhereIsDeletedAndNeverHandedOut() {
        start()
        core.exact("/_address 1", MyLinkSamples.created(short = FOREIGN_SHORT_ADDRESS))
        core.exact("/_delete_address 1", result("userContactLinkDeleted"))
        val a = answer<SecuredInvite> { h.engine.createMyLink(it) }
        assertEquals(Kind.UNAPPROVED_RELAY, a.error().kind)
        assertEquals(ErrorMapper.MY_LINK_ELSEWHERE, a.error().message)
        assertEquals(listOf("test-net"), core.sent("/_delete_address 1").map { it.thread })
        assertFalse("no link in the error", a.error().message.contains("simplex.im"))

        // A full link on another relay is refused the same way.
        val other = FULL_ADDRESS.replace("encrogram.nytmanager.com", "smp4.simplex.im")
        core.exact("/_address 1", MyLinkSamples.created(full = other))
        val b = answer<SecuredInvite> { h.engine.createMyLink(it) }
        assertEquals(Kind.UNAPPROVED_RELAY, b.error().kind)
        assertEquals(2, core.sent("/_delete_address 1").size)
    }

    @Test
    fun aStoredLinkElsewhereIsNotShownNorDeleted() {
        start()
        core.exact("/_show_address 1", MyLinkSamples.shown(short = FOREIGN_SHORT_ADDRESS))
        val a = answer<SecuredInvite?> { h.engine.myLink(it) }
        assertEquals(Kind.UNAPPROVED_RELAY, a.error().kind)
        assertEquals(ErrorMapper.MY_LINK_NOT_OURS, a.error().message)
        assertTrue(core.sent("/_delete_address").isEmpty())
    }

    @Test
    fun deleteStopsTheLinkAndNoLinkIsFine() {
        start()
        core.exact("/_delete_address 1", result("userContactLinkDeleted"))
        val reloads = core.sent("/_get chats 1").size
        answer<Unit> { h.engine.deleteMyLink(it) }.value()
        assertEquals(setOf("test-net"), threads("/_delete_address 1"))
        assertTrue("the list is read again", core.sent("/_get chats 1").size > reloads)

        core.exact("/_delete_address 1", storeError("userContactLinkNotFound"))
        answer<Unit> { h.engine.deleteMyLink(it) }.value()
    }

    // ---- never accepted automatically -------------------------------------------------------------------------------

    @Test
    fun aLinkSetToAcceptOnItsOwnIsSwitchedBackBeforeItIsShown() {
        start()
        core.exact("/_show_address 1", MyLinkSamples.shown(settings = """{"businessAddress":false,"autoAccept":{"acceptIncognito":false},"chatLayout":"x"}"""))
        core.prefix("/_address_settings 1 ", MyLinkSamples.shown(settings = """{"businessAddress":false,"chatLayout":"x"}""", type = "userContactLinkUpdated"))
        val a = answer<SecuredInvite?> { h.engine.myLink(it) }
        assertEquals(COMPACT_ADDRESS, a.value()!!.link)
        val sent = core.sent("/_address_settings 1 ").single()
        assertEquals("test-net", sent.thread)
        val settings = JSONObject(sent.cmd.removePrefix("/_address_settings 1 "))
        assertFalse(settings.has("autoAccept"))
        assertEquals(false, settings.get("businessAddress"))
        assertEquals("x", settings.getString("chatLayout"))
    }

    @Test
    fun aLinkThatStaysAutomaticIsNeverShown() {
        start()
        val auto = """{"businessAddress":true}"""
        core.exact("/_show_address 1", MyLinkSamples.shown(settings = auto))
        core.prefix("/_address_settings 1 ", MyLinkSamples.shown(settings = auto, type = "userContactLinkUpdated"))
        val a = answer<SecuredInvite?> { h.engine.myLink(it) }
        assertEquals(ErrorMapper.MY_LINK_AUTO_ACCEPT, a.error().message)

        // Offline: the relay's error, still no link.
        core.prefix("/_address_settings 1 ", Samples.AGENT_BROKER_TIMEOUT)
        val b = answer<SecuredInvite?> { h.engine.myLink(it) }
        assertEquals(Kind.NETWORK, b.error().kind)
    }

    @Test
    fun anAutomaticLinkIsSwitchedBackAtStart() {
        core.exact("/_show_address 1", MyLinkSamples.shown(settings = """{"businessAddress":false,"autoAccept":{"acceptIncognito":false}}"""))
        core.prefix("/_address_settings 1 ", MyLinkSamples.shown(type = "userContactLinkUpdated"))
        start()
        val sent = core.sent("/_address_settings 1 ").single()
        assertEquals("test-net", sent.thread)
        assertFalse(JSONObject(sent.cmd.removePrefix("/_address_settings 1 ")).has("autoAccept"))
    }

    @Test
    fun aStartWithAManualLinkChangesNothing() {
        core.exact("/_show_address 1", MyLinkSamples.shown())
        start()
        assertEquals(listOf("test-engine"), core.sent("/_show_address 1").map { it.thread })
        assertTrue(core.sent("/_address_settings").isEmpty())
        assertTrue("a request is never accepted by the engine on its own", core.sent("/_accept").isEmpty())
    }

    // ---- requests ---------------------------------------------------------------------------------------------------------

    @Test
    fun requestsAreReadWithTheListAndNeverShownAsChats() {
        core.chats = chats(bob, row(requestContact(9, 7, HOSTILE_NAME, createdAt = "2026-11-21T10:00:00Z")), legacyRequestRow(8, "Carol"))
        start()
        assertEquals(listOf(5L), h.engine.chats().map { it.chatId })
        assertEquals(listOf(7L, 8L), h.engine.contactRequests().map { it.requestId })
        assertEquals(InputRules.mkValidName(HOSTILE_NAME), h.engine.contactRequests()[0].displayName)
        assertTrue("told at start", requests.changes.get() >= 1)
        assertEquals(setOf("test-main"), requests.threads.toSet())
        assertTrue("names never reach a log line", logs.none { it.contains("Zelda") || it.contains("Carol") })
    }

    @Test
    fun aStartWithNoRequestsStillTellsTheScreens() {
        start()
        assertTrue(h.engine.contactRequests().isEmpty())
        assertEquals(1, requests.changes.get())
    }

    @Test
    fun aNewRequestArrives() {
        start()
        val before = requests.changes.get()
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        core.push(MyLinkSamples.received(9, 7, "Eve"))
        h.awaitIdle()
        assertEquals(listOf(7L), h.engine.contactRequests().map { it.requestId })
        assertEquals(listOf(5L), h.engine.chats().map { it.chatId })
        assertTrue(requests.changes.get() > before)
        assertTrue("never accepted on its own", core.sent("/_accept").isEmpty())
    }

    @Test
    fun aNewRequestIsAnnouncedOnceForTheNotification() {
        // D12: the background counts it in the one combined notification; a repeat with a new name is not news.
        start()
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        core.push(MyLinkSamples.received(9, 7, "Eve"))
        h.awaitIdle()
        assertEquals(listOf(7L), requests.announced)
        core.chats = chats(bob, row(requestContact(9, 7, "Eve Two")))
        core.push(MyLinkSamples.received(9, 7, "Eve Two"))
        h.awaitIdle()
        assertEquals(listOf(7L), requests.announced)
        assertEquals(setOf("test-main"), requests.threads.toSet())
        assertTrue("names never reach a log line", logs.none { it.contains("Eve") })

        // Rejected, then a new request (a new id) from someone: announced.
        core.prefix("/_reject ") {
            core.chats = chats(bob)
            result("contactRequestRejected")
        }
        answer<Unit> { h.engine.rejectRequest(7, it) }.value()
        core.chats = chats(bob, row(requestContact(10, 8, "Eve")))
        core.push(MyLinkSamples.received(10, 8, "Eve"))
        h.awaitIdle()
        assertEquals(listOf(7L, 8L), requests.announced)
    }

    @Test
    fun requestsWaitingAtStartAreNeverAnnounced() {
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        start()
        assertEquals(listOf(7L), h.engine.contactRequests().map { it.requestId })
        core.push(MyLinkSamples.received(9, 7, "Eve"))
        h.awaitIdle()
        assertTrue(requests.announced.isEmpty())
        // An event with no readable id announces nothing either.
        core.push("""{"result":{"type":"receivedContactRequest","user":$USER,"contactRequest":{}}}""")
        h.awaitIdle()
        assertTrue(requests.announced.isEmpty())
    }

    @Test
    fun aMessageSentWithARequestIsNotAReceivedMessage() {
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        start()
        core.push("""{"result":{"type":"newChatItems","user":$USER,"chatItems":[{"chatInfo":{"type":"direct","contact":${requestContact(9, 7, "Eve")}},"chatItem":${rcv(50)}}]}}""")
        h.awaitIdle()
        assertTrue(h.listener.received.isEmpty())
        assertEquals(listOf(5L), h.engine.chats().map { it.chatId })
    }

    @Test
    fun acceptingOpensTheNewChat() {
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        start()
        val after = chats(bob, row(requestContact(9, 7, "Eve", connStatus = "sndReady")))
        core.prefix("/_accept ") {
            core.chats = after
            MyLinkSamples.accepted(9)
        }
        val seen = CopyOnWriteArrayList<List<Long>>()
        val results = CopyOnWriteArrayList<SecuredResult<Long>>()
        val before = requests.changes.get()
        h.engine.acceptRequest(7, SecuredCallback { r ->
            // The UI opens the chat from here: it is already a row, and the request is gone.
            seen.add(h.engine.chats().map { it.chatId })
            seen.add(h.engine.contactRequests().map { it.requestId })
            results.add(r)
        })
        h.awaitIdle()
        assertEquals(9L, (results.single() as SecuredResult.Ok).value)
        assertEquals(listOf("/_accept incognito=off 7"), core.sent("/_accept").map { it.cmd })
        assertEquals(setOf("test-net"), threads("/_accept"))
        assertTrue(9L in seen[0])
        assertTrue(seen[1].isEmpty())
        assertTrue(requests.changes.get() > before)
    }

    @Test
    fun onlyAListedRequestCanBeAcceptedOrRejected() {
        start()
        val a = answer<Long> { h.engine.acceptRequest(7, it) }
        assertEquals(ErrorMapper.REQUEST_GONE, a.error().message)
        val r = answer<Unit> { h.engine.rejectRequest(7, it) }
        assertEquals(ErrorMapper.REQUEST_GONE, r.error().message)
        assertTrue(core.sent("/_accept").isEmpty())
        assertTrue(core.sent("/_reject").isEmpty())
    }

    @Test
    fun aRequestFromAForeignServerCantBeAccepted() {
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        start()
        core.prefix("/_accept ") {
            // The core keeps the new connection at `new`: still a request, so it can be rejected.
            core.chats = chats(bob, row(requestContact(9, 7, "Eve", connStatus = "new")))
            MyLinkSamples.PROXY_ERROR
        }
        val a = answer<Long> { h.engine.acceptRequest(7, it) }
        assertEquals(Kind.UNAPPROVED_RELAY, a.error().kind)
        assertEquals(ErrorMapper.REQUEST_FOREIGN, a.error().message)
        assertEquals(listOf(7L), h.engine.contactRequests().map { it.requestId })
        assertEquals(listOf(5L), h.engine.chats().map { it.chatId })
    }

    @Test
    fun rejectingIsQuietAndLocal() {
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")), legacyRequestRow(8, "Carol"))
        start()
        core.prefix("/_reject ") {
            core.chats = chats(bob, legacyRequestRow(8, "Carol"))
            result("contactRequestRejected")
        }
        val before = requests.changes.get()
        answer<Unit> { h.engine.rejectRequest(7, it) }.value()
        assertEquals(listOf("/_reject 7 notify=off"), core.sent("/_reject").map { it.cmd })
        assertEquals(setOf("test-engine"), threads("/_reject"))
        assertEquals(listOf(8L), h.engine.contactRequests().map { it.requestId })
        assertTrue(requests.changes.get() > before)
    }

    @Test
    fun stoppingEmptiesTheRequests() {
        core.chats = chats(bob, row(requestContact(9, 7, "Eve")))
        start()
        assertEquals(1, h.engine.contactRequests().size)
        val before = requests.changes.get()
        h.engine.stop()
        h.awaitIdle()
        assertTrue(h.engine.contactRequests().isEmpty())
        assertTrue(requests.changes.get() > before)
    }

    // ---- someone else's personal link ---------------------------------------------------------------------------------

    private fun addressPlan(plan: String) =
        """{"result":{"type":"connectionPlan","user":$USER,
            "connLink":${JSONObject().put("connFullLink", FULL_ADDRESS).put("connShortLink", SHORT_ADDRESS)},
            "connectionPlan":{"type":"contactAddress","contactAddressPlan":{"type":"$plan"}}}}"""

    @Test
    fun openingSomeonesPersonalLinkSendsARequest() {
        start()
        core.prefix("/_connect plan 1 ", addressPlan("ok"))
        core.prefix("/connect ", result("sentInvitation"))
        // The compact form, as our app hands it out: its relay's port and key come back before the core sees it.
        answer<Unit> { h.engine.connect(COMPACT_ADDRESS, it) }.value()
        assertEquals(listOf("/_connect plan 1 $SHORT_ADDRESS"), core.sent("/_connect plan").map { it.cmd })
        assertEquals(listOf("/connect $SHORT_ADDRESS"), core.sent("/connect ").map { it.cmd })
        assertEquals(setOf("test-net"), threads("/connect "))
    }

    @Test
    fun aPersonalLinkElsewhereIsRefusedBeforeTheCore() {
        start()
        val a = answer<Unit> { h.engine.connect(FOREIGN_SHORT_ADDRESS, it) }
        assertEquals(Kind.UNAPPROVED_RELAY, a.error().kind)
        assertTrue(core.sent("/_connect plan").isEmpty())

        // Its data naming a request on another relay is refused after the plan, before /connect.
        // (The full link's queue address is URL-encoded inside it: host%3Aport.)
        core.prefix("/_connect plan 1 ", addressPlan("ok").replace("encrogram.nytmanager.com%3A5223", "smp4.simplex.im%3A5223"))
        val b = answer<Unit> { h.engine.connect(COMPACT_ADDRESS, it) }
        assertEquals(Kind.UNAPPROVED_RELAY, b.error().kind)
        assertTrue(core.sent("/connect ").isEmpty())
    }

    @Test
    fun aRequestAlreadySentIsNotSentAgain() {
        start()
        core.prefix("/_connect plan 1 ", addressPlan("connectingConfirmReconnect"))
        val a = answer<Unit> { h.engine.connect(COMPACT_ADDRESS, it) }
        assertEquals(ErrorMapper.REQUEST_SENT, a.error().message)
        assertTrue(core.sent("/connect ").isEmpty())

        // Our own personal link: never a request to ourselves.
        core.prefix("/_connect plan 1 ", addressPlan("ownLink"))
        val own = answer<Unit> { h.engine.connect(COMPACT_ADDRESS, it) }
        assertEquals(Kind.OWN_LINK, own.error().kind)
        assertTrue(core.sent("/connect ").isEmpty())
    }
}
