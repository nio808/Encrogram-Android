package app.encrogram.core.internal

import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MessagePage
import app.encrogram.core.api.MessageStatus
import app.encrogram.core.api.ReportReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P11: reports merged into a page of the group's main chat for moderators. Ids and times are chosen so the core's
 * order (item time, then id) and our order (id) agree, as they do for a group's own items.
 */
class ReportRowsTest {

    private val chat = CoreJson.groupChatId(3)

    private fun msg(id: Long) = CoreItem(chat, id, false, true, "m$id", id * 1000, "rcvRead", MessageStatus.DELIVERED, false)

    private fun rep(id: Long, live: Boolean = true) =
        CoreItem(chat, id, false, true, "", id * 1000, "rcvNew", MessageStatus.DELIVERED, false, report = if (live) ReportReason.SPAM else null)

    private fun ids(items: List<CoreItem>) = items.map { it.itemId }

    @Test
    fun aShortPageTakesEveryReport() {
        // Main page: 3 of 10 asked, so the chat ends there in both directions it could go.
        val main = listOf(msg(10), msg(20), msg(30))
        val merged = ReportRows.merge(main, listOf(rep(5), rep(25), rep(35)), MessagePage(10), coreCount = 10)
        assertEquals(listOf(5L, 10L, 20L, 25L, 30L, 35L), ids(merged))
    }

    @Test
    fun aFullPageKeepsOnlyReportsInsideItsSpan() {
        val main = (10L..14L).map { msg(it * 10) }   // 100..140, full (coreCount 5)
        val reports = listOf(rep(90), rep(115), rep(145))
        // Last page: older than its oldest message comes with the next page; newer is the newest anyway.
        assertEquals(listOf(100L, 110L, 115L, 120L, 130L, 140L, 145L), ids(ReportRows.merge(main, reports, MessagePage(5), 5)))
        // Before: the cursor bounds the newer side for both pages.
        assertEquals(listOf(100L, 110L, 115L, 120L, 130L, 140L, 145L),
            ids(ReportRows.merge(main, reports, MessagePage(5, beforeId = 150), 5)))
        // After: the cursor bounds the older side; newer than the newest message waits for the next page.
        assertEquals(listOf(90L, 100L, 110L, 115L, 120L, 130L, 140L),
            ids(ReportRows.merge(main, reports, MessagePage(5, afterId = 80), 5)))
    }

    @Test
    fun aroundAPivotEachSideCountsOnItsOwn() {
        // Two before the pivot (120), two after, coreCount 2: both sides full.
        val main = listOf(msg(100), msg(110), msg(120), msg(130), msg(140))
        val reports = listOf(rep(90), rep(125), rep(150))
        assertEquals(listOf(100L, 110L, 120L, 125L, 130L, 140L), ids(ReportRows.merge(main, reports, MessagePage(4, aroundId = 120), 2)))
        // The older side came back short: the chat starts there.
        val short = listOf(msg(110), msg(120), msg(130), msg(140))
        assertEquals(listOf(90L, 110L, 120L, 125L, 130L, 140L), ids(ReportRows.merge(short, reports, MessagePage(4, aroundId = 120), 2)))
        // Jumping to a report: the core puts the pivot on the main page too; it appears once.
        val onReport = listOf(msg(110), msg(120), rep(125), msg(130), msg(140))
        assertEquals(listOf(110L, 120L, 125L, 130L, 140L), ids(ReportRows.merge(onReport, listOf(rep(125)), MessagePage(4, aroundId = 125), 2)))
    }

    @Test
    fun deletedReportsAndPagesWithoutReportsStayAsTheyAre() {
        val main = listOf(msg(10), msg(20))
        assertSame(main, ReportRows.merge(main, listOf(rep(15, live = false)), MessagePage(10), 10))
        assertSame(main, ReportRows.merge(main, emptyList(), MessagePage(10), 10))
        assertEquals(listOf(15L), ids(ReportRows.merge(emptyList(), listOf(rep(15)), MessagePage(10, beforeId = 40), 10)))
    }

    @Test
    fun onlyModeratorsAndUpSeeReports() {
        assertFalse(ReportRows.visibleTo(null))
        assertFalse(ReportRows.visibleTo(MemberRole.OBSERVER))
        assertFalse(ReportRows.visibleTo(MemberRole.MEMBER))
        for (r in listOf(MemberRole.MODERATOR, MemberRole.ADMIN, MemberRole.OWNER)) assertTrue(ReportRows.visibleTo(r))
        val items = listOf(msg(10), rep(15), msg(20))
        assertEquals(listOf(10L, 20L), ids(ReportRows.forRole(items, MemberRole.MEMBER)))
        assertEquals(listOf(10L, 20L), ids(ReportRows.forRole(items, null)))
        assertSame(items, ReportRows.forRole(items, MemberRole.MODERATOR))
    }
}
