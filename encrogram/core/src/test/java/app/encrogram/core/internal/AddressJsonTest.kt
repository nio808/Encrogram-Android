package app.encrogram.core.internal

import app.encrogram.core.api.ContactRequest
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.internal.MyLinkSamples.HOSTILE_NAME
import app.encrogram.core.internal.MyLinkSamples.chats
import app.encrogram.core.internal.MyLinkSamples.legacyRequestRow
import app.encrogram.core.internal.MyLinkSamples.requestContact
import app.encrogram.core.internal.MyLinkSamples.row
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P14b, pure parts: the personal link's and requests' commands, the core's JSON for them (simplex-chat v7.1.4), the
 * "never accept automatically" settings, request rows kept out of the chat list, untrusted names and photos, and the
 * readable errors.
 */
class AddressJsonTest {

    @Before
    fun quiet() {
        SecuredLog.enabled = false
    }

    private fun body(raw: String) = (CoreJson.parseReply(raw) as CoreReply.Result).body

    // ---- commands (Commands.hs:6786-6787, :7017-7027) ------------------------------------------------------------------

    @Test
    fun onlyAuthFromTheRelayProvesADeletedLinkGone() {
        val probe = { raw: String -> AddressJson.linkProbe(CoreJson.parseReply(raw)) }
        val server = "\"serverAddress\":\"smp://fp@encrogram.nytmanager.com:5223\""
        assertEquals(AddressJson.LinkProbe.GONE, probe("""{"error":{"type":"errorAgent","agentError":{"type":"SMP",$server,"smpErr":{"type":"AUTH"}}}}"""))
        val plan = { tag: String, inner: String ->
            """{"result":{"type":"connectionPlan","user":${FakeCore.USER},"connLink":{},"connectionPlan":{"type":"$tag",$inner}}}"""
        }
        assertEquals(AddressJson.LinkProbe.STILL_THERE, probe(plan("contactAddress", "\"contactAddressPlan\":{\"type\":\"ok\"}")))
        assertEquals(AddressJson.LinkProbe.STILL_THERE, probe(plan("contactAddress", "\"contactAddressPlan\":{\"type\":\"ownLink\"}")))
        for (other in listOf(
            """{"error":{"type":"errorAgent","agentError":{"type":"SMP",$server,"smpErr":{"type":"QUOTA"}}}}""",
            """{"error":{"type":"errorAgent","agentError":{"type":"BROKER","brokerErr":{"type":"TIMEOUT"}}}}""",
            """{"error":{"type":"error","errorType":{"type":"invalidConnReq"}}}""",
            plan("invitationLink", "\"invitationLinkPlan\":{\"type\":\"ok\"}"),
            FakeCore.OK,
            "not json",
        )) assertEquals(other, AddressJson.LinkProbe.UNKNOWN, probe(other))
    }

    @Test
    fun queueDeletionIsCleanOnlyWithNoErrorAnywhere() {
        val q = """{"agentConnId":"YWJj","server":"smp://fp@encrogram.nytmanager.com:5223","agentQueueId":"cXVl"}"""
        val err = """{"agentConnId":"YWJj","server":"smp://fp@encrogram.nytmanager.com:5223","agentQueueId":"cXVl","agentError_":{"type":"BROKER","brokerErr":{"type":"NETWORK"}}}"""
        assertTrue(AddressJson.queuesDeletedCleanly(JSONObject("""{"deletedRcvQueues":[$q]}""")))
        assertFalse(AddressJson.queuesDeletedCleanly(JSONObject("""{"deletedRcvQueues":[$q,$err]}""")))
        assertFalse(AddressJson.queuesDeletedCleanly(JSONObject("""{"deletedRcvQueues":[]}""")))
        assertFalse(AddressJson.queuesDeletedCleanly(JSONObject("""{}""")))
        assertFalse(AddressJson.queuesDeletedCleanly(JSONObject("""{"deletedRcvQueues":[1]}""")))
    }

