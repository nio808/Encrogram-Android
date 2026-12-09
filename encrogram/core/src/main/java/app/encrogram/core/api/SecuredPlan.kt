package app.encrogram.core.api

/**
 * The paid plan behind Secured (owner, 6 December 2026: "no free base"; research/monetization.md sections 11-12; wire
 * format in docs/plan-protocol.md).
 *
 * People buy a plan outside the app and get a code. Entering the code here ([activate]) asks our own activation server
 * for a signed grant and the relay passwords, which no longer ship inside the app. The grant says how long the plan
 * runs and what it includes ([PlanLimits]); a guest pass is a short grant with tighter limits.
 *
 * One object per process, separate from [SecuredEngine]: the plan decides WHETHER the engine may use our relays
 * ([RelayAccess]); the engine never talks to the activation server. Nothing here knows about Telegram, and nothing
 * here is ever sent to a relay: the code and this phone's random device token go to our activation host only, and the
 * Secured profile is never sent to it.
 *
 * Rules every implementation keeps:
 * - A stored, signed, unexpired grant works with no network. A failed [refresh] never locks Secured; only an answer
 *   from our server (ended, revoked, in use on another phone) or the grant's own end does.
 * - Time: the grant's end is judged against a clock that never runs backwards on its own; only a newer signed grant
 *   may correct it.
 * - All callbacks and listener calls arrive on the main thread. Errors are [SecuredError]s with a readable message;
 *   never the code, a password or a server answer in a message or a log.
 */
interface SecuredPlan {

    /**
     * False: this build names no activation server, so Secured is open as before and [status] is [PlanState.NOT_REQUIRED].
     * True also for a build whose address or keys can't be used: then it stays [PlanState.NO_PLAN] (locked).
     */
    fun required(): Boolean

    /** The plan as this phone knows it now. Cheap: memory only. */
    fun status(): PlanStatus

    /** Adds [listener] and then tells it the current status on the main thread. */
    fun addListener(listener: PlanListener)

    fun removeListener(listener: PlanListener)

    /**
     * Turns [code] into a plan on this phone: one request to our activation server. Ok: the new status
     * ([PlanState.ACTIVE] or [PlanState.GRACE]). Err: [SecuredError.Kind.CODE_REFUSED] (unknown, ended, revoked, or in
     * use on too many phones; the message says which), [SecuredError.Kind.NETWORK] (no answer; nothing changed).
     * A code typed with spaces, lower case or without dashes is accepted ([PlanCodes.normalize]).
     */
    fun activate(code: String, callback: SecuredCallback<PlanStatus>)

    /**
     * Asks the server again with the stored code: picks up a renewal, a relay password change, or an end. Never needed
     * for the plan to keep working. Err [SecuredError.Kind.NETWORK] leaves everything as it was.
     * With no stored code: Err [SecuredError.Kind.NEEDS_PLAN].
     */
    fun refresh(callback: SecuredCallback<PlanStatus>)

    /** The guest passes this plan has made and how many are left this period. Err [SecuredError.Kind.NOT_ALLOWED] on a guest pass. */
    fun guestPasses(callback: SecuredCallback<GuestPasses>)

    /** Makes one more guest pass. Err [SecuredError.Kind.NOT_ALLOWED] when none are left this period or this is a guest pass. */
    fun createGuestPass(callback: SecuredCallback<GuestPasses>)

    /**
     * Takes the plan off this phone and frees its place for another phone (best effort: the local part always happens).
     * Ends in [PlanState.NO_PLAN]. The code itself stays valid.
     */
    fun removeFromThisPhone(callback: SecuredCallback<Unit>)
}

/**
 * [NOT_REQUIRED]: this build has no paid gate. [NO_PLAN]: no code on this phone (or it was taken over by another phone,
 * or revoked). [ACTIVE]: inside the plan. [GRACE]: the plan has ended but still works for a short while, so a renewal
 * is not a cliff; the UI says so. [EXPIRED]: ended; Secured is locked until a code is entered or the plan is renewed.
 */
enum class PlanState { NOT_REQUIRED, NO_PLAN, ACTIVE, GRACE, EXPIRED }

/** A bought plan, or a guest pass handed out by someone with a plan. */
enum class PlanKind { PLAN, GUEST }

/**
 * @param kind null in [PlanState.NOT_REQUIRED] and [PlanState.NO_PLAN].
 * @param planId the server's name for the plan ("plus-30"); for display the UI maps the ids it knows and shows others as is.
 * @param endsAtMs when the plan ends (the grace period starts then); null with no plan.
 * @param graceEndsAtMs when Secured locks; null with no plan.
 * @param limits what the plan includes; [PlanLimits.OPEN] when not required, [PlanLimits.NONE] when locked.
 */
