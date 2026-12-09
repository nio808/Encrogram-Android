package app.encrogram.core.internal

import app.encrogram.core.api.GroupProtection
import app.encrogram.core.lock.CodeCheck
import app.encrogram.core.plan.PlanJson
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * A group's password settings as they travel to every member's phone: in the group profile's `fullName`, which our app
 * never shows and always sent empty before (research/locks-and-duress.md §2.1, §3.3). Only the owner can change a group's
 * profile, and members drop a change from anyone else. Pure: the engine reads and writes the profile
 * ([CoreJson.groupLockUpdate], [CoreJson.groupLock]) and logs a damaged value; nothing here logs or stores.
 *
 * Honest wording: the "password to open" is a lock on the screen, not extra encryption. The check value below lets each
 * member's phone tell the right password; anyone who can read the profile (anyone with the plain link) can guess it
 * offline, which is why it is published only while "open" is on, and why the join password renews the link.
 *
 * ```
 * fullName = "enc1:" + base64url without padding of:
 *   version (1 byte, 1) | flags (1 byte: bit 0 join password on, bit 1 open password on)
 *   | ONLY with bit 1: salt (16) | iterations (4, big endian) | check value (32)      = a CodeCheck.Value
 * ```
 * [Settings.NONE] is written as the empty fullName every group had before.
 *
 * Reading, strict ([parse]):
 *
 * | fullName                                                                        | result                      |
 * |---------------------------------------------------------------------------------|-----------------------------|
 * | null, empty, or not starting with `enc1:` (a profile from before, another app)   | [Settings.NONE]             |
 * | `enc1:` + one of the two shapes above, in its one canonical spelling            | those settings              |
 * | `enc1:` + anything else: empty, not base64url, padded or another spelling of the | null = damaged              |
 * |   same bytes, wrong length, version, unknown flag bits, rounds outside [ROUNDS]  |                             |
 *
 * A damaged value never unlocks a group ([openOn], [joinOn], [opens]): the open password counts as on with nothing that
 * opens it, the join password as on. The owner ends it by setting the password again ([editable]).
 *
 * Everything that reads the carrier takes a `carrier` switch defaulting to [CARRIER_ENABLED]: with it off nothing is read
 * from `fullName` ([read] answers NONE) and nothing is written there ([CoreJson.groupLockUpdate] leaves it as it is).
 */
internal object GroupLock {

    /**
     * The one switch for this carrier. It depends on the core delivering a group profile's `fullName` to members unchanged
     * (true in core 7.0 source; to be proved on 7.1.4). False: the engine answers "password to open" with NOT_ALLOWED,
     * and nothing is written to or read from `fullName`.
     */
    const val CARRIER_ENABLED = true

    const val PREFIX = "enc1:"
    const val VERSION = 1
    const val FLAG_JOIN = 1
    const val FLAG_OPEN = 2

    private const val HEADER_BYTES = 2
    private const val OPEN_BYTES = HEADER_BYTES + CodeCheck.SALT_BYTES + 4 + CodeCheck.VALUE_BYTES

    private val RANDOM = SecureRandom()

    /**
     * The rounds a check value from the carrier may ask for: today's up to twice that, so a later build can raise
     * [CodeCheck.ITERATIONS] a step. More would let a hostile owner make every try hold the phrase thread (backup words,
     * link locks) for many seconds; fewer is a value no build of ours made (review rk3, finding 5). A parameter of [parse]
     * only so tests can read values made with few rounds.
     */
    val ROUNDS: IntRange = CodeCheck.ITERATIONS..2 * CodeCheck.ITERATIONS

    /**
     * One group's settings. [check] is the "password to open" check value while that is on ([open]), else null: there is
     * no open password without one. toString prints the two switches only.
     */
    class Settings(val join: Boolean, val check: CodeCheck.Value?) {
        val open: Boolean get() = check != null

        fun withJoin(on: Boolean): Settings = Settings(on, check)

        /** Open password on with [check], or off (null). */
        fun withOpen(check: CodeCheck.Value?): Settings = Settings(join, check)

        override fun equals(other: Any?): Boolean = other is Settings && join == other.join && check == other.check

        override fun hashCode(): Int = (check?.hashCode() ?: 0) * 31 + if (join) 1 else 0

        override fun toString() = "GroupLock.Settings(join=$join, open=$open)"

        companion object {
            @JvmField val NONE = Settings(join = false, check = null)
        }
    }

