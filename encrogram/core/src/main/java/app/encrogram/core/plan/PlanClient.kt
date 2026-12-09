package app.encrogram.core.plan

import app.encrogram.core.api.GuestPass
import app.encrogram.core.api.GuestPasses
import app.encrogram.core.api.PlanCodes
import app.encrogram.core.backup.BackupClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/**
 * The three calls to our activation server (docs/plan-protocol.md §4-7) through a [PlanHost]: builds each request body
 * and reads each answer into a sealed [Answer]. Pure apart from the host call; the parsers are companion functions so
 * every branch is tested without a host.
 *
 * Answers:
 * - `200`: the call's own answer, read strictly ([PlanJson]); one that doesn't read is [Answer.NoAnswer] with
 *   [Why.BAD_ANSWER]. A grant answer's content is checked later by [GrantVerifier], not here.
 * - A 4xx whose body is `{"error": "<code>"}` with a code of §5 or §6: [Answer.Refused] with that [ServerError].
 *   `slow_down` (429) is [Why.BUSY]. The code decides, not the status: 403, 409 and 410 each carry several codes.
 * - Anything else is "no answer" (§5), never a refusal: a 4xx with no usable code (a proxy's HTML page, an empty body,
 *   a code this version doesn't know), any 3xx (redirects are never followed) or 5xx (503 and 429 are [Why.BUSY]),
 *   a body over [MAX_ANSWER_BYTES], no answer at all. So an answer that locks or removes a plan only ever comes from our
 *   server's own JSON.
 */
internal class PlanClient(private val host: PlanHost) {

    /** Why there was no usable answer. Fixed words for logs. */
    enum class Why { NETWORK, BUSY, SERVER, TOO_LARGE, BAD_ANSWER }

    sealed class Answer<out T> {
        class Ok<out T>(val value: T) : Answer<T>() {
            override fun toString() = "PlanClient.Answer.Ok"
        }

        data class Refused(val error: ServerError) : Answer<Nothing>()

        /** [status]: the HTTP status when there was one (safe to log and show), else 0. */
        data class NoAnswer(val why: Why, val status: Int = 0) : Answer<Nothing>()
    }

    /** `POST activate` (§4): first activation and every refresh. */
    fun activate(code: String, device: ByteArray): Answer<SignedGrant> =
        call(PlanPath.ACTIVATE, activateBody(code, device)) { status, body -> grantAnswer(status, body) }

    /** `POST passes` (§6), `list` or `create`. */
    fun passes(code: String, device: ByteArray, create: Boolean): Answer<GuestPasses> =
        call(PlanPath.PASSES, passesBody(code, device, create)) { status, body -> passesAnswer(status, body) }

    /** `POST release` (§7). */
    fun release(code: String, device: ByteArray): Answer<Unit> =
        call(PlanPath.RELEASE, releaseBody(code, device)) { status, body -> releaseAnswer(status, body) }

    private fun <T> call(path: PlanPath, body: ByteArray, parse: (Int, ByteArray?) -> Answer<T>): Answer<T> = try {
        host.post(path, body) { status, declared, stream -> answer(status, declared, stream, parse) }
    } catch (e: Exception) {
        // No answer, or one that broke while being read. The exception may name the address: dropped, never logged.
        Answer.NoAnswer(Why.NETWORK)
    }

    override fun toString() = "PlanClient"

