package app.encrogram.core.internal

import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MemberRole.ADMIN
import app.encrogram.core.api.MemberRole.MEMBER
import app.encrogram.core.api.MemberRole.MODERATOR
import app.encrogram.core.api.MemberRole.OBSERVER
import app.encrogram.core.api.MemberRole.OWNER
import app.encrogram.core.api.MemberStatus
import app.encrogram.core.api.MessageStatus
import app.encrogram.core.api.ReportReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** P11: who may block whom (for themselves, for everyone) and which messages can be reported, before anything is sent. */
class SafetyRulesTest {

    private fun m(id: Long, role: MemberRole, status: MemberStatus = MemberStatus.CONNECTED, isMe: Boolean = false, pending: Boolean = false) =
        CoreMember(id, "n$id", role, status, isMe, null, active = status == MemberStatus.CONNECTED, pending = pending)

    private fun me(role: MemberRole, status: MemberStatus = MemberStatus.CONNECTED) = m(1, role, status, isMe = true)

    @Test
    fun blockForMe() {
        for (mine in listOf(OBSERVER, MEMBER)) for (theirs in MemberRole.values()) {
            assertNull("$mine hides $theirs", GroupRules.blockForMeRefusal(me(mine), m(5, theirs), blocked = true))
        }
        // Moderators and up block for everyone instead (the core's own rule for /block, Commands.hs:2041)...
        for (mine in listOf(MODERATOR, ADMIN, OWNER)) {
            assertEquals(ErrorMapper.BLOCK_FOR_ME_MODERATORS, GroupRules.blockForMeRefusal(me(mine), m(5, MEMBER), blocked = true))
            // ...but can show again someone they hid before a promotion.
            assertNull(GroupRules.blockForMeRefusal(me(mine), m(5, MEMBER), blocked = false))
        }
        assertEquals(ErrorMapper.BLOCK_SELF, GroupRules.blockForMeRefusal(me(MEMBER), me(MEMBER), blocked = true))
        assertEquals(ErrorMapper.BLOCK_SELF, GroupRules.blockForMeRefusal(me(MEMBER), m(1, MEMBER), blocked = false))
        assertEquals(ErrorMapper.MEMBER_GONE, GroupRules.blockForMeRefusal(me(MEMBER), null, blocked = true))
        assertEquals(ErrorMapper.NOT_A_MEMBER, GroupRules.blockForMeRefusal(null, m(5, MEMBER), blocked = true))
        // Local only: a member who left still has messages to hide, and so does someone who left the group.
        assertNull(GroupRules.blockForMeRefusal(me(MEMBER), m(5, MEMBER, MemberStatus.LEFT), blocked = true))
        assertNull(GroupRules.blockForMeRefusal(me(MEMBER, MemberStatus.LEFT), m(5, MEMBER), blocked = true))
    }

    @Test
    fun blockForAll() {
        assertNull(GroupRules.blockForAllRefusal(me(MODERATOR), m(5, MEMBER)))
        assertNull(GroupRules.blockForAllRefusal(me(MODERATOR), m(5, MODERATOR)))
        assertNull(GroupRules.blockForAllRefusal(me(ADMIN), m(5, ADMIN)))
        assertNull(GroupRules.blockForAllRefusal(me(OWNER), m(5, OWNER)))
        assertNull(GroupRules.blockForAllRefusal(me(ADMIN), m(5, OBSERVER, MemberStatus.INVITED)))
        // Moderator or higher, and at least their role (Commands.hs:2975).
        for (mine in listOf(OBSERVER, MEMBER)) assertEquals(ErrorMapper.ONLY_MODERATORS_BLOCK, GroupRules.blockForAllRefusal(me(mine), m(5, OBSERVER)))
        assertEquals(ErrorMapper.ONLY_MODERATORS_BLOCK, GroupRules.blockForAllRefusal(me(MODERATOR), m(5, ADMIN)))
        assertEquals(ErrorMapper.ONLY_MODERATORS_BLOCK, GroupRules.blockForAllRefusal(me(ADMIN), m(5, OWNER)))
        // Never ourselves (:2969), never someone pending approval (:2974), never someone gone.
        assertEquals(ErrorMapper.BLOCK_SELF, GroupRules.blockForAllRefusal(me(OWNER), me(OWNER)))
        assertEquals(ErrorMapper.MEMBER_PENDING, GroupRules.blockForAllRefusal(me(OWNER), m(5, MEMBER, MemberStatus.CONNECTING, pending = true)))
        assertEquals(ErrorMapper.MEMBER_GONE, GroupRules.blockForAllRefusal(me(OWNER), null))
        assertEquals(ErrorMapper.MEMBER_GONE, GroupRules.blockForAllRefusal(me(OWNER), m(5, MEMBER, MemberStatus.REMOVED)))
        // It is sent to everyone: we must be a connected member.
        assertEquals(ErrorMapper.NOT_JOINED, GroupRules.blockForAllRefusal(me(ADMIN, MemberStatus.INVITED), m(5, MEMBER)))
        assertEquals(ErrorMapper.NOT_A_MEMBER, GroupRules.blockForAllRefusal(me(ADMIN, MemberStatus.LEFT), m(5, MEMBER)))
        assertEquals(ErrorMapper.NOT_A_MEMBER, GroupRules.blockForAllRefusal(null, m(5, MEMBER)))
    }

    private fun item(
        outgoing: Boolean = false,
        isMessage: Boolean = true,
        shared: Boolean = true,
        deleted: Boolean = false,
        earlierOwn: Boolean = false,
        local: Boolean = false,
        report: ReportReason? = null,
        blockedSender: Boolean = false,
        type: String? = "text",
    ) = CoreItem(
        chatId = CoreJson.groupChatId(3), itemId = 12, outgoing = outgoing, isMessage = isMessage, text = "", timeMs = 1,
        statusTag = "rcvRead", status = MessageStatus.DELIVERED, unread = false, msgContentType = type, deleted = deleted,
        shared = shared, earlierOwn = earlierOwn, local = local, report = report, blockedSender = blockedSender,
    )

    @Test
    fun whatCanBeReported() {
        assertNull(GroupRules.reportRefusal(item()))
        assertNull(GroupRules.reportRefusal(item(type = "image")))
        // Someone you hid still can be: the message is on this phone.
        assertNull(GroupRules.reportRefusal(item(blockedSender = true)))
        assertEquals(ErrorMapper.REPORT_OWN, GroupRules.reportRefusal(item(outgoing = true)))
        assertEquals(ErrorMapper.REPORT_OWN, GroupRules.reportRefusal(item(earlierOwn = true)))
        assertEquals(ErrorMapper.REPORT_OWN, GroupRules.reportRefusal(item(local = true)))
        assertEquals(ErrorMapper.REPORT_CANT, GroupRules.reportRefusal(item(isMessage = false, type = null)))
        assertEquals(ErrorMapper.REPORT_CANT, GroupRules.reportRefusal(item(report = ReportReason.SPAM, type = "report")))
        assertEquals(ErrorMapper.REPORT_CANT, GroupRules.reportRefusal(item(deleted = true)))
        assertEquals(ErrorMapper.REPORT_CANT, GroupRules.reportRefusal(item(shared = false)))
        // An admin's placeholder holds nothing to quote.
        assertEquals(ErrorMapper.REPORT_CANT, GroupRules.reportRefusal(item(blockedSender = true, type = null)))
    }
}
