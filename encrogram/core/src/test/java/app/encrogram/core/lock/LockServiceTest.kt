package app.encrogram.core.lock

import app.encrogram.core.api.LockAccess
import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockAnswer.Result
import app.encrogram.core.api.LockListener
import app.encrogram.core.api.LockPurpose
import app.encrogram.core.api.LockState
import app.encrogram.core.api.LockStatus
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.api.SecuredLock
import app.encrogram.core.api.SecuredLocks
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.api.WipeReach
import app.encrogram.core.internal.Answer
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.wipe.WipeLatch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LockServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var h: LockHarness
    private val logs = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        h = LockHarness(tmp.root)
        SecuredLog.testSink = { logs.add(it) }
    }

    /** Every test is also a canary: nothing typed or stored in any log line, and every line is fixed words and a number. */
    @After
    fun tearDown() {
        WipeLatch.open()
        SecuredLog.testSink = null
        h.shutdown()
        val secrets = listOf(Lx.PASS, Lx.PASS2, Lx.DURESS, Lx.GROUP_PASSWORD, Lx.LINK, "example.com", Lx.GROUP.toString())
        val shape = Regex("^[A-Z_]+( kind=[A-Za-z0-9_.-]+)?( n=-?[0-9]+)?$")
        for (line in logs) {
            assertTrue("log line shape: $line", shape.matches(line))
            for (s in secrets) assertFalse("log line carries a secret: $line", line.contains(s))
        }
    }

    private fun c(code: String) = code.toCharArray()

    private fun unlock(l: SecuredLock, code: String) = h.call<LockAnswer> { l.unlock(c(code), it) }

    private fun setPasscode(l: SecuredLock, current: String?, code: String) =
        h.call<LockStatus> { l.setPasscode(current?.let { s -> c(s) }, c(code), it) }

    private fun setDuress(l: SecuredLock, passcode: String, duress: String) =
        h.call<LockStatus> { l.setDuressCode(c(passcode), c(duress), it) }

    private fun withPasscode(): LockService {
        val l = h.service()
        assertEquals(LockStatus(LockState.UNLOCKED), setPasscode(l, null, Lx.PASS).value())
        return l
    }

    private fun withDuress(): LockService {
        val l = withPasscode()
        assertTrue(setDuress(l, Lx.PASS, Lx.DURESS).value().hasDuressCode)
        return l
    }

    /** [n] wrong passcodes in a row, at the present instant. */
    private fun wrong(l: SecuredLock, n: Int) {
        repeat(n) { assertEquals(Result.WRONG, unlock(l, "0000").value().result) }
    }

    private fun groupOpen(l: LockAccess, typed: String, group: Long = Lx.GROUP, checks: AtomicInteger = AtomicInteger()): LockAnswer =
        l.attempt(LockPurpose.GROUP_OPEN, group, c(typed)) { checks.incrementAndGet(); it.contentEquals(c(Lx.GROUP_PASSWORD)) }

    private fun refused(answer: Answer<*>, kind: Kind, message: String) =
        assertEquals(SecuredError(kind, message), answer.error())

    // ---- no lock file ----

    @Test
    fun aFreshPhoneIsOffAndTouchesNeitherTheDiskNorTheKeystore() {
        val l = h.service()
        assertEquals(LockStatus.OFF, l.status())
        assertFalse(l.contentLocked())
        assertNull(l.joinLink(Lx.GROUP))
        assertEquals(LockAnswer.OPENED, unlock(l, "anything").value())
        h.awaitIdle()
        assertFalse(h.lockDir.exists())
        assertEquals(0, h.box.opens.get())
        assertEquals(0, h.box.seals.get())
        assertEquals("lock", h.parts.single().name)
        assertSame(l.wipePart, h.parts.single())
        assertEquals("LockService", l.toString())
    }

    @Test
    fun statusIsLockedWhileAFileIsStillBeingRead() {
        withPasscode()
        val slow = LockHarness(tmp.root, loadWaitMs = 50)
        try {
            val gate = CountDownLatch(1)
            slow.box.openGate = gate
            val l = slow.service()
            assertEquals("fail closed", LockState.LOCKED, l.status().state)
            assertTrue(l.contentLocked())
            gate.countDown()
            slow.awaitIdle()
            assertEquals(LockState.LOCKED, l.status().state)
        } finally {
            slow.shutdown()
        }
    }

    // ---- the passcode ----

    @Test
    fun aPasscodeUnlocksThisSessionAndARestartStartsLocked() {
        val l = withPasscode()
        assertTrue(h.file.isFile)
        assertFalse(l.contentLocked())
        val again = h.service()
        assertEquals(LockStatus(LockState.LOCKED), again.status())
        assertTrue(again.contentLocked())
        assertEquals(LockAnswer.OPENED, unlock(again, Lx.PASS).value())
        assertEquals(LockStatus(LockState.UNLOCKED), again.status())
        assertFalse(again.contentLocked())
        again.lockNow()
        assertEquals(LockState.LOCKED, again.status().state)
    }

    @Test
    fun wrongAnswersAreCountedAndTheFifthStartsAWait() {
        val l = withPasscode()
        wrong(l, 4)
        assertNull(l.status().waitUntilMs)
        val fifth = unlock(l, "0000").value()
        assertEquals(LockAnswer(Result.WRONG, Lx.T0 + 30 * Lx.SECOND), fifth)
        assertEquals(Lx.T0 + 30 * Lx.SECOND, l.status().waitUntilMs)
        assertEquals("not checked during the wait", LockAnswer(Result.WAIT, Lx.T0 + 30 * Lx.SECOND), unlock(l, Lx.PASS).value())
        h.pass(30 * Lx.SECOND)
        assertNull(l.status().waitUntilMs)
        assertEquals(LockAnswer.OPENED, unlock(l, Lx.PASS).value())
        // A right answer cleared the count: four more wrong answers wait for nothing.
        wrong(l, 4)
        assertNull(l.status().waitUntilMs)
    }

    @Test
    fun theCountAndItsWaitSurviveARestart() {
        val l = withPasscode()
        wrong(l, 5)
        val again = h.service()
        assertEquals(Lx.T0 + 30 * Lx.SECOND, again.status().waitUntilMs)
        assertEquals(Result.WAIT, unlock(again, Lx.PASS).value().result)
    }

    @Test
    fun aClockSetBackDoesNotShortenAWait() {
        val l = withPasscode()
        wrong(l, 5)
        val back = Lx.T0 - Lx.DAY
        h.setDate(back)
        assertEquals("shown on the phone's clock", LockAnswer(Result.WAIT, back + 30 * Lx.SECOND), unlock(l, Lx.PASS).value())
        // The app restarts with the date still back: the stored mark keeps the lock's clock where it was.
        val again = h.service()
        assertEquals(Result.WAIT, unlock(again, Lx.PASS).value().result)
        // The phone restarts with the date back: the time since boot is all that counts.
        h.reboot(offMs = 0, uptime = 10 * Lx.SECOND)
        h.setDate(back)
        val afterBoot = h.service()
        assertEquals(Result.WAIT, unlock(afterBoot, Lx.PASS).value().result)
        // Real time passes (elapsedRealtime), the date stays back: the wait ends on time.
        h.pass(20 * Lx.SECOND)
        assertEquals(LockAnswer.OPENED, unlock(afterBoot, Lx.PASS).value())
    }

    /** Wrong passcodes until the ninth, each once the wait the one before started has passed: the next wait is an hour. */
    private fun wrongUntilAnHoursWait(l: SecuredLock) {
        for (n in 1..9) {
            assertEquals(Result.WRONG, unlock(l, "0000").value().result)
            if (n < 9) h.pass(AttemptPolicy.waitMs(n))
        }
    }

    /** Review rk1, finding 1: the lock's clock once followed the phone's date forward, so moving it ended every wait. */
    @Test
    fun aClockSetForwardDoesNotShortenAWait() {
        val l = withPasscode()
        wrongUntilAnHoursWait(l)
        val ninth = h.wall.get()
        assertEquals(ninth + Lx.HOUR, l.status().waitUntilMs)
        // The phone's date moves two hours ahead; no time passes.
        val ahead = ninth + 2 * Lx.HOUR
        h.setDate(ahead)
        assertEquals("shown on the phone's clock: the hour still left", LockAnswer(Result.WAIT, ahead + Lx.HOUR), unlock(l, Lx.PASS).value())
        assertEquals(ahead + Lx.HOUR, l.status().waitUntilMs)
        // The app restarts with the date still ahead: the stored mark, moved on by real time only.
        val again = h.service()
        assertEquals(LockAnswer(Result.WAIT, ahead + Lx.HOUR), unlock(again, Lx.PASS).value())
        // Real time passes: the wait ends on time, whatever the date says.
        h.pass(Lx.HOUR - Lx.SECOND)
        assertEquals(Result.WAIT, unlock(again, Lx.PASS).value().result)
        h.pass(Lx.SECOND)
        assertEquals(LockAnswer.OPENED, unlock(again, Lx.PASS).value())
    }

    @Test
    fun aClockReadWhileTheFileIsStillReadDoesNotMoveTheLockClock() {
        val l = withPasscode()
        wrongUntilAnHoursWait(l)
        h.setDate(h.wall.get() + 2 * Lx.HOUR)
        val gate = CountDownLatch(1)
        h.box.openGate = gate
        val again = h.service()
        // The app comes to the screen while the file is still being read: that reads the clock before any mark is known.
        again.onAppForeground()
        gate.countDown()
        assertEquals(Result.WAIT, unlock(again, Lx.PASS).value().result)
    }

    @Test
    fun aCountThatCantBeWrittenIsNotChecked() {
        val l = withPasscode()
        h.box.sealFailure = RuntimeException("keystore busy")
        val checks = AtomicInteger()
        try {
            groupOpen(l, Lx.GROUP_PASSWORD, checks = checks)
            fail("an unwritten count was checked")
        } catch (expected: IOException) {
        }
        assertEquals(0, checks.get())
        assertFalse(l.groupOpened(Lx.GROUP))
        l.lockNow()
        refused(unlock(l, Lx.PASS), Kind.STORAGE, LockMessages.NOT_COUNTED)
        assertEquals("never opened", LockState.LOCKED, l.status().state)
    }

    // ---- changing the passcode ----

    @Test
    fun setPasscodeRefusals() {
        val l = h.service()
        refused(setPasscode(l, null, "123"), Kind.NOT_ALLOWED, LockMessages.TOO_SHORT)
        refused(setPasscode(l, null, "1".repeat(SecuredLock.MAX_CODE_LENGTH + 1)), Kind.NOT_ALLOWED, LockMessages.TOO_LONG)
        refused(setPasscode(l, null, "abc\uD800"), Kind.NOT_ALLOWED, LockMessages.NOT_USABLE)
        assertFalse(h.file.exists())
        assertEquals(LockState.UNLOCKED, setPasscode(l, null, "1".repeat(SecuredLock.MAX_CODE_LENGTH)).value().state)
        assertTrue(setPasscode(l, "1".repeat(SecuredLock.MAX_CODE_LENGTH), Lx.PASS).results.single() is SecuredResult.Ok)
        assertTrue(setDuress(l, Lx.PASS, Lx.DURESS).value().hasDuressCode)
        refused(setPasscode(l, null, Lx.PASS2), Kind.NOT_ALLOWED, LockMessages.NEEDS_CURRENT)
        refused(setPasscode(l, "0000", Lx.PASS2), Kind.NOT_ALLOWED, LockMessages.WRONG_CODE)
        refused(setPasscode(l, Lx.PASS, Lx.DURESS), Kind.NOT_ALLOWED, LockMessages.SAME_AS_DURESS)
        // The right answer above cleared the count: five more start a wait.
        wrong(l, 5)
        refused(setPasscode(l, Lx.PASS, Lx.PASS2), Kind.NOT_ALLOWED, LockMessages.WAIT)
        h.pass(30 * Lx.SECOND)
        assertEquals(LockStatus(LockState.UNLOCKED, hasDuressCode = true), setPasscode(l, Lx.PASS, Lx.PASS2).value())
        assertEquals(0, h.wipes.get())
        val again = h.service()
        assertEquals(Result.WRONG, unlock(again, Lx.PASS).value().result)
        assertEquals(LockAnswer.OPENED, unlock(again, Lx.PASS2).value())
    }

    @Test
    fun duressRefusals() {
        val l = h.service()
        refused(setDuress(l, Lx.PASS, Lx.DURESS), Kind.NOT_ALLOWED, LockMessages.NEEDS_PASSCODE)
        setPasscode(l, null, Lx.PASS).value()
        refused(setDuress(l, "0000", Lx.DURESS), Kind.NOT_ALLOWED, LockMessages.WRONG_CODE)
        refused(setDuress(l, Lx.PASS, Lx.PASS), Kind.NOT_ALLOWED, LockMessages.SAME_AS_PASSCODE)
        refused(setDuress(l, Lx.PASS, "99"), Kind.NOT_ALLOWED, LockMessages.TOO_SHORT)
        assertFalse(l.status().hasDuressCode)
        assertTrue(setDuress(l, Lx.PASS, Lx.DURESS).value().hasDuressCode)
        assertTrue(h.service().status().hasDuressCode)
        assertEquals(0, h.wipes.get())
    }

    @Test
    fun removingThePasscodeRemovesTheDuressCode() {
        val l = withDuress()
        refused(h.call<LockStatus> { l.removePasscode(c("0000"), it) }, Kind.NOT_ALLOWED, LockMessages.WRONG_CODE)
        assertEquals(LockStatus.OFF, h.call<LockStatus> { l.removePasscode(c(Lx.PASS), it) }.value())
        val again = h.service()
        assertEquals(LockStatus.OFF, again.status())
        assertFalse(again.contentLocked())
        assertEquals(Result.WRONG, again.attempt(LockPurpose.GROUP_LINK, null, c(Lx.DURESS)) { false }.result)
        assertEquals(0, h.wipes.get())
    }

    @Test
    fun removingTheDuressCodeKeepsThePasscode() {
        val l = withDuress()
        refused(h.call<LockStatus> { l.removeDuressCode(c("0000"), it) }, Kind.NOT_ALLOWED, LockMessages.WRONG_CODE)
        assertEquals(LockStatus(LockState.UNLOCKED), h.call<LockStatus> { l.removeDuressCode(c(Lx.PASS), it) }.value())
        assertEquals(Result.WRONG, unlock(l, Lx.DURESS).value().result)
        assertEquals(0, h.wipes.get())
        assertEquals(LockState.LOCKED, h.service().status().state)
    }

    // ---- the duress code ----

    @Test
    fun theDuressCodeErasesFromEveryDoorEvenDuringAWait() {
        val l = withDuress()
        wrong(l, 5)
        assertEquals(Result.WAIT, unlock(l, Lx.PASS).value().result)
        assertEquals(LockAnswer.WIPED, unlock(l, Lx.DURESS).value())
        assertEquals(1, h.wipes.get())

        repeat(5) { assertEquals(Result.WRONG, groupOpen(l, "nope").result) }
        val checks = AtomicInteger()
        assertEquals(LockAnswer.WIPED, groupOpen(l, Lx.DURESS, checks = checks))
        assertEquals(2, h.wipes.get())
        assertEquals(LockAnswer.WIPED, l.attempt(LockPurpose.GROUP_LINK, null, c(Lx.DURESS)) { checks.incrementAndGet(); true })
        assertEquals(3, h.wipes.get())
        assertEquals("no check ran for the duress code", 0, checks.get())

        h.pass(Lx.HOUR)
        refused(setPasscode(l, Lx.DURESS, Lx.PASS2), Kind.NOT_ALLOWED, LockMessages.ERASING)
        refused(h.call<LockStatus> { l.removePasscode(c(Lx.DURESS), it) }, Kind.NOT_ALLOWED, LockMessages.ERASING)
        assertEquals(5, h.wipes.get())
        // F7 (owner, 8 December 2026): from every door the duress code erases the backup on our server too.
        assertEquals(List(5) { WipeReach.EVERYTHING }, h.reaches.toList())
        // The fake wipe erased nothing: the passcode is as it was, but content stays locked until the wipe reopens the lock.
        assertEquals(LockAnswer.OPENED, unlock(l, Lx.PASS).value())
        assertTrue(l.contentLocked())
        assertEquals(LockState.LOCKED, l.status().state)
    }

    /** Review rk1: the session after a duress answer stays content-locked until the wipe's reopen. */
    @Test
    fun theDuressAnswerLocksContentAtOnceUntilTheWipeReopensTheLock() {
        val l = withDuress()
        assertFalse(l.contentLocked())
        // A group's password typed while Secured is unlocked.
        assertEquals(LockAnswer.WIPED, groupOpen(l, Lx.DURESS))
        assertTrue("locked from the answer on", l.contentLocked())
        assertEquals(LockState.LOCKED, l.status().state)
        l.onAppBackground()
        l.onAppForeground()
        l.closeGroup(Lx.GROUP)
        assertTrue("nothing moves it", l.contentLocked())

        val part = h.parts.single()
        WipeLatch.close()
        part.quiesce { }
        assertTrue("through the wipe", l.contentLocked())
        h.lockDir.deleteRecursively()
        WipeLatch.open()
        val back = CountDownLatch(1)
        part.reopen { back.countDown() }
        assertTrue(back.await(5, TimeUnit.SECONDS))
        assertEquals("as after a first install", LockStatus.OFF, l.status())
    }

    /** Review rk1: an erase not started by a code ("Erase" in Settings) locks content from its first step too. */
    @Test
    fun contentIsLockedWhileAWipeRunsWhateverTheSession() {
        val l = withPasscode()
        assertFalse(l.contentLocked())
        h.wipeRunning.set(true)
        assertTrue(l.contentLocked())
        assertEquals("the session itself is the lock's own", LockState.UNLOCKED, l.status().state)
        h.wipeRunning.set(false)
        assertFalse(l.contentLocked())
    }

    /** Review rk1: a build with no wipe must not answer WIPED (nothing would be erased). */
    @Test
    fun withNoWipeInstalledTheDuressCodeIsAWrongCode() {
        val l = withDuress()
        h.wipeInstalled.set(false)
        l.lockNow()
        assertEquals(LockAnswer(Result.WRONG), unlock(l, Lx.DURESS).value())
        assertEquals(0, h.wipes.get())
        assertEquals("never erasing", LockState.LOCKED, l.status().state)
        assertEquals(LockAnswer.OPENED, unlock(l, Lx.PASS).value())
        assertEquals(1, logs.count { it.endsWith("kind=lock_no_wipe_installed") })
    }

    // ---- broken ----

    @Test
    fun anUnreadableFileIsBrokenAndNeverOpens() {
        h.lockDir.mkdirs()
        h.file.writeBytes(byteArrayOf(1, 2, 3))
        val l = h.service()
        assertEquals(LockStatus(LockState.BROKEN), l.status())
        assertTrue(l.contentLocked())
        refused(unlock(l, Lx.PASS), Kind.STORAGE, LockMessages.UNREADABLE)
        refused(setPasscode(l, null, Lx.PASS), Kind.STORAGE, LockMessages.UNREADABLE)
        refused(h.call<LockStatus> { l.setLockAfter(0, it) }, Kind.STORAGE, LockMessages.UNREADABLE)
        for (purpose in LockPurpose.values()) {
            try {
                l.attempt(purpose, Lx.GROUP, c(Lx.GROUP_PASSWORD)) { true }
                fail("$purpose was judged on a broken lock")
            } catch (expected: IOException) {
            }
        }
        try {
            l.setJoinLink(Lx.GROUP, Lx.LINK)
            fail("a broken lock file was written over")
        } catch (expected: IOException) {
        }
        l.lockNow()
        l.onAppBackground()
        l.onAppForeground()
        assertEquals(LockState.BROKEN, l.status().state)
        assertArrayEquals(byteArrayOf(1, 2, 3), h.file.readBytes())
        assertEquals(0, h.box.seals.get())
    }

    @Test
    fun aKeystoreThatComesBackIsReadAgainByUnlock() {
        withPasscode()
        h.box.openFailure = IllegalStateException("key_missing")
        val l = h.service()
        assertEquals(LockState.BROKEN, l.status().state)
        refused(unlock(l, Lx.PASS), Kind.STORAGE, LockMessages.UNREADABLE)
        h.box.openFailure = null
        assertEquals(LockAnswer.OPENED, unlock(l, Lx.PASS).value())
        assertEquals(LockState.UNLOCKED, l.status().state)
    }

    // ---- lock after ----

    @Test
    fun setLockAfterRefusals() {
        val l = h.service()
        refused(h.call<LockStatus> { l.setLockAfter(60, it) }, Kind.NOT_ALLOWED, LockMessages.NEEDS_PASSCODE)
        setPasscode(l, null, Lx.PASS).value()
        refused(h.call<LockStatus> { l.setLockAfter(30, it) }, Kind.NOT_ALLOWED, LockMessages.NOT_A_CHOICE)
        l.lockNow()
        refused(h.call<LockStatus> { l.setLockAfter(300, it) }, Kind.NOT_ALLOWED, LockMessages.NOT_UNLOCKED)
        assertEquals(SecuredLock.LOCK_AFTER_DEFAULT, l.status().lockAfterSeconds)
    }

    @Test
    fun lockAfterZeroSixtyAndThreeHundred() {
        val l = withPasscode()
        assertEquals(LockStatus(LockState.UNLOCKED, lockAfterSeconds = 0), h.call<LockStatus> { l.setLockAfter(0, it) }.value())
        l.onAppBackground()
        assertEquals("at once", LockState.LOCKED, l.status().state)
        l.onAppForeground()
        unlock(l, Lx.PASS).value()

        for (seconds in listOf(60, 300)) {
            assertEquals(seconds, h.call<LockStatus> { l.setLockAfter(seconds, it) }.value().lockAfterSeconds)
            assertEquals("the choice survives a restart", seconds, h.service().status().lockAfterSeconds)
            l.onAppBackground()
            h.pass(seconds * Lx.SECOND - 1)
            l.onAppForeground()
            assertEquals("back in time ($seconds)", LockState.UNLOCKED, l.status().state)
            l.onAppBackground()
            h.pass(seconds * Lx.SECOND)
            l.onAppForeground()
            assertEquals("away too long ($seconds)", LockState.LOCKED, l.status().state)
            unlock(l, Lx.PASS).value()
        }
    }

    @Test
    fun aClockSetBackWhileAwayStillEndsTheSession() {
        val l = withPasscode()
        l.onAppBackground()
        h.pass(2 * Lx.MINUTE)
        h.setDate(Lx.T0 - Lx.DAY)
        l.onAppForeground()
        assertEquals(LockState.LOCKED, l.status().state)
    }

    // ---- groups ----

    @Test
    fun aGroupOpenedWithItsPasswordStaysOpenUntilTheSessionEndsOrTheChatCloses() {
        val l = h.service()
        // The first read (locked while loading, then OFF) is announced before the hook is set.
        assertEquals(LockStatus.OFF, l.status())
        h.awaitIdle()
        val hook = SessionHook()
        l.setSessionListener(hook)
        assertEquals(Result.WRONG, groupOpen(l, "nope").result)
        assertFalse(l.groupOpened(Lx.GROUP))
        assertEquals(LockAnswer.OPENED, groupOpen(l, Lx.GROUP_PASSWORD))
        assertTrue(l.groupOpened(Lx.GROUP))
        assertFalse(l.groupOpened(Lx.GROUP2))
        // No passcode: the count went to a lock file with no passcode, and the session stays OFF.
        assertTrue(h.file.isFile)
        assertEquals(LockStatus.OFF, h.service().status())
        l.lockNow()
        assertTrue("no passcode: lockNow does nothing", l.groupOpened(Lx.GROUP))
        l.closeGroup(Lx.GROUP)
        assertFalse(l.groupOpened(Lx.GROUP))
        h.awaitIdle()
        assertEquals(2, hook.calls.get())
        assertEquals(setOf("test-main"), hook.threads.toSet())

        setPasscode(l, null, Lx.PASS).value()
        assertEquals(LockAnswer.OPENED, groupOpen(l, Lx.GROUP_PASSWORD))
        l.lockNow()
        assertFalse("lockNow drops it", l.groupOpened(Lx.GROUP))
        assertEquals("not marked while locked", LockAnswer.OPENED, groupOpen(l, Lx.GROUP_PASSWORD))
        assertFalse(l.groupOpened(Lx.GROUP))
        unlock(l, Lx.PASS).value()
        assertFalse(l.groupOpened(Lx.GROUP))
        groupOpen(l, Lx.GROUP_PASSWORD)
        l.onAppBackground()
        h.pass(SecuredLock.LOCK_AFTER_DEFAULT * Lx.SECOND)
        l.onAppForeground()
        assertFalse("the session's end drops it", l.groupOpened(Lx.GROUP))
    }

    /** Review rk3, finding 2: the chat screen closed while the password was being checked: the group stays closed. */
    @Test
    fun aCloseDuringTheCheckWins() {
        val l = h.service()
        val right = c(Lx.GROUP_PASSWORD)
        assertEquals(LockAnswer.OPENED, l.attempt(LockPurpose.GROUP_OPEN, Lx.GROUP, c(Lx.GROUP_PASSWORD)) {
            l.closeGroup(Lx.GROUP)
            it.contentEquals(right)
        })
        assertFalse("closed during the check", l.groupOpened(Lx.GROUP))
        // Another group's close doesn't hold this one back.
        assertEquals(LockAnswer.OPENED, l.attempt(LockPurpose.GROUP_OPEN, Lx.GROUP, c(Lx.GROUP_PASSWORD)) {
            l.closeGroup(Lx.GROUP2)
            it.contentEquals(right)
        })
        assertTrue(l.groupOpened(Lx.GROUP))
        // A close before the attempt began is not one during it.
        l.closeGroup(Lx.GROUP)
        assertFalse(l.groupOpened(Lx.GROUP))
        assertEquals(LockAnswer.OPENED, groupOpen(l, Lx.GROUP_PASSWORD))
        assertTrue(l.groupOpened(Lx.GROUP))
    }

    /** Review rk5, finding 2: the baseline read when the open was asked; a close before the attempt began wins too. */
    @Test
    fun aCloseSinceTheOpenWasAskedWins() {
        val l = h.service()
        val right = c(Lx.GROUP_PASSWORD)
        val asked = l.closesOf(Lx.GROUP)
        l.closeGroup(Lx.GROUP)
        assertEquals(LockAnswer.OPENED, l.attemptGroupOpen(Lx.GROUP, c(Lx.GROUP_PASSWORD), asked) { it.contentEquals(right) })
        assertFalse("closed before the attempt began", l.groupOpened(Lx.GROUP))
        // Another group's close doesn't count; a baseline read after the close marks it.
        val again = l.closesOf(Lx.GROUP)
        l.closeGroup(Lx.GROUP2)
        assertEquals(LockAnswer.OPENED, l.attemptGroupOpen(Lx.GROUP, c(Lx.GROUP_PASSWORD), again) { it.contentEquals(right) })
        assertTrue(l.groupOpened(Lx.GROUP))
    }

    @Test
    fun aGroupsWrongAnswersWaitForThatGroupOnly() {
        val l = h.service()
        repeat(4) { assertEquals(LockAnswer(Result.WRONG), groupOpen(l, "nope")) }
        assertEquals(LockAnswer(Result.WRONG, Lx.T0 + 30 * Lx.SECOND), groupOpen(l, "nope"))
        val checks = AtomicInteger()
        assertEquals(LockAnswer(Result.WAIT, Lx.T0 + 30 * Lx.SECOND), groupOpen(l, Lx.GROUP_PASSWORD, checks = checks))
        assertEquals(0, checks.get())
        assertEquals(LockAnswer.OPENED, groupOpen(l, Lx.GROUP_PASSWORD, group = Lx.GROUP2))
        assertEquals("a restart keeps it", Result.WAIT, groupOpen(h.service(), Lx.GROUP_PASSWORD).result)
        repeat(20) { assertEquals(Result.WRONG, l.attempt(LockPurpose.GROUP_LINK, null, c("nope")) { false }.result) }
    }

    // ---- join links ----

    @Test
    fun joinLinksSurviveARestartAndAreForgotten() {
        val l = h.service()
        l.setJoinLink(Lx.GROUP, null)
        assertFalse("nothing to store, nothing written", h.file.exists())
        l.setJoinLink(Lx.GROUP, Lx.LINK)
        assertEquals(Lx.LINK, l.joinLink(Lx.GROUP))
        val again = h.service()
        assertEquals(Lx.LINK, again.joinLink(Lx.GROUP))
        assertEquals("a link file holds no passcode", LockStatus.OFF, again.status())
        again.setJoinLink(Lx.GROUP, null)
        assertNull(h.service().joinLink(Lx.GROUP))
        try {
            again.setJoinLink(Lx.GROUP, "")
            fail("an empty link")
        } catch (expected: IllegalArgumentException) {
        }
    }

    /** [LockAccess.joinLink] answers "not known" ([IOException]), never null ("none"). */
    private fun assertNotKnown(l: LockAccess, group: Long = Lx.GROUP) {
        try {
            l.joinLink(group)
            fail("\"not known\" was answered as known")
        } catch (expected: IOException) {
        }
    }

    /** Review rk4, finding 1: only a record that was read answers; loading, unreadable and erased are "not known". */
    @Test
    fun aJoinLinkIsKnownOnlyFromARecordThatWasRead() {
        val l = h.service()
        l.setJoinLink(Lx.GROUP, Lx.LINK)
        assertEquals("read: the link", Lx.LINK, l.joinLink(Lx.GROUP))
        assertNull("read: none for another group", l.joinLink(Lx.GROUP2))

        // Loading: before the first read is done, and again once the first wait for it ran out.
        val slow = LockHarness(tmp.root, loadWaitMs = 50)
        try {
            val gate = CountDownLatch(1)
            slow.box.openGate = gate
            val loading = slow.service()
            assertNotKnown(loading)
            assertNotKnown(loading)
            assertNotKnown(loading, Lx.GROUP2)
            gate.countDown()
            slow.awaitIdle()
            assertEquals(Lx.LINK, loading.joinLink(Lx.GROUP))
            assertNull(loading.joinLink(Lx.GROUP2))
        } finally {
            slow.shutdown()
        }

        // Unreadable (BROKEN; a passing Keystore error gives the same).
        h.box.openFailure = IllegalStateException("key_missing")
        val broken = h.service()
        assertEquals(LockState.BROKEN, broken.status().state)
        assertNotKnown(broken)
        assertNotKnown(broken, Lx.GROUP2)
        h.box.openFailure = null

        // Being erased: from the quiesce until the reopen has read the file again.
        WipeLatch.close()
        l.wipePart.quiesce { }
        assertNotKnown(l)
        assertNotKnown(l, Lx.GROUP2)
        WipeLatch.open()
        val back = CountDownLatch(1)
        l.wipePart.reopen { back.countDown() }
        assertTrue(back.await(5, TimeUnit.SECONDS))
        assertEquals("the file wasn't deleted here: read again", Lx.LINK, l.joinLink(Lx.GROUP))
    }

    @Test
    fun aJoinLinkThatCantBeWrittenThrows() {
        val l = h.service()
        h.box.sealFailure = RuntimeException("keystore busy")
        try {
            l.setJoinLink(Lx.GROUP, Lx.LINK)
            fail("no write, no error")
        } catch (expected: IOException) {
        }
        assertNull(l.joinLink(Lx.GROUP))
    }

    // ---- the wipe ----

    @Test
    fun nothingIsWrittenWhileAWipeRuns() {
        val l = h.service()
        WipeLatch.close()
        refused(setPasscode(l, null, Lx.PASS), Kind.STORAGE, LockMessages.NOT_SAVED)
        val checks = AtomicInteger()
        try {
            groupOpen(l, Lx.GROUP_PASSWORD, checks = checks)
            fail("counted during a wipe")
        } catch (expected: IOException) {
        }
        assertEquals(0, checks.get())
        try {
            l.setJoinLink(Lx.GROUP, Lx.LINK)
            fail("written during a wipe")
        } catch (expected: IOException) {
        }
        assertFalse(h.lockDir.exists())
        assertEquals("no seal, so no key made", 0, h.box.seals.get())
    }

    /** Was "goes off" before review rk1: between the quiesce and the reopen the lock now reads LOCKED, never OFF. */
    @Test
    fun theWipePartStaysLockedThroughTheWipeAndComesBackEmpty() {
        val l = withDuress()
        l.setJoinLink(Lx.GROUP, Lx.LINK)
        val recorder = LockRecorder()
        l.addListener(recorder)
        val hook = SessionHook()
        l.setSessionListener(hook)
        l.lockNow()
        h.awaitIdle()
        val part = h.parts.single()

        // A call made before the wipe, still queued behind other work when the wipe quiesces the lock.
        val gate = CountDownLatch(1)
        h.worker.execute { gate.await(10, TimeUnit.SECONDS) }
        val late = Answer<LockAnswer>()
        l.unlock(c(Lx.PASS), late)

        val quiesced = CountDownLatch(1)
        WipeLatch.close()
        part.quiesce { quiesced.countDown() }
        assertTrue(quiesced.await(5, TimeUnit.SECONDS))
        assertEquals("nothing held, content locked", LockStatus(LockState.LOCKED), l.status())
        assertTrue(l.contentLocked())
        // Review rk4, finding 1: was null ("none"), which made the engine delete the group's real link.
        assertNotKnown(l)
        gate.countDown()
        h.awaitIdle()
        assertEquals(SecuredError(Kind.STORAGE, LockMessages.ERASED), late.error())

        // The wipe machine deletes the folder and the key, then opens the latch.
        h.lockDir.deleteRecursively()
        WipeLatch.open()
        val reopened = CountDownLatch(1)
        val errors = CopyOnWriteArrayList<SecuredError?>()
        part.reopen { errors.add(it); reopened.countDown() }
        assertTrue(reopened.await(5, TimeUnit.SECONDS))
        assertEquals(listOf<SecuredError?>(null), errors)
        h.awaitIdle()
        assertEquals(LockStatus.OFF, l.status())
        assertEquals(LockStatus.OFF, recorder.statuses.last())
        assertTrue(hook.calls.get() >= 2)
        assertFalse("the old call wrote nothing back", h.lockDir.exists())
        // As after a first install: a new passcode can be set.
        assertEquals(LockState.UNLOCKED, setPasscode(l, null, Lx.PASS2).value().state)
    }

    @Test
    fun reopenWithAFileStillThereReportsIt() {
        val l = withPasscode()
        val part = h.parts.single()
        part.quiesce { }
        h.box.openFailure = IllegalStateException("key_missing")
        val errors = CopyOnWriteArrayList<SecuredError?>()
        val done = CountDownLatch(1)
        part.reopen { errors.add(it); done.countDown() }
        assertTrue(done.await(5, TimeUnit.SECONDS))
        assertEquals(Kind.STORAGE, errors.single()!!.kind)
        assertEquals(LockState.BROKEN, l.status().state)
    }

    /**
     * The wipe machine may make several passes (WipePart: both calls safe to repeat): quiesce (still waiting behind a key
     * stretch), reopen (its wait ran out), quiesce, reopen. The lock takes them in turn and ends as after a first install.
     */
    @Test
    fun aWipeThatQuiescesAndReopensTwiceEndsAsAfterAFirstInstall() {
        val l = withDuress()
        l.setJoinLink(Lx.GROUP, Lx.LINK)
        // A key stretch holds the lock (a group's link password being checked on the engine's thread).
        val holding = CountDownLatch(1)
        val stretch = CountDownLatch(1)
        val holder = Thread {
            l.attempt(LockPurpose.GROUP_LINK, null, c("not it")) {
                holding.countDown()
                stretch.await(10, TimeUnit.SECONDS)
                false
            }
        }
        holder.start()
        assertTrue(holding.await(5, TimeUnit.SECONDS))

        WipeLatch.close()
        val firstQuiet = CountDownLatch(1)
        val first = Thread { l.wipePart.quiesce { firstQuiet.countDown() } }
        first.start()
        assertFalse("the first quiesce waits for the stretch", firstQuiet.await(100, TimeUnit.MILLISECONDS))
        val reopened = CopyOnWriteArrayList<SecuredError?>()
        l.wipePart.reopen { reopened.add(it) }
        val secondQuiet = CountDownLatch(1)
        val second = Thread { l.wipePart.quiesce { secondQuiet.countDown() } }
        second.start()
        parked(second)
        // The machine goes on without them: the files go, the latch opens, the second pass reopens.
        h.lockDir.deleteRecursively()
        WipeLatch.open()
        l.wipePart.reopen { reopened.add(it) }

        stretch.countDown()
        for (t in listOf(holder, first, second)) t.join(10_000)
        assertTrue(firstQuiet.await(5, TimeUnit.SECONDS))
        assertTrue(secondQuiet.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
        // The first pass's reopen was overtaken by the second quiesce: it read nothing. The second pass's read the file.
        assertEquals(listOf(SecuredError(Kind.STORAGE, LockMessages.ERASING), null), reopened.toList())
        assertEquals("as after a first install", LockStatus.OFF, l.status())
        assertFalse(l.contentLocked())
        assertNull(l.joinLink(Lx.GROUP))
        assertFalse(h.lockDir.exists())
        assertEquals(LockState.UNLOCKED, setPasscode(l, null, Lx.PASS2).value().state)
    }

    /** Waits until [t] is blocked (here: on the lock's mutex). */
    private fun parked(t: Thread) {
        val end = System.nanoTime() + 5_000_000_000L
        while (t.state != Thread.State.WAITING && t.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < end) { "never blocked" }
            Thread.sleep(2)
        }
    }

    // ---- codes and threads ----

    @Test
    fun codesPassedInAreNotKept() {
        val l = h.service()
        val current = c(Lx.PASS)
        val next = c(Lx.PASS2)
        l.setPasscode(null, next, Answer())
        assertTrue("overwritten at once", next.all { it == '\u0000' })
        h.awaitIdle()
        l.setPasscode(c(Lx.PASS2), current, Answer())
        assertTrue(current.all { it == '\u0000' })
        h.awaitIdle()

        val typed = c(Lx.PASS)
        l.unlock(typed, Answer())
        assertTrue("unlock overwrites the caller's code", typed.all { it == '\u0000' })
        h.awaitIdle()

        val group = c(Lx.GROUP_PASSWORD)
        val seen = CopyOnWriteArrayList<String>()
        l.attempt(LockPurpose.GROUP_OPEN, Lx.GROUP, group) { seen.add(String(it)); true }
        assertArrayEquals("attempt leaves the caller's code to the caller", c(Lx.GROUP_PASSWORD), group)
        assertEquals(listOf(Lx.GROUP_PASSWORD), seen)
        assertEquals(LockAnswer.OPENED, unlock(l, Lx.PASS).value())
    }

    @Test
    fun listenersAndCallbacksRunOnTheMainThread() {
        val l = h.service()
        // The first read's own announcement has gone out (to no one) before the listener is added.
        assertEquals(LockStatus.OFF, l.status())
        h.awaitIdle()
        val recorder = LockRecorder()
        l.addListener(recorder)
        val answer = setPasscode(l, null, Lx.PASS)
        l.lockNow()
        h.awaitIdle()
        assertEquals(listOf(LockStatus.OFF, LockStatus(LockState.UNLOCKED), LockStatus(LockState.LOCKED)), recorder.statuses.toList())
        assertEquals(setOf("test-main"), (recorder.threads + answer.threads).toSet())
        l.removeListener(recorder)
        unlock(l, Lx.PASS)
        assertEquals(3, recorder.statuses.size)
    }

    // ---- the factory ----

    @Test
    fun accessOfIsTheLockItselfAndRefusesAnyOther() {
        val l = h.service()
        assertSame(l, SecuredLocks.accessOf(l))
        val fake = object : SecuredLock {
            override fun status() = LockStatus.OFF
            override fun addListener(listener: LockListener) {}
            override fun removeListener(listener: LockListener) {}
            override fun unlock(typed: CharArray, callback: SecuredCallback<LockAnswer>) {}
            override fun lockNow() {}
            override fun onAppBackground() {}
            override fun onAppForeground() {}
            override fun setPasscode(current: CharArray?, newCode: CharArray, callback: SecuredCallback<LockStatus>) {}
            override fun removePasscode(current: CharArray, callback: SecuredCallback<LockStatus>) {}
            override fun setLockAfter(seconds: Int, callback: SecuredCallback<LockStatus>) {}
            override fun setDuressCode(passcode: CharArray, duress: CharArray, callback: SecuredCallback<LockStatus>) {}
            override fun removeDuressCode(passcode: CharArray, callback: SecuredCallback<LockStatus>) {}
        }
        try {
            SecuredLocks.accessOf(fake)
            fail("a fake lock was trusted")
        } catch (expected: IllegalArgumentException) {
        }
    }
}