    companion object {
        /** §1: the request body is at most 2 KB (ours are about 120 bytes)... */
        const val MAX_REQUEST_BYTES = 2 * 1024

        /** ...and the answer at most 16 KB. */
        const val MAX_ANSWER_BYTES = 16 * 1024

        /** The plan address: the same rules as the backup address ([BackupClient.validBase]): `https://<host>[:port]/<path>/`. */
        fun validBase(base: String?): Boolean = base != null && BackupClient.validBase(base)

        // ---- requests ----

        fun activateBody(code: String, device: ByteArray): ByteArray = base(code, device).toBytes()

        fun passesBody(code: String, device: ByteArray, create: Boolean): ByteArray =
            base(code, device).put("action", if (create) "create" else "list").toBytes()

        fun releaseBody(code: String, device: ByteArray): ByteArray = base(code, device).toBytes()

        /** `{"v": 1, "code": …, "device": <43 characters of base64url>}`: all the server ever learns from the app. */
        private fun base(code: String, device: ByteArray): JSONObject =
            JSONObject().put("v", PROTOCOL).put("code", code).put("device", PlanJson.url(device))

        private fun JSONObject.toBytes(): ByteArray = toString().toByteArray(Charsets.UTF_8)

        private const val PROTOCOL = 1

        // ---- answers ----

        /** Reads at most [MAX_ANSWER_BYTES] + 1 bytes of [body], then hands status and bytes to [parse]. */
        fun <T> answer(status: Int, declaredLength: Long, body: InputStream?, parse: (Int, ByteArray?) -> Answer<T>): Answer<T> {
            if (declaredLength > MAX_ANSWER_BYTES) return Answer.NoAnswer(Why.TOO_LARGE, status)
            val bytes = if (body == null) null else (BackupClient.readCapped(body, MAX_ANSWER_BYTES) ?: return Answer.NoAnswer(Why.TOO_LARGE, status))
            return parse(status, bytes)
        }

        /** §4: `{"grant", "sig", "kid", "smp", "xftp"}`; the first three non-empty strings. */
        fun grantAnswer(status: Int, body: ByteArray?): Answer<SignedGrant> {
            if (status != 200) return errorAnswer(status, body)
            val o = body?.let { PlanJson.strictObject(it) } ?: return Answer.NoAnswer(Why.BAD_ANSWER, status)
            val grant = (o.opt("grant") as? String)?.takeIf { it.isNotEmpty() } ?: return Answer.NoAnswer(Why.BAD_ANSWER, status)
            val sig = (o.opt("sig") as? String)?.takeIf { it.isNotEmpty() } ?: return Answer.NoAnswer(Why.BAD_ANSWER, status)
            val kid = (o.opt("kid") as? String)?.takeIf { it.isNotEmpty() } ?: return Answer.NoAnswer(Why.BAD_ANSWER, status)
            return Answer.Ok(SignedGrant(grant, sig, kid, o.opt("smp"), o.opt("xftp")))
        }

        /**
         * §6: `{"passes": [...], "left", "per", "guestDays"}`, newest first. A pass's `code` is read only while it is
         * `unused`, and must then be a code in its exact form; a pass in a state this version doesn't know is left out.
         */
        fun passesAnswer(status: Int, body: ByteArray?): Answer<GuestPasses> {
            if (status != 200) return errorAnswer(status, body)
            val bad = Answer.NoAnswer(Why.BAD_ANSWER, status)
            val o = body?.let { PlanJson.strictObject(it) } ?: return bad
            val array = o.opt("passes") as? JSONArray ?: return bad
            val passes = ArrayList<GuestPass>(array.length())
            for (i in 0 until array.length()) {
                val p = array.opt(i) as? JSONObject ?: return bad
                val exp = PlanJson.long(p.opt("exp"))?.takeIf { it >= 0 } ?: return bad
                val state = when (p.opt("state")) {
                    "unused" -> GuestPass.State.UNUSED
                    "used" -> GuestPass.State.USED
                    "ended" -> GuestPass.State.ENDED
                    else -> null
                } ?: continue
                val code = if (state == GuestPass.State.UNUSED) {
                    (p.opt("code") as? String)?.takeIf { PlanCodes.normalize(it) == it } ?: return bad
                } else {
                    null
                }
                passes.add(GuestPass(code, state, exp))
            }
            val left = PlanJson.int(o.opt("left"))?.takeIf { it >= 0 } ?: return bad
            val per = PlanJson.int(o.opt("per"))?.takeIf { it >= 0 } ?: return bad
            val guestDays = PlanJson.int(o.opt("guestDays"))?.takeIf { it >= 0 } ?: return bad
            return Answer.Ok(GuestPasses(passes, left, per, guestDays))
        }

        /** §7: `{"ok": true}`. */
        fun releaseAnswer(status: Int, body: ByteArray?): Answer<Unit> {
            if (status != 200) return errorAnswer(status, body)
            val o = body?.let { PlanJson.strictObject(it) } ?: return Answer.NoAnswer(Why.BAD_ANSWER, status)
            return if (o.opt("ok") == true) Answer.Ok(Unit) else Answer.NoAnswer(Why.BAD_ANSWER, status)
        }

        /** Any status but 200 (see the class comment): a refusal only from a 4xx with one of our codes. */
        fun errorAnswer(status: Int, body: ByteArray?): Answer<Nothing> {
            if (status in 400..499) {
                val code = body?.let { PlanJson.strictObject(it) }?.opt("error") as? String
                if (code == SLOW_DOWN || code == BUSY) return Answer.NoAnswer(Why.BUSY, status)
                ServerError.of(code)?.let { return Answer.Refused(it) }
            }
            return Answer.NoAnswer(if (status == 429 || status == 503) Why.BUSY else Why.SERVER, status)
        }

        private const val SLOW_DOWN = "slow_down"
        private const val BUSY = "busy"
    }
}

/** The error codes of protocol §5 and §6 the app acts on ([PlanAnswers.refused]). `slow_down` and `busy` are "no answer". */
internal enum class ServerError(val wire: String) {
    BAD_REQUEST("bad_request"),
    UNKNOWN_CODE("unknown_code"),
    REVOKED("revoked"),
    UNKNOWN_DEVICE("unknown_device"),
    DEVICE_LIMIT("device_limit"),
    ENDED("ended"),
    PASS_UNUSED_TOO_LONG("pass_unused_too_long"),
    NOT_ALLOWED("not_allowed"),
    NO_PASSES_LEFT("no_passes_left"),
    ;

    companion object {
        fun of(wire: String?): ServerError? = if (wire == null) null else entries.firstOrNull { it.wire == wire }
    }
}
