package app.encrogram.core.internal

import app.encrogram.core.api.ChatAction
import app.encrogram.core.api.EngineState
import app.encrogram.core.api.GroupProtection
import app.encrogram.core.api.ItemAction
import app.encrogram.core.api.LockAccess
import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.MediaKind
import app.encrogram.core.api.MediaPlayback
import app.encrogram.core.api.MessageInfo
import app.encrogram.core.api.MessagePage
import app.encrogram.core.api.PreparedMedia
import app.encrogram.core.api.ReportReason
import app.encrogram.core.api.SAVED_MESSAGES_CHAT_ID
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredInvite
import app.encrogram.core.api.SecuredMessage
import app.encrogram.core.internal.FakeCore.Companion.chatsReply
import app.encrogram.core.internal.FakeCore.Companion.contact
import app.encrogram.core.internal.FakeCore.Companion.group
import app.encrogram.core.internal.FakeCore.Companion.groupChat
import app.encrogram.core.internal.FakeCore.Companion.groupInfo
import app.encrogram.core.internal.FakeCore.Companion.newItems
import app.encrogram.core.internal.FakeCore.Companion.rcv
import app.encrogram.core.internal.FakeCore.Companion.result
import app.encrogram.core.internal.FakeCore.Companion.storeError
import app.encrogram.core.lock.GroupCloses
import app.encrogram.core.lock.LockMessages
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * K5b: the engine side of the locks (research/locks-and-duress.md §3.2-3.3). Part 1, the read gate at the public reads
 * and on the chat list; part 2, "password to join" (locked links in, locked links out); part 3, "password to open" in
 * the group profile's fullName. The lock is [FakeLockAccess]; the crypto is real (links lock and open with the full
 * rounds, so answers are awaited, not just the counted threads: the key stretch runs on the phrase thread).
 */
class EngineLocksTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val lock = FakeLockAccess()
    private lateinit var h: EngineHarness
    private val core get() = h.core
    private val groupChatId = CoreJson.groupChatId(3)

    @Before
    fun quiet() {
        SecuredLog.enabled = false
    }

    @After
    fun tearDown() {
        if (::h.isInitialized) h.close()
    }

    private fun harness(carrier: Boolean = true) {
        // Today's rounds and the test's cheap ones are both read from the carrier.
        h = EngineHarness(tmp.newFolder(), lock = lock, carrier = carrier, openRounds = TEST_ROUNDS..GroupLock.ROUNDS.last)
        // As the real lock: the session listener is posted to the main thread, never called inline.
        lock.main = h.main
    }

    /** Waits for the one answer (the phrase thread isn't one the harness counts), then for everything queued after it. */
    private fun <T> answer(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        h.waitFor("the answer", 20_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    /** A GroupInfo for group 3 with [fullName] in its profile (the carrier of the group's password settings). */
    private fun info(myRole: String = "member", fullName: String = ""): String {
        val o = JSONObject(groupInfo(myRole = myRole, myStatus = if (myRole == "owner") "creator" else "connected"))
        o.getJSONObject("groupProfile").put("fullName", fullName)
        return o.toString()
    }

    /** Bob (a received "m40", [bobUnread] unread) and group 3 as [info] holds it ([groupUnread] unread), running. */
    private fun startWith(info: String, bobUnread: Int = 0, carrier: Boolean = true, groupUnread: Int = 0) {
        harness(carrier)
        core.chats = chatsReply(contact(5, "Bob", unread = bobUnread, last = rcv(40)), group(info, unread = groupUnread))
        core.exact("/_get chat #3 count=1", groupChat(info))
        h.startRunning()
    }

    private fun row(chatId: Long) = h.engine.chats().single { it.chatId == chatId }

    private fun zeroed(a: CharArray) = a.all { it == '\u0000' }

    private val openPassword = "open sesame 1"
    /** A "password to open" check value with few rounds: [GroupLock.opens] uses the rounds stored with it. */
    private val openCheck = GroupLock.newCheck(openPassword.toCharArray(), iterations = TEST_ROUNDS)
    private val openOnly = GroupLock.format(GroupLock.Settings(join = false, check = openCheck))
    private val joinOnly = GroupLock.format(GroupLock.Settings(join = true, check = null))

    // =============================================================================================================
    // Part 1: the read gate
    // =============================================================================================================

    @Test
    fun thePasscodeCoversEveryReadAndEveryRowUntilUnlocked() {
        lock.passcodeLocked = true
        startWith(info(), bobUnread = 2)
        val bob = row(5)
        assertTrue(bob.contentLocked)
        assertNull(bob.lastMessageText)
        assertNull(bob.lastMessageStatus)
        assertNull(bob.lastEvent)
        assertNull(bob.lastMessageMedia)
        assertNull(bob.lastMessageSender)
        // What stays: name, time, unread count, kind.
        assertEquals("Bob", bob.displayName)
        assertEquals(2, bob.unreadCount)
        assertTrue(bob.lastMessageTimeMs > 0)
        assertTrue(row(groupChatId).contentLocked)

        val before = core.calls.size
        fun lockedAnswer(a: Answer<*>) {
            assertEquals(SecuredError.Kind.LOCKED, a.error().kind)
            assertEquals(ErrorMapper.LOCKED, a.error().message)
        }
        lockedAnswer(answer<List<SecuredMessage>> { h.engine.messages(5, 20, it) })
        lockedAnswer(answer<List<SecuredMessage>> { h.engine.messages(5, MessagePage(20, search = "m40"), it) })
        lockedAnswer(answer<List<SecuredMessage>> { h.engine.messages(SAVED_MESSAGES_CHAT_ID, 20, it) })
        lockedAnswer(answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) })
        lockedAnswer(answer<MessageInfo> { h.engine.messageInfo(5, 40, it) })
        lockedAnswer(answer<ByteArray> { h.engine.readMediaBytes(5, 40, it) })
        lockedAnswer(answer<MediaPlayback> { h.engine.openMediaForPlayback(5, 40, it) })
        h.engine.markRead(5)
        h.awaitIdle()
        val asked = core.calls.drop(before).map { it.cmd }
        assertTrue("nothing read from the core: $asked", asked.none { it.startsWith("/_get chat @5") || it.startsWith("/_get item info") })
        assertTrue("not marked read", asked.none { it.startsWith("/_read chat") })
        assertEquals(2, row(5).unreadCount)

        // Unlocking publishes the list again: the rows come back.
        h.listener.log.clear()
        lock.unlock()
        h.awaitIdle()
        assertTrue(h.listener.log.contains("chats"))
        assertFalse(row(5).contentLocked)
        assertEquals("m40", row(5).lastMessageText)
        assertTrue(answer<List<SecuredMessage>> { h.engine.messages(5, 20, it) }.results.single() is app.encrogram.core.api.SecuredResult.Ok)
        h.engine.markRead(5)
        h.awaitIdle()
        assertTrue(core.sent("/_read chat @5").isNotEmpty())
    }

    @Test
    fun lockingCoversTheRowsAndMessagesStillReachTheListeners() {
        startWith(info())
        assertEquals("m40", row(5).lastMessageText)
        lock.lockNow()
        h.awaitIdle()
        assertTrue(row(5).contentLocked)
        assertNull(row(5).lastMessageText)

        // The background notifier and the unread counter are listeners: they keep hearing (they show counts only).
        core.push(newItems(5, 41))
        h.waitFor("the message while locked") { h.listener.received.any { it.messageId == 41L } }
        h.awaitIdle()
        assertEquals(1, row(5).unreadCount)
        assertNull("still covered", row(5).lastMessageText)
    }

    @Test
    fun aGroupWithAPasswordToOpenStaysCoveredUntilItIsTyped() {
        startWith(info(fullName = openOnly), groupUnread = 2)
        val g = row(groupChatId)
        assertTrue(g.openPassword)
        assertFalse(g.joinPassword)
        assertTrue(g.contentLocked)
        assertEquals(2, g.unreadCount)
        // Other chats follow the passcode only.
        assertFalse(row(5).contentLocked)
        val before = core.calls.size
        assertEquals(SecuredError.Kind.LOCKED, answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.error().kind)
        assertEquals(SecuredError.Kind.LOCKED,
            answer<List<SecuredMessage>> { h.engine.messages(groupChatId, MessagePage(20, search = "g"), it) }.error().kind)
        assertEquals(SecuredError.Kind.LOCKED, answer<MessageInfo> { h.engine.messageInfo(groupChatId, 60, it) }.error().kind)
        assertEquals(SecuredError.Kind.LOCKED, answer<ByteArray> { h.engine.readMediaBytes(groupChatId, 60, it) }.error().kind)
        assertEquals(SecuredError.Kind.LOCKED, answer<MediaPlayback> { h.engine.openMediaForPlayback(groupChatId, 60, it) }.error().kind)
        h.engine.markRead(groupChatId)
        h.awaitIdle()
        val asked = core.calls.drop(before).map { it.cmd }
        assertTrue("nothing read or marked: $asked", asked.none {
            it.startsWith("/_get chat #3") || it.startsWith("/_get item info") || it.startsWith("/_read chat")
        })
        assertEquals(2, row(groupChatId).unreadCount)
        assertEquals(GroupProtection(joinPassword = false, openPassword = true, canChange = false),
            answer<GroupProtection> { h.engine.groupProtection(groupChatId, it) }.value())

        val wrong = "open sesame 2".toCharArray()
        assertEquals(LockAnswer.Result.WRONG, answer<LockAnswer> { h.engine.openGroup(groupChatId, wrong, it) }.value().result)
        assertTrue("the caller's array is overwritten", zeroed(wrong))
        assertTrue(row(groupChatId).contentLocked)

        val right = openPassword.toCharArray()
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, right, it) }.value())
        assertTrue(zeroed(right))
        assertEquals(listOf(LockPurpose.GROUP_OPEN, LockPurpose.GROUP_OPEN), lock.attempts)
        assertFalse(row(groupChatId).contentLocked)
        assertTrue(answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.results.single() is app.encrogram.core.api.SecuredResult.Ok)

        // The chat screen closed: covered again.
        h.engine.closeGroup(groupChatId)
        h.awaitIdle()
        assertTrue(row(groupChatId).contentLocked)
        assertEquals(SecuredError.Kind.LOCKED, answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.error().kind)
    }

    @Test
    fun aGroupWithNoPasswordToOpenOpensWithoutAskingTheLock() {
        startWith(info(fullName = joinOnly))
        assertFalse(row(groupChatId).contentLocked)
        assertTrue(row(groupChatId).joinPassword)
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, "anything".toCharArray(), it) }.value())
        assertTrue(lock.attempts.isEmpty())
    }

    @Test
    fun aDamagedValueNeverOpensButTheDuressCodeStillErases() {
        startWith(info(fullName = GroupLock.PREFIX + "AQ"))
        assertTrue(row(groupChatId).openPassword)
        assertTrue(row(groupChatId).contentLocked)
        assertEquals(LockAnswer.Result.WRONG, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value().result)
        lock.duress = "duress code 1"
        assertEquals(LockAnswer.WIPED, answer<LockAnswer> { h.engine.openGroup(groupChatId, "duress code 1".toCharArray(), it) }.value())
        assertEquals("the duress code never reaches the check", 1, lock.checksRun.get())
        assertTrue(row(groupChatId).contentLocked)
    }

    @Test
    fun aLockThatCantAnswerIsNeverOpened() {
        startWith(info(fullName = openOnly))
        lock.attemptFails = true
        val failed = answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.error()
        assertEquals(SecuredError.Kind.LOCKED, failed.kind)
        assertEquals(ErrorMapper.LOCK_NOT_READY, failed.message)
        assertTrue(row(groupChatId).contentLocked)
    }

    @Test
    fun withTheCarrierOffNothingIsReadFromOrWrittenToTheProfile() {
        startWith(info(myRole = "owner", fullName = openOnly), carrier = false)
        assertFalse(row(groupChatId).openPassword)
        assertFalse(row(groupChatId).contentLocked)
        assertTrue(answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.results.single() is app.encrogram.core.api.SecuredResult.Ok)
        val typed = "a long password".toCharArray()
        val refused = answer<Unit> { h.engine.setOpenPassword(groupChatId, typed, it) }.error()
        assertEquals(SecuredError.Kind.NOT_ALLOWED, refused.kind)
        assertEquals(ErrorMapper.OPEN_PASSWORD_UNAVAILABLE, refused.message)
        assertTrue(zeroed(typed))
        assertTrue(core.sent("/_group_profile").isEmpty())
    }

    @Test
    fun duringAWipeTheLockCallsAnswerAsEveryOtherCall() {
        startWith(info(myRole = "owner", fullName = openOnly))
        val quiet = CountDownLatch(1)
        h.engine.wipePart.quiesce { quiet.countDown() }
        assertTrue(quiet.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
        val expected = ErrorMapper.notRunning(EngineState.STARTING).kind
        assertEquals(expected, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.error().kind)
        assertEquals(expected, answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, "join pass 12".toCharArray(), it) }.error().kind)
        assertEquals(expected, answer<LockAnswer> { h.engine.connect(lockedLink(1), "join pass 12".toCharArray(), it) }.error().kind)
        assertTrue(lock.attempts.isEmpty())
    }

    // =============================================================================================================
    // Part 2: "password to join"
    // =============================================================================================================

    private val host = "encrogram.nytmanager.com"
    private val fp = "7fc79ge_ADax0g_Lwu6YYwI1hFH6KwOG0y11w1YVORg"
    private val joinPassword = "join pass 12"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** Link [n]'s key: 43 characters, one per link. */
    private fun key(n: Int) = "x7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm12345" + n.toString().padStart(4, '0')

    private fun fullLink(n: Int) =
        "simplex:/contact#/?v=2-7&smp=${enc("smp://$fp@$host:5223/q${n}q2q3q4#/?v=1-4&dh=MCowBQYDK2VuAyEA")}" +
            "&data=${enc("""{"groupLinkId":"AAECAwQFBgcICQoLDA0ODw=="}""")}"

    /** As the core writes it; the engine hands it out compacted ([plainLink]). */
    private fun shortLink(n: Int) = "https://$host/g#${key(n)}?p=5223&c=$fp"

    private fun plainLink(n: Int) = "https://$host/g#${key(n)}"

    private fun lockedLink(n: Int, password: String = joinPassword) = GroupLinkLock.lock(plainLink(n), password.toCharArray())

    private fun linkReply(type: String, n: Int, short: Boolean = true) = result(type, """"groupLink":{"connLinkContact":{"connFullLink":"${fullLink(n)}"${
        if (short) ""","connShortLink":"${shortLink(n)}"""" else ""}},"acceptMemberRole":"member"}""")

    /** `/_get link #3`, `/_create link #3 member` (link 1, 2, ... in turn) and `/_delete link #3` over one stored link. */
    private fun linkStore(initial: Int?): AtomicReference<Int?> {
        val stored = AtomicReference(initial)
        core.exact("/_get link #3") { stored.get()?.let { linkReply("groupLink", it) } ?: storeError("groupLinkNotFound") }
        core.exact("/_create link #3 member") {
            val n = core.sent("/_create link #3").size
            stored.set(n)
            linkReply("groupLinkCreated", n)
        }
        core.exact("/_delete link #3") {
            stored.set(null)
            result("groupLinkDeleted")
        }
        return stored
    }

    /** The owner's group 3 (profile updates stored as the core does), with link [initialLink] on the relay. */
    private fun ownerWithLink(initialLink: Int? = 0, fullName: String = ""): AtomicReference<Int?> {
        startWith(info(myRole = "owner", fullName = fullName))
        core.groupProfiles(3, info(myRole = "owner", fullName = fullName), result("groupUpdated"))
        return linkStore(initialLink)
    }

    private fun sentFullNames(): List<String> =
        core.sent("/_group_profile #3 ").map { JSONObject(it.cmd.removePrefix("/_group_profile #3 ")).getString("fullName") }

    @Test
    fun theJoinPasswordReplacesTheLinkWithALockedOneInTheSafeOrder() {
        val stored = ownerWithLink()
        val typed = joinPassword.toCharArray()
        val invite = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, typed, it) }.value()
        assertTrue(zeroed(typed))

        assertTrue(invite.link.startsWith("https://$host/g#p1."))
        assertEquals(plainLink(1), GroupLinkLock.open(invite.link, joinPassword.toCharArray()))
        assertEquals(invite.link, lock.joinLinks[groupChatId])
        assertEquals("the new link is live", 1, stored.get())
        // Delete the old link, then the bit, then the new link.
        val delete = core.indexOf("/_delete link #3")
        val profile = core.indexOf("/_group_profile #3 ")
        val create = core.indexOf("/_create link #3")
        assertTrue("$delete < $profile < $create", delete in 0 until profile && profile < create)
        assertEquals(GroupLock.Settings(join = true, check = null), GroupLock.parse(sentFullNames().single()))
        assertTrue(row(groupChatId).joinPassword)
        assertFalse("join only: nothing covered", row(groupChatId).contentLocked)

        // The link is now the locked one: nothing is made or read on the relay.
        val reads = core.sent("/_get link #3").size
        assertEquals(invite.link, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.value().link)
        assertEquals(reads, core.sent("/_get link #3").size)
        assertEquals(1, core.sent("/_create link #3").size)
        assertEquals(GroupProtection(joinPassword = true, openPassword = false, canChange = true),
            answer<GroupProtection> { h.engine.groupProtection(groupChatId, it) }.value())
    }

    @Test
    fun changingThePasswordMakesANewLinkAndTurningItOffHandsOutAPlainOne() {
        val stored = ownerWithLink()
        val first = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.value()
        val second = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, "another pass 3".toCharArray(), it) }.value()
        assertNotEquals(first.link, second.link)
        assertEquals(plainLink(2), GroupLinkLock.open(second.link, "another pass 3".toCharArray()))
        assertNull("the old password opens nothing now", GroupLinkLock.open(second.link, joinPassword.toCharArray()))
        assertEquals(second.link, lock.joinLinks[groupChatId])
        assertEquals(2, stored.get())

        val off = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, null, it) }.value()
        assertEquals(plainLink(3), off.link)
        assertNull(lock.joinLinks[groupChatId])
        assertEquals("", sentFullNames().last())
        assertFalse(row(groupChatId).joinPassword)
        assertEquals(plainLink(3), answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.value().link)
    }

    @Test
    fun eachFailedStepLeavesNoPlainLinkThatLooksProtected() {
        // Step 1: the relay delete fails. Nothing changed.
        var stored = ownerWithLink()
        core.exact("/_delete link #3", storeError("somethingElse"))
        assertTrue(answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.results.single()
            is app.encrogram.core.api.SecuredResult.Err)
        assertTrue(core.sent("/_group_profile").isEmpty())
        assertTrue(core.sent("/_create link").isEmpty())
        assertEquals(0, stored.get())
        assertTrue(lock.joinLinks.isEmpty())
        h.close()

        // Step 1: the kept locked link can't be forgotten. Stops there: no bit, no new link.
        lock.joinLinks[groupChatId] = lockedLink(0)
        stored = ownerWithLink(fullName = joinOnly)
        lock.storeFails = true
        val notForgotten = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, null, it) }.error()
        assertEquals(SecuredError.Kind.STORAGE, notForgotten.kind)
        assertEquals(LockMessages.NOT_SAVED, notForgotten.message)
        assertTrue(core.sent("/_group_profile").isEmpty())
        assertTrue(core.sent("/_create link").isEmpty())
        assertNull("the old link is gone", stored.get())
        lock.storeFails = false
        lock.joinLinks.clear()
        h.close()

        // Step 2: the profile can't reach the relay. No new link.
        stored = ownerWithLink()
        core.groupProfiles(3, info(myRole = "owner"), Samples.AGENT_BROKER_TIMEOUT)
        assertTrue(answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.results.single()
            is app.encrogram.core.api.SecuredResult.Err)
        assertTrue(core.sent("/_create link").isEmpty())
        assertNull(stored.get())
        assertTrue(lock.joinLinks.isEmpty())
        h.close()

        // Step 3: no new link. Nothing kept.
        stored = ownerWithLink()
        core.exact("/_create link #3 member", storeError("somethingElse"))
        assertTrue(answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.results.single()
            is app.encrogram.core.api.SecuredResult.Err)
        assertNull(stored.get())
        assertTrue(lock.joinLinks.isEmpty())
        h.close()

        // Step 4: the locked link can't be kept. The new link is deleted again.
        stored = ownerWithLink()
        lock.storeFails = true
        val notKept = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.error()
        assertEquals(SecuredError.Kind.STORAGE, notKept.kind)
        assertEquals(1, core.sent("/_create link #3").size)
        assertTrue(core.calls.indexOfLast { it.cmd == "/_delete link #3" } > core.indexOf("/_create link #3"))
        assertNull("no plain link left on the relay", stored.get())
        assertTrue(lock.joinLinks.isEmpty())
        lock.storeFails = false
        h.close()

        // Step 4: a link made without a short link can't be locked. Deleted again, nothing kept.
        stored = ownerWithLink()
        core.exact("/_create link #3 member") {
            stored.set(1)
            linkReply("groupLinkCreated", 1, short = false)
        }
        assertEquals(SecuredError.Kind.ENGINE,
            answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.error().kind)
        assertNull(stored.get())
        assertTrue(lock.joinLinks.isEmpty())
    }

    @Test
    fun theLinkIsNeverHandedOutWhileItIsBeingReplaced() {
        ownerWithLink()
        val slow = core.hold("/_create link #3")
        val change = Answer<SecuredInvite>()
        h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), change)
        slow.awaitEntered()
        val meanwhile = Answer<SecuredInvite>()
        h.engine.groupLink(groupChatId, meanwhile)
        h.waitFor("the link call") { meanwhile.results.isNotEmpty() }
        assertEquals(SecuredError.Kind.NOT_ALLOWED, meanwhile.error().kind)
        slow.release()
        h.waitFor("the change", 20_000) { change.results.isNotEmpty() }
        h.awaitIdle()
        assertEquals(change.value().link, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.value().link)
    }

    @Test
    fun checksComeBeforeAnythingIsSent() {
        // An admin is refused, and so is a password that is too short; nothing reaches the relay.
        startWith(info(myRole = "admin"))
        val admin = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.error()
        assertEquals(SecuredError.Kind.NOT_ALLOWED, admin.kind)
        assertEquals(ErrorMapper.ONLY_OWNERS_PASSWORD, admin.message)
        assertTrue(core.sent("/_delete link").isEmpty())
        h.close()
        ownerWithLink()
        val typed = "short".toCharArray()
        val short = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, typed, it) }.error()
        assertEquals(ErrorMapper.GROUP_PASSWORD_SHORT, short.message)
        assertTrue(zeroed(typed))
        assertTrue(core.sent("/_delete link").isEmpty())
        assertTrue(core.sent("/_group_profile").isEmpty())
    }

    @Test
    fun aDamagedValueRefusesAJoinChangeAndTheOpenPasswordRepairsIt() {
        ownerWithLink(fullName = GroupLock.PREFIX + "AQ")
        val refused = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.error()
        assertEquals(ErrorMapper.GROUP_LOCK_DAMAGED, refused.message)
        assertTrue(core.sent("/_delete link").isEmpty())
        // The owner sets the password to open again: the value is whole again.
        answer<Unit> { h.engine.setOpenPassword(groupChatId, openPassword.toCharArray(), it) }.value()
        val settings = GroupLock.parse(sentFullNames().single())!!
        assertTrue(settings.open)
        assertFalse(settings.join)
    }

    @Test
    fun whileTheJoinPasswordIsOnOnlyTheOwnerKeepingTheLockedLinkGetsALink() {
        startWith(info(myRole = "admin", fullName = joinOnly))
        assertEquals(ErrorMapper.ONLY_OWNER_LINK_PASSWORD, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.error().message)
        assertTrue(core.sent("/_get link").isEmpty())
        h.close()
        startWith(info(myRole = "owner", fullName = joinOnly))
        assertEquals(ErrorMapper.JOIN_LINK_NOT_KEPT, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.error().message)
        assertTrue(core.sent("/_get link").isEmpty())
    }

    @Test
    fun deletingTheLinkLeavingOrDeletingTheGroupForgetsTheLockedLink() {
        lock.joinLinks[groupChatId] = lockedLink(0)
        ownerWithLink()
        answer<Unit> { h.engine.deleteGroupLink(groupChatId, it) }.value()
        assertNull(lock.joinLinks[groupChatId])
        h.close()

        lock.joinLinks[groupChatId] = lockedLink(0)
        ownerWithLink()
        core.exact("/_leave #3", result("leftMemberUser"))
        answer<Unit> { h.engine.leaveGroup(groupChatId, it) }.value()
        h.waitFor("the locked link forgotten after leaving") { lock.joinLinks[groupChatId] == null }
        h.close()

        lock.joinLinks[groupChatId] = lockedLink(0)
        ownerWithLink()
        core.exact("/_leave #3", result("leftMemberUser"))
        core.exact("/_delete #3 full notify=off", result("groupDeletedUser"))
        answer<Unit> { h.engine.chatAction(groupChatId, ChatAction.Delete(notifyContact = false), it) }.value()
        h.waitFor("the locked link forgotten after deleting") { lock.joinLinks[groupChatId] == null }
    }

    /**
     * With the carrier off there is no bit: the kept locked link alone marks the group, and only [linkChanging] keeps a
     * plain link from being handed out while it is replaced, both for a call already waiting on the relay when the change
     * starts and for one made during it.
     */
    @Test
    fun withoutTheCarrierTheKeptLinkAloneMarksTheGroupAndNothingIsHandedOutMeanwhile() {
        startWith(info(myRole = "owner"), carrier = false)
        val stored = linkStore(0)
        val slowRead = core.hold("/_get link #3")
        val early = Answer<SecuredInvite>()
        h.engine.groupLink(groupChatId, early)
        slowRead.awaitEntered()
        val slowCreate = core.hold("/_create link #3")
        val change = Answer<SecuredInvite>()
        h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), change)
        h.waitFor("the change queued behind the read") { h.netThread.pending.get() == 2 }
        slowRead.release()
        h.waitFor("the early call") { early.results.isNotEmpty() }
        assertEquals("read before the change, refused at hand-out", ErrorMapper.GROUP_LINK_CHANGING, early.error().message)

        slowCreate.awaitEntered()
        val during = Answer<SecuredInvite>()
        h.engine.groupLink(groupChatId, during)
        h.waitFor("the call during the change") { during.results.isNotEmpty() }
        assertEquals(ErrorMapper.GROUP_LINK_CHANGING, during.error().message)
        slowCreate.release()
        h.waitFor("the change", 20_000) { change.results.isNotEmpty() }
        h.awaitIdle()

        val locked = change.value().link
        assertEquals(plainLink(1), GroupLinkLock.open(locked, joinPassword.toCharArray()))
        assertEquals(1, stored.get())
        assertTrue("no profile update without the carrier", core.sent("/_group_profile").isEmpty())
        assertTrue(row(groupChatId).joinPassword)
        assertEquals(locked, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.value().link)

        val off = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, null, it) }.value()
        assertEquals(plainLink(2), off.link)
        assertNull(lock.joinLinks[groupChatId])
        assertFalse(row(groupChatId).joinPassword)
        assertTrue(core.sent("/_group_profile").isEmpty())
        h.close()

        // A member's phone with the carrier off reads no bit, so it deletes nothing.
        startWith(info(myRole = "admin"), carrier = false)
        core.exact("/_delete link #3", result("groupLinkDeleted"))
        core.push("""{"result":{"type":"groupUpdated","user":${FakeCore.USER},"fromGroup":${info("admin")},"toGroup":${info("admin", joinOnly)}}}""")
        h.awaitIdle()
        assertTrue(core.sent("/_delete link").isEmpty())
        assertFalse(row(groupChatId).joinPassword)
    }

    @Test
    fun aMembersPhoneDropsItsOwnLinkWhenTheJoinBitArrives() {
        startWith(info(myRole = "admin"))
        core.exact("/_delete link #3", result("groupLinkDeleted"))
        fun updated(from: String, to: String) =
            """{"result":{"type":"groupUpdated","user":${FakeCore.USER},"fromGroup":${info("admin", from)},"toGroup":${info("admin", to)}}}"""
        core.push(updated("", openOnly))
        h.awaitIdle()
        assertTrue("open only: the link stays", core.sent("/_delete link").isEmpty())
        core.push(updated("", GroupLock.PREFIX + "AQ"))
        h.awaitIdle()
        assertTrue("damaged: nothing deleted", core.sent("/_delete link").isEmpty())
        core.push(updated("", joinOnly))
        h.awaitIdle()
        assertEquals(1, core.sent("/_delete link #3").size)
        core.push(updated(joinOnly, joinOnly))
        h.awaitIdle()
        assertEquals("only when the bit comes on", 1, core.sent("/_delete link #3").size)
    }

    private fun groupUpdated(role: String, from: String, to: String) =
        """{"result":{"type":"groupUpdated","user":${FakeCore.USER},"fromGroup":${info(role, from)},"toGroup":${info(role, to)}}}"""

    /** One list load: a chat-list event with the refresh window closed, then the window ends with nothing owed. */
    private fun reloadList() {
        core.push(result("contactUpdated"))
        h.awaitIdle()
        h.main.fireTimers()
        h.awaitIdle()
    }

    /**
     * Review rk3, finding 1 (this test asserted the gap before): SimpleX groups can have several owners, and one that didn't
     * set the password keeps no locked link, so its plain link would still let anyone in.
     */
    @Test
    fun anOwnersPhoneWithoutTheLockedLinkDropsItsOwnLinkWhenTheBitArrives() {
        startWith(info(myRole = "owner"))
        core.exact("/_delete link #3", result("groupLinkDeleted"))
        core.push(groupUpdated("owner", "", joinOnly))
        h.awaitIdle()
        assertEquals(1, core.sent("/_delete link #3").size)
    }

    @Test
    fun theOwnerKeepingTheLockedLinkKeepsIt() {
        lock.joinLinks[groupChatId] = lockedLink(0)
        startWith(info(myRole = "owner", fullName = joinOnly))
        core.exact("/_delete link #3", result("groupLinkDeleted"))
        core.push(groupUpdated("owner", "", joinOnly))
        h.awaitIdle()
        reloadList()
        assertTrue(core.sent("/_delete link").isEmpty())
    }

    /**
     * A missed `groupUpdated` is made good at the next list load (here: the start's). A failed delete is not tried at each
     * load (review rk4, finding 4, which changed this test from "the next list load tries once more"): only once
     * [GroupRules.LINK_DROP_RETRY_MS] has passed, or at the next start. Never in a loop.
     */
    @Test
    fun aMissedEventIsMadeGoodAndAFailedDeleteWaitsForItsBackOffOrTheNextStart() {
        harness()
        // The bit came on while this phone wasn't listening: only the list shows it.
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(info("admin", joinOnly)))
        core.exact("/_get chat #3 count=1", groupChat(info("admin", joinOnly)))
        val failing = AtomicBoolean(true)
        core.exact("/_delete link #3") { if (failing.get()) storeError("somethingElse") else result("groupLinkDeleted") }
        h.startRunning()
        h.awaitIdle()
        assertEquals("on reaching RUNNING", 1, core.sent("/_delete link #3").size)
        h.awaitIdle()
        assertEquals("a failure isn't tried again on its own", 1, core.sent("/_delete link #3").size)

        reloadList()
        reloadList()
        assertEquals("nor at each list load", 1, core.sent("/_delete link #3").size)
        h.elapsed.addAndGet(GroupRules.LINK_DROP_RETRY_MS - 1)
        reloadList()
        assertEquals("nor before the back-off has passed", 1, core.sent("/_delete link #3").size)
        h.elapsed.addAndGet(1)
        reloadList()
        assertEquals("once it has, the next list load tries once more", 2, core.sent("/_delete link #3").size)
        reloadList()
        assertEquals("failed again: it waits again", 2, core.sent("/_delete link #3").size)

        // The next start tries at once, and this time it goes through.
        failing.set(false)
        h.engine.stop()
        h.awaitIdle()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.RUNNING, h.engine.state())
        val afterSuccess = core.sent("/_delete link #3").size
        assertEquals("the next start", 3, afterSuccess)
        // Gone: later loads send nothing more, however long.
        h.elapsed.addAndGet(GroupRules.LINK_DROP_RETRY_MS)
        reloadList()
        reloadList()
        assertEquals(afterSuccess, core.sent("/_delete link #3").size)
    }

    /** "Not found" is gone too: never tried again while the bit stays on. */
    @Test
    fun aLinkAlreadyGoneIsNotTriedAgain() {
        harness()
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(info("admin", joinOnly)))
        core.exact("/_get chat #3 count=1", groupChat(info("admin", joinOnly)))
        core.exact("/_delete link #3", storeError("groupLinkNotFound"))
        h.startRunning()
        h.awaitIdle()
        assertEquals(1, core.sent("/_delete link #3").size)
        h.elapsed.addAndGet(GroupRules.LINK_DROP_RETRY_MS)
        reloadList()
        assertEquals(1, core.sent("/_delete link #3").size)
    }

    // ---- the lock can't say (review rk4, finding 1): "not known" is never "none" ----

    /**
     * The blocker: a BROKEN or loading lock read as "no locked link here", so the owner's phone deleted the group's only
     * link. Now nothing is deleted and nothing is recorded, so each load asks again until the lock can say.
     */
    @Test
    fun aLockThatCantSayDeletesNoLinkAndIsAskedAgainAtTheNextLoad() {
        lock.linkUnknown = true
        startWith(info(myRole = "owner", fullName = joinOnly))
        core.exact("/_delete link #3", result("groupLinkDeleted"))
        reloadList()
        assertTrue("not known: nothing deleted", core.sent("/_delete link").isEmpty())
        reloadList()
        assertTrue("still not known: still nothing", core.sent("/_delete link").isEmpty())
        assertTrue("the join password shows as the profile has it", row(groupChatId).joinPassword)

        // Known, with the locked link: the plain link is the locked one's, so it stays.
        lock.joinLinks[groupChatId] = lockedLink(0)
        lock.linkUnknown = false
        reloadList()
        assertTrue(core.sent("/_delete link").isEmpty())

        // Known, none kept here: the plain link would get round the password, so it goes.
        lock.joinLinks.clear()
        reloadList()
        assertEquals(1, core.sent("/_delete link #3").size)
    }

    /** Straight from "not known" to "none": nothing was recorded meanwhile, so the next load deletes. */
    @Test
    fun aLoadAfterTheLockCanSayAgainDeletesAtOnce() {
        lock.linkUnknown = true
        startWith(info(myRole = "admin", fullName = joinOnly))
        core.exact("/_delete link #3", result("groupLinkDeleted"))
        core.push(groupUpdated("admin", "", joinOnly))
        h.awaitIdle()
        reloadList()
        assertTrue(core.sent("/_delete link").isEmpty())
        lock.linkUnknown = false
        reloadList()
        assertEquals(1, core.sent("/_delete link #3").size)
    }

    @Test
    fun whileTheLockCantSayTheGroupsLinkIsNotHandedOutOrMade() {
        lock.joinLinks[groupChatId] = lockedLink(0)
        ownerWithLink(fullName = joinOnly)
        lock.linkUnknown = true
        val refused = answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.error()
        assertEquals(ErrorMapper.JOIN_LINK_UNKNOWN, refused.message)
        assertTrue(core.sent("/_get link").isEmpty())
        assertTrue(core.sent("/_create link").isEmpty())
        // A group with no join password: no plain link either.
        h.close()
        lock.joinLinks.clear()
        ownerWithLink()
        lock.linkUnknown = true
        assertEquals(ErrorMapper.JOIN_LINK_UNKNOWN, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.error().message)
        assertTrue(core.sent("/_get link").isEmpty())
        assertTrue(core.sent("/_create link").isEmpty())
    }

    @Test
    fun whileTheLockCantSayTheJoinPasswordIsNotChangedAndNothingIsDeleted() {
        val stored = ownerWithLink()
        lock.linkUnknown = true
        val typed = joinPassword.toCharArray()
        val refused = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, typed, it) }.error()
        assertEquals(ErrorMapper.JOIN_LINK_UNKNOWN, refused.message)
        assertTrue("the caller's array is overwritten", zeroed(typed))
        assertTrue(core.sent("/_delete link").isEmpty())
        assertTrue(core.sent("/_group_profile").isEmpty())
        assertTrue(core.sent("/_create link").isEmpty())
        assertEquals("the old link stays", 0, stored.get())
        assertEquals(ErrorMapper.JOIN_LINK_UNKNOWN,
            answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, null, it) }.error().message)
        assertTrue(core.sent("/_delete link").isEmpty())
    }

    @Test
    fun whileTheLockCantSayTheLinkIsNotDeleted() {
        val kept = lockedLink(0)   // a fresh salt each call: compare with this one
        lock.joinLinks[groupChatId] = kept
        val stored = ownerWithLink(fullName = joinOnly)
        lock.linkUnknown = true
        assertEquals(ErrorMapper.JOIN_LINK_UNKNOWN, answer<Unit> { h.engine.deleteGroupLink(groupChatId, it) }.error().message)
        assertTrue(core.sent("/_delete link").isEmpty())
        assertEquals(0, stored.get())
        assertEquals("the kept locked link stays", kept, lock.joinLinks[groupChatId])
    }

    /** A damaged value is replaced with the join bit this phone knows: not a guess while the lock can't say. */
    @Test
    fun whileTheLockCantSayThePasswordToOpenIsNotWritten() {
        startWith(info(myRole = "owner", fullName = joinOnly))
        core.groupProfiles(3, info(myRole = "owner", fullName = joinOnly), result("groupUpdated"))
        lock.linkUnknown = true
        val typed = openPassword.toCharArray()
        assertEquals(ErrorMapper.JOIN_LINK_UNKNOWN, answer<Unit> { h.engine.setOpenPassword(groupChatId, typed, it) }.error().message)
        assertTrue(zeroed(typed))
        assertTrue(core.sent("/_group_profile").isEmpty())
    }

    /** The marks fall back to the group's profile: no claim either way about a kept link. */
    @Test
    fun whileTheLockCantSayTheJoinPasswordShowsAsTheProfileHasIt() {
        lock.joinLinks[groupChatId] = lockedLink(0)
        lock.linkUnknown = true
        startWith(info(myRole = "owner"))
        assertFalse("no bit in the profile: off, whatever is kept", row(groupChatId).joinPassword)
        assertEquals(GroupProtection(joinPassword = false, openPassword = false, canChange = true),
            answer<GroupProtection> { h.engine.groupProtection(groupChatId, it) }.value())
        h.close()
        startWith(info(myRole = "owner", fullName = joinOnly))
        assertTrue(row(groupChatId).joinPassword)
        assertEquals(GroupProtection(joinPassword = true, openPassword = false, canChange = true),
            answer<GroupProtection> { h.engine.groupProtection(groupChatId, it) }.value())
    }

    /** Leaving goes on; the kept link that couldn't be forgotten meanwhile is harmless (it is never handed out again). */
    @Test
    fun whileTheLockCantSayLeavingStillWorks() {
        lock.joinLinks[groupChatId] = lockedLink(0)
        ownerWithLink()
        lock.linkUnknown = true
        core.exact("/_leave #3", result("leftMemberUser"))
        answer<Unit> { h.engine.leaveGroup(groupChatId, it) }.value()
        assertEquals(1, core.sent("/_leave #3").size)
    }

    // ---- joining by a locked link ----

    private fun groupPlan(n: Int) = """{"result":{"type":"connectionPlan","user":${FakeCore.USER},
        "connLink":{"connFullLink":"${fullLink(n)}","connShortLink":"${shortLink(n)}"},
        "connectionPlan":{"type":"groupLink","groupLinkPlan":{"type":"ok","groupSLinkInfo_":{"direct":true,"groupRelays":[]},
        "groupSLinkData_":{"groupProfile":{"displayName":"Team","fullName":""}},"ownerVerification":null}}}}"""

    private fun joinable(n: Int) {
        harness()
        h.startRunning()
        core.prefix("/_connect plan 1 ", groupPlan(n))
        core.prefix("/_connect 1 ", result("sentInvitation"))
    }

    @Test
    fun theRightPasswordJoinsWithThePlainLinkInside() {
        joinable(7)
        val locked = lockedLink(7)
        assertEquals(app.encrogram.core.api.LinkCheck.NeedsPassword, h.engine.checkLink(locked))
        val typed = joinPassword.toCharArray()
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.connect(locked, typed, it) }.value())
        assertTrue(zeroed(typed))
        assertEquals(listOf(LockPurpose.GROUP_LINK), lock.attempts)
        // The plain link, with our relay's port and key put back, is what the core was asked about.
        assertEquals("/_connect plan 1 ${shortLink(7)}", core.sent("/_connect plan").single().cmd)
        assertEquals("/_connect 1 ${fullLink(7)} ${shortLink(7)}", core.sent("/_connect 1 ").single().cmd)
        assertEquals("test-net", core.sent("/_connect plan").single().thread)
    }

    @Test
    fun aWrongPasswordTheDuressCodeOrABrokenLockSendNothing() {
        joinable(7)
        val locked = lockedLink(7)
        assertEquals(LockAnswer.Result.WRONG, answer<LockAnswer> { h.engine.connect(locked, "wrong pass 1".toCharArray(), it) }.value().result)
        lock.duress = "duress code 1"
        assertEquals(LockAnswer.WIPED, answer<LockAnswer> { h.engine.connect(locked, "duress code 1".toCharArray(), it) }.value())
        assertEquals("the duress code never reaches the check", 1, lock.checksRun.get())
        lock.attemptFails = true
        val broken = answer<LockAnswer> { h.engine.connect(locked, joinPassword.toCharArray(), it) }.error()
        assertEquals(SecuredError.Kind.LOCKED, broken.kind)
        assertEquals(ErrorMapper.LOCK_NOT_READY, broken.message)
        assertTrue(core.sent("/_connect").isEmpty())
    }

    @Test
    fun aLockedLinkWithoutItsPasswordAndAPlainLinkWithOneFailClosed() {
        joinable(7)
        val withoutPassword = answer<Unit> { h.engine.connect(lockedLink(7), it) }.error()
        assertEquals(SecuredError.Kind.INVALID_LINK, withoutPassword.kind)
        assertEquals(ErrorMapper.LINK_NEEDS_PASSWORD, withoutPassword.message)
        val plain = answer<LockAnswer> { h.engine.connect(plainLink(7), joinPassword.toCharArray(), it) }.error()
        assertEquals(SecuredError.Kind.INVALID_LINK, plain.kind)
        assertTrue("the password is never tried on a plain link", lock.attempts.isEmpty())
        val foreign = lockedLink(7).replace(host, "smp8.simplex.im")
        assertEquals(SecuredError.Kind.UNAPPROVED_RELAY, answer<LockAnswer> { h.engine.connect(foreign, joinPassword.toCharArray(), it) }.error().kind)
        assertTrue(lock.attempts.isEmpty())
        assertTrue(core.sent("/_connect").isEmpty())
    }

    // =============================================================================================================
    // Part 3: "password to open" in the group profile
    // =============================================================================================================

    @Test
    fun thePasswordToOpenIsWrittenToFullNameWithTheRestOfTheProfileKept() {
        startWith(info(myRole = "owner", fullName = joinOnly))
        core.groupProfiles(3, info(myRole = "owner", fullName = joinOnly), result("groupUpdated"))
        val typed = openPassword.toCharArray()
        answer<Unit> { h.engine.setOpenPassword(groupChatId, typed, it) }.value()
        assertTrue(zeroed(typed))

        val sent = JSONObject(core.sent("/_group_profile #3 ").single().cmd.removePrefix("/_group_profile #3 "))
        val settings = GroupLock.parse(sent.getString("fullName"))!!
        assertTrue("the join bit kept", settings.join)
        assertTrue(settings.open)
        assertTrue(settings.check!!.matches(openPassword.toCharArray()))
        assertFalse(settings.check!!.matches("open sesame 2".toCharArray()))
        // Everything else as stored.
        val expected = JSONObject(info(myRole = "owner", fullName = joinOnly)).getJSONObject("groupProfile")
        expected.put("fullName", sent.getString("fullName"))
        assertTrue(sameJson(expected, sent))
        // The owner's own phone asks too: a lock on every member's screen.
        assertTrue(row(groupChatId).openPassword)
        assertTrue(row(groupChatId).contentLocked)

        // Turned off: only the join bit stays.
        answer<Unit> { h.engine.setOpenPassword(groupChatId, null, it) }.value()
        assertEquals(GroupLock.Settings(join = true, check = null), GroupLock.parse(sentFullNames().last()))
    }

    @Test
    fun onlyTheOwnerSetsAPasswordToOpenAndItMustBeLongEnough() {
        startWith(info(myRole = "admin"))
        assertEquals(ErrorMapper.ONLY_OWNERS_PASSWORD,
            answer<Unit> { h.engine.setOpenPassword(groupChatId, openPassword.toCharArray(), it) }.error().message)
        h.close()
        startWith(info(myRole = "owner"))
        assertEquals(ErrorMapper.GROUP_PASSWORD_SHORT,
            answer<Unit> { h.engine.setOpenPassword(groupChatId, "short".toCharArray(), it) }.error().message)
        assertTrue(core.sent("/_group_profile").isEmpty())
    }

    @Test
    fun aMembersEngineReadsThePasswordToOpenFromTheProfileItReceives() {
        // The owner's update arrives as a list reload: the row then asks for the password.
        startWith(info())
        assertFalse(row(groupChatId).openPassword)
        core.chats = chatsReply(contact(5, "Bob", last = rcv(40)), group(info(fullName = openOnly)))
        core.push("""{"result":{"type":"groupUpdated","user":${FakeCore.USER},"fromGroup":${info()},"toGroup":${info(fullName = openOnly)}}}""")
        h.awaitIdle()
        h.main.fireTimers()
        h.awaitIdle()
        assertTrue(row(groupChatId).openPassword)
        assertTrue(row(groupChatId).contentLocked)
        assertEquals(SecuredError.Kind.LOCKED, answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.error().kind)
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value())
        assertTrue(answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.results.single() is app.encrogram.core.api.SecuredResult.Ok)
    }

    // =============================================================================================================
    // Part 4: the fix round of review rk3 (findings 2, 3, 4, 6, 7; the fake as the real lock)
    // =============================================================================================================

    /** Finding 2: the chat screen closed while the password was being checked. The lock's own rule is in LockServiceTest. */
    @Test
    fun aCloseWhileThePasswordIsCheckedLeavesTheGroupClosed() {
        startWith(info(fullName = openOnly))
        lock.duringCheck = { h.engine.closeGroup(groupChatId) }
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value())
        assertTrue(row(groupChatId).contentLocked)
        assertEquals(SecuredError.Kind.LOCKED, answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.error().kind)
        lock.duringCheck = null
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value())
        assertFalse(row(groupChatId).contentLocked)
    }

    /**
     * Review rk5, finding 2: Open tapped, then Back, while the engine thread is still busy: the close lands before the
     * attempt begins. The baseline was read when `openGroup` was called, so the close still wins.
     */
    @Test
    fun aCloseBeforeTheAttemptBeginsLeavesTheGroupClosed() {
        startWith(info(fullName = openOnly))
        // The engine thread is busy with a slow core call; openGroup's work queues behind it.
        val busy = core.hold("/_get chat @5")
        val read = Answer<List<SecuredMessage>>()
        h.engine.messages(5, 20, read)
        busy.awaitEntered()
        val open = Answer<LockAnswer>()
        h.engine.openGroup(groupChatId, openPassword.toCharArray(), open)
        h.engine.closeGroup(groupChatId)
        assertTrue("the attempt hasn't begun", lock.attempts.isEmpty())
        busy.release()
        h.waitFor("the answer", 20_000) { open.results.isNotEmpty() }
        h.awaitIdle()

        assertEquals("the password was right", LockAnswer.OPENED, open.value())
        assertEquals(listOf(LockPurpose.GROUP_OPEN), lock.attempts.toList())
        assertTrue("not marked: its screen went", row(groupChatId).contentLocked)
        assertEquals(SecuredError.Kind.LOCKED, answer<List<SecuredMessage>> { h.engine.messages(groupChatId, 20, it) }.error().kind)
        // Opened again with no close meanwhile: open.
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value())
        assertFalse(row(groupChatId).contentLocked)
    }

    /** Finding 3: `chats()` is covered from the moment the lock locks, before the list is published again. */
    @Test
    fun theListIsCoveredTheMomentTheLockLocks() {
        startWith(info(fullName = openOnly))
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value())
        assertFalse(row(groupChatId).contentLocked)
        assertEquals("m40", row(5).lastMessageText)
        // The lock's word is held back: a main or engine thread busy with a long core call.
        lock.delivery = FakeLockAccess.Delivery.HELD
        h.listener.log.clear()
        h.engine.closeGroup(groupChatId)
        assertTrue("closed: covered at once", row(groupChatId).contentLocked)
        assertFalse(row(5).contentLocked)
        lock.lockNow()
        assertTrue(row(5).contentLocked)
        assertNull(row(5).lastMessageText)
        assertTrue(h.engine.chats().all { it.contentLocked })
        h.awaitIdle()
        assertFalse("nothing was published meanwhile", h.listener.log.contains("chats"))
        // The publish that follows agrees.
        lock.deliverHeld()
        h.awaitIdle()
        assertTrue(h.listener.log.contains("chats"))
        assertTrue(h.engine.chats().all { it.contentLocked })
        lock.unlock()
        h.awaitIdle()
        assertEquals("m40", row(5).lastMessageText)
        assertTrue("the group asks again", row(groupChatId).contentLocked)
    }

    /**
     * Finding 4: write calls never hand a covered message back. Delete is refused too: a delete that only marks hands
     * the row back (onMessageChanged) and its refusals tell whose a message is, and a lock view has nothing to select.
     */
    @Test
    fun writeCallsOnACoveredChatAreRefusedBeforeTheCoreIsAsked() {
        startWith(info(fullName = openOnly))
        val before = core.calls.size
        fun locked(a: Answer<*>) = assertEquals(SecuredError.Kind.LOCKED, a.error().kind)
        val g = groupChatId
        locked(answer<Unit> { h.engine.itemAction(g, listOf(60L, 61L), ItemAction.ForwardTo(SAVED_MESSAGES_CHAT_ID), it) })
        locked(answer<Unit> { h.engine.itemAction(5, listOf(40L), ItemAction.ForwardTo(g), it) })
        locked(answer<Unit> { h.engine.itemAction(g, listOf(60L), ItemAction.Edit("edited"), it) })
        locked(answer<Unit> { h.engine.itemAction(g, listOf(60L), ItemAction.React("👍", true), it) })
        locked(answer<Unit> { h.engine.itemAction(g, listOf(60L), ItemAction.DeleteForMe, it) })
        locked(answer<Unit> { h.engine.itemAction(g, listOf(60L), ItemAction.DeleteForEveryone, it) })
        locked(answer<SecuredMessage> { h.engine.sendMessage(g, "a reply", 60L, it) })
        locked(answer<SecuredMessage> { h.engine.sendMedia(g, prepared(), "", 60L, it) })
        locked(answer<Unit> { h.engine.reportMessage(g, 60L, ReportReason.SPAM, "", it) })
        val asked = core.calls.drop(before).map { it.cmd }
        assertTrue("nothing read or sent: $asked", asked.none { cmd ->
            listOf("/_get chat", "/_forward", "/_update item", "/_reaction", "/_delete item", "/_delete member item", "/_send", "/_report")
                .any { cmd.startsWith(it) }
        })

        // Opened: the same calls reach the core again.
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(g, openPassword.toCharArray(), it) }.value())
        val opened = core.calls.size
        answer<Unit> { h.engine.itemAction(g, listOf(60L), ItemAction.ForwardTo(5), it) }
        assertTrue("past the gate: the message is read", core.calls.drop(opened).any { it.cmd.startsWith("/_get chat #3") })

        // The passcode covers a 1:1 chat the same way; a send without a reply still goes.
        lock.lockNow()
        h.awaitIdle()
        locked(answer<Unit> { h.engine.itemAction(5, listOf(40L), ItemAction.ForwardTo(SAVED_MESSAGES_CHAT_ID), it) })
        locked(answer<SecuredMessage> { h.engine.sendMessage(5, "a reply", 40L, it) })
        val sends = core.sent("/_send").size
        answer<SecuredMessage> { h.engine.sendMessage(5, "no reply", null, it) }
        assertEquals(sends + 1, core.sent("/_send").size)
    }

    private fun prepared() = PreparedMedia(MediaKind.FILE, "report.pdf", 1_000L, "application/pdf", null, null, true, 424242L)

    /** Finding 6: a stop or wipe during the key stretch gets no locked link and no delete. */
    @Test
    fun aWipeDuringTheKeyStretchAnswersNoLinkAndSendsNothing() {
        ownerWithLink()
        // On the phrase thread, after the stretch: a wipe begins (not awaited: it waits behind this thread).
        lock.onSetJoinLink = { h.engine.wipePart.quiesce { } }
        val a = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }
        assertEquals(ErrorMapper.notRunning(EngineState.STARTING).kind, a.error().kind)
        val made = core.indexOf("/_create link #3")
        assertTrue(made >= 0)
        assertTrue("nothing sent after the stretch", core.calls.drop(made + 1).none { it.cmd.startsWith("/_delete link") })
    }

    @Test
    fun theLinkCantBeDeletedWhileItIsBeingReplaced() {
        val stored = ownerWithLink()
        val slow = core.hold("/_create link #3")
        val change = Answer<SecuredInvite>()
        h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), change)
        slow.awaitEntered()
        val meanwhile = Answer<Unit>()
        h.engine.deleteGroupLink(groupChatId, meanwhile)
        h.waitFor("the delete call") { meanwhile.results.isNotEmpty() }
        assertEquals(ErrorMapper.GROUP_LINK_CHANGING, meanwhile.error().message)
        slow.release()
        h.waitFor("the change", 20_000) { change.results.isNotEmpty() }
        h.awaitIdle()
        assertEquals(change.value().link, lock.joinLinks[groupChatId])
        assertEquals("the new link stays live", 1, stored.get())
    }

    /** Finding 7: step 4 failed after the bit went on. The owner is told plainly, and setting it again works. */
    @Test
    fun anOwnerWhoseChangeStoppedHalfWayIsToldPlainlyAndCanSetItAgain() {
        val stored = ownerWithLink()
        lock.storeFails = true
        assertEquals(SecuredError.Kind.STORAGE,
            answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.error().kind)
        lock.storeFails = false
        assertTrue("the bit stayed on", row(groupChatId).joinPassword)
        assertNull(lock.joinLinks[groupChatId])
        val refused = answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.error()
        assertEquals(ErrorMapper.JOIN_LINK_NOT_KEPT, refused.message)
        assertFalse(refused.message.contains("another phone"))

        val again = answer<SecuredInvite> { h.engine.setJoinPassword(groupChatId, joinPassword.toCharArray(), it) }.value()
        assertEquals(again.link, lock.joinLinks[groupChatId])
        assertEquals(stored.get()?.let { plainLink(it) }, GroupLinkLock.open(again.link, joinPassword.toCharArray()))
        assertEquals(again.link, answer<SecuredInvite> { h.engine.groupLink(groupChatId, it) }.value().link)
    }

    /** The fake as the real lock: a group typed open while the passcode is locked isn't marked (LockSession.opened). */
    @Test
    fun aGroupIsNotMarkedOpenWhileThePasscodeIsLocked() {
        startWith(info(fullName = openOnly))
        lock.lockNow()
        h.awaitIdle()
        assertEquals(LockAnswer.OPENED, answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.value())
        lock.unlock()
        h.awaitIdle()
        assertFalse(row(5).contentLocked)
        assertTrue("the passcode first, then the group asks again", row(groupChatId).contentLocked)
    }

    /** The fake as the real lock: the duress code is compared before the count is written, so it erases even then. */
    @Test
    fun theDuressCodeErasesEvenWhenTheCountCantBeWritten() {
        startWith(info(fullName = openOnly))
        lock.duress = "duress code 1"
        lock.attemptFails = true
        assertEquals(LockAnswer.WIPED, answer<LockAnswer> { h.engine.openGroup(groupChatId, "duress code 1".toCharArray(), it) }.value())
        assertEquals(SecuredError.Kind.LOCKED,
            answer<LockAnswer> { h.engine.openGroup(groupChatId, openPassword.toCharArray(), it) }.error().kind)
        assertEquals(0, lock.checksRun.get())
    }

    private companion object {
        /** PBKDF2 rounds of the test's "password to open" check value (through [EngineHarness]'s `openRounds`). */
        const val TEST_ROUNDS = 1_000
    }
}

