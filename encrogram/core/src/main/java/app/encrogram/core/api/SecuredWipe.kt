package app.encrogram.core.api

/**
 * "Erase Secured on this phone" (owner, 7 December 2026; research/locks-and-duress.md section 3.4): what the duress
 * code runs, and what "Forgot passcode" offers. Local and offline. Not [SecuredEngine.deleteSecured] (that one tells
 * our relays and ends the profile for good) and wider than [SecuredEngine.resetSecured] (which keeps the plan).
 *
 * One object per process, a peer of [SecuredPlan], [SecuredLock] and [SecuredEngine]; it works whatever state those
 * are in.
 *
 * What it removes, always: the Secured profile, chats, files and keys on this phone, the plan on this phone, the
 * passcode and duress code, and Secured's own settings. With [WipeReach.EVERYTHING] (the duress code; owner, 8 December
 * 2026: "erase shall erase everything fully, no way to get it at all") also the 12-word backup on our server, so the
 * recovery phrase restores nothing. What no wipe can remove: what other people's phones already hold (messages sent, the
 * name in their lists and groups: a dead contact nobody can use again), and anything of Telegram's.
 *
 * Rules every implementation keeps:
 * - Order: a "wipe pending" marker outside the Secured folder is written and synced first; then every key is
 *   destroyed; then everything is stopped; then the files and settings are deleted; then the marker is removed. A step
 *   that fails is logged and the wipe goes on; the marker then stays so the next start tries again.
 * - While a wipe runs, no store writes or makes a key again (one latch all stores honour).
 * - A process that dies midway finishes the wipe at its next start, before anything opens a store
 *   ([SecuredWipes.install]).
 * - Only after the wipe: one best-effort call that frees this phone's place in the plan, from values held in memory.
 *   Never before, and never from the marker.
 * - [WipeReach.EVERYTHING]: before any key is destroyed, a note of what is owed on our server (the backup's server id
 *   and every id still queued for deletion: no key, no word, nothing of a chat) is written and synced beside the
 *   marker, outside the Secured folder. The server copy is then deleted without condition (a phone that still holds
 *   the profile uploads again by itself): right after the wipe when there is a connection, else by a system job as soon
 *   as the phone has one, also when the app is not opened (a force-stopped app: at its next start), and at every later
 *   start, until our server answers; only then is the note removed. A phone that never connects again never sends it.
 *   A wipe never waits for the network.
 * - Afterwards the app is as after a first install: [SecuredEngine.state] is NEEDS_PROFILE (or NEEDS_PLAN in a build
 *   with the paid gate), [SecuredPlan.status] NO_PLAN or NOT_REQUIRED, [SecuredLock.status] OFF.
 */
interface SecuredWipe {

    /** [state] is not [WipeState.IDLE]: nothing of Secured is shown, opened or made. Memory only. */
    fun wiping(): Boolean

    /**
     * Where the wipe stands (the table at [WipeState]). Memory only. The default serves a wipe that only knows
     * [wiping] (tests).
     */
    fun state(): WipeState = if (wiping()) WipeState.RUNNING else WipeState.IDLE

    /**
     * Erases Secured on this phone and, with [WipeReach.EVERYTHING], its backup on our server. A wipe joined while one
     * runs, or run again after an unfinished one, never narrows what the first one owed: the note is already written.
     * Otherwise as [wipe] below.
     */
    fun wipe(reach: WipeReach, callback: SecuredCallback<Unit>)

    /**
     * [wipe] with [WipeReach.THIS_PHONE]: "Forgot passcode" and the unreadable-lock page, whose text promises that the
     * recovery phrase still restores the profile. Ok when the stores are empty and reopened; Err [SecuredError.Kind.STORAGE] when
     * something couldn't be deleted (the keys are gone all the same, and the next start tries again). A second call
     * while one runs joins it. The callback arrives on the main thread.
     */
    fun wipe(callback: SecuredCallback<Unit>) = wipe(WipeReach.THIS_PHONE, callback)

    /** Told on the main thread when a wipe starts (drop drafts, pending links and open screens) and when it ends. */
    fun addListener(listener: WipeListener)

    fun removeListener(listener: WipeListener)
}

/** How far one erase reaches ([SecuredWipe.wipe]). */
enum class WipeReach {
    /** This phone only: the 12-word backup on our server stays, and the recovery phrase can restore the profile. */
    THIS_PHONE,

    /** This phone and the backup on our server: nothing can bring the profile back. What the duress code runs. */
    EVERYTHING,
}

/**
 * The wipe as the screens and the engine read it ([SecuredWipe.state]).
 *
 * | State      | Means                                                                 | Leaves by                                  |
 * |------------|-----------------------------------------------------------------------|--------------------------------------------|
 * | IDLE       | no wipe runs and none is owed                                         | [SecuredWipe.wipe] (or the duress code)    |
 * | RUNNING    | a wipe runs, its own retries included                                 | by itself: IDLE, or UNFINISHED             |
 * | UNFINISHED | a wipe ended (in this process, or in one that died) with something    | [SecuredWipe.wipe] again (the screens      |
 * |            | left; its marker is still on disk and nothing runs now                | offer it), or the next start               |
 *
 * While not IDLE the engine makes and restores no profile: the marker is still on disk, and the next start would
 * erase whatever was made over it. The core retries by itself (several passes inside one wipe, and once after a start
 * that found a marker it couldn't finish); UNFINISHED is what is left when those didn't get everything.
 */
enum class WipeState { IDLE, RUNNING, UNFINISHED }

interface WipeListener {
    /** A wipe has started: show nothing of Secured from now on. */
    fun onWipeStarted() {}

    /** The wipe ended: [SecuredWipe.state] is IDLE (the stores are empty again), or UNFINISHED and [error] says so. */
    fun onWipeEnded(error: SecuredError?) {}
}
