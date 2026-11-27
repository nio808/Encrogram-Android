package app.encrogram.core.internal

import app.encrogram.core.api.ChatKind
import app.encrogram.core.api.ChatSummary
import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.ReportReason
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.internal.FakeCore.Companion.groupInfo
import app.encrogram.core.internal.SafetySamples.RCV_BLOCKED
import app.encrogram.core.internal.SafetySamples.bob
import app.encrogram.core.internal.SafetySamples.bobBlockedByAdmin
import app.encrogram.core.internal.SafetySamples.bobHidden
import app.encrogram.core.internal.SafetySamples.item
import app.encrogram.core.internal.SafetySamples.quote
import app.encrogram.core.internal.SafetySamples.report
import app.encrogram.core.internal.SafetySamples.text
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P11 in JSON: blocked members' messages, member reports, the member flags, the support-scope gate, the command
 * strings and the error sentences. Shapes from reference/simplex-chat at 7.0.0.12.
 */
class SafetyJsonTest {

    @Before
    fun quiet() {
        SecuredLog.enabled = false
    }

    private val chat = CoreJson.groupChatId(3)

    private fun parse(item: String) = CoreJson.parseChatItem(chat, JSONObject(item))!!

    // ---- blocked members' messages ---------------------------------------------------------------------------------

    @Test
    fun aMessageYouHidIsACollapsedRowWithNothingInIt() {
        // markGroupChatItemBlocked: content kept, itemDeleted {type: blocked}; the member's showMessages is false.
        val i = parse(item(12, text("secret words"), from = bobHidden, itemText = "secret words", deleted = "blocked", quoted = quote(10, "q")))
        assertTrue(i.blockedSender)
        assertTrue(i.isMessage)
        assertTrue(i.shown)
        assertFalse("a block is not a deletion", i.deleted)
        assertEquals("", i.text)
        assertNull(i.quote)
        assertTrue(i.reactions.isEmpty())
        assertFalse("never unread", i.unread)
        assertEquals("rcvNew", i.statusTag)
        assertFalse(i.editable)
        assertFalse(i.deletable)
        assertFalse(i.toString().contains("secret"))

        val m = MessageMapper.toMessage(i, MemberRole.MEMBER)
        assertTrue(m.blockedSender)
        assertEquals("", m.text)
        assertNull(m.replyTo)
        assertNull(m.media)
        assertTrue(m.reactions.isEmpty())
        assertFalse(m.canDeleteForEveryone)
        assertFalse(m.canEdit)
        assertFalse(m.deleted)
        assertFalse(m.toString().contains("secret"))
    }

    @Test
    fun afterUnblockingTheHiddenMessageShowsAgain() {
        // The same stored item, read after showMessages went back to true.
        val i = parse(item(12, text("hello again"), from = bob, deleted = "blocked"))
        assertFalse(i.blockedSender)
        assertFalse(i.deleted)
        assertEquals("hello again", i.text)
        assertTrue(i.unread)
    }

    @Test
    fun messagesFromBeforeTheBlockAreHiddenWhileItLasts() {
        for (from in listOf(bobHidden, bobBlockedByAdmin)) {
            val i = parse(item(9, text("older"), from = from, itemText = "older"))
            assertTrue(i.blockedSender)
            assertEquals("", i.text)
            assertFalse(i.deleted)
        }
    }

    @Test
    fun anAdminsBlockIsAPlaceholderRowEvenAfterTheBlockEnds() {
        // fullDelete on: CIRcvBlocked replaces the content (Subscriber.hs:2196-2204).
        for (from in listOf(bobBlockedByAdmin, bob)) {
            val i = parse(item(13, RCV_BLOCKED, from = from, deleted = "blockedByAdmin"))
            assertTrue(i.isMessage)
            assertTrue(i.shown)
            assertTrue(i.blockedSender)
            assertFalse(i.deleted)
            assertEquals("", i.text)
            assertNull(i.msgContentType)
        }
        // fullDelete off: content kept but marked; still hidden after the admin unblocks.
        val kept = parse(item(14, text("spam"), from = bob, deleted = "blockedByAdmin"))
        assertTrue(kept.blockedSender)
        assertEquals("", kept.text)
    }

