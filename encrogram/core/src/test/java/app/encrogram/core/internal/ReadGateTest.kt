package app.encrogram.core.internal

import app.encrogram.core.api.ChatKind
import app.encrogram.core.api.ChatSummary
import app.encrogram.core.api.GROUP_CHAT_ID_BASE
import app.encrogram.core.api.GroupEvent
import app.encrogram.core.api.LockAccess
import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.MediaKind
import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MessageStatus
import app.encrogram.core.api.SAVED_MESSAGES_CHAT_ID
import app.encrogram.core.api.SecuredError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** K5 part 1: the read gate's table (research/locks-and-duress.md §3.2), row by row, and the covered list row. */
class ReadGateTest {

    /** A lock with only what the gate asks: the passcode session and the groups opened in it. */
    private class FakeLock(var passcodeLocked: Boolean = false, val opened: MutableSet<Long> = HashSet()) : LockAccess {
        var openedAsked = 0
        override fun contentLocked() = passcodeLocked
        override fun groupOpened(groupChatId: Long): Boolean {
            openedAsked++
            return groupChatId in opened
        }
        override fun closeGroup(groupChatId: Long) {
            opened.remove(groupChatId)
        }
        override fun attempt(purpose: LockPurpose, groupChatId: Long?, typed: CharArray, check: (CharArray) -> Boolean) = LockAnswer.OPENED
        override fun joinLink(groupChatId: Long): String? = null
        override fun setJoinLink(groupChatId: Long, lockedLink: String?) {}
        override fun setSessionListener(listener: (() -> Unit)?) {}
    }

    private val group = GROUP_CHAT_ID_BASE + 3
    private val contact = 7L

    @Test
    fun theTableRowByRow() {
        // Row 1: the passcode session is locked: every chat, whatever else.
        for (isGroup in listOf(false, true)) for (open in listOf(false, true)) for (opened in listOf(false, true)) {
            assertTrue("passcode, group=$isGroup open=$open opened=$opened", ReadGate.locked(true, isGroup, open, opened))
        }
        // Row 2: not a group: the open password never applies.
        for (open in listOf(false, true)) for (opened in listOf(false, true)) assertFalse(ReadGate.locked(false, false, open, opened))
        // Row 3: a group without an open password.
        for (opened in listOf(false, true)) assertFalse(ReadGate.locked(false, true, false, opened))
        // Row 4: a group with an open password, not opened in this session.
        assertTrue(ReadGate.locked(false, true, true, false))
        // Row 5: the same, opened.
        assertFalse(ReadGate.locked(false, true, true, true))
    }

    @Test
    fun theLockAsItIsNow() {
        val lock = FakeLock()
        assertFalse(ReadGate.locked(lock, contact, openPassword = false))
        assertFalse(ReadGate.locked(lock, group, openPassword = false))
        assertTrue(ReadGate.locked(lock, group, openPassword = true))
        lock.opened.add(group)
        assertFalse(ReadGate.locked(lock, group, openPassword = true))
        // Another group with an open password stays locked.
        assertTrue(ReadGate.locked(lock, group + 1, openPassword = true))
        // Closing the chat locks the group again.
        lock.closeGroup(group)
        assertTrue(ReadGate.locked(lock, group, openPassword = true))
        // The passcode covers everything, Saved Messages and opened groups included.
        lock.opened.add(group)
        lock.passcodeLocked = true
        for (id in listOf(contact, group, SAVED_MESSAGES_CHAT_ID)) assertTrue("chat $id", ReadGate.locked(lock, id, openPassword = false))
        assertTrue(ReadGate.locked(lock, group, openPassword = true))
        lock.passcodeLocked = false
        assertFalse(ReadGate.locked(lock, SAVED_MESSAGES_CHAT_ID, openPassword = false))
    }

    @Test
    fun theOpenMarkIsAskedOnlyWhenItMatters() {
        val lock = FakeLock()
        ReadGate.locked(lock, contact, openPassword = true)
        ReadGate.locked(lock, group, openPassword = false)
        assertEquals(0, lock.openedAsked)
        ReadGate.locked(lock, group, openPassword = true)
        assertEquals(1, lock.openedAsked)
        lock.passcodeLocked = true
        ReadGate.locked(lock, group, openPassword = true)
        assertEquals(1, lock.openedAsked)
    }