    /**
     * Settings from a profile's `fullName` (the table above): [Settings.NONE], the settings, or null for damaged.
     * [rounds]: [ROUNDS] (tests only pass another).
     */
    fun parse(fullName: String?, rounds: IntRange = ROUNDS): Settings? {
        if (fullName.isNullOrEmpty() || !fullName.startsWith(PREFIX)) return Settings.NONE
        val text = fullName.substring(PREFIX.length)
        val bytes = PlanJson.fromUrl(text) ?: return null
        if (PlanJson.url(bytes) != text) return null
        if (bytes.size < HEADER_BYTES || bytes[0].toInt() != VERSION) return null
        val flags = bytes[1].toInt() and 0xFF
        if ((flags and (FLAG_JOIN or FLAG_OPEN).inv()) != 0) return null
        val join = (flags and FLAG_JOIN) != 0
        if ((flags and FLAG_OPEN) == 0) return if (bytes.size == HEADER_BYTES) Settings(join, null) else null
        if (bytes.size != OPEN_BYTES) return null
        val buf = ByteBuffer.wrap(bytes, HEADER_BYTES, bytes.size - HEADER_BYTES)
        val salt = ByteArray(CodeCheck.SALT_BYTES).also { buf.get(it) }
        val iterations = buf.int
        val value = ByteArray(CodeCheck.VALUE_BYTES).also { buf.get(it) }
        // Checked here so that hostile input is "damaged", never an exception from CodeCheck.Value.
        if (iterations !in rounds || iterations !in 1..CodeCheck.MAX_ITERATIONS) return null
        return Settings(join, CodeCheck.Value(salt, iterations, value))
    }

    /** The `fullName` for [settings]: empty for [Settings.NONE], else `enc1:` + the bytes above. [parse] reads it back. */
    fun format(settings: Settings): String {
        val check = settings.check
        if (!settings.join && check == null) return ""
        val flags = (if (settings.join) FLAG_JOIN else 0) or (if (check != null) FLAG_OPEN else 0)
        val buf = ByteBuffer.allocate(if (check == null) HEADER_BYTES else OPEN_BYTES)
        buf.put(VERSION.toByte()).put(flags.toByte())
        if (check != null) buf.put(check.salt).putInt(check.iterations).put(check.value)
        return PREFIX + PlanJson.url(buf.array())
    }

    /** [parse] behind the carrier switch: with [carrier] off nothing is read, so every group has [Settings.NONE]. */
    fun read(fullName: String?, carrier: Boolean = CARRIER_ENABLED, rounds: IntRange = ROUNDS): Settings? =
        if (carrier) parse(fullName, rounds) else Settings.NONE

    /** The group asks for a password before showing it. Damaged (null) counts as on. */
    fun openOn(settings: Settings?): Boolean = settings == null || settings.open

    /** The group's invite link is locked. Damaged (null) counts as on. */
    fun joinOn(settings: Settings?): Boolean = settings == null || settings.join

    /**
     * Whether [typed] opens a group with [settings]: never when damaged, always with no open password (the engine answers
     * OPENED for such a group without asking the lock), else the check value. [typed] is only read. Slow (key stretching).
     */
    fun opens(typed: CharArray, settings: Settings?): Boolean {
        if (settings == null) return false
        val check = settings.check ?: return true
        return check.matches(typed)
    }

    /**
     * What an owner's change starts from: [current] as read from the profile as stored now, or, when that is damaged,
     * the join switch this phone knows ([joinStored]: it keeps the locked link while the join password is on) with the
     * open password off. A damaged value can't be edited bit by bit, so the owner's change replaces it; the screens show
     * "open" as on until then ([openOn]), so the owner sees that it needs setting again.
     */
    fun editable(current: Settings?, joinStored: Boolean): Settings = current ?: Settings(joinStored, null)

    /**
     * A new "password to open" check value for [password] with a fresh salt ([CodeCheck.make]). [password] is only read.
     * @throws IllegalArgumentException when [password] is not [CodeCheck.usable] (check the rule first:
     *   [GroupRules.newPasswordRefusal]).
     */
    fun newCheck(password: CharArray, random: (ByteArray) -> Unit = { RANDOM.nextBytes(it) }, iterations: Int = CodeCheck.ITERATIONS): CodeCheck.Value =
        CodeCheck.make(password, random, iterations)

    /**
     * The group's two locks as the screens show them. [joinLinkStored]: this phone keeps the group's locked link (it set
     * the join password); [owner]: this phone may change them.
     */
    fun protection(settings: Settings?, joinLinkStored: Boolean, owner: Boolean): GroupProtection =
        GroupProtection(joinPassword = joinLinkStored || joinOn(settings), openPassword = openOn(settings), canChange = owner)
}
