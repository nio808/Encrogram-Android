package app.encrogram.core.plan

import app.encrogram.core.api.PlanCodes
import app.encrogram.core.backup.Bip39
import org.json.JSONObject
import java.security.MessageDigest

/**
 * What this phone keeps of its plan (docs/plan-protocol.md §3-4), sealed on disk by [PlanStore]:
 *
 * - [code]: the plan code, in [PlanCodes.normalize]'s exact form;
 * - [device]: the 32 random bytes of this phone's token for that code (§3), made at its first activation here;
 * - [grantBytes], [sig], [kid]: the grant exactly as the server signed it, so it can be checked again at every load;
 * - [smpPassword], [xftpPassword]: the relay passwords that came with it;
 * - [fetchedAtMs]: trusted time ([PlanClock]) when the grant arrived, for the refresh policy;
 * - [clockMs], [clockElapsedMs]: the trusted clock's mark ([PlanClock.Mark]) when the record was last written;
 * - [endedByServer]: the server answered `ended` to a refresh (§5): locked until a newer grant arrives.
 *
 * [grant] is never stored on its own: reading it back ([read], then [Stored.verify]) runs [GrantVerifier.verifyBytes],
 * the same check a fresh answer gets. Immutable; the byte arrays are copied in and out. The format is strict and
 * versioned ([FORMAT]); reading is two steps, so "this file isn't ours" and "this grant no longer verifies" stay apart
 * (see [read]). [toString] prints nothing.
 */