/**
 * [LockAccess] for engine tests: a passcode switch, groups opened, kept locked links, and failures on demand. It keeps
 * the real lock's rules the engine relies on (review rk3, answer 7; `LockService`, `LockMachine`, `LockSession`):
 * - the session listener is posted to the main thread ([main]), never called inline; [Delivery.HELD] keeps it back to
 *   show what the engine answers before it arrives;
 * - the duress code is compared first, before a count that can't be written ([attemptFails]) and before the check;
 * - a group is marked open only while the passcode isn't locked, and only when no [closeGroup] came since the baseline
 *   (read when the attempt begins, or carried from `openGroup` through [GroupCloses]); [lockNow] drops every mark.
 */
internal class FakeLockAccess : LockAccess, GroupCloses {
    /** How the session listener is called. */
    enum class Delivery {
        /** As the real lock: posted to [main]. The default. */
        POSTED,
        /** Kept until [deliverHeld]: a main or engine thread busy elsewhere. */
        HELD,
        /** At once, on the caller's thread (no test needs it today; kept for one that does). */
        INLINE,
    }

    @Volatile var passcodeLocked = false
    val opened: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    val joinLinks = ConcurrentHashMap<Long, String>()
    @Volatile var duress: String? = null
    /** The count can't be written: thrown after the duress compare and before the check (LockMachine rows 1 and 5). */
    @Volatile var attemptFails = false
    @Volatile var storeFails = false
    /**
     * The lock can't say right now (loading, BROKEN or being erased): [joinLink] and [setJoinLink] throw, as the real
     * lock's do (review rk4, finding 1). [joinLinks] stays as it was, for when it can say again.
     */
    @Volatile var linkUnknown = false
    val attempts = CopyOnWriteArrayList<LockPurpose>()
    /** Checks that ran (a duress code or a failed count runs none). */
    val checksRun = AtomicInteger()
    @Volatile var delivery = Delivery.POSTED
    /** The harness's main thread, where [Delivery.POSTED] calls go. */
    @Volatile var main: MainThread? = null
    /** Runs inside a right [LockPurpose.GROUP_OPEN] attempt, after its check and before the mark (during the stretch). */
    @Volatile var duringCheck: (() -> Unit)? = null
    /** Runs inside [setJoinLink] before it stores (the phrase thread, after the link's key stretch). */
    @Volatile var onSetJoinLink: (() -> Unit)? = null
    @Volatile private var listener: (() -> Unit)? = null
    private val held = CopyOnWriteArrayList<() -> Unit>()
    /** Per group, the closes so far (LockService's rule: a close during an attempt wins). */
    private val closes = ConcurrentHashMap<Long, Long>()

