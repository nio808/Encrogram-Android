package app.encrogram.core.lock

import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.SecuredLock
import app.encrogram.core.plan.PlanClock
import app.encrogram.core.plan.PlanJson
import org.json.JSONObject

/** Wrong answers in a row for one counted secret, and when the last one was (the lock's own clock). */
internal data class Attempts(val failed: Int, val lastFailAtMs: Long) {
    init {
        require(failed >= 0) { "failed" }
    }

    companion object {
        val NONE = Attempts(0, 0L)
    }
}

/**
 * What the lock keeps on this phone, sealed on disk by [LockStore]:
 *
 * - [passcode], [duress]: check values ([CodeCheck.Value]), never the codes; a duress code needs a passcode;
 * - [lockAfterSeconds]: one of [SecuredLock.LOCK_AFTER_CHOICES];
 * - [passcodeAttempts], [groupAttempts]: the counts behind the waits ([AttemptPolicy]); a group with no wrong answer has
 *   no entry;
 * - [clock]: the lock clock's mark ([PlanClock.Mark], reused as it is), written with every change so a restart, or a
 *   phone clock set back, never starts a wait over;
 * - [joinLinks]: a group's locked invite link, kept for the group's owner on this phone. A locked link is what the owner
 *   shares, not a secret; it is sealed with the rest.
 *
 * Immutable. The stored form is strict UTF-8 JSON read with `PlanJson` (reused): every key exactly once, no other key, each
 * value of its one type and range. Anything else is not a record ([read] answers null), never a default. [toString]
 * prints nothing.
 */
