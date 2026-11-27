package app.encrogram.core.internal

import app.encrogram.core.api.GroupMember
import app.encrogram.core.api.ItemAction
import app.encrogram.core.api.MessagePage
import app.encrogram.core.api.ReportReason
import app.encrogram.core.api.SAVED_MESSAGES_CHAT_ID
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredMessage
import app.encrogram.core.background.SecuredService
import app.encrogram.core.internal.FakeCore.Companion.OK
import app.encrogram.core.internal.FakeCore.Companion.chatsReply
import app.encrogram.core.internal.FakeCore.Companion.contact
import app.encrogram.core.internal.FakeCore.Companion.group
import app.encrogram.core.internal.FakeCore.Companion.groupInfo
import app.encrogram.core.internal.FakeCore.Companion.rcv
import app.encrogram.core.internal.FakeCore.Companion.result
import app.encrogram.core.internal.SafetySamples.aChatItem
import app.encrogram.core.internal.SafetySamples.apiChat
import app.encrogram.core.internal.SafetySamples.bob
import app.encrogram.core.internal.SafetySamples.bobHidden
import app.encrogram.core.internal.SafetySamples.carol
import app.encrogram.core.internal.SafetySamples.dan
import app.encrogram.core.internal.SafetySamples.item
import app.encrogram.core.internal.SafetySamples.newItems
import app.encrogram.core.internal.SafetySamples.quote
import app.encrogram.core.internal.SafetySamples.report
import app.encrogram.core.internal.SafetySamples.text
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

/**
 * P11 through the engine on the fake core (A11 harness): the block and report commands and their refusals, report
 * rows for moderators only (pages and events), blocked members' rows (never notify, never unread), and that a report's
 * comment never reaches a log line.
 */
class SafetyEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: EngineHarness
    private val core get() = h.core
    private val chat = CoreJson.groupChatId(3)
    private val logs = CopyOnWriteArrayList<String>()
    private var info = groupInfo()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { logs.add(it) }
        h = EngineHarness(tmp.newFolder("nobackup"))
    }

    @After
    fun tearDown() {
        SecuredLog.testSink = null
        h.close()
    }

    private fun startAs(myRole: String) {
        info = groupInfo(myRole = myRole, myStatus = if (myRole == "owner") "creator" else "connected")
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(info))
        core.exact("/_members #3", SafetySamples.members(info, bob, carol, dan))
        h.startRunning()
    }

    private fun <T> answer(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        h.awaitIdle()
        return a
    }

    // ---- block for me ------------------------------------------------------------------------------------------------

    @Test
    fun aMemberHidesSomeoneOnThisPhoneOnly() {
        startAs("member")
        core.prefix("/_member settings ", OK)
        val a = answer<Unit> { h.engine.blockMemberForMe(chat, 5, true, it) }
        assertEquals(Unit, a.value())
        assertEquals(listOf("""/_member settings #3 5 {"showMessages":false}"""), core.sent("/_member settings ").map { it.cmd })
        assertEquals("the callback runs on the main thread", listOf("test-main"), a.threads)
        assertTrue("nothing is sent to the group", core.sent("/_block").isEmpty())

        val shown = answer<Unit> { h.engine.blockMemberForMe(chat, 5, false, it) }
        assertEquals(Unit, shown.value())
        assertEquals("""/_member settings #3 5 {"showMessages":true}""", core.sent("/_member settings ").last().cmd)
    }

    @Test
    fun hidingIsRefusedForYourselfAndForModerators() {
        startAs("member")
        val self = answer<Unit> { h.engine.blockMemberForMe(chat, 1, true, it) }
        assertEquals(Kind.NOT_ALLOWED, self.error().kind)
        assertEquals(ErrorMapper.BLOCK_SELF, self.error().message)
        val gone = answer<Unit> { h.engine.blockMemberForMe(chat, 99, true, it) }
        assertEquals(ErrorMapper.MEMBER_GONE, gone.error().message)
        assertTrue(core.sent("/_member settings ").isEmpty())
    }

    @Test
    fun aModeratorBlocksForEveryoneInstead() {
        startAs("moderator")
        val a = answer<Unit> { h.engine.blockMemberForMe(chat, 5, true, it) }
        assertEquals(Kind.NOT_ALLOWED, a.error().kind)
        assertEquals(ErrorMapper.BLOCK_FOR_ME_MODERATORS, a.error().message)
        assertTrue(core.sent("/_member settings ").isEmpty())

        core.prefix("/_block ", result("membersBlockedForAllUser"))
        val all = answer<Unit> { h.engine.blockMemberForAll(chat, 5, true, it) }
        assertEquals(Unit, all.value())
        assertEquals(listOf("/_block #3 5 blocked=on"), core.sent("/_block ").map { it.cmd })
        val undo = answer<Unit> { h.engine.blockMemberForAll(chat, 5, false, it) }
        assertEquals(Unit, undo.value())
        assertEquals("/_block #3 5 blocked=off", core.sent("/_block ").last().cmd)

        // Never someone above us (Dan is an admin), never ourselves.
        val above = answer<Unit> { h.engine.blockMemberForAll(chat, 7, true, it) }
        assertEquals(ErrorMapper.ONLY_MODERATORS_BLOCK, above.error().message)
        val self = answer<Unit> { h.engine.blockMemberForAll(chat, 1, true, it) }
        assertEquals(ErrorMapper.BLOCK_SELF, self.error().message)
        assertEquals(2, core.sent("/_block ").size)
    }

    @Test
    fun aMemberCantBlockForEveryone() {
        startAs("member")
        val a = answer<Unit> { h.engine.blockMemberForAll(chat, 5, true, it) }
        assertEquals(Kind.NOT_ALLOWED, a.error().kind)
        assertEquals(ErrorMapper.ONLY_MODERATORS_BLOCK, a.error().message)
        assertTrue(core.sent("/_block ").isEmpty())
    }

    @Test
    fun theCoresBlockErrorsAreReadable() {
        startAs("owner")
        core.prefix("/_block ", SafetySamples.commandError("can't block/unblock members pending approval"))
        val a = answer<Unit> { h.engine.blockMemberForAll(chat, 5, true, it) }
        assertEquals(Kind.NOT_ALLOWED, a.error().kind)
        assertEquals(ErrorMapper.MEMBER_PENDING, a.error().message)
    }

    // ---- reports -----------------------------------------------------------------------------------------------------

    @Test
    fun aMemberReportsSomeoneElsesMessage() {
        startAs("member")
        core.exact("/_get chat #3 around=12 count=1", apiChat(info, item(12, text("buy pills now"), from = bob)))
        core.prefix("/_report ", newItems(aChatItem(info, item(40, report("he sells pills", dir = "snd"), from = null), scope = true)))
        val a = answer<Unit> { h.engine.reportMessage(chat, 12, ReportReason.SPAM, "  he sells pills 💊 ", it) }
        assertEquals(Unit, a.value())
        // Emoji can't cross JNI in plain text: dropped; the rest as typed.
        assertEquals(listOf("/_report #3 12 reason=spam he sells pills"), core.sent("/_report ").map { it.cmd })
        assertEquals(listOf("test-main"), a.threads)
        // The reply's item is our own report in our support scope: nothing reaches the chat or the list.
        assertTrue(h.listener.received.isEmpty())
        assertFalse("the comment never reaches a log", logs.any { it.contains("pills") })

        val bare = answer<Unit> { h.engine.reportMessage(chat, 12, ReportReason.COMMUNITY_RULES, "", it) }
        assertEquals(Unit, bare.value())
        assertEquals("/_report #3 12 reason=community", core.sent("/_report ").last().cmd)
    }

    @Test
    fun whatCantBeReported() {
        startAs("member")
        core.exact("/_get chat #3 around=13 count=1", apiChat(info, item(13, text("mine", "snd"), from = null)))
        core.exact(
            "/_get chat #3 around=14 count=1",
            apiChat(info, item(14, """{"type":"rcvGroupFeature","groupFeature":"reactions","preference":{"enable":"on"}}""", from = bob)),
        )
        val own = answer<Unit> { h.engine.reportMessage(chat, 13, ReportReason.SPAM, "", it) }
        assertEquals(Kind.NOT_ALLOWED, own.error().kind)
        assertEquals(ErrorMapper.REPORT_OWN, own.error().message)
        val service = answer<Unit> { h.engine.reportMessage(chat, 14, ReportReason.SPAM, "", it) }
        assertEquals(ErrorMapper.REPORT_CANT, service.error().message)
        val saved = answer<Unit> { h.engine.reportMessage(SAVED_MESSAGES_CHAT_ID, 1, ReportReason.SPAM, "", it) }
        assertEquals(Kind.NOT_ALLOWED, saved.error().kind)
        assertEquals(ErrorMapper.NOT_IN_SAVED, saved.error().message)
        val contact = answer<Unit> { h.engine.reportMessage(5, 40, ReportReason.SPAM, "", it) }
        assertEquals(ErrorMapper.REPORT_GROUPS_ONLY, contact.error().message)
        val long = answer<Unit> { h.engine.reportMessage(chat, 12, ReportReason.OTHER, "x".repeat(InputRules.MAX_REPORT_COMMENT_CHARS + 1), it) }
        assertEquals(Kind.UNKNOWN, long.error().kind)
        assertEquals(ErrorMapper.REPORT_COMMENT_LENGTH, long.error().message)
        assertTrue(core.sent("/_report ").isEmpty())
    }

    @Test
    fun aGroupWithNobodyToReceiveReports() {
        startAs("member")
        core.exact("/_get chat #3 around=12 count=1", apiChat(info, item(12, text("x"), from = bob)))
        core.prefix("/_report ", SafetySamples.commandError("no admins support this message"))
        val a = answer<Unit> { h.engine.reportMessage(chat, 12, ReportReason.PROFILE, "secret note", it) }
        assertEquals(Kind.NOT_ALLOWED, a.error().kind)
        assertEquals(ErrorMapper.REPORT_NO_RECIPIENTS, a.error().message)
        assertFalse(logs.any { it.contains("secret") })
    }

    // ---- report rows: moderators only ------------------------------------------------------------------------------

    private fun scriptPages() {
        core.prefix("/_get chat #3 count=", apiChat(info, item(10, text("buy pills"), from = bob), item(11, text("hi"), from = carol)))
        core.prefix(
            "/_get chat #3 content=report ",
            apiChat(info, item(20, report("selling", "content"), from = carol, itemText = "report content: selling", quoted = quote(10, "buy pills"))),
        )
    }

    @Test
    fun moderatorsSeeReportsInTheChatAtTheirTime() {
        startAs("moderator")
        scriptPages()
        val page = answer<List<SecuredMessage>> { h.engine.messages(chat, MessagePage(50), it) }.value()
        assertEquals(listOf(10L, 11L, 20L), page.map { it.messageId })
        val r = page.last()
        assertEquals(ReportReason.ILLEGAL_CONTENT, r.report)
        assertEquals("selling", r.text)
        assertEquals(10L, r.replyTo!!.messageId)
        assertFalse(r.unread)
        assertEquals(listOf("/_get chat #3 content=report count=100"), core.sent("/_get chat #3 content=report").map { it.cmd })
        // A search reads the main chat only.
        answer<List<SecuredMessage>> { h.engine.messages(chat, MessagePage(50, search = "pills"), it) }
        assertEquals(1, core.sent("/_get chat #3 content=report").size)
    }

    @Test
    fun membersNeverSeeReports() {
        startAs("member")
        scriptPages()
        val page = answer<List<SecuredMessage>> { h.engine.messages(chat, MessagePage(50), it) }.value()
        assertEquals(listOf(10L, 11L), page.map { it.messageId })
        assertTrue(core.sent("/_get chat #3 content=report").isEmpty())

        // A live report (it never reaches a member, but a demoted moderator may still have some): not shown.
        core.push(newItems(aChatItem(info, item(21, report("x"), from = carol), scope = true)))
        h.awaitIdle()
        assertTrue(h.listener.received.isEmpty())
        core.push(SafetySamples.groupItemsDeleted(info, 21))
        h.awaitIdle()
        assertFalse(h.listener.log.any { it.startsWith("removed:") })
    }

    @Test
    fun aLiveReportReachesModeratorsAndNotifiesWithoutTouchingTheList() {
        startAs("moderator")
        val before = h.engine.chats().single { it.chatId == chat }
        core.push(newItems(aChatItem(info, item(22, report("look at this"), from = bob, quoted = quote(10, "buy pills")), scope = true)))
        h.awaitIdle()
        val m = h.listener.received.single()
        assertEquals(chat, m.chatId)
        assertEquals(ReportReason.SPAM, m.report)
        assertEquals("look at this", m.text)
        assertTrue("moderators are told, like a message", SecuredService.notifies(m))
        val after = h.engine.chats().single { it.chatId == chat }
        assertEquals(before.lastMessageText, after.lastMessageText)
        assertEquals(before.unreadCount, after.unreadCount)

        // Settled (the reported message was moderated): the row goes.
        core.push(SafetySamples.groupItemsDeleted(info, 22))
        h.awaitIdle()
        assertTrue(h.listener.log.contains("removed:[22]"))
    }

    @Test
    fun aReportShowsModeratorsTheBlockedMembersMessageItReports() {
        // D13: the report keeps its evidence; an ordinary reply quoting the same message still doesn't.
        startAs("moderator")
        val eve = SafetySamples.member(8, "Eve")
        val evidence = quote(10, "buy pills", from = bobHidden)
        core.push(newItems(aChatItem(info, item(23, report("selling", "content"), from = eve, quoted = evidence), scope = true)))
        core.push(newItems(aChatItem(info, item(24, text("agree"), from = eve, quoted = evidence))))
        h.awaitIdle()
        val (r, reply) = h.listener.received.toList()
        assertEquals(23L, r.messageId)
        assertFalse(r.replyTo!!.blockedSender)
        assertEquals("buy pills", r.replyTo!!.text)
        assertEquals(24L, reply.messageId)
        assertTrue(reply.replyTo!!.blockedSender)
        assertEquals("", reply.replyTo!!.text)
        assertFalse(logs.any { it.contains("pills") })
    }

    /** A chatItemReaction event on report row 21 (a reaction is the one changed-row path without its own gate). */
    private fun reactionOnAReport() {
        val row = item(21, report("x"), from = carol, quoted = quote(10, "buy pills", from = bobHidden))
        core.push("""{"result":{"type":"chatItemReaction","user":${FakeCore.USER},"added":true,"reaction":{
            "chatInfo":${SafetySamples.chatInfo(info)},"chatReaction":{"chatDir":{"type":"groupRcv","groupMember":$carol},
            "chatItem":$row,"sentAt":"2026-11-08T10:00:00Z","reaction":{"type":"emoji","emoji":"👍"}}}}}""")
        h.awaitIdle()
    }

    @Test
    fun aReportNeverReachesAMemberThroughAReactionEither() {
        startAs("member")
        reactionOnAReport()
        assertFalse(h.listener.log.any { it.startsWith("changed:") })
        assertTrue(h.listener.received.isEmpty())
    }

    @Test
    fun aReactionOnAReportStillReachesAModerator() {
        startAs("moderator")
        reactionOnAReport()
        assertTrue(h.listener.log.contains("changed:21"))
    }

    @Test
    fun aReportRowIsNeverRepliedToReactedToOrForwarded() {
        startAs("moderator")
        core.exact("/_get chat #3 around=20 count=1", apiChat(info, item(20, report("selling"), from = bob, quoted = quote(10, "buy pills"))))
        // Each would copy the report (or point at it) for every member, or for a contact.
        val reply = answer<SecuredMessage> { h.engine.sendMessage(chat, "ok", 20L, it) }
        assertEquals(Kind.NOT_ALLOWED, reply.error().kind)
        assertEquals(ErrorMapper.CANT_REPLY, reply.error().message)
        val react = answer<Unit> { h.engine.itemAction(chat, listOf(20L), ItemAction.React("👍", true), it) }
        assertEquals(ErrorMapper.CANT_REACT, react.error().message)
        val forward = answer<Unit> { h.engine.itemAction(chat, listOf(20L), ItemAction.ForwardTo(5), it) }
        assertEquals(ErrorMapper.CANT_FORWARD, forward.error().message)
        assertTrue(core.sent("/_send ").isEmpty())
        assertTrue(core.sent("/_reaction ").isEmpty())
        assertTrue(core.sent("/_forward ").isEmpty())
    }

    // ---- blocked members' rows ---------------------------------------------------------------------------------------

    @Test
    fun aBlockedMembersRowIsNeverForwarded() {
        // D3: hidden on this phone only, the core still holds the text and would copy it; an admin's block is a placeholder.
        startAs("member")
        core.exact("/_get chat #3 around=30 count=1", apiChat(info, item(30, text("buy now"), from = bobHidden)))
        core.exact("/_get chat #3 around=31 count=1", apiChat(info, item(31, SafetySamples.RCV_BLOCKED, from = SafetySamples.bobBlockedByAdmin)))
        for (id in listOf(30L, 31L)) {
            val forward = answer<Unit> { h.engine.itemAction(chat, listOf(id), ItemAction.ForwardTo(5), it) }
            assertEquals(Kind.NOT_ALLOWED, forward.error().kind)
            assertEquals(ErrorMapper.CANT_FORWARD, forward.error().message)
        }
        // Not even beside a message that may be passed on.
        core.exact("/_get chat #3 around=32 count=1", apiChat(info, item(32, text("hello"))))
        val mixed = answer<Unit> { h.engine.itemAction(chat, listOf(32L, 30L), ItemAction.ForwardTo(5), it) }
        assertEquals(ErrorMapper.CANT_FORWARD, mixed.error().message)
        assertTrue(core.sent("/_forward ").isEmpty())
    }

    @Test
    fun aRowThatCannotBeReadNowIsNeverForwarded() {
        // D3: fail closed. Without the row the engine can't tell it isn't a blocked member's.
        startAs("member")
        val forward = answer<Unit> { h.engine.itemAction(chat, listOf(33L), ItemAction.ForwardTo(5), it) }
        assertEquals(ErrorMapper.CANT_FORWARD, forward.error().message)
        assertTrue(core.sent("/_forward ").isEmpty())
    }

    @Test
    fun anOrdinaryGroupMessageStillForwards() {
        startAs("member")
        core.exact("/_get chat #3 around=32 count=1", apiChat(info, item(32, text("hello"))))
        core.prefix("/_forward ", FakeCore.newItems(5, 50))
        assertEquals(Unit, answer<Unit> { h.engine.itemAction(chat, listOf(32L), ItemAction.ForwardTo(5), it) }.value())
        assertEquals(listOf("/_forward @5 #3 32 ttl=default"), core.sent("/_forward ").map { it.cmd })
    }

    @Test
    fun aHiddenMembersMessageArrivesCollapsedReadAndSilent() {
        startAs("member")
        core.push(newItems(aChatItem(info, item(30, text("buy now"), from = bobHidden, itemText = "buy now", deleted = "blocked"))))
        h.awaitIdle()
        val m = h.listener.received.single()
        assertTrue(m.blockedSender)
        assertEquals("", m.text)
        assertFalse(m.unread)
        assertFalse("never notifies", SecuredService.notifies(m))
        assertEquals("read in the core, so no badge counts it", listOf("/_read chat items #3 30"), core.sent("/_read chat items ").map { it.cmd })
        val row = h.engine.chats().single { it.chatId == chat }
        assertEquals(0, row.unreadCount)
        assertEquals(null, row.lastMessageText)
        assertFalse(logs.any { it.contains("buy now") })
    }

    @Test
    fun theMemberListShowsBothBlocks() {
        startAs("member")
        core.exact("/_members #3", SafetySamples.members(info, bobHidden, SafetySamples.member(6, "Carol", blockedByAdmin = true)))
        val list = answer<List<GroupMember>> { h.engine.members(chat, it) }.value()
        val bobRow = list.single { it.memberId == 5L }
        assertTrue(bobRow.blockedByMe)
        assertFalse(bobRow.blockedByAdmin)
        val carolRow = list.single { it.memberId == 6L }
        assertFalse(carolRow.blockedByMe)
        assertTrue(carolRow.blockedByAdmin)
        assertFalse(list.single { it.isMe }.blockedByMe)
    }
}