    fun lockNow() {
        synchronized(this) {
            passcodeLocked = true
            opened.clear()
        }
        changed()
    }

    fun unlock() {
        passcodeLocked = false
        changed()
    }

    /** Lets the held listener calls go, posted as the real lock does, and goes back to [Delivery.POSTED]. */
    fun deliverHeld() {
        delivery = Delivery.POSTED
        val calls = ArrayList(held)
        held.clear()
        for (call in calls) post(call)
    }

    private fun changed() {
        val l = listener ?: return
        when (delivery) {
            Delivery.POSTED -> post(l)
            Delivery.HELD -> held.add(l)
            Delivery.INLINE -> l()
        }
    }

    private fun post(call: () -> Unit) {
        val m = checkNotNull(main) { "FakeLockAccess.main: set it to the harness's main thread" }
        m.post(Runnable { call() })
    }

    override fun contentLocked() = passcodeLocked

    override fun groupOpened(groupChatId: Long) = groupChatId in opened

    override fun closeGroup(groupChatId: Long) {
        val removed = synchronized(this) {
            closes.merge(groupChatId, 1L) { a, b -> a + b }
            opened.remove(groupChatId)
        }
        if (removed) changed()
    }

    override fun attempt(purpose: LockPurpose, groupChatId: Long?, typed: CharArray, check: (CharArray) -> Boolean): LockAnswer =
        attemptSince(purpose, groupChatId, groupChatId?.let { closesOf(it) }, typed, check)