data class PlanStatus @JvmOverloads constructor(
    val state: PlanState,
    val kind: PlanKind? = null,
    val planId: String? = null,
    val endsAtMs: Long? = null,
    val graceEndsAtMs: Long? = null,
    val limits: PlanLimits = PlanLimits.NONE,
) {
    /** True when the engine may use our relays: not required, active or in grace. */
    val unlocked: Boolean get() = state == PlanState.NOT_REQUIRED || state == PlanState.ACTIVE || state == PlanState.GRACE

    companion object {
        @JvmField val NOT_REQUIRED = PlanStatus(PlanState.NOT_REQUIRED, limits = PlanLimits.OPEN)
        @JvmField val NO_PLAN = PlanStatus(PlanState.NO_PLAN)
    }
}

/**
 * What a plan includes. Sending files is also refused by our file server for a pass without it (the pass gets no file
 * server password); the other limits are kept by the app (research/monetization.md section 12 says which is which).
 * The app's refusals answer [SecuredError.Kind.PLAN_LIMIT], never the locked kind [SecuredError.Kind.NEEDS_PLAN].
 *
 * @param canSendFiles photos, videos, voice and files out; receiving is never limited.
 * @param maxFileBytes largest file that may be sent.
 * @param canCreateGroups new groups and channels; joining one you were invited to is never limited.
 * @param maxGroupMembers largest group this plan may build (members including you); null: the product's own limit.
 * @param canClaimName "Your @name".
 * @param guestPassesPerPeriod guest passes this plan may make each period (0 for a guest pass).
 */
data class PlanLimits(
    val canSendFiles: Boolean,
    val maxFileBytes: Long,
    val canCreateGroups: Boolean,
    val maxGroupMembers: Int?,
    val canClaimName: Boolean,
    val guestPassesPerPeriod: Int,
) {
    companion object {
        /** The product's own limits (100 MB files while on our first server): a build with no paid gate. */
        const val PRODUCT_MAX_FILE_BYTES = 100L * 1024 * 1024

        @JvmField val OPEN = PlanLimits(true, PRODUCT_MAX_FILE_BYTES, true, null, true, 0)

        /** Locked: nothing that needs our relays. */
        @JvmField val NONE = PlanLimits(false, 0, false, 0, false, 0)
    }
}

interface PlanListener {
    /** The status changed (activated, renewed, entered grace, ended, removed). Main thread. */
    fun onPlanChanged(status: PlanStatus)
}

/**
 * @param passes newest first.
 * @param left how many more may be made in this period.
 * @param perPeriod the plan's allowance ([PlanLimits.guestPassesPerPeriod]).
 * @param guestDays how long a pass works from its first use.
 */
data class GuestPasses(val passes: List<GuestPass>, val left: Int, val perPeriod: Int, val guestDays: Int)

/**
 * @param code the pass to hand over, shown only while [state] is [State.UNUSED]; null afterwards.
 * @param endsAtMs [State.UNUSED]: when it stops being usable if nobody uses it. [State.USED]: when the guest's time ends.
 */
data class GuestPass(val code: String?, val state: State, val endsAtMs: Long) {
    enum class State { UNUSED, USED, ENDED }

    /** Never the code. */
    override fun toString() = "GuestPass($state)"
}

/** The shape of a plan code, shared by the UI's input field and the plan client. Pure Kotlin. */
object PlanCodes {

    /** Crockford base32 without I, L, O, U: what people can read aloud and type without mistakes. */
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    const val PREFIX = "ENCRO"
    const val GROUPS = 3
    const val GROUP_LEN = 5

    /** The prefix as people mistype it, with a zero for its last letter. */
    private const val PREFIX_ZERO = "ENCR0"

    /**
     * What the user typed, as a code: `encro 7k2m9-abcde fghjk` -> `ENCRO-7K2M9-ABCDE-FGHJK`. Spaces and dashes are
     * ignored, case is folded, and the letters people confuse are read as their digits (O -> 0, I and L -> 1), in the
     * prefix too (`ENCR0-…`). The prefix may be left out. Null when it isn't a code.
     *
     * The prefix with only two groups after it is 15 characters, the length of a whole body. That is a code still being
     * typed, never a body: read as one it would be sent as `ENCRO-ENCR0-…`, a code nobody was given. (A real body
     * starting with those five characters, about one in 33 million, still works typed with its prefix.)
     */
    @JvmStatic
    fun normalize(input: String?): String? {
        var s = (input ?: return null).uppercase(java.util.Locale.ROOT).filter { !it.isWhitespace() && it != '-' && it != '–' && it != '—' }
        val bodyLen = GROUPS * GROUP_LEN
        if (s.startsWith(PREFIX) || s.startsWith(PREFIX_ZERO)) {
            when (s.length) {
                PREFIX.length + bodyLen -> s = s.substring(PREFIX.length)
                bodyLen -> return null
            }
        }
        if (s.length != bodyLen) return null
        val body = StringBuilder(s.length)
        for (c in s) {
            val r = when (c) {
                'O' -> '0'
                'I', 'L' -> '1'
                else -> c
            }
            if (ALPHABET.indexOf(r) < 0) return null
            body.append(r)
        }
        return PREFIX + "-" + body.chunked(GROUP_LEN).joinToString("-")
    }

