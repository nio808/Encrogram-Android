package app.encrogram.core.background

/**
 * What the one combined notification counts: unseen incoming messages per chat, and new contact requests (D12) by
 * request id. Counts and ids only, in memory (a process restart starts the count again, which can only undercount).
 * A request stops counting once it is answered ([retainRequests]) or the list is opened ([clearAll]): the list is
 * where it shows. Pure so a JVM test can pin it down.
 */
internal class UnreadTracker {
    private val counts = LinkedHashMap<Long, Int>()
    private val requests = LinkedHashSet<Long>()

    @Synchronized fun add(chatId: Long) { counts[chatId] = (counts[chatId] ?: 0) + 1 }
    @Synchronized fun clear(chatId: Long) { counts.remove(chatId) }
    @Synchronized fun clearAll() {
        counts.clear()
        requests.clear()
    }
    @Synchronized fun total(): Int = counts.values.sum()
    @Synchronized fun chats(): Int = counts.size

    /** A new contact request, [requestId] as listed by the engine. */
    @Synchronized fun addRequest(requestId: Long) { requests.add(requestId) }

    /** Only the requests still waiting ([waiting]) keep counting. True when one went (accepted or rejected). */
    @Synchronized fun retainRequests(waiting: Set<Long>): Boolean = requests.retainAll(waiting)
    @Synchronized fun requests(): Int = requests.size

    /** Nothing left to show: no unseen message and no new request. */
    @Synchronized fun isEmpty(): Boolean = counts.isEmpty() && requests.isEmpty()

    /** The chat to open on tap when every unseen message is from one chat and no request waits, else null (the list). */
    @Synchronized fun singleChat(): Long? = if (counts.size == 1 && requests.isEmpty()) counts.keys.first() else null

    /** The notification's text and its lock-screen version, from one consistent reading of the counts. */
    @Synchronized fun text(): String = NotificationText.combinedText(total(), chats(), requests.size)
    @Synchronized fun publicText(): String = NotificationText.publicText(total(), requests.size)
}