    override fun closesOf(groupChatId: Long): Long = closes[groupChatId] ?: 0L

    override fun attemptGroupOpen(groupChatId: Long, typed: CharArray, closedAt: Long, check: (CharArray) -> Boolean): LockAnswer =
        attemptSince(LockPurpose.GROUP_OPEN, groupChatId, closedAt, typed, check)

    private fun attemptSince(purpose: LockPurpose, groupChatId: Long?, closedAt: Long?, typed: CharArray, check: (CharArray) -> Boolean): LockAnswer {
        attempts.add(purpose)
        if (duress != null && String(typed) == duress) return LockAnswer.WIPED
        if (attemptFails) throw IOException("test: not counted")
        checksRun.incrementAndGet()
        if (!check(typed)) return LockAnswer(LockAnswer.Result.WRONG)
        if (purpose == LockPurpose.GROUP_OPEN && groupChatId != null) {
            duringCheck?.invoke()
            val marked = synchronized(this) {
                !passcodeLocked && (closes[groupChatId] ?: 0L) == closedAt && opened.add(groupChatId)
            }
            if (marked) changed()
        }
        return LockAnswer.OPENED
    }

    override fun joinLink(groupChatId: Long): String? {
        if (linkUnknown) throw IOException("test: not known")
        return joinLinks[groupChatId]
    }

    override fun setJoinLink(groupChatId: Long, lockedLink: String?) {
        onSetJoinLink?.invoke()
        if (linkUnknown) throw IOException("test: not ready")
        if (storeFails) throw IOException("test: not saved")
        if (lockedLink == null) joinLinks.remove(groupChatId) else joinLinks[groupChatId] = lockedLink
    }

    override fun setSessionListener(listener: (() -> Unit)?) {
        this.listener = listener
    }
}
