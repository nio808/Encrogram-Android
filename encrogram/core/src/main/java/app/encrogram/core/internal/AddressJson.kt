package app.encrogram.core.internal

import app.encrogram.core.api.ContactRequest
import org.json.JSONObject

/**
 * The user's address (the personal link) as the core holds it: its links exactly as the core wrote them (the engine
 * checks them before handing one out) and its whole AddressSettings, for a read-modify-write. Never logged: the links
 * are invite links ([toString] leaves them out).
 */
internal class CoreAddress(val fullLink: String?, val shortLink: String?, val settings: JSONObject?) {
    override fun toString() = "CoreAddress(short=${shortLink != null})"
}

/**
 * The core's JSON for the personal link and contact requests (product v1, P14b), read for the engine. Pure. Shapes
 * from simplex-chat v7.1.4 (the shipped core):
 *  - `userContactLinkCreated {connLinkContact}` (Controller.hs:920) and `userContactLink` / `userContactLinkUpdated
 *    {contactLink: UserContactLink}` (Controller.hs:884-885). UserContactLink {userContactLinkId, connLinkContact,
 *    shortLinkDataSet, shortLinkLargeDataSet, addressSettings} and AddressSettings {businessAddress, autoAccept?,
 *    chatLayout?, autoReply?} (Store/Profiles.hs:505-538, defaultJSON: absent Maybe fields are left out).
 *    CreatedConnLink {connFullLink, connShortLink?} (simplexmq Agent/Protocol.hs:1684, :2395-2400).
 *  - A request: since short-link addresses, a request carrying an xContactId (every current app sends one) is stored
 *    with a Contact of its own that has `contactRequestId` set and no connection yet (Store/ContactRequest.hs:202-217),
 *    so the chat list shows it as a `direct` chat (Store/Messages.hs:830). Only an old request without an xContactId is
 *    a `contactRequest` chat {contactRequest: UserContactRequest} (Store/Messages.hs:1137-1182; Types.hs:392-410).
 *  - `acceptingContactRequest {contact}` (Controller.hs:922).
 */
internal object AddressJson {

    /**
     * `agentRcvQueuesDeleted {deletedRcvQueues: [{agentConnId, server, agentQueueId, agentError_?}]}` (Controller.hs:1019,
     * :1038-1043; sent from Subscriber.hs:122-123 when the agent finished deleting queues on their relays): true when
     * every queue in it went with no error. The agent sends nothing for a temporary error it will retry
     * (Agent.hs:2610-2617), so no event at all means "not yet". It doesn't say which address a queue was: the proof for a
     * link on our relay is the relay's own answer ([linkProbe]).
     */
    fun queuesDeletedCleanly(body: JSONObject): Boolean {
        val qs = body.optJSONArray("deletedRcvQueues") ?: return false
        if (qs.length() == 0) return false
        for (i in 0 until qs.length()) {
            val q = qs.optJSONObject(i) ?: return false
            if (q.has("agentError_")) return false
        }
        return true
    }

    /** What our relay said, asked about the personal link just deleted ([linkProbe]). */
    enum class LinkProbe {
        /** AUTH: the relay has no queue for the link any more. */
        GONE,
        /** The link's data still came back (a `contactAddress` plan): not deleted yet. */
        STILL_THERE,
        /** Anything else (no answer, another error): nothing is proven. */
        UNKNOWN,
    }

    /**
     * D8: the `/_connect plan` reply for our own short link after `/_delete_address`. That delete removes the address row
     * from this phone at once (Commands.hs APIDeleteMyAddress -> deleteUserAddress), so the plan finds nothing locally
     * (connectPlan's knownLinkPlans, Commands.hs:4395-4402) and reads the link's data from the relay itself
     * (getShortLinkConnReq -> the agent's getConnShortLink, simplexmq Agent.hs:1161-1164: LGET, no local copy). The
     * relay answers AUTH once the queue that holds the data is deleted (seen on the emulator: errorAgent SMP AUTH), the
     * data while it isn't. A full link's plan is answered from this phone's store and proves nothing: never asked.
     */
    fun linkProbe(reply: CoreReply): LinkProbe = when (reply) {
        is CoreReply.Error ->
            if (reply.error.type == "errorAgent" && reply.error.detail == "SMP" && reply.error.subDetail == "AUTH") LinkProbe.GONE
            else LinkProbe.UNKNOWN
        is CoreReply.Result ->
            if (reply.type == "connectionPlan" && CoreJson.connectionPlanTag(reply.body).startsWith("contactAddress.")) LinkProbe.STILL_THERE
            else LinkProbe.UNKNOWN
        CoreReply.Invalid -> LinkProbe.UNKNOWN
    }

    /** `userContactLinkCreated` body -> the new address (its settings are the core's defaults: nothing automatic). */
    fun created(body: JSONObject): CoreAddress? = links(body.optJSONObject("connLinkContact"), settings = null)

    /** `userContactLink` / `userContactLinkUpdated` body -> the address with its settings. */
    fun shown(body: JSONObject): CoreAddress? {
        val ucl = body.optJSONObject("contactLink") ?: return null
        return links(ucl.optJSONObject("connLinkContact"), ucl.optJSONObject("addressSettings"))
    }