internal class PlanRecord(
    val code: String,
    device: ByteArray,
    grantBytes: ByteArray,
    sig: ByteArray,
    val kid: String,
    val smpPassword: String,
    val xftpPassword: String?,
    val fetchedAtMs: Long,
    val clockMs: Long,
    val clockElapsedMs: Long,
    val endedByServer: Boolean,
    val grant: Grant,
) {
    private val deviceBytes = device.copyOf()
    private val grantCopy = grantBytes.copyOf()
    private val sigCopy = sig.copyOf()

    val device: ByteArray get() = deviceBytes.copyOf()
    val grantBytes: ByteArray get() = grantCopy.copyOf()
    val sig: ByteArray get() = sigCopy.copyOf()

    /** The stored clock mark as one value. */
    val clockMark: PlanClock.Mark get() = PlanClock.Mark(clockMs, clockElapsedMs)

    /** [deviceTag] of [device]: what the grant's `device` field must say. */
    val deviceTag: String by lazy { deviceTag(deviceBytes) }

    /** True when this record is for [code] and the token [device]: a server answer about that pair applies to it. */
    fun isFor(code: String, device: ByteArray): Boolean = this.code == code && deviceBytes.contentEquals(device)

    /** The same record with the clock's [mark]: both numbers, always together. */
    fun withClock(mark: PlanClock.Mark): PlanRecord =
        PlanRecord(code, deviceBytes, grantCopy, sigCopy, kid, smpPassword, xftpPassword, fetchedAtMs, mark.trustedMs, mark.elapsedMs, endedByServer, grant)

    fun markedEnded(): PlanRecord =
        PlanRecord(code, deviceBytes, grantCopy, sigCopy, kid, smpPassword, xftpPassword, fetchedAtMs, clockMs, clockElapsedMs, true, grant)

    /** The stored form: UTF-8 JSON, sealed by [PlanStore]. Holds the code, the token and the passwords: only ever sealed. */
    fun encode(): ByteArray = JSONObject()
        .put("f", FORMAT)
        .put("code", code)
        .put("device", PlanJson.url(deviceBytes))
        .put("grant", PlanJson.url(grantCopy))
        .put("sig", PlanJson.url(sigCopy))
        .put("kid", kid)
        .put("smp", smpPassword)
        .put("xftp", xftpPassword ?: JSONObject.NULL)
        .put("fetchedAt", fetchedAtMs)
        .put("clock", clockMs)
        .put("clockElapsed", clockElapsedMs)
        .put("ended", endedByServer)
        .toString()
        .toByteArray(Charsets.UTF_8)

    override fun equals(other: Any?): Boolean =
        other is PlanRecord && code == other.code && deviceBytes.contentEquals(other.deviceBytes) &&
            grantCopy.contentEquals(other.grantCopy) && sigCopy.contentEquals(other.sigCopy) && kid == other.kid &&
            smpPassword == other.smpPassword && xftpPassword == other.xftpPassword && fetchedAtMs == other.fetchedAtMs &&
            clockMs == other.clockMs && clockElapsedMs == other.clockElapsedMs && endedByServer == other.endedByServer

    override fun hashCode(): Int = (code.hashCode() * 31 + deviceBytes.contentHashCode()) * 31 + grantCopy.contentHashCode()

    /** Never the code, the token, the grant or a password. */
    override fun toString() = "PlanRecord"

    /**
     * A stored record that read exactly, its grant not checked yet: [read]'s first step. [verify] is the second. Its
     * [code] and [device] are this phone's even when the grant no longer verifies (`PlanStore.Load.Stale`). Holds the
     * code, the token and the passwords: never printed.
     */
    class Stored internal constructor(
        val code: String,
        device: ByteArray,
        private val grantBytes: ByteArray,
        private val sig: ByteArray,
        private val kid: String,
        /** The raw JSON values, checked by the verifier exactly as a fresh answer's are. */
        private val smp: Any?,
        private val xftp: Any?,
        private val fetchedAtMs: Long,
        private val clockMs: Long,
        private val clockElapsedMs: Long,
        private val ended: Boolean,
    ) {
        private val token = device.copyOf()

        val device: ByteArray get() = token.copyOf()

        /** The record, or null when its grant no longer passes [verifier] (for example signed by a key a later build dropped). */
        fun verify(verifier: GrantVerifier): PlanRecord? {
            val ok = verifier.verifyBytes(grantBytes, sig, kid, deviceTag(token), smp, xftp) as? GrantVerifier.Result.Ok ?: return null
            return PlanRecord(code, token, grantBytes, sig, kid, ok.smp, ok.xftp, fetchedAtMs, clockMs, clockElapsedMs, ended, ok.grant)
        }

        override fun toString() = "PlanRecord.Stored"
    }

    companion object {
        /** The stored format's version. A file with another one is no record. (The clock's elapsed part came before any build shipped this format.) */
        const val FORMAT = 1

        /** The device token's size (§3). */
        const val DEVICE_BYTES = 32

        /** The first 16 lower-case hex characters of SHA-256 of the token's bytes (§4, the grant's `device`). */
        fun deviceTag(device: ByteArray): String =
            Bip39.hex(MessageDigest.getInstance("SHA-256").digest(device)).substring(0, 16)

        /**
         * The first step of reading a stored record: every field exactly as [encode] writes it, nothing checked by the
         * verifier yet. Null when [bytes] aren't one: another format version, a field missing or of another type, a code
         * not in its exact form, a token not 32 bytes, a negative elapsed time. Unknown fields are ignored. The relay
         * passwords are only taken as they are here; [Stored.verify] judges them with the grant.
         */
        fun read(bytes: ByteArray): Stored? {
            val o = PlanJson.strictObject(bytes) ?: return null
            if (PlanJson.long(o.opt("f")) != FORMAT.toLong()) return null
            val code = (o.opt("code") as? String)?.takeIf { PlanCodes.normalize(it) == it } ?: return null
            val device = PlanJson.fromUrl(o.opt("device"))?.takeIf { it.size == DEVICE_BYTES } ?: return null
            val grantBytes = PlanJson.fromUrl(o.opt("grant")) ?: return null
            val sig = PlanJson.fromUrl(o.opt("sig")) ?: return null
            val kid = (o.opt("kid") as? String)?.takeIf { it.isNotEmpty() } ?: return null
            val fetchedAt = PlanJson.long(o.opt("fetchedAt")) ?: return null
            val clock = PlanJson.long(o.opt("clock")) ?: return null
            val clockElapsed = PlanJson.long(o.opt("clockElapsed"))?.takeIf { it >= 0 } ?: return null
            val ended = o.opt("ended") as? Boolean ?: return null
            return Stored(code, device, grantBytes, sig, kid, o.opt("smp"), o.opt("xftp"), fetchedAt, clock, clockElapsed, ended)
        }

        /** Both steps: a stored record whose grant still verifies, or null (see [read] and [Stored.verify]). */
        fun decode(bytes: ByteArray, verifier: GrantVerifier): PlanRecord? = read(bytes)?.verify(verifier)
    }
}