    @Test
    fun ordinaryDeletionsAndOurOwnMessagesAreUntouched() {
        val del = parse(item(15, text("gone"), from = bob, deleted = "deleted"))
        assertTrue(del.deleted)
        assertFalse(del.blockedSender)
        val mine = parse(item(16, text("mine", "snd"), from = null))
        assertFalse(mine.blockedSender)
        assertEquals("mine", mine.text)
        val plain = parse(item(17, text("hi"), from = bob))
        assertFalse(plain.blockedSender)
        assertEquals("hi", plain.text)
        assertNull(plain.report)
    }

    @Test
    fun theChatListNeverPreviewsABlockedMessage() {
        val row = ChatSummary(chat, "Team", "before", 1L, 0, false, true, kind = ChatKind.GROUP, lastMessageSender = "Ann")
        val blocked = parse(item(18, text("secret"), from = bobHidden))
        val after = MessageMapper.withNewItem(row, blocked)
        assertNull(after.lastMessageText)
        assertNull(after.lastMessageSender)
        assertEquals(0, after.unreadCount)
        assertNull(MessageMapper.withLastItemChanged(row.copy(lastMessageTimeMs = blocked.timeMs), blocked)!!.lastMessageText)
    }

    /**
     * Review, 28 Nov 2026: a reply quoting a blocked member's message carries none of it while the block lasts, whoever
     * replied (someone else, or us) and whichever block (yours, or an admin's): the quote's member is read as it is now.
     */
    @Test
    fun aQuoteOfABlockedMembersMessageCarriesNoneOfIt() {
        val carol = SafetySamples.carol
        for (blockedBob in listOf(bobHidden, bobBlockedByAdmin)) {
            for (replier in listOf(carol, null)) {
                val reply = item(20, text("I disagree", if (replier == null) "snd" else "rcv"), from = replier,
                    quoted = quote(10, "secret words *here*", from = blockedBob))
                val i = parse(reply)
                val q = i.quote!!
                assertTrue(q.blockedSender)
                assertEquals("", q.text)
                assertEquals("", q.shownText)
                assertNull(q.msgContentType)
                assertEquals("the reply jumps to the quoted row", 10L, q.itemId)
                assertFalse(q.outgoing)
                assertFalse(i.toString().contains("secret"))

                val m = MessageMapper.toMessage(i, MemberRole.MEMBER)
                assertEquals("I disagree", m.text)
                val r = m.replyTo!!
                assertTrue(r.blockedSender)
                assertEquals("", r.text)
                assertNull(r.mediaKind)
                assertEquals(10L, r.messageId)
            }
        }
    }

    @Test
    fun aQuoteOfABlockedMembersPhotoDoesNotSayPhoto() {
        val photo = """{"chatDir":{"type":"groupRcv","groupMember":$bobHidden},"itemId":11,"sharedMsgId":"cXVvdGVk",
            "sentAt":"2026-11-08T09:59:00Z","content":{"type":"image","text":"look","image":"data:image/jpg;base64,AA=="}}"""
        val r = MessageMapper.toMessage(parse(item(21, text("nice"), from = SafetySamples.carol, quoted = photo)), MemberRole.MEMBER).replyTo!!
        assertTrue(r.blockedSender)
        assertEquals("", r.text)
        assertNull(r.mediaKind)
    }

    @Test
    fun aQuoteShowsAgainOnceTheBlockEnds() {
        val i = parse(item(22, text("ok"), from = SafetySamples.carol, quoted = quote(10, "hello", from = bob)))
        val q = i.quote!!
        assertFalse(q.blockedSender)
        assertEquals("hello", q.text)
        assertEquals("hello", q.shownText)
        assertEquals("text", q.msgContentType)
        val r = MessageMapper.toMessage(i, MemberRole.MEMBER).replyTo!!
        assertFalse(r.blockedSender)
        assertEquals("hello", r.text)
    }

