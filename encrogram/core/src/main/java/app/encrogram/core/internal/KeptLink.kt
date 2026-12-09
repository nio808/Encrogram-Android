package app.encrogram.core.internal

import app.encrogram.core.api.LockAccess

/**
 * What the lock says of a group's kept locked link ([LockAccess.joinLink]): three answers, because "not known" is never
 * "none" (review rk4, finding 1). On [Unknown] the engine deletes, replaces, forgets and hands out no link of the group,
 * and asks again later; leaving or deleting the group is the one exception (its forget is still tried, best effort).
 */
internal sealed class KeptLink {
    /** The lock can't say right now: its file still loading, unreadable (BROKEN) or being erased. */
    object Unknown : KeptLink()

    /** Read: this phone keeps no locked link for the group. */
    object None : KeptLink()

    /** Read: this phone keeps [link], the group's locked link (it set the password to join). */
    class Kept(val link: String) : KeptLink()

    companion object {
        /** [lock]'s answer for [groupChatId]. A lock that throws anything is [Unknown] (fail closed). */
        fun of(lock: LockAccess, groupChatId: Long): KeptLink = try {
            lock.joinLink(groupChatId)?.let { Kept(it) } ?: None
        } catch (e: Exception) {
            Unknown
        }
    }
}
