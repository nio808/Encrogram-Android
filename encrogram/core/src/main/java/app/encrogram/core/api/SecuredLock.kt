package app.encrogram.core.api

/**
 * Secured's own locks on this phone (owner, 7 December 2026; research/locks-and-duress.md):
 *
 * - the **passcode**: a lock on the Secured tab. While the session is [LockState.LOCKED] the engine hands out no
 *   message, media or preview ([SecuredError.Kind.LOCKED]) and the screens show the lock view;
 * - the **duress code**: typed wherever Secured asks for a passcode or a group password, it erases Secured on this
 *   phone ([SecuredWipe]) and answers [LockAnswer.Result.WIPED];
 * - which groups with a "password to open" are open in this session.
 *
 * One object per process, a peer of [SecuredPlan] and [SecuredEngine]: it works while the engine is locked for a plan,
 * failed or not started. Nothing here knows about Telegram, and nothing here is sent anywhere.
 *
 * What it is: a lock on the screen. The store is already encrypted with a key in the Android Keystore; the passcode
 * does not encrypt it again. Never worded as more than that.
 *
 * Rules every implementation keeps:
 * - Every secret typed into Secured goes through one entry point that compares the duress code FIRST, then counts the
 *   attempt on disk BEFORE checking it, then checks. Waits grow with wrong answers and survive a restart and a clock
 *   set back.
 * - A lock file that exists but cannot be read is [LockState.BROKEN]: locked, never [LockState.OFF].
 * - Codes are [CharArray]s; the implementation overwrites them when done and never logs or stores them.
 * - All callbacks and listener calls arrive on the main thread.
 */
interface SecuredLock {

    /** The lock as it is now. Cheap: memory only (the first call waits for the lock file to be read). */
    fun status(): LockStatus

    /** Adds [listener] and then tells it the current status on the main thread. */
    fun addListener(listener: LockListener)

    fun removeListener(listener: LockListener)

    /**
     * Tries [typed] as the passcode. Ok: what happened ([LockAnswer]); [LockAnswer.Result.OPENED] starts the session.
     * Never Err for a wrong code: Err is only [SecuredError.Kind.STORAGE] (the attempt couldn't be counted, so it
     * wasn't checked).
     */
    fun unlock(typed: CharArray, callback: SecuredCallback<LockAnswer>)

    /** Ends the session now. Nothing with no passcode. */
    fun lockNow()

    /**
     * The app left the screen / came back (the screens' activity counter tells). The session ends when the app has
     * been away for [LockStatus.lockAfterSeconds]; coming back earlier keeps it.
     */
    fun onAppBackground()

    fun onAppForeground()

    /**
     * Sets or changes the passcode. [current] is null only when there is none ([LockState.OFF]); otherwise it is
     * checked like [unlock] (a duress code there erases). At least [MIN_PASSCODE_LENGTH] characters. Ok leaves the
     * session [LockState.UNLOCKED]. Err [SecuredError.Kind.NOT_ALLOWED]: wrong current code, a wait is running, too
     * short, or the same as the duress code (the message says which).
     */
    fun setPasscode(current: CharArray?, newCode: CharArray, callback: SecuredCallback<LockStatus>)

    /** Turns the passcode off; the duress code goes with it (it needs a passcode). [current] is checked like [unlock]. */
    fun removePasscode(current: CharArray, callback: SecuredCallback<LockStatus>)

    /** One of [LOCK_AFTER_CHOICES]. Only while [LockState.UNLOCKED]. */
    fun setLockAfter(seconds: Int, callback: SecuredCallback<LockStatus>)

    /**
     * Sets or changes the duress code. Needs a passcode; [passcode] is checked like [unlock]. Err
     * [SecuredError.Kind.NOT_ALLOWED] when [duress] is shorter than [MIN_PASSCODE_LENGTH] or equals the passcode.
     */
    fun setDuressCode(passcode: CharArray, duress: CharArray, callback: SecuredCallback<LockStatus>)

    fun removeDuressCode(passcode: CharArray, callback: SecuredCallback<LockStatus>)

    companion object {
        // All four are @JvmField (not const): an interface's companion allows @JvmField only when every property has it.
        @JvmField val MIN_PASSCODE_LENGTH = 4
        @JvmField val MAX_CODE_LENGTH = 64
        /** Seconds away before the session ends: at once, 1 minute (default: the photo and file pickers fit), 5 minutes. */
        @JvmField val LOCK_AFTER_CHOICES: List<Int> = listOf(0, 60, 300)
        @JvmField val LOCK_AFTER_DEFAULT = 60
    }
}

/**
 * [OFF]: no passcode. [LOCKED]: a passcode is set and this session hasn't typed it (or it ended). [UNLOCKED]: typed.
 * [BROKEN]: the lock file is there but can't be read; locked, and the only way on is [SecuredWipe.wipe].
 */
enum class LockState { OFF, LOCKED, UNLOCKED, BROKEN }

/**
 * @param waitUntilMs wall-clock time before which no code is checked (too many wrong answers); null: none. For display
 *   only: the lock keeps its own clock that a changed phone clock cannot shorten.
 */
