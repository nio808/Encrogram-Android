package app.encrogram.core.plan

import app.encrogram.core.api.PlanKind
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.internal.RelayAddresses
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * Checks a grant from the activation server (docs/plan-protocol.md §4) against the public keys in this build
 * (`PlanConfig.keys`), with the platform's own crypto only: `KeyFactory("EC")` + `X509EncodedKeySpec` for the keys and
 * `Signature("SHA256withECDSA")` for the DER signature. No library.
 *
 * The checks run in the protocol's order and the first that fails refuses the whole answer:
 * 1. [kid] is a key this build knows, and the signature verifies over the decoded grant bytes;
 * 2. `v` is 1, `kind` is known, `device` matches this phone's token;
 *    (then the rest of the grant is read strictly: every known field present with its type; unknown fields, in the grant
 *    and in `limits`, are ignored so the server can add some later)
 * 3. `iat` is not later than `exp + graceMs`;
 * 4. `smp` is a non-empty string of ASCII letters and digits, `xftp` the same or null (they go inside
 *    `smp://fingerprint:password@host` addresses, so nothing else may get in).
 *
 * The result names the failed check ([Reason], a fixed word for logs), never the content. A key in the config that
 * isn't an X.509 P-256 public key is dropped, so a grant signed for it fails check 1 (fail closed); a config with no
 * key left at all is caught before this is built ([hasUsableKey]). Thread-safe.
 */
internal class GrantVerifier(keys: Map<String, String>) {

    enum class Reason { UNKNOWN_KID, BAD_ENCODING, BAD_SIGNATURE, BAD_GRANT, BAD_VERSION, BAD_KIND, WRONG_DEVICE, BAD_TIMES, BAD_PASSWORD }

    sealed class Result {
        /** Everything checked. [grantBytes] and [sig] are kept exactly as signed, for the stored record. */
        class Ok(
            val grant: Grant,
            val grantBytes: ByteArray,
            val sig: ByteArray,
            val kid: String,
            val smp: String,
            val xftp: String?,
        ) : Result() {
            override fun toString() = "GrantVerifier.Result.Ok"
        }

        data class Refused(val reason: Reason) : Result()
    }

    private val publicKeys: Map<String, PublicKey> = LinkedHashMap<String, PublicKey>().also { out ->
        for ((kid, b64) in keys) publicKey(b64)?.let { out[kid] = it }
    }

    /** The key ids that parsed: for tests and the start log (ids are not secret). */
    fun kids(): Set<String> = publicKeys.keys

    /** A `200` answer to `activate` for the phone whose token has [deviceTag] ([PlanRecord.deviceTag]). */
    fun verify(answer: SignedGrant, deviceTag: String): Result {
        if (!publicKeys.containsKey(answer.kid)) return Result.Refused(Reason.UNKNOWN_KID)
        val grantBytes = PlanJson.fromUrl(answer.grant) ?: return Result.Refused(Reason.BAD_ENCODING)
        val sig = PlanJson.fromUrl(answer.sig) ?: return Result.Refused(Reason.BAD_ENCODING)
        return verifyBytes(grantBytes, sig, answer.kid, deviceTag, answer.smp, answer.xftp)
    }

    /**
     * The same checks on decoded bytes: a fresh answer ([verify]) and a stored record ([PlanRecord.decode]) are judged by
     * this one function, so they can never disagree.
     */
    fun verifyBytes(grantBytes: ByteArray, sig: ByteArray, kid: String, deviceTag: String, smp: Any?, xftp: Any?): Result {
        // 1. A key this build knows, and a signature that verifies over exactly these bytes.
        val key = publicKeys[kid] ?: return Result.Refused(Reason.UNKNOWN_KID)
        if (!signatureOk(key, grantBytes, sig)) return Result.Refused(Reason.BAD_SIGNATURE)
        // 2. Version, kind, device.
        val o = PlanJson.strictObject(grantBytes) ?: return Result.Refused(Reason.BAD_GRANT)
        if (PlanJson.long(o.opt("v")) != VERSION) return Result.Refused(Reason.BAD_VERSION)
        val kind = when (o.opt("kind")) {
            "plan" -> PlanKind.PLAN
            "guest" -> PlanKind.GUEST
            else -> return Result.Refused(Reason.BAD_KIND)
        }
        val device = o.opt("device") as? String
        if (device == null || device != deviceTag) return Result.Refused(Reason.WRONG_DEVICE)
        val grant = grantOf(o, kind, device) ?: return Result.Refused(Reason.BAD_GRANT)
        // 3. Signed while the plan could still be used.
        if (grant.iatMs > grant.graceEndMs) return Result.Refused(Reason.BAD_TIMES)
        // 4. The relay passwords.
        val smpPassword = password(smp) ?: return Result.Refused(Reason.BAD_PASSWORD)
        val xftpPassword = if (PlanJson.isNull(xftp)) null else (password(xftp) ?: return Result.Refused(Reason.BAD_PASSWORD))
        return Result.Ok(grant, grantBytes.copyOf(), sig.copyOf(), kid, smpPassword, xftpPassword)
    }