    @Test
    fun noLockNeverLocks() {
        for (id in listOf(contact, group, SAVED_MESSAGES_CHAT_ID)) {
            for (open in listOf(false, true)) assertFalse(ReadGate.locked(LockAccess.NONE, id, open))
        }
    }

    @Test
    fun aCoveredRowKeepsItsPlaceAndLosesItsPreview() {
        val row = ChatSummary(
            chatId = group, displayName = "Team", lastMessageText = "see you at 6", lastMessageTimeMs = 1_796_500_000_000L,
            unreadCount = 5, verified = false, ready = true, lastMessageStatus = MessageStatus.RECEIVED, pinned = true,
            muted = true, archived = true, disappearingTtlSeconds = 60, kind = ChatKind.GROUP, memberCount = 4,
            myRole = MemberRole.MEMBER, lastMessageSender = "Ann", lastEvent = GroupEvent(GroupEvent.Kind.JOINED, "Bob"),
            lastMessageMedia = MediaKind.IMAGE, joinPassword = true, openPassword = true,
        )
        val covered = ReadGate.cover(row)
        assertNull(covered.lastMessageText)
        assertNull(covered.lastMessageSender)
        assertNull(covered.lastMessageMedia)
        assertNull(covered.lastEvent)
        assertNull(covered.lastMessageStatus)
        assertTrue(covered.contentLocked)
        // Everything else exactly as it was.
        val back = covered.copy(
            lastMessageText = row.lastMessageText, lastMessageSender = row.lastMessageSender, lastMessageMedia = row.lastMessageMedia,
            lastEvent = row.lastEvent, lastMessageStatus = row.lastMessageStatus, contentLocked = false,
        )
        assertEquals(row, back)
    }

    /** Review rk3, finding 3: the published rows checked again against the lock as it is when they are read. */
    @Test
    fun publishedRowsAreCoveredByTheLockAsItIsNow() {
        fun row(id: Long, open: Boolean = false) = ChatSummary(
            chatId = id, displayName = "c$id", lastMessageText = "hello $id", lastMessageTimeMs = 1L, unreadCount = 0,
            verified = false, ready = true, openPassword = open,
        )
        val rows = listOf(row(contact), row(group, open = true), row(group + 1), row(SAVED_MESSAGES_CHAT_ID))
        val lock = FakeLock(opened = hashSetOf(group))
        // Nothing to cover: the very same list.
        assertTrue(ReadGate.coverNow(rows, lock) === rows)
        // The group's screen closed: that row only.
        lock.closeGroup(group)
        val closed = ReadGate.coverNow(rows, lock)
        assertEquals(listOf(false, true, false, false), closed.map { it.contentLocked })
        assertNull(closed[1].lastMessageText)
        assertEquals("hello $contact", closed[0].lastMessageText)
        assertFalse("the published list is left alone", rows[1].contentLocked)
        // The passcode locked: every row, Saved Messages included, before any publish.
        lock.opened.add(group)
        lock.passcodeLocked = true
        val locked = ReadGate.coverNow(rows, lock)
        assertTrue(locked.all { it.contentLocked && it.lastMessageText == null })
        assertEquals(rows.map { it.chatId }, locked.map { it.chatId })
        // A covered row stays covered: only a publish uncovers it.
        lock.passcodeLocked = false
        val published = listOf(ReadGate.cover(row(contact)))
        assertTrue(ReadGate.coverNow(published, lock).single().contentLocked)
        assertTrue(ReadGate.coverNow(emptyList(), lock).isEmpty())
    }

    @Test
    fun theLockedAnswerIsItsOwnKindInPlainWords() {
        val e = ErrorMapper.locked()
        assertEquals(SecuredError.Kind.LOCKED, e.kind)
        assertEquals("Locked. Enter the password to open it.", e.message)
        for (word in listOf("encrypt", "unhackable", "military")) assertFalse(word, e.message.lowercase().contains(word))
    }
}