data class LockStatus @JvmOverloads constructor(
    val state: LockState,
    val hasDuressCode: Boolean = false,
    val lockAfterSeconds: Int = SecuredLock.LOCK_AFTER_DEFAULT,
    val waitUntilMs: Long? = null,
) {
    /** True when the engine must hand out no content and the screens show the lock view. */
    val contentLocked: Boolean get() = state == LockState.LOCKED || state == LockState.BROKEN

    companion object {
        @JvmField val OFF = LockStatus(LockState.OFF)
    }
}

fun interface LockListener {
    fun onLockChanged(status: LockStatus)
}

/**
 * What one typed secret led to. The same type for the passcode, a group's "password to open" and a locked group link.
 *
 * @param waitUntilMs set with [Result.WAIT] and, when the next try must wait, with [Result.WRONG].
 */
data class LockAnswer @JvmOverloads constructor(val result: Result, val waitUntilMs: Long? = null) {
    enum class Result {
        /** Right. */
        OPENED,
        /** Wrong; counted. */
        WRONG,
        /** Not checked: a wait is running. */
        WAIT,
        /** It was the duress code: Secured is being erased on this phone. The screens go to the start. */
        WIPED,
    }

    companion object {
        @JvmField val OPENED = LockAnswer(Result.OPENED)
        @JvmField val WIPED = LockAnswer(Result.WIPED)
    }
}

/** What a typed secret is for; decides the counting ([LockAccess.attempt]). */
enum class LockPurpose {
    PASSCODE,
    /** A group's "password to open". Counted per group. */
    GROUP_OPEN,
    /** A locked group link. Not counted (a link can be tried offline anyway); the duress code still erases. */
    GROUP_LINK,
}

/**
 * The engine's narrow view of the lock, the same shape as [RelayAccess]: the engine never sees a code or the lock
 * file. Pass [SecuredLocks.accessOf] of the process's lock to `SecuredEngines.create`.
 *
 * Thread: any. [attempt] blocks (key stretching and a disk write); never call it on the main thread.
 */
interface LockAccess {

    /**
     * [LockStatus.contentLocked], or true whatever the session while "Erase Secured on this phone" runs or is
     * unfinished ([SecuredWipe.state] not IDLE). Memory only.
     */
    fun contentLocked(): Boolean

    /** True when [groupChatId] was opened with its password in this session ([attempt] with [LockPurpose.GROUP_OPEN]). */
    fun groupOpened(groupChatId: Long): Boolean

    /** The chat screen closed: the group is locked again. */
    fun closeGroup(groupChatId: Long)

    /**
     * The one entry point for a secret typed into Secured (see [SecuredLock]): duress code first (erase, [LockAnswer.WIPED]),
     * then the count on disk for a counted [purpose], then [check]. [LockPurpose.GROUP_OPEN] that ends OPENED marks
     * [groupChatId] open for the session. [typed] is not overwritten here: the caller owns it.
     *
     * @param groupChatId the group for [LockPurpose.GROUP_OPEN]; null otherwise.
     * @throws java.io.IOException when a counted attempt couldn't be written (it was not checked).
     */
    fun attempt(purpose: LockPurpose, groupChatId: Long?, typed: CharArray, check: (CharArray) -> Boolean): LockAnswer

    /**
     * The locked link stored for a group whose "password to join" is on (this phone is its owner). Null only when the
     * lock has been read and holds none for this group.
     *
     * @throws java.io.IOException when the lock can't say right now: still loading, unreadable (BROKEN, which a passing
     *   Keystore error also gives), or being erased. "Not known" is never "none": on it a caller must not delete,
     *   replace or hand out any link of the group; it leaves the group as it is and asks again later.
     */
    @Throws(java.io.IOException::class)
    fun joinLink(groupChatId: Long): String?

    /**
     * Stores ([lockedLink]) or forgets (null) a group's locked link.
     * @throws java.io.IOException when it couldn't be written.
     */
    fun setJoinLink(groupChatId: Long, lockedLink: String?)

    /** Called (any thread) whenever [contentLocked] or a group's open mark changes, so the engine publishes its chats again. */
    fun setSessionListener(listener: (() -> Unit)?)

    companion object {
        /** A build or test with no lock: nothing is ever locked, nothing is stored, every attempt just runs its check. */
        @JvmField
        val NONE: LockAccess = object : LockAccess {
            override fun contentLocked() = false
            override fun groupOpened(groupChatId: Long) = true
            override fun closeGroup(groupChatId: Long) {}
            override fun attempt(purpose: LockPurpose, groupChatId: Long?, typed: CharArray, check: (CharArray) -> Boolean) =
                if (check(typed)) LockAnswer.OPENED else LockAnswer(LockAnswer.Result.WRONG)
            override fun joinLink(groupChatId: Long): String? = null
            override fun setJoinLink(groupChatId: Long, lockedLink: String?) {}
            override fun setSessionListener(listener: (() -> Unit)?) {}
        }
    }
}