    @Test
    fun aReportKeepsTheBlockedMembersMessageItReports() {
        // D13: a report's quote is the evidence its moderators judge; any other quote of the same message stays blank.
        val eve = SafetySamples.member(8, "Eve")
        for (blockedBob in listOf(bobHidden, bobBlockedByAdmin)) {
            val evidence = quote(10, "buy pills", from = blockedBob)
            val r = parse(item(30, report("selling", "content"), from = eve, quoted = evidence))
            val q = r.quote!!
            assertFalse(q.blockedSender)
            assertEquals("buy pills", q.text)
            assertEquals("buy pills", q.shownText)
            assertEquals("text", q.msgContentType)
            assertEquals(10L, q.itemId)
            assertFalse(r.toString().contains("pills"))
            val shown = MessageMapper.toMessage(r, MemberRole.MODERATOR).replyTo!!
            assertFalse(shown.blockedSender)
            assertEquals("buy pills", shown.text)

            val reply = parse(item(31, text("agree"), from = eve, quoted = evidence)).quote!!
            assertTrue(reply.blockedSender)
            assertEquals("", reply.text)
            assertEquals("", reply.shownText)
        }
    }

    // ---- member flags ------------------------------------------------------------------------------------------------

    @Test
    fun memberFlagsAndTheirSettings() {
        val hidden = CoreJson.parseMember(JSONObject(bobHidden), isMe = false)!!
        assertTrue(hidden.blockedByMe)
        assertFalse(hidden.blockedByAdmin)
        val byAdmin = CoreJson.parseMember(JSONObject(bobBlockedByAdmin), isMe = false)!!
        assertFalse(byAdmin.blockedByMe)
        assertTrue(byAdmin.blockedByAdmin)
        val plain = CoreJson.parseMember(JSONObject(bob), isMe = false)!!
        assertFalse(plain.blockedByMe || plain.blockedByAdmin)
        assertEquals("""{"showMessages":true}""", plain.settingsJson)
        // A member JSON from before memberSettings: shown.
        val bare = JSONObject(bob).apply { remove("memberSettings"); remove("blockedByAdmin") }
        val old = CoreJson.parseMember(bare, isMe = false)!!
        assertFalse(old.blockedByMe || old.blockedByAdmin)
        assertNull(old.settingsJson)
    }

    @Test
    fun theWholeSettingsGoBackWithOnlyShowMessagesChanged() {
        val withFuture = CoreJson.parseMember(JSONObject(SafetySamples.member(5, "Bob", settingsExtra = ""","future":7""")), isMe = false)!!
        val update = SafetyJson.memberSettingsUpdate(withFuture.settingsJson, showMessages = false)
        assertFalse(update.getBoolean("showMessages"))
        assertEquals(7, update.getInt("future"))
        assertEquals("""{"showMessages":true}""", SafetyJson.memberSettingsUpdate(null, true).toString())
        assertEquals("""{"showMessages":false}""", SafetyJson.memberSettingsUpdate("not json", false).toString())
    }

    // ---- reports ---------------------------------------------------------------------------------------------------

    @Test
    fun aReportReadsAsItsReasonCommentAndTheReportedMessage() {
        // meta.itemText would read "report spam" (Protocol.hs:792-795): never used as the text.
        val empty = parse(item(20, report(""), from = bob, itemText = "report spam", quoted = quote(10, "buy now")))
        assertEquals(ReportReason.SPAM, empty.report)
        assertEquals("", empty.text)
        assertEquals("report", empty.msgContentType)
        assertEquals(10L, empty.quote!!.itemId)
        assertFalse("a report is never unread", empty.unread)

        val withComment = parse(item(21, report("he sells pills", "content"), from = bob, itemText = "report content: he sells pills"))
        assertEquals(ReportReason.ILLEGAL_CONTENT, withComment.report)
        assertEquals("he sells pills", withComment.text)
        assertFalse(withComment.toString().contains("pills"))

        val m = MessageMapper.toMessage(withComment, MemberRole.OWNER)
        assertEquals(ReportReason.ILLEGAL_CONTENT, m.report)
        assertEquals("he sells pills", m.text)
        assertFalse("reports are settled by moderating the message", m.canDeleteForEveryone)
        assertTrue(m.reactions.isEmpty())
        assertFalse(m.toString().contains("pills"))
        val q = MessageMapper.toMessage(empty, MemberRole.MODERATOR).replyTo
        assertEquals(10L, q!!.messageId)
        assertEquals("buy now", q.text)

        // A deleted report is no report.
        assertNull(parse(item(22, report("x"), from = bob, deleted = "deleted")).report)
    }

