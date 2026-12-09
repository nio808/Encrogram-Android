package app.encrogram.core.plan

import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/**
 * The strict JSON reading the plan module shares (docs/plan-protocol.md): the server's answers, the grant inside them,
 * and our own stored record all go through these few rules, so a value is never coerced from another type.
 *
 * - Text is strict UTF-8 (a small copy of `NamesClient.parse`'s decoder): bytes that aren't UTF-8 are refused, never
 *   decoded with replacement characters.
 * - Numbers are whole numbers only: `Int` or `Long` from `opt()`. Android's org.json and the real one (used by the JVM
 *   tests) agree on those two for whole numbers; a fraction, an exponent or a number too large for a Long is refused.
 *   Never `optLong`/`optString`, which turn strings into numbers and numbers into strings.
 * - JSON `null` and a missing key are the same ([isNull]).
 * - Binary values are base64url without padding ([url], [fromUrl]), with `java.util.Base64` (android.util.Base64 is a
 *   stub that answers null in JVM tests).
 */
internal object PlanJson {

    /** A JSON object from strict UTF-8 [bytes], or null when it isn't one. */
    fun strictObject(bytes: ByteArray): JSONObject? = try {
        val text = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        JSONObject(text)
    } catch (e: Exception) {
        null
    }

    /** A whole number as read by `opt()`, or null for anything else. */
    fun long(v: Any?): Long? = when (v) {
        is Int -> v.toLong()
        is Long -> v
        else -> null
    }

    /** A whole number that fits an Int, or null. */
    fun int(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> if (v.toInt().toLong() == v) v.toInt() else null
        else -> null
    }

    /** JSON `null`, or the key is missing. */
    fun isNull(v: Any?): Boolean = v == null || v === JSONObject.NULL

    /** base64url without padding: the device token (43 characters for 32 bytes), the grant and its signature. */
    fun url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    /** The bytes of an unpadded base64url string; null for anything else (padding, '+', '/', other characters, not a string). */
    fun fromUrl(v: Any?): ByteArray? {
        val s = v as? String ?: return null
        if (s.isEmpty() || s.indexOf('=') >= 0) return null
        return try {
            Base64.getUrlDecoder().decode(s)
        } catch (e: IllegalArgumentException) {
            null
        }
    }
}
