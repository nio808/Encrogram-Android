package app.encrogram.core.names

import app.encrogram.core.api.SecuredNames
import app.encrogram.core.backup.BackupClient
import app.encrogram.core.internal.ServerAddress
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/**
 * Reads one `@name` record from our names host ([NamesHost]): `GET <base><label>.<suffix>.json` (infra runbook 14.4).
 *
 * - 200: a JSON object, of which only two keys are read: `name` (the full name) and `simplexContact[0]` (a link). A body
 *   over [MAX_BODY_BYTES] is [Failure.TOO_LARGE]; anything that isn't such an object (not UTF-8, not JSON, a key missing
 *   or of another type, an empty array) is [Failure.BAD_RECORD].
 * - 404: [Result.NotFound]. 429: [Failure.BUSY]. Any other status, redirects included (none is followed): [Failure.SERVER].
 * - No answer: [Failure.NETWORK].
 *
 * It only reads the record. Whether it may be used (exactly that name, a contact link on our relay) is
 * [NameRules.check]'s decision, and [NameResolver] puts the two together.
 */
internal class NamesClient(private val host: NamesHost) {

    enum class Failure { NETWORK, BUSY, SERVER, TOO_LARGE, BAD_RECORD }

    /** A record as served: its `name` and `simplexContact[0]`, not yet checked. Public data, still never logged. */
    class Record(val name: String, val contact: String) {
        override fun toString() = "NamesClient.Record"
    }

    sealed class Result {
        class Found(val record: Record) : Result() {
            override fun toString() = "NamesClient.Result.Found"
        }

        object NotFound : Result()

        /** [code]: the HTTP status when there was one (safe to log and show), else 0. */
        data class Failed(val failure: Failure, val code: Int = 0) : Result()
    }

    /**
     * Blocking: the names thread only. [label] must already be a label ([SecuredNames.label]) and [suffix] a usable suffix
     * ([validSuffix]): the path is built from nothing else.
     */
    fun get(label: String, suffix: String): Result {
        val file = requireNotNull(fileName(label, suffix)) { "not a name" }
        return try {
            host.get(file) { code, declared, body -> answer(code, declared, body) }
        } catch (e: Exception) {
            // No answer (or a broken one). The exception may name the address: it is dropped, never logged.
            Result.Failed(Failure.NETWORK)
        }
    }

    override fun toString() = "NamesClient"

    companion object {
        /** A record is about 500 bytes and the host refuses more than 1 KB; this leaves room and still bounds a read. */
        const val MAX_BODY_BYTES = 16 * 1024

        /** The names address: the same rules as the backup address ([BackupClient.validBase]): `https://<host>[:port]/<path>/`. */
        fun validBase(base: String?): Boolean = base != null && BackupClient.validBase(base)

        /** A suffix that can go into the path: a lower-case DNS name ([ServerAddress.isValidHost]). */
        fun validSuffix(suffix: String?): Boolean =
            suffix != null && suffix == suffix.lowercase(Locale.ROOT) && ServerAddress.isValidHost(suffix)

        /** `<label>.<suffix>.json`, or null unless [label] is exactly a label and [suffix] usable. */
        fun fileName(label: String, suffix: String): String? {
            if (SecuredNames.label(label, null) != label || !validSuffix(suffix)) return null
            return "$label.$suffix.json"
        }

        /** The host's own check before it fetches: `<dns name>.json`, so no `/`, `..`, `%`, query or upper case gets through. */
        fun validFileName(fileName: String): Boolean =
            fileName.endsWith(".json") && ServerAddress.isValidHost(fileName.removeSuffix(".json"))

        /** The host's answer as a [Result]. Reads at most [MAX_BODY_BYTES] + 1 bytes of [body]. */
        fun answer(code: Int, declaredLength: Long, body: InputStream?): Result = when (code) {
            200 -> when {
                declaredLength > MAX_BODY_BYTES -> Result.Failed(Failure.TOO_LARGE, code)
                body == null -> Result.Failed(Failure.BAD_RECORD, code)
                else -> {
                    val bytes = BackupClient.readCapped(body, MAX_BODY_BYTES)
                    when (val record = bytes?.let { parse(it) }) {
                        null -> Result.Failed(if (bytes == null) Failure.TOO_LARGE else Failure.BAD_RECORD, code)
                        else -> Result.Found(record)
                    }
                }
            }
            404 -> Result.NotFound
            429 -> Result.Failed(Failure.BUSY, code)
            else -> Result.Failed(Failure.SERVER, code)
        }

        /** `name` and `simplexContact[0]` of a JSON object in strict UTF-8, or null when it isn't one. */
        fun parse(bytes: ByteArray): Record? = try {
            val text = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
            val o = JSONObject(text)
            val name = o.opt("name") as? String
            val contacts = o.opt("simplexContact") as? JSONArray
            val contact = contacts?.takeIf { it.length() > 0 }?.opt(0) as? String
            if (name.isNullOrEmpty() || contact.isNullOrEmpty()) null else Record(name, contact)
        } catch (e: Exception) {
            null
        }
    }
}