    @Test
    fun reasonWords() {
        val words = mapOf(
            ReportReason.SPAM to "spam", ReportReason.ILLEGAL_CONTENT to "content", ReportReason.COMMUNITY_RULES to "community",
            ReportReason.PROFILE to "profile", ReportReason.OTHER to "other",
        )
        for ((reason, word) in words) {
            assertEquals(word, SafetyJson.reasonWord(reason))
            assertEquals(reason, SafetyJson.reasonOf(word))
        }
        // RRUnknown: a reason newer than this reader.
        assertEquals(ReportReason.OTHER, SafetyJson.reasonOf("harassment"))
        assertEquals(ReportReason.OTHER, SafetyJson.reasonOf(null))
        assertEquals(ReportReason.OTHER, parse(item(23, report("x", "harassment"), from = bob)).report)
    }

    @Test
    fun onlyLiveReportsComeThroughASupportScope() {
        val info = groupInfo(myRole = "moderator", myStatus = "connected")
        fun scoped(item: String) = CoreJson.parseAChatItem(JSONObject(SafetySamples.aChatItem(info, item, scope = true)))
        val r = scoped(item(30, report("look"), from = bob))
        assertNotNull(r)
        assertEquals(chat, r!!.chatId)
        assertEquals(ReportReason.SPAM, r.report)
        // Anything else in a support scope stays out, as before: a chat with admins, a deleted report.
        assertNull(scoped(item(31, text("support chat"), from = bob)))
        assertNull(scoped(item(32, report("old"), from = bob, deleted = "deleted")))
        assertNull(scoped(item(33, RCV_BLOCKED, from = bob, deleted = "blockedByAdmin")))
        // A relay channel never.
        val relays = JSONObject(info).put("useRelays", true).toString()
        assertNull(CoreJson.parseAChatItem(JSONObject(SafetySamples.aChatItem(relays, item(34, report("x"), from = bob), scope = true))))
        // The main chat is unchanged.
        assertEquals(chat, CoreJson.parseAChatItem(JSONObject(SafetySamples.aChatItem(info, item(35, text("hi"), from = bob))))!!.chatId)
    }

    @Test
    fun settledReports() {
        val info = groupInfo(myRole = "moderator", myStatus = "connected")
        val body = JSONObject(SafetySamples.groupItemsDeleted(info, 20, 21)).getJSONObject("result")
        assertEquals(chat to listOf(20L, 21L), SafetyJson.groupItemsDeleted(body))
        assertNull(SafetyJson.groupItemsDeleted(JSONObject(SafetySamples.groupItemsDeleted(info)).getJSONObject("result")))
    }

    // ---- commands ----------------------------------------------------------------------------------------------------

    private fun ascii(s: String) = s.all { it.code in 0x20..0x7E }

    @Test
    fun blockCommands() {
        assertEquals("""/_member settings #3 5 {"showMessages":false}""", Commands.setMemberSettings(3, 5, SafetyJson.memberSettingsUpdate(null, false)))
        assertEquals("""/_member settings #3 5 {"showMessages":true}""", Commands.setMemberSettings(3, 5, SafetyJson.memberSettingsUpdate(null, true)))
        assertEquals("/_block #3 5 blocked=on", Commands.blockForAll(3, 5, true))
        assertEquals("/_block #3 5 blocked=off", Commands.blockForAll(3, 5, false))
    }

