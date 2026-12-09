package app.encrogram.core.plan

import app.encrogram.core.internal.ErrorMapper

/**
 * OWNER MAY REWORD: every sentence the plan module shows, in one place. Fixed English (hard rule 6: honest, no claims
 * the app can't back), never a code, a password, a device token or a server answer inside. [PlanAnswers] picks them.
 */
internal object PlanMessages {
    /** What was typed isn't a code ([app.encrogram.core.api.PlanCodes.normalize]), or the server said `bad_request`. */
    const val NOT_VALID = "This isn't a valid code."

    /** `unknown_code`. */
    const val NOT_KNOWN = "This code isn't known. Check it and try again."

    /** `ended`: the plan or pass is past its end and its grace. */
    const val ENDED = "This code has ended."

    /** `pass_unused_too_long`. */
    const val PASS_UNUSED = "This guest pass wasn't used in time, so it has ended."

    /** `revoked` (a refund or abuse). */
    const val CANCELLED = "This code was cancelled."

    /** `device_limit`. */
    const val DEVICE_LIMIT = "This code is already used on other phones. Remove it from one of them, or try again later."

    /** `unknown_device`: another phone took this phone's place on the code. */
    const val ON_ANOTHER_PHONE = "This code is now used on another phone."

    /** No answer at all: the engine's own wording. */
    const val NO_CONNECTION = ErrorMapper.NETWORK

    /** `slow_down`, `busy`, 429, 503: the backup's wording. */
    const val BUSY = ErrorMapper.BACKUP_BUSY

    /** An answer that isn't one: not our JSON, too large, or a grant that fails its checks (protocol §4 counts it as no answer). */
    const val UNUSABLE = "Encrogram's activation server sent an answer that couldn't be checked. Try again later."

    /** The server sent a live plan and this phone's clock says it is already over: the phone's date is set ahead. */
    const val CLOCK_AHEAD = "Your phone's date and time look wrong. Set them to automatic, then try again."

    /** Another server status (a 5xx, a redirect, a 4xx without our code). */
    fun serverError(status: Int): String =
        if (status > 0) "Encrogram's activation server had a problem (error $status). Try again later." else UNUSABLE

    /** `no_passes_left`. */
    const val NONE_LEFT = "No guest passes are left this period."

    /** On a guest pass, seen on the phone before asking the server. */
    const val NOT_ON_GUEST = "This isn't available on a guest pass."

    /** `not_allowed`: a guest pass, or a plan with no passes. */
    const val NOT_INCLUDED = "Guest passes aren't included in this plan."

    /** Refresh or guest passes with no plan on this phone. */
    const val NEEDS_PLAN = "There's no plan on this phone. Enter your code."

    /** A build with no activation server. */
    const val NOT_USED = "This version of Encrogram doesn't use plans."

    /** A build whose activation address or keys can't be used ([MisconfiguredPlan]): locked, and no code can be checked. */
    const val CANT_CHECK = "This version of Encrogram can't check plan codes. Update the app."

    /** A code typed while the plan saved on this phone can't be read just now (the Keystore may come back). Nothing changed. */
    const val RECORD_BUSY = "Encrogram couldn't read the plan saved on this phone just now. Try again in a moment."
}