    @Test
    fun commandStrings() {
        assertEquals("/_address 1", Commands.createMyAddress(1))
        assertEquals("/_show_address 1", Commands.showMyAddress(1))
        assertEquals("/_delete_address 1", Commands.deleteMyAddress(1))
        assertEquals("""/_address_settings 1 {"businessAddress":false}""", Commands.setAddressSettings(1, JSONObject().put("businessAddress", false)))
        assertEquals("/_accept incognito=off 7", Commands.acceptContact(7))
        assertEquals("/_reject 7 notify=off", Commands.rejectContact(7))
        assertThrows(IllegalArgumentException::class.java) { Commands.acceptContact(0) }
        assertThrows(IllegalArgumentException::class.java) { Commands.rejectContact(-1) }
    }

    @Test
    fun addressSettingsStayAscii() {
        val s = JSONObject().put("businessAddress", false).put("autoReply", JSONObject().put("type", "text").put("text", "héllo 👋"))
        assertTrue(Commands.setAddressSettings(1, s).all { it.code in 0x20..0x7E })
    }

    // ---- the address ---------------------------------------------------------------------------------------------------

    @Test
    fun createdAndShownAddressesReadTheirLinks() {
        val created = AddressJson.created(body(MyLinkSamples.created()))!!
        assertEquals(MyLinkSamples.FULL_ADDRESS, created.fullLink)
        assertEquals(MyLinkSamples.SHORT_ADDRESS, created.shortLink)
        assertNull(created.settings)

        val shown = AddressJson.shown(body(MyLinkSamples.shown()))!!
        assertEquals(MyLinkSamples.SHORT_ADDRESS, shown.shortLink)
        assertEquals(false, shown.settings!!.get("businessAddress"))
        assertFalse("links never in toString", shown.toString().contains("nytmanager"))

        // No links at all: nothing to hand out.
        assertNull(AddressJson.created(JSONObject("""{"connLinkContact":{}}""")))
        assertNull(AddressJson.shown(JSONObject("""{"contactLink":{"addressSettings":{"businessAddress":false}}}""")))
    }

    @Test
    fun onlyManualSettingsAreLeftAlone() {
        assertNull(AddressJson.manualSettings(JSONObject("""{"businessAddress":false}""")))
        assertNull(AddressJson.manualSettings(JSONObject("""{"businessAddress":false,"autoAccept":null}""")))

        // Auto-accept on: removed, every other field kept.
        val auto = JSONObject("""{"businessAddress":false,"autoAccept":{"acceptIncognito":false},"chatLayout":"x","autoReply":{"type":"text","text":"hi"}}""")
        val fixed = AddressJson.manualSettings(auto)!!
        assertFalse(fixed.has("autoAccept"))
        assertEquals(false, fixed.get("businessAddress"))
        assertEquals("x", fixed.getString("chatLayout"))
        assertEquals("hi", fixed.getJSONObject("autoReply").getString("text"))
        assertTrue("the input is not changed", auto.has("autoAccept"))

        // A business address accepts every request whatever autoAccept says (Subscriber.hs:1551-1554).
        assertEquals(false, AddressJson.manualSettings(JSONObject("""{"businessAddress":true}"""))!!.get("businessAddress"))
        // Settings we can't read can't be proven manual.
        assertEquals("""{"businessAddress":false}""", AddressJson.manualSettings(null).toString())
        assertNotNull(AddressJson.manualSettings(JSONObject("""{"businessAddress":"no"}""")))
    }

    // ---- requests --------------------------------------------------------------------------------------------------------

