package app.encrogram.core.lock

import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.LockState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every row of [LockSession]'s transition table. */
class LockSessionTest {

    private val off = LockSession(LockState.OFF)
    private val locked = LockSession(LockState.LOCKED)
    private val unlocked = LockSession(LockState.UNLOCKED)
    private val broken = LockSession(LockState.BROKEN)
    private val t = Lx.T0

    @Test
    fun startedFollowsTheFile() {
        assertEquals(off, LockSession.started(null))
        assertEquals(off, LockSession.started(LockRecord.empty(Lx.mark())))
        assertEquals(locked, LockSession.started(LockRecord.empty(Lx.mark()).copy(passcode = Lx.check(Lx.PASS))))
        assertEquals(LockState.BROKEN, LockSession.BROKEN.state)
        assertEquals("loading is locked (fail closed)", LockState.LOCKED, LockSession.LOADING.state)
        assertTrue(LockSession.LOADING.contentLocked)
        assertTrue(broken.contentLocked)
        assertTrue(locked.contentLocked)
        assertFalse(unlocked.contentLocked)
        assertFalse(off.contentLocked)
    }

    @Test
    fun openedPasscode() {
        assertEquals(off, off.opened(LockPurpose.PASSCODE, null))
        assertEquals(unlocked, locked.opened(LockPurpose.PASSCODE, null))
        assertEquals(unlocked, unlocked.opened(LockPurpose.PASSCODE, null))
        assertEquals(broken, broken.opened(LockPurpose.PASSCODE, null))
    }

    @Test
    fun openedGroupIsMarkedOnlyWhileContentIsShown() {
        assertEquals(setOf(Lx.GROUP), off.opened(LockPurpose.GROUP_OPEN, Lx.GROUP).openGroups)
        assertEquals(setOf(Lx.GROUP), unlocked.opened(LockPurpose.GROUP_OPEN, Lx.GROUP).openGroups)
        assertEquals(locked, locked.opened(LockPurpose.GROUP_OPEN, Lx.GROUP))
        assertEquals(broken, broken.opened(LockPurpose.GROUP_OPEN, Lx.GROUP))
        for (s in listOf(off, locked, unlocked, broken)) assertEquals(s, s.opened(LockPurpose.GROUP_LINK, Lx.GROUP))
    }

    @Test
    fun lockNow() {
        val open = unlocked.copy(openGroups = setOf(Lx.GROUP))
        assertEquals(locked, open.lockNow())
        assertEquals(locked, locked.copy(openGroups = setOf(Lx.GROUP)).lockNow())
        val offOpen = off.copy(openGroups = setOf(Lx.GROUP))
        assertEquals("nothing with no passcode", offOpen, offOpen.lockNow())
        assertEquals(broken, broken.lockNow())
    }

    @Test
    fun lockAfterZeroLocksAtBackground() {
        val open = unlocked.copy(openGroups = setOf(Lx.GROUP))
        val away = open.background(t, 0)
        assertEquals(LockState.LOCKED, away.state)
        assertTrue(away.openGroups.isEmpty())
        assertEquals(t, away.awayAtMs)
    }

    @Test
    fun lockAfterSixtyAndThreeHundred() {
        for (seconds in listOf(60, 300)) {
            val open = unlocked.copy(openGroups = setOf(Lx.GROUP))
            val away = open.background(t, seconds)
            assertEquals(open.copy(awayAtMs = t), away)
            val early = away.foreground(t + seconds * 1_000L - 1, seconds)
            assertEquals("back earlier keeps the session ($seconds)", open, early)
            val late = away.foreground(t + seconds * 1_000L, seconds)
            assertEquals(LockState.LOCKED, late.state)
            assertTrue(late.openGroups.isEmpty())
            assertNull(late.awayAtMs)
        }
    }

    @Test
    fun aSecondBackgroundKeepsTheFirstTime() {
        val away = unlocked.background(t, 60).background(t + 50 * Lx.SECOND, 60)
        assertEquals(t, away.awayAtMs)
        assertEquals(LockState.LOCKED, away.foreground(t + 60 * Lx.SECOND, 60).state)
    }

    @Test
    fun backgroundAndForegroundChangeNothingElseOutsideTheSession() {
        val offOpen = off.copy(openGroups = setOf(Lx.GROUP))
        assertEquals("no passcode: marks live on", offOpen, offOpen.background(t, 0).foreground(t + Lx.DAY, 0))
        assertEquals(locked, locked.background(t, 60).foreground(t + Lx.DAY, 60))
        assertEquals(broken, broken.background(t, 0).foreground(t + Lx.DAY, 0))
        assertEquals("foreground with no background", unlocked, unlocked.foreground(t + Lx.DAY, 60))
    }

    @Test
    fun closeGroupPasscodeChangesAndWiped() {
        for (s in listOf(off, locked, unlocked, broken)) {
            assertTrue(s.copy(openGroups = setOf(Lx.GROUP, Lx.GROUP2)).closeGroup(Lx.GROUP).openGroups == setOf(Lx.GROUP2))
        }
        assertEquals(unlocked, off.passcodeSet())
        assertEquals(unlocked, locked.passcodeSet())
        val open = unlocked.copy(openGroups = setOf(Lx.GROUP))
        assertEquals("marks kept", open.copy(state = LockState.OFF), open.passcodeRemoved())
    }

    /** Was "WIPED is OFF" before review rk1: a wipe now keeps content locked until the lock reads its file again. */
    @Test
    fun erasingIsLockedAndNoEventMovesItUntilTheFileIsReadAgain() {
        val wiped = LockSession.WIPED
        assertEquals(LockState.LOCKED, wiped.state)
        assertTrue(wiped.erasing)
        assertTrue(wiped.contentLocked)
        assertTrue(wiped.openGroups.isEmpty())
        assertNull(wiped.awayAtMs)
        for (purpose in LockPurpose.values()) assertEquals(purpose.name, wiped, wiped.opened(purpose, Lx.GROUP))
        assertEquals(wiped, wiped.lockNow())
        assertEquals(wiped, wiped.background(t, 0))
        assertEquals(wiped, wiped.foreground(t + Lx.DAY, 0))
        assertEquals(wiped, wiped.closeGroup(Lx.GROUP))
        assertEquals(wiped, wiped.passcodeSet())
        assertEquals(wiped, wiped.passcodeRemoved())
        assertEquals("the read after the wipe ends it", off, LockSession.started(null))
        assertFalse(LockSession.started(null).erasing)
    }
}
