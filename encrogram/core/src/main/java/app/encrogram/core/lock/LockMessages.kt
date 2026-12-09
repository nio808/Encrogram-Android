package app.encrogram.core.lock

import app.encrogram.core.api.SecuredLock

/**
 * OWNER MAY REWORD: every sentence the lock module hands to a screen, in one place, like `PlanMessages`. Fixed English
 * (hard rule 6: the passcode is a lock on the screen, never worded as more), never a code or anything typed inside.
 */
internal object LockMessages {
    /** The current passcode typed to change, remove or add to the lock was wrong (counted). */
    const val WRONG_CODE = "That passcode isn't right."

    /** Too many wrong tries: nothing is checked until the wait is over ([app.encrogram.core.api.LockStatus.waitUntilMs] says when). */
    const val WAIT = "Too many wrong tries. Wait, then try again."

    val TOO_SHORT = "Use at least ${SecuredLock.MIN_PASSCODE_LENGTH} characters."

    val TOO_LONG = "Use at most ${SecuredLock.MAX_CODE_LENGTH} characters."

    /** A code that isn't valid text (a broken character from a keyboard): it can't be turned into bytes the same way twice. */
    const val NOT_USABLE = "This code has a character that can't be used. Try another."

    const val SAME_AS_DURESS = "The passcode must be different from the duress code."

    const val SAME_AS_PASSCODE = "The duress code must be different from the passcode."

    /** A duress code, or the lock-after time, with no passcode on this phone. */
    const val NEEDS_PASSCODE = "Set a passcode first."

    /** Changing the passcode without typing the one set now. */
    const val NEEDS_CURRENT = "Type your current passcode."

    /** The lock-after time is changed only while Secured is unlocked. */
    const val NOT_UNLOCKED = "Unlock Secured first."

    const val NOT_A_CHOICE = "Choose one of the times offered."

    /** The lock file is there but can't be read ([app.encrogram.core.api.LockState.BROKEN]). */
    const val UNREADABLE = "Secured's lock settings on this phone can't be read."

    /** The try couldn't be written before the check, so the code wasn't checked (the contract's STORAGE). */
    const val NOT_COUNTED = "This try couldn't be saved on this phone, so the code wasn't checked. Try again."

    const val NOT_SAVED = "This couldn't be saved on this phone. Try again."

    /** The code typed was the duress code: the change did not happen, the erase has started. */
    const val ERASING = "Secured is being erased on this phone."

    /** A call made before an erase, answered after it: nothing was changed. */
    const val ERASED = "Secured was erased on this phone."
}