    @Test
    fun aRequestContactIsARequestNotAChat() {
        assertTrue(AddressJson.isPendingRequest(JSONObject(requestContact(9, 7, "Eve"))))
        // Accepted: its connection is sndReady (Commands.hs:1486-1492); it keeps its contactRequestId.
        assertFalse(AddressJson.isPendingRequest(JSONObject(requestContact(9, 7, "Eve", connStatus = "sndReady"))))
        // An accept that stopped before the relay answered can be tried again (official app's nextAcceptContactRequest).
        assertTrue(AddressJson.isPendingRequest(JSONObject(requestContact(9, 7, "Eve", connStatus = "new"))))
        assertFalse(AddressJson.isPendingRequest(JSONObject(Samples.contact(5, "Bob", "ready"))))
        assertFalse(AddressJson.isPendingRequest(JSONObject(Samples.contact(5, "Bob", null))))
        assertFalse(AddressJson.isPendingRequest(JSONObject(requestContact(9, 7, "Eve")).put("contactStatus", "deleted")))
        assertFalse(AddressJson.isPendingRequest(null))

        // In the chat list: marked, never listed.
        val parsed = CoreJson.parseChats(body(chats(row(Samples.contact(5, "Bob", "ready")), row(requestContact(9, 7, "Eve")))))
        assertEquals(listOf(5L, 9L), parsed.map { it.contact.contactId })
        assertEquals(listOf(true, false), parsed.map { it.contact.listed })
        assertTrue(parsed[1].contact.pendingRequest)
    }

    @Test
    fun requestsComeFromBothShapesNewestFirst() {
        val list = AddressJson.requests(body(chats(
            row(Samples.contact(5, "Bob", "ready")),
            row(requestContact(9, 7, "Eve", createdAt = "2026-11-21T10:00:00Z")),
            row(requestContact(10, 6, "Accepted", connStatus = "sndReady")),
            legacyRequestRow(8, "Carol", createdAt = "2026-11-20T10:00:00Z", image = AvatarsTest.jpgUrl()),
            row(requestContact(11, 5, "Dan", createdAt = "2026-11-22T10:00:00Z")),
            // The same request twice (a repeat while loading): one row.
            row(requestContact(12, 5, "Dan again", createdAt = "2026-11-22T10:00:00Z")),
        )))
        assertEquals(listOf(5L, 7L, 8L), list.map { it.requestId })
        assertEquals(listOf("Dan", "Eve", "Carol"), list.map { it.displayName })
        assertEquals(java.time.Instant.parse("2026-11-21T10:00:00Z").toEpochMilli(), list[1].receivedAtMs)
        assertArrayEquals(AvatarsTest.JPEG, list[2].avatar!!.bytes())
        assertNull(list[0].avatar)
    }