    override fun toString() = "GrantVerifier(keys=${publicKeys.size})"

    companion object {
        const val VERSION = 1L

        const val MAX_PLAN_ID_CHARS = 64

        /** The order of the P-256 (secp256r1) group: how a key in the config is known to be on that curve. */
        private val P256_ORDER = BigInteger("FFFFFFFF00000000FFFFFFFFFFFFFFFFBCE6FAADA7179E84F3B9CAC2FC632551", 16)

        /**
         * True when at least one of [keys] (`PlanConfig.keys`) is a key this verifier would use ([publicKey]). With none,
         * every grant fails check 1, so a build without one can never unlock (`SecuredPlans` locks it from the start).
         */
        fun hasUsableKey(keys: Map<String, String>): Boolean = keys.values.any { publicKey(it) != null }

        /** Base64 (standard alphabet, padding optional) of an X.509 SubjectPublicKeyInfo of a P-256 key; null otherwise. */
        fun publicKey(b64: String): PublicKey? = try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(b64))) as? ECPublicKey
            key?.takeIf { it.params.order == P256_ORDER }
        } catch (e: Exception) {
            null
        }

        /** A DER ECDSA P-256 / SHA-256 signature over [data]. A malformed signature is simply false. */
        fun signatureOk(key: PublicKey, data: ByteArray, sig: ByteArray): Boolean = try {
            val s = Signature.getInstance("SHA256withECDSA")
            s.initVerify(key)
            s.update(data)
            s.verify(sig)
        } catch (e: Exception) {
            false
        }

        /**
         * Non-empty ASCII letters and digits, at most [RelayAddresses.MAX_PASSWORD] (the one limit the engine also puts on
         * a password inside an address, so a grant this accepts is never refused there); null otherwise (not
         * `isLetterOrDigit`: that lets in any script). Ours are about 30 characters.
         */
        fun password(v: Any?): String? {
            val s = v as? String ?: return null
            if (s.isEmpty() || s.length > RelayAddresses.MAX_PASSWORD) return null
            for (c in s) if (!(c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9')) return null
            return s
        }

        /** The plan's id, shown by the UI: 1 to [MAX_PLAN_ID_CHARS] ASCII letters, digits, '-', '_' or '.'. */
        fun validPlanId(s: String): Boolean =
            s.isNotEmpty() && s.length <= MAX_PLAN_ID_CHARS && s.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }

        /**
         * The rest of the grant: `plan`, the four times and the six limits, each present with its type. `maxGroupMembers`
         * may be null (or missing): the product's own limit. Null when anything is off.
         */
        private fun grantOf(o: JSONObject, kind: PlanKind, deviceTag: String): Grant? {
            val plan = (o.opt("plan") as? String)?.takeIf { validPlanId(it) } ?: return null
            val iat = PlanJson.long(o.opt("iat"))?.takeIf { it > 0 } ?: return null
            val exp = PlanJson.long(o.opt("exp"))?.takeIf { it > 0 } ?: return null
            val grace = PlanJson.long(o.opt("graceMs"))?.takeIf { it >= 0 } ?: return null
            val refresh = PlanJson.long(o.opt("refreshMs"))?.takeIf { it > 0 } ?: return null
            val l = o.opt("limits") as? JSONObject ?: return null
            val files = l.opt("files") as? Boolean ?: return null
            val maxFileBytes = PlanJson.long(l.opt("maxFileBytes"))?.takeIf { it >= 0 } ?: return null
            val groups = l.opt("groups") as? Boolean ?: return null
            val rawMembers = l.opt("maxGroupMembers")
            val maxMembers: Int? = if (PlanJson.isNull(rawMembers)) null else (PlanJson.int(rawMembers)?.takeIf { it >= 1 } ?: return null)
            val names = l.opt("names") as? Boolean ?: return null
            val passes = PlanJson.int(l.opt("passes"))?.takeIf { it >= 0 } ?: return null
            return Grant(kind, plan, deviceTag, iat, exp, grace, refresh, PlanLimits(files, maxFileBytes, groups, maxMembers, names, passes))
        }
    }
}