internal data class LockRecord(
    val passcode: CodeCheck.Value?,
    val duress: CodeCheck.Value?,
    val lockAfterSeconds: Int,
    val passcodeAttempts: Attempts,
    val groupAttempts: Map<Long, Attempts>,
    val clock: PlanClock.Mark,
    val joinLinks: Map<Long, String>,
) {
    init {
        require(duress == null || passcode != null) { "duress needs a passcode" }
        require(lockAfterSeconds in SecuredLock.LOCK_AFTER_CHOICES) { "lockAfter" }
        require(groupAttempts.values.all { it.failed > 0 }) { "group attempts" }
        require(clock.elapsedMs >= 0) { "clock" }
        require(joinLinks.values.all { validLink(it) }) { "join link" }
    }

    /** The count behind [purpose]'s waits; [Attempts.NONE] for a group with none and for a locked link (never counted). */
    fun attempts(purpose: LockPurpose, groupChatId: Long?): Attempts = when (purpose) {
        LockPurpose.PASSCODE -> passcodeAttempts
        LockPurpose.GROUP_OPEN -> groupChatId?.let { groupAttempts[it] } ?: Attempts.NONE
        LockPurpose.GROUP_LINK -> Attempts.NONE
    }

    /** The same record with [purpose]'s count set to [attempts] ([Attempts.NONE] drops a group's entry). */
    fun withAttempts(purpose: LockPurpose, groupChatId: Long?, attempts: Attempts): LockRecord = when (purpose) {
        LockPurpose.PASSCODE -> copy(passcodeAttempts = attempts)
        LockPurpose.GROUP_OPEN -> {
            val id = requireNotNull(groupChatId) { "group" }
            copy(groupAttempts = if (attempts.failed == 0) groupAttempts - id else groupAttempts + (id to attempts))
        }
        LockPurpose.GROUP_LINK -> this
    }

    /** The same record with [link] stored for [groupChatId] (null: forgotten). */
    fun withJoinLink(groupChatId: Long, link: String?): LockRecord =
        copy(joinLinks = if (link == null) joinLinks - groupChatId else joinLinks + (groupChatId to link))

    /** The stored form: UTF-8 JSON, only ever sealed. */
    fun encode(): ByteArray = JSONObject()
        .put(K_FORMAT, FORMAT)
        .put(K_PASSCODE, checkJson(passcode))
        .put(K_DURESS, checkJson(duress))
        .put(K_LOCK_AFTER, lockAfterSeconds)
        .put(K_TRIES, triesJson(passcodeAttempts))
        .put(K_GROUP_TRIES, JSONObject().also { o -> for ((id, a) in groupAttempts) o.put(id.toString(), triesJson(a)) })
        .put(K_CLOCK, clock.trustedMs)
        .put(K_CLOCK_ELAPSED, clock.elapsedMs)
        .put(K_JOIN_LINKS, JSONObject().also { o -> for ((id, link) in joinLinks) o.put(id.toString(), link) })
        .toString()
        .toByteArray(Charsets.UTF_8)

    override fun toString() = "LockRecord"

    companion object {
        /** The stored format's version. A file with another one is not a record (the lock is BROKEN, never OFF). */
        const val FORMAT = 1

        /** A locked group link is about 150 characters; anything far longer is not one. */
        const val MAX_LINK_CHARS = 2048

        private const val K_FORMAT = "f"
        private const val K_PASSCODE = "passcode"
        private const val K_DURESS = "duress"
        private const val K_LOCK_AFTER = "lockAfter"
        private const val K_TRIES = "tries"
        private const val K_GROUP_TRIES = "groupTries"
        private const val K_CLOCK = "clock"
        private const val K_CLOCK_ELAPSED = "clockElapsed"
        private const val K_JOIN_LINKS = "joinLinks"
        private const val K_SALT = "salt"
        private const val K_ITER = "iter"
        private const val K_VALUE = "value"
        private const val K_FAILED = "failed"
        private const val K_AT = "at"

        private val TOP_KEYS = setOf(K_FORMAT, K_PASSCODE, K_DURESS, K_LOCK_AFTER, K_TRIES, K_GROUP_TRIES, K_CLOCK, K_CLOCK_ELAPSED, K_JOIN_LINKS)
        private val CHECK_KEYS = setOf(K_SALT, K_ITER, K_VALUE)
        private val TRIES_KEYS = setOf(K_FAILED, K_AT)

        /** No passcode, no duress code, nothing counted, no link: what a phone with no lock file starts from. */
        fun empty(clock: PlanClock.Mark) =
            LockRecord(null, null, SecuredLock.LOCK_AFTER_DEFAULT, Attempts.NONE, emptyMap(), clock, emptyMap())

        fun validLink(link: String): Boolean = link.isNotEmpty() && link.length <= MAX_LINK_CHARS

        /** The record in [bytes], or null when they are not exactly one (see the class). */
        fun read(bytes: ByteArray): LockRecord? = try {
            parse(bytes)
        } catch (e: NotARecord) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }

        private class NotARecord : Exception()

        private fun bad(): Nothing = throw NotARecord()

        private fun parse(bytes: ByteArray): LockRecord {
            val o = PlanJson.strictObject(bytes) ?: bad()
            exactKeys(o, TOP_KEYS)
            if (PlanJson.long(o.opt(K_FORMAT)) != FORMAT.toLong()) bad()
            val passcode = checkValue(o.opt(K_PASSCODE))
            val duress = checkValue(o.opt(K_DURESS))
            if (duress != null && passcode == null) bad()
            val lockAfter = PlanJson.int(o.opt(K_LOCK_AFTER))?.takeIf { it in SecuredLock.LOCK_AFTER_CHOICES } ?: bad()
            val tries = tries(o.opt(K_TRIES), minFailed = 0)
            val groupTries = byGroup(o.opt(K_GROUP_TRIES)) { tries(it, minFailed = 1) }
            val clockMs = PlanJson.long(o.opt(K_CLOCK)) ?: bad()
            val clockElapsed = PlanJson.long(o.opt(K_CLOCK_ELAPSED))?.takeIf { it >= 0 } ?: bad()
            val links = byGroup(o.opt(K_JOIN_LINKS)) { v -> (v as? String)?.takeIf { validLink(it) } ?: bad() }
            return LockRecord(passcode, duress, lockAfter, tries, groupTries, PlanClock.Mark(clockMs, clockElapsed), links)
        }

        /** Every one of [keys], and nothing else. */
        private fun exactKeys(o: JSONObject, keys: Set<String>) {
            if (o.length() != keys.size) bad()
            for (k in keys) if (!o.has(k)) bad()
        }

        /** JSON null: none; otherwise exactly a check value. */
        private fun checkValue(v: Any?): CodeCheck.Value? {
            if (v === JSONObject.NULL) return null
            val o = v as? JSONObject ?: bad()
            exactKeys(o, CHECK_KEYS)
            val salt = PlanJson.fromUrl(o.opt(K_SALT))?.takeIf { it.size == CodeCheck.SALT_BYTES } ?: bad()
            val iterations = PlanJson.int(o.opt(K_ITER))?.takeIf { it in 1..CodeCheck.MAX_ITERATIONS } ?: bad()
            val value = PlanJson.fromUrl(o.opt(K_VALUE))?.takeIf { it.size == CodeCheck.VALUE_BYTES } ?: bad()
            return CodeCheck.Value(salt, iterations, value)
        }

        private fun tries(v: Any?, minFailed: Int): Attempts {
            val o = v as? JSONObject ?: bad()
            exactKeys(o, TRIES_KEYS)
            val failed = PlanJson.int(o.opt(K_FAILED))?.takeIf { it >= minFailed } ?: bad()
            val at = PlanJson.long(o.opt(K_AT)) ?: bad()
            return Attempts(failed, at)
        }

        /** An object keyed by group chat id, each key a whole number in its one written form (no "+1", no "01"). */
        private fun <T> byGroup(v: Any?, value: (Any?) -> T): Map<Long, T> {
            val o = v as? JSONObject ?: bad()
            val out = HashMap<Long, T>()
            for (key in o.keys()) {
                val id = key.toLongOrNull()?.takeIf { it.toString() == key } ?: bad()
                out[id] = value(o.opt(key))
            }
            return out
        }

        private fun checkJson(check: CodeCheck.Value?): Any = if (check == null) {
            JSONObject.NULL
        } else {
            JSONObject()
                .put(K_SALT, PlanJson.url(check.salt))
                .put(K_ITER, check.iterations)
                .put(K_VALUE, PlanJson.url(check.value))
        }

        private fun triesJson(a: Attempts): JSONObject = JSONObject().put(K_FAILED, a.failed).put(K_AT, a.lastFailAtMs)
    }
}