    @Test
    fun aHostileNameAndAnOversizedPhotoAreCleaned() {
        val huge = AvatarsTest.jpgUrl(AvatarsTest.jpegWithSegment(0xFE, 12_000))
        assertTrue(huge.length > Avatars.MAX_DATA_URL_CHARS)
        val list = AddressJson.requests(body(chats(row(requestContact(9, 7, HOSTILE_NAME, image = huge)))))
        val r = list.single()
        assertEquals(InputRules.mkValidName(HOSTILE_NAME), r.displayName)
        assertTrue(r.displayName.isNotEmpty())
        assertTrue("one line, no controls", r.displayName.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() })
        assertFalse(r.displayName.contains('@'))
        assertTrue("at most 50", r.displayName.codePointCount(0, r.displayName.length) <= InputRules.MAX_NAME_CHARS)
        assertNull("too large: no photo", r.avatar)
        // A name the core accepts is kept as it is.
        assertEquals("Eve 🙂", AddressJson.requests(body(chats(row(requestContact(9, 7, "Eve 🙂"))))).single().displayName)
        // toString: ids only.
        assertEquals("ContactRequest(7)", r.toString())
        assertFalse(ContactRequest(7, "Eve", 1L).toString().contains("Eve"))
    }

    @Test
    fun aRequestsOwnItemsBelongToNoChat() {
        val item = """{"chatInfo":{"type":"direct","contact":${requestContact(9, 7, "Eve")}},"chatItem":${FakeCore.rcv(50)}}"""
        assertNull(CoreJson.parseAChatItem(JSONObject(item)))
        val accepted = """{"chatInfo":{"type":"direct","contact":${requestContact(9, 7, "Eve", connStatus = "sndReady")}},"chatItem":${FakeCore.rcv(50)}}"""
        assertEquals(9L, CoreJson.parseAChatItem(JSONObject(accepted))!!.chatId)
    }

    @Test
    fun acceptedContactId() {
        assertEquals(9L, AddressJson.acceptedContactId(body(MyLinkSamples.accepted(9))))
        assertNull(AddressJson.acceptedContactId(JSONObject("""{"contact":{"contactId":0}}""")))
        assertNull(AddressJson.acceptedContactId(JSONObject("{}")))
    }

    // ---- readable errors -------------------------------------------------------------------------------------------------

    private fun error(raw: String) = (CoreJson.parseReply(raw) as CoreReply.Error).error

    @Test
    fun errors() {
        val dup = ErrorMapper.fromMyLink(error(FakeCore.storeError("duplicateContactLink")))
        assertEquals(Kind.NOT_ALLOWED, dup.kind)
        assertEquals(ErrorMapper.MY_LINK_EXISTS, dup.message)
        assertEquals(Kind.NETWORK, ErrorMapper.fromMyLink(error(Samples.AGENT_BROKER_TIMEOUT)).kind)

        assertEquals(ErrorMapper.REQUEST_GONE, ErrorMapper.fromRequest(error(FakeCore.storeError("contactRequestNotFound"))).message)
        assertEquals(ErrorMapper.REQUEST_GONE, ErrorMapper.fromRequest(error(FakeCore.storeError("contactNotFound"))).message)
        val foreign = ErrorMapper.fromRequest(error(MyLinkSamples.PROXY_ERROR))
        assertEquals(Kind.UNAPPROVED_RELAY, foreign.kind)
        assertEquals(ErrorMapper.REQUEST_FOREIGN, foreign.message)
        assertFalse("never a server address", foreign.message.contains("simplex.im"))
        assertEquals(Kind.NETWORK, ErrorMapper.fromRequest(error(Samples.AGENT_BROKER_TIMEOUT)).kind)
    }

    @Test
    fun aRequestAlreadySentIsNotSentAgain() {
        val r = ErrorMapper.planRefusal("contactAddress.connectingConfirmReconnect")!!
        assertEquals(Kind.INVALID_LINK, r.kind)
        assertEquals(ErrorMapper.REQUEST_SENT, r.message)
        assertEquals(ErrorMapper.REQUEST_SENT, ErrorMapper.fromConnectionPlan("contactAddress.connectingConfirmReconnect").message)
        // Someone else's personal link itself still connects.
        assertNull(ErrorMapper.planRefusal("contactAddress.ok"))
    }
}

/** P14b shapes after simplex-chat v7.1.4 (Controller.hs:884-922, Types.hs:196-226 and :392-410, Store/Profiles.hs:505-538). */
internal object MyLinkSamples {

    private const val FP = "7fc79ge_ADax0g_Lwu6YYwI1hFH6KwOG0y11w1YVORg"
    const val KEY = "x7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"
    const val SHORT_ADDRESS = "https://encrogram.nytmanager.com/a#$KEY?p=5223&c=$FP"
    const val COMPACT_ADDRESS = "https://encrogram.nytmanager.com/a#$KEY"
    const val FOREIGN_SHORT_ADDRESS = "https://smp.simplex.im/a#$KEY"

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    val FULL_ADDRESS: String = "simplex:/contact#/?v=2-7&smp=" +
        enc("smp://$FP@encrogram.nytmanager.com:5223/a1a2a3a4#/?v=1-4&dh=${enc("MCowBQYDK2VuAyEA+abc=")}")

    /** Newlines, a right-to-left override, prohibited characters and far more than 50 characters. */
    val HOSTILE_NAME = "  Zelda\n\u202Eadmin@evil\u0000 " + "x".repeat(200)