    /** True once [input] could be sent: the UI enables its button on this. */
    @JvmStatic
    fun looksComplete(input: String?): Boolean = normalize(input) != null
}

/**
 * What the engine may use of our relays right now, decided by the plan. The engine asks at every start and whenever
 * [setListener]'s callback fires; it never stores a grant.
 *
 * [OPEN] is a build with no paid gate: the relay addresses in [RelayConfig] are used exactly as written (they may carry
 * their passwords, as before). With a plan, the addresses in [RelayConfig] carry NO password and the grant supplies
 * them, so a build with the gate on holds no relay secret.
 */
interface RelayAccess {

    /** True when grants come from a plan: then a password inside a [RelayConfig] address is a build mistake and the engine refuses to start. */
    fun fromPlan(): Boolean

    /** The grant, or null while Secured is locked ([EngineState.NEEDS_PLAN]). Any thread; cheap. */
    fun grant(): RelayGrant?

    /** [onChange] runs (on any thread) whenever [grant] may answer differently: activated, renewed, passwords changed, ended. One listener: the engine. */
    fun setListener(onChange: Runnable?)

    /**
     * Our relay refused a create for its password: the passwords were changed on our servers since this grant was given.
     * Asks for them again now, in the background, never blocking; new ones come back through [setListener]'s callback
     * like any other change. The engine calls it only when [fromPlan], at most once per 10 minutes
     * (`internal/AccessRenewal`). Nothing by default: built-in passwords have nothing to renew.
     */
    fun renew() {}

    companion object {
        @JvmField
        val OPEN: RelayAccess = object : RelayAccess {
            private val grant = RelayGrant(null, null, PlanLimits.OPEN)
            override fun fromPlan() = false
            override fun grant() = grant
            override fun setListener(onChange: Runnable?) {}
            override fun toString() = "RelayAccess.OPEN"
        }
    }
}

/**
 * @param smpPassword the chat relay's password for new addresses; null: use the address as written.
 * @param xftpPassword the file relay's password for uploads; null: use the address as written (with a plan that means
 *   uploads are refused by the server, which is how a guest pass is kept from sending files).
 * @param limits what the plan includes.
 */
class RelayGrant(val smpPassword: String?, val xftpPassword: String?, val limits: PlanLimits) {

    override fun equals(other: Any?): Boolean =
        other is RelayGrant && smpPassword == other.smpPassword && xftpPassword == other.xftpPassword && limits == other.limits

    override fun hashCode(): Int = ((smpPassword?.hashCode() ?: 0) * 31 + (xftpPassword?.hashCode() ?: 0)) * 31 + limits.hashCode()

    /** Passwords are never printed. */
    override fun toString() = "RelayGrant(smp=${smpPassword != null}, xftp=${xftpPassword != null}, limits=$limits)"
}

/**
 * Where the plan service lives and whose signature a grant must carry. Built by the app module from build settings.
 *
 * @param baseUrl `https://<our chat host>/v1/plan/` (ends with '/'); null or blank: no paid gate ([SecuredPlan.required]
 *   false). An address that isn't a usable one is a build mistake: Secured is locked for good ([PlanStatus.NO_PLAN],
 *   every call says to update the app), never opened, because such a build's relay addresses carry no password.
 * @param keys the activation server's public keys by key id: base64 of an X.509 SubjectPublicKeyInfo, ECDSA P-256.
 *   With a [baseUrl] and no key that parses: locked the same way (fail closed).
 */
class PlanConfig(baseUrl: String?, keys: Map<String, String>) {
    val baseUrl: String? = baseUrl?.trim()?.ifEmpty { null }
    val keys: Map<String, String> = keys.mapKeys { it.key.trim() }.mapValues { it.value.trim() }.filter { it.key.isNotEmpty() && it.value.isNotEmpty() }

    override fun toString() = "PlanConfig(on=${baseUrl != null}, keys=${keys.size})"

    companion object {
        /**
         * `k1:BASE64,k2:BASE64` (the build setting SECURED_PLAN_KEYS) as a map; entries that don't parse are dropped.
         */
        @JvmStatic
        fun parseKeys(setting: String?): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (part in (setting ?: return out).split(',', ';', ' ', '\n')) {
                val at = part.indexOf(':')
                if (at <= 0 || at == part.length - 1) continue
                out[part.substring(0, at).trim()] = part.substring(at + 1).trim()
            }
            return out
        }
    }
}