    private fun links(l: JSONObject?, settings: JSONObject?): CoreAddress? {
        val full = l?.str("connFullLink")?.ifEmpty { null }
        val short = l?.str("connShortLink")?.ifEmpty { null }
        if (full == null && short == null) return null
        return CoreAddress(full, short, settings)
    }

    /**
     * Null when [settings] make the core wait for the user on every request. Otherwise the whole AddressSettings to
     * send with `/_address_settings` (the core replaces all of it, Commands.hs:2547-2558), every field kept but
     * `autoAccept` (removed: the core then stores auto_accept off) and `businessAddress` (false). Both accept on their
     * own: autoAccept accepts a request as it arrives (Subscriber.hs:1537-1550), and a business address accepts every
     * request whatever autoAccept says (Subscriber.hs:1551-1554). Missing settings can't be proven manual: corrected too.
     */
    fun manualSettings(settings: JSONObject?): JSONObject? {
        val auto = settings != null && settings.has("autoAccept") && !settings.isNull("autoAccept")
        val business = settings == null || settings.opt("businessAddress") != false
        if (!auto && !business) return null
        val fixed = settings?.deepCopy() ?: JSONObject()
        fixed.remove("autoAccept")
        fixed.put("businessAddress", false)
        return fixed
    }

    /** ConnStatus of a request contact's connection while it can still be accepted (the official app's nextAcceptContactRequest). */
    private val WAITING_CONN = setOf("new", "prepared")

    /**
     * A Contact that is a request still waiting for the user, not a chat: `contactRequestId` set, active, and no
     * connection yet (or one the accept left at `new`/`prepared`, which can be accepted again). After an accept the
     * contact keeps its contactRequestId (the request row goes only on reject, Commands.hs:1520) but its connection is
     * `sndReady` once the accept secured the sender's queue (APIAcceptContact, Commands.hs:1486-1492; every current app
     * supports that), so it becomes a chat. An accept left at `new` (an app too old to secure it) stays a request until
     * the connection completes.
     */
    fun isPendingRequest(contact: JSONObject?): Boolean {
        if (contact == null || !contact.has("contactRequestId") || contact.isNull("contactRequestId")) return false
        if (contact.optLong("contactRequestId", 0L) <= 0L) return false
        if ((CoreJson.tagOf(contact.opt("contactStatus")) ?: "active") != "active") return false
        val conn = contact.optJSONObject("activeConn") ?: return true
        return CoreJson.tagOf(conn.opt("connStatus")) in WAITING_CONN
    }

    /**
     * Every request waiting in an `apiChats` body, newest first (one per request id): request contacts
     * ([isPendingRequest]) and old `contactRequest` rows. The name and photo are the sender's, untrusted: the name goes
     * through the core's own name rules ([InputRules.mkValidName]: no control, format or prohibited characters, at most
     * 50), the photo through [Avatars.of] (anything oversized or not a real small image is no photo).
     */
    fun requests(body: JSONObject): List<ContactRequest> {
        val byId = LinkedHashMap<Long, ContactRequest>()
        body.optJSONArray("chats").forEachObject { chat ->
            val info = chat.optJSONObject("chatInfo")
            val found = when (CoreJson.tagOf(info)) {
                "direct" -> info?.optJSONObject("contact")?.takeIf { isPendingRequest(it) }
                    ?.let { request(it.optLong("contactRequestId"), it, it.optJSONObject("profile")) }
                "contactRequest" -> info?.optJSONObject("contactRequest")
                    ?.let { request(it.optLong("contactRequestId", 0L), it, it.optJSONObject("profile")) }
                else -> null
            }
            if (found != null) byId.putIfAbsent(found.requestId, found)
        }
        return byId.values.sortedWith(compareByDescending<ContactRequest> { it.receivedAtMs }.thenByDescending { it.requestId })
    }

    /**
     * `receivedContactRequest` body {user, contactRequest: UserContactRequest, chat_} (Controller.hs:945) -> its
     * contactRequestId, the id [requests] lists it by. Nothing else of it is read: the profile is the requester's.
     */
    fun receivedRequestId(body: JSONObject): Long? =
        body.optJSONObject("contactRequest")?.optLong("contactRequestId", 0L)?.takeIf { it > 0L }

    /** [row]: the Contact or UserContactRequest (both have localDisplayName and createdAt), [profile] its LocalProfile. */
    private fun request(id: Long, row: JSONObject, profile: JSONObject?): ContactRequest? {
        if (id <= 0L) return null
        val raw = profile?.str("displayName").orEmpty().ifEmpty { row.str("localDisplayName").orEmpty() }
        // createdAt: when the request first came, stable across restarts and repeats (a repeat updates the same request).
        val at = CoreJson.timeMs(row.str("createdAt")).takeIf { it > 0 } ?: CoreJson.timeMs(row.str("updatedAt"))
        return ContactRequest(id, InputRules.mkValidName(raw), at, Avatars.of(profile?.str("image")))
    }

    /** `acceptingContactRequest` body -> the new contact's id, which is its chat id. */
    fun acceptedContactId(body: JSONObject): Long? =
        body.optJSONObject("contact")?.optLong("contactId", 0L)?.takeIf { it > 0L }
}
