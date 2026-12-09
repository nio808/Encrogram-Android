package app.encrogram.core.lock

import app.encrogram.core.api.LockAnswer

/**
 * The lock's own rule for a group's "password to open", seen from a caller that asks for the open before the attempt
 * can run (the engine posts it to its thread, then to the phrase thread). [LockService] alone keeps the count and decides
 * the mark; the caller only carries the count from the moment it was asked (review rk5, finding 2):
 *
 * | Close | Mark |
 * |---|---|
 * | none since [closesOf] was read | the group is marked open (as [LockAccess.attempt][app.encrogram.core.api.LockAccess.attempt]) |
 * | any since then: before the attempt began, during the key stretch, or before the mark | not marked; the answer is still OPENED |
 *
 * Internal: the contract's [app.encrogram.core.api.LockAccess] stays as it is. A lock that isn't one of these (the
 * build with no lock, whose groups are always open) needs no baseline.
 */
internal interface GroupCloses {

    /** How many times [groupChatId] was closed so far. Memory only, any thread: read when the open is asked. */
    fun closesOf(groupChatId: Long): Long

    /**
     * [app.encrogram.core.api.LockPurpose.GROUP_OPEN] through the one entry point, with [closedAt] read by [closesOf] when the open was asked:
     * a close from then on keeps the group closed. Blocks, as `LockAccess.attempt` does; same answers and IOException.
     */
    fun attemptGroupOpen(groupChatId: Long, typed: CharArray, closedAt: Long, check: (CharArray) -> Boolean): LockAnswer
}
