package app.encrogram.core.internal

import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MessagePage

/**
 * Where member reports appear (product v1, P11). A report travels only to the group's moderators, admins and owners,
 * and the core stores it in the reporter's support scope (Internal.hs:1822-1826, :1864-1867), never in the group's
 * main chat that `/_get chat #g` pages (Store/Messages.hs:1530-1535). Encrogram has no separate "reports" screen: for
 * moderators and up, reports are rows of the group chat itself, at their time, quoting the reported message. A page
 * of the main chat gets the reports from `/_get chat #g content=report` with the same cursor ([Commands.getReports])
 * merged in ([merge]); a live one arrives as newChatItems ([SafetyJson.scopedReportChatId]). Everyone else never sees
 * one, their own included. Pure.
 */
internal object ReportRows {

    /** Reports are rows for moderators and up only. */
    fun visibleTo(role: MemberRole?): Boolean = role != null && role >= MemberRole.MODERATOR

    /** [items] without report rows, unless [role] may see them. */
    fun forRole(items: List<CoreItem>, role: MemberRole?): List<CoreItem> =
        if (visibleTo(role) || items.none { it.report != null }) items else items.filter { it.report == null }

    /**
     * A main-chat page ([main], as parsed) with the live reports of a report page fetched with the same cursor and
     * [coreCount] merged in, oldest first by item id like [CoreJson.parseChatItemsOfChat]. Only reports inside the span
     * the main page covers are kept, so paging on from either end never skips a main message: on a side where the main
     * page came back full (it hit [coreCount]), nothing beyond its last item is taken; a side the cursor bounds is
     * shared by both pages; a side where the main page came back short has nothing more, so every report there is
     * taken. A report page holds at most [coreCount] reports per side, more than the UI's window ([InputRules.pageWindow]),
     * so reports it left out always fall outside what is shown. Duplicates (the `around` pivot) are dropped.
     */
    fun merge(main: List<CoreItem>, reports: List<CoreItem>, page: MessagePage, coreCount: Int): List<CoreItem> {
        val known = main.mapTo(HashSet()) { it.itemId }
        val live = reports.filter { it.report != null && it.itemId !in known }
        if (live.isEmpty()) return main
        val order = CoreJson.ITEM_ORDER
        val sorted = main.sortedWith(order)
        var olderFull: Boolean
        var newerFull: Boolean
        when {
            page.afterId != null -> {
                olderFull = false
                newerFull = main.size >= coreCount
            }
            page.aroundId != null -> {
                val pivot = main.firstOrNull { it.itemId == page.aroundId }
                if (pivot == null) {
                    // Not on the page: keep only what lies between its ends.
                    olderFull = true
                    newerFull = true
                } else {
                    olderFull = main.count { order.compare(it, pivot) < 0 } >= coreCount
                    newerFull = main.count { order.compare(it, pivot) > 0 } >= coreCount
                }
            }
            else -> {
                olderFull = main.size >= coreCount
                newerFull = false
            }
        }
        if (sorted.isEmpty()) {
            olderFull = false
            newerFull = false
        }
        val oldest = if (olderFull) sorted.first() else null
        val newest = if (newerFull) sorted.last() else null
        val inSpan = live.filter { r ->
            (oldest == null || order.compare(r, oldest) >= 0) && (newest == null || order.compare(r, newest) <= 0)
        }
        if (inSpan.isEmpty()) return main
        return (main + inSpan).sortedBy { it.itemId }
    }
}