    /** An agent PROXY error (a queue reached through a proxy): only its tags are ever kept. */
    const val PROXY_ERROR = """{"error":{"type":"errorAgent","agentError":{"type":"PROXY","proxyServer":"smp://a@encrogram.nytmanager.com",
        "relayServer":"smp://b@smp.simplex.im","proxyErr":{"type":"BROKER","brokerErr":{"type":"TIMEOUT"}}}}}"""

    private fun links(full: String?, short: String?) =
        JSONObject().apply { if (full != null) put("connFullLink", full); if (short != null) put("connShortLink", short) }.toString()

    fun created(full: String? = FULL_ADDRESS, short: String? = SHORT_ADDRESS) =
        """{"result":{"type":"userContactLinkCreated","user":${FakeCore.USER},"connLinkContact":${links(full, short)}}}"""

    fun shown(settings: String = """{"businessAddress":false}""", short: String? = SHORT_ADDRESS, type: String = "userContactLink") =
        """{"result":{"type":"$type","user":${FakeCore.USER},"contactLink":{"userContactLinkId":1,
           "connLinkContact":${links(FULL_ADDRESS, short)},"shortLinkDataSet":true,"shortLinkLargeDataSet":true,"addressSettings":$settings}}}"""

    fun accepted(contactId: Long) =
        """{"result":{"type":"acceptingContactRequest","user":${FakeCore.USER},"contact":${requestContact(contactId, 7, "Eve", connStatus = "sndReady")}}}"""

    /** A request contact (Store/ContactRequest.hs:202-217): contactRequestId set, no connection until accepted. */
    fun requestContact(
        contactId: Long,
        requestId: Long,
        name: String,
        connStatus: String? = null,
        createdAt: String = "2026-11-20T09:00:00Z",
        image: String? = null,
    ): String {
        val c = JSONObject(Samples.contact(contactId, "x", connStatus))
        c.getJSONObject("profile").put("displayName", name).apply { if (image != null) put("image", image) }
        c.put("localDisplayName", "req$requestId").put("contactRequestId", requestId)
            .put("contactRequest", JSONObject().put("contactRequestId", requestId).put("rejectionSupported", true))
            .put("createdAt", createdAt)
        return c.toString()
    }

    private const val STATS = """{"unreadCount":1,"unreadMentions":0,"reportsCount":0,"minUnreadItemId":0,"unreadChat":false}"""

    fun row(contact: String) = """{"chatInfo":{"type":"direct","contact":$contact},"chatItems":[],"chatStats":$STATS}"""

    /** An old request without an xContactId: a `contactRequest` chat (Store/Messages.hs:1137-1182). */
    fun legacyRequestRow(requestId: Long, name: String, createdAt: String = "2026-11-20T09:00:00Z", image: String? = null): String {
        val profile = JSONObject().put("profileId", requestId + 30).put("displayName", name).put("fullName", "").put("localAlias", "")
        if (image != null) profile.put("image", image)
        val req = JSONObject().put("contactRequestId", requestId).put("agentInvitationId", "aW52").put("userContactLinkId_", 1)
            .put("cReqChatVRange", JSONObject().put("minVersion", 1).put("maxVersion", 16)).put("localDisplayName", name.lowercase())
            .put("profileId", requestId + 30).put("profile", profile).put("createdAt", createdAt).put("updatedAt", "2026-11-25T09:00:00Z")
            .put("pqSupport", true).put("rejectionSupported", true)
        return """{"chatInfo":{"type":"contactRequest","contactRequest":$req},"chatItems":[],"chatStats":$STATS}"""
    }

    fun chats(vararg rows: String) = FakeCore.chatsReply(*rows)

    /** The event (Controller.hs:1009) with the request contact's chat as chat_. */
    fun received(contactId: Long, requestId: Long, name: String) =
        """{"result":{"type":"receivedContactRequest","user":${FakeCore.USER},
           "contactRequest":{"contactRequestId":$requestId,"localDisplayName":"req$requestId","profile":{"displayName":${JSONObject.quote(name)}}},
           "chat_":${row(requestContact(contactId, requestId, name))}}}"""
}