    @Test
    fun reportCommands() {
        assertEquals("/_report #3 12 reason=spam", Commands.report(3, 12, ReportReason.SPAM, ""))
        assertEquals("/_report #3 12 reason=community not ok", Commands.report(3, 12, ReportReason.COMMUNITY_RULES, "not ok"))
        assertEquals("/_report #3 12 reason=profile", Commands.report(3, 12, ReportReason.PROFILE, ""))
        assertEquals("/_report #3 12 reason=other line one\nline two", Commands.report(3, 12, ReportReason.OTHER, "line one\nline two"))
        // BMP text goes as it is (modified UTF-8 is plain UTF-8 there).
        assertEquals("/_report #3 12 reason=content Привет", Commands.report(3, 12, ReportReason.ILLEGAL_CONTENT, "Привет"))
        try {
            Commands.report(3, 12, ReportReason.SPAM, "emoji 😀")
            throw AssertionError("an unsanitised comment must be refused")
        } catch (e: IllegalArgumentException) {
            // expected
        }
        assertEquals("/_get chat #3 content=report count=100", Commands.getReports(3, 100))
        assertEquals("/_get chat #3 content=report before=40 count=100", Commands.getReports(3, 100, beforeId = 40))
        assertEquals("/_get chat #3 content=report after=40 count=100", Commands.getReports(3, 100, afterId = 40))
        assertEquals("/_get chat #3 content=report around=40 count=75", Commands.getReports(3, 75, aroundId = 40))
        // The main chat's pagination is unchanged by the shared helper.
        assertEquals("/_get chat #3 before=40 count=100", Commands.getChat(ChatRef.group(3), 100, beforeId = 40))
        assertTrue(ascii(Commands.blockForAll(3, 5, true)))
    }

    @Test
    fun reportCommentsCanCrossJni() {
        assertEquals("bad", InputRules.reportComment("  bad 😀 "))
        assertEquals("a\nb\tc", InputRules.reportComment("a\nb\tc"))
        assertEquals("ab", InputRules.reportComment("a\u0000b\u0007"))
        assertEquals("", InputRules.reportComment("😀😀"))
        assertEquals("x", InputRules.reportComment("x\uD800"))
        assertEquals("Привет мир", InputRules.reportComment("Привет мир"))
        for (raw in listOf("  bad 😀 ", "a\u0000 b ", " \n x \n ", "Привет 😀 мир")) {
            val once = InputRules.reportComment(raw)
            assertEquals("idempotent: $raw", once, InputRules.reportComment(once))
        }
    }

    // ---- errors ------------------------------------------------------------------------------------------------------

    private fun coreError(raw: String) = (CoreJson.parseReply(raw) as CoreReply.Error).error

    @Test
    fun theCoresSafetyErrorsReadAsSentences() {
        val forSelf = ErrorMapper.fromCore(coreError(SafetySamples.chatError("cantBlockMemberForSelf")), ErrorMapper.Op.CHAT)
        assertEquals(Kind.NOT_ALLOWED, forSelf.kind)
        assertEquals(ErrorMapper.BLOCK_FOR_ME_MODERATORS, forSelf.message)
        assertEquals(ErrorMapper.BLOCK_SELF, ErrorMapper.fromCore(coreError(SafetySamples.commandError("can't block/unblock self")), ErrorMapper.Op.CHAT).message)
        assertEquals(ErrorMapper.MEMBER_PENDING,
            ErrorMapper.fromCore(coreError(SafetySamples.commandError("can't block/unblock members pending approval")), ErrorMapper.Op.CHAT).message)
        val none = ErrorMapper.fromCore(coreError(SafetySamples.commandError("no admins support this message")), ErrorMapper.Op.SEND)
        assertEquals(Kind.NOT_ALLOWED, none.kind)
        assertEquals(ErrorMapper.REPORT_NO_RECIPIENTS, none.message)
        // Other free text still never reaches the UI; reactions keep their sentence.
        val other = ErrorMapper.fromCore(coreError(SafetySamples.commandError("member 'Bob' says hi")), ErrorMapper.Op.CHAT)
        assertEquals(Kind.ENGINE, other.kind)
        assertFalse(other.message.contains("Bob"))
        assertEquals(ErrorMapper.CANT_REACT, ErrorMapper.fromCore(coreError(SafetySamples.commandError("too many reactions")), ErrorMapper.Op.REACT).message)
    }
}
