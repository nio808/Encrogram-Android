package app.encrogram.core.lock

import app.encrogram.core.api.LockAnswer
import app.encrogram.core.api.LockAnswer.Result
import app.encrogram.core.api.LockPurpose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

/** Every row of [LockMachine]'s decision table. */
class LockMachineTest {

    private val passcode = Lx.check(Lx.PASS, 1)
    private val duress = Lx.check(Lx.DURESS, 2)
    private val now = Lx.mark(Lx.T0 + Lx.HOUR)
    private val base = LockRecord.empty(Lx.mark()).copy(passcode = passcode, duress = duress)

    private val counted = listOf(LockPurpose.PASSCODE, LockPurpose.GROUP_OPEN)

    private fun group(purpose: LockPurpose): Long? = if (purpose == LockPurpose.GROUP_OPEN) Lx.GROUP else null

    /** Runs effects by recording them; [failCount]: the count can't be written. */
    private class Run(val failCount: Boolean = false) : (LockMachine.Effect) -> Unit {
        val effects = ArrayList<LockMachine.Effect>()

        override fun invoke(effect: LockMachine.Effect) {
            if (failCount && effect is LockMachine.Effect.Count) throw IOException("disk full")
            effects.add(effect)
        }
    }

    /** A check that answers [right] and records that it ran, and what had been run before it. */
    private class Check(val right: Boolean, val run: Run) : (CharArray) -> Boolean {
        var calls = 0
        var effectsBefore: List<LockMachine.Effect>? = null

        override fun invoke(typed: CharArray): Boolean {
            calls++
            effectsBefore = ArrayList(run.effects)
            return right
        }
    }

    private fun attempt(record: LockRecord, purpose: LockPurpose, typed: String, right: Boolean, run: Run = Run()): Triple<LockMachine.Outcome, Check, Run> {
        val check = Check(right, run)
        val outcome = LockMachine.attempt(record, now, purpose, group(purpose), typed.toCharArray(), check, run)
        assertEquals(run.effects.size, outcome.effects.size)
        return Triple(outcome, check, run)
    }

    private fun waiting(purpose: LockPurpose): LockRecord =
        base.withAttempts(purpose, group(purpose), Attempts(9, now.trustedMs - Lx.MINUTE))

    // ---- row 1: the duress code ----

    @Test
    fun row1TheDuressCodeWipesForEveryPurposeBeforeAnythingElse() {
        for (purpose in LockPurpose.values()) {
            val (outcome, check, run) = attempt(base, purpose, Lx.DURESS, right = true)
            assertEquals(purpose.name, LockAnswer.WIPED, outcome.answer)
            assertEquals(listOf(LockMachine.Effect.Wipe), run.effects)
            assertEquals("the check never runs", 0, check.calls)
            assertSame("nothing counted", base, outcome.record)
        }
    }

    @Test
    fun row1TheDuressCodeWinsWhileAWaitRuns() {
        for (purpose in counted) {
            val record = waiting(purpose)
            val (outcome, check, run) = attempt(record, purpose, Lx.DURESS, right = false)
            assertEquals(LockAnswer.WIPED, outcome.answer)
            assertEquals(listOf(LockMachine.Effect.Wipe), run.effects)
            assertEquals(0, check.calls)
        }
    }

    @Test
    fun withNoDuressCodeTheSameTextIsJustChecked() {
        val (outcome, check, _) = attempt(base.copy(duress = null), LockPurpose.GROUP_LINK, Lx.DURESS, right = false)
        assertEquals(Result.WRONG, outcome.answer.result)
        assertEquals(1, check.calls)
    }

    // ---- row 1b: no wipe installed ----

    @Test
    fun row1bWithNoWipeInstalledTheDuressCodeIsJudgedLikeAWrongCode() {
        for (purpose in counted) {
            val run = Run()
            val check = Check(right = false, run = run)
            val outcome = LockMachine.attempt(base, now, purpose, group(purpose), Lx.DURESS.toCharArray(), check, run, canWipe = false)
            assertEquals(purpose.name, LockAnswer(Result.WRONG), outcome.answer)
            assertSame("logged first", LockMachine.Effect.NoWipe, run.effects[0])
            assertTrue("then counted like any wrong code", run.effects[1] is LockMachine.Effect.Count)
            assertEquals(2, run.effects.size)
            assertEquals(1, check.calls)
            assertEquals(Attempts(1, now.trustedMs), outcome.record.attempts(purpose, group(purpose)))
        }
    }

    // ---- key stretches: the time an attempt takes doesn't tell whether a duress code is set ----

    /** Counts every key stretch: the duress compare (or its decoy) through `matches`, and the purpose's check as one. */
    private class Stretches {
        var count = 0
        val matches: (CodeCheck.Value, CharArray) -> Boolean = { value, code ->
            count++
            value.matches(code)
        }

        fun check(right: Boolean): (CharArray) -> Boolean = {
            count++
            right
        }
    }

    private fun stretches(record: LockRecord, purpose: LockPurpose, typed: String, right: Boolean): Int {
        val s = Stretches()
        LockMachine.attempt(record, now, purpose, group(purpose), typed.toCharArray(), s.check(right), Run(), matches = s.matches)
        return s.count
    }

    @Test
    fun everyAttemptOnAPhoneWithAPasscodeStretchesAsOftenWithOrWithoutADuressCode() {
        val without = base.copy(duress = null)
        for (purpose in LockPurpose.values()) {
            for ((name, record) in listOf("with" to base, "without" to without)) {
                assertEquals("$purpose wrong, $name", 2, stretches(record, purpose, "wrong", right = false))
                assertEquals("$purpose right, $name", 2, stretches(record, purpose, Lx.PASS, right = true))
            }
        }
        for (purpose in counted) {
            assertEquals("$purpose during a wait, with", 1, stretches(waiting(purpose), purpose, Lx.PASS, right = true))
            assertEquals("$purpose during a wait, without", 1, stretches(waiting(purpose).copy(duress = null), purpose, Lx.PASS, right = true))
        }
        assertEquals("the duress code: its compare, then the wipe", 1, stretches(base, LockPurpose.PASSCODE, Lx.DURESS, right = false))
        assertEquals("no passcode: no duress code and no decoy", 1, stretches(LockRecord.empty(Lx.mark()), LockPurpose.GROUP_OPEN, "wrong", right = false))
    }

    @Test
    fun theDecoyIsIgnoredWhateverItAnswers() {
        val without = base.copy(duress = null)
        val run = Run()
        val outcome = LockMachine.attempt(without, now, LockPurpose.PASSCODE, null, Lx.PASS.toCharArray(), { true }, run, matches = { _, _ -> true })
        assertEquals("a decoy that 'matched' erases nothing", LockAnswer.OPENED, outcome.answer)
        assertTrue(run.effects.none { it === LockMachine.Effect.Wipe })
    }

    // ---- row 2: a wait runs ----

    @Test
    fun row2ACountedSecretWaitsUncheckedAndUncounted() {
        for (purpose in counted) {
            val record = waiting(purpose)
            val (outcome, check, run) = attempt(record, purpose, Lx.PASS, right = true)
            assertEquals(LockAnswer(Result.WAIT, now.trustedMs - Lx.MINUTE + Lx.HOUR), outcome.answer)
            assertTrue(run.effects.isEmpty())
            assertEquals(0, check.calls)
            assertSame(record, outcome.record)
        }
    }

    @Test
    fun theWaitEndsExactlyAtTheNextTry() {
        val record = base.withAttempts(LockPurpose.PASSCODE, null, Attempts(5, now.trustedMs - 30 * Lx.SECOND))
        val (outcome, check, _) = attempt(record, LockPurpose.PASSCODE, Lx.PASS, right = true)
        assertEquals(LockAnswer.OPENED, outcome.answer)
        assertEquals(1, check.calls)
    }

    @Test
    fun aGroupsWaitIsItsOwn() {
        val record = base.withAttempts(LockPurpose.GROUP_OPEN, Lx.GROUP, Attempts(9, now.trustedMs))
        val other = LockMachine.attempt(record, now, LockPurpose.GROUP_OPEN, Lx.GROUP2, "x".toCharArray(), { true }, Run())
        assertEquals(LockAnswer.OPENED, other.answer)
        val pass = LockMachine.attempt(record, now, LockPurpose.PASSCODE, null, "x".toCharArray(), { true }, Run())
        assertEquals(LockAnswer.OPENED, pass.answer)
        val same = LockMachine.attempt(record, now, LockPurpose.GROUP_OPEN, Lx.GROUP, "x".toCharArray(), { true }, Run())
        assertEquals(Result.WAIT, same.answer.result)
    }

    // ---- rows 3 and 4: counted, then checked ----

    @Test
    fun row3ARightAnswerIsCountedFirstThenCleared() {
        for (purpose in counted) {
            val before = base.withAttempts(purpose, group(purpose), Attempts(3, Lx.T0))
            val (outcome, check, run) = attempt(before, purpose, Lx.PASS, right = true)
            assertEquals(LockAnswer.OPENED, outcome.answer)
            assertEquals(1, check.calls)
            val count = run.effects[0] as LockMachine.Effect.Count
            assertEquals("the count was written before the check ran", listOf(count), check.effectsBefore)
            assertEquals(Attempts(4, now.trustedMs), count.record.attempts(purpose, group(purpose)))
            assertEquals("the count carries the clock", now, count.record.clock)
            val clear = run.effects[1] as LockMachine.Effect.Clear
            assertEquals(2, run.effects.size)
            assertEquals(Attempts.NONE, clear.record.attempts(purpose, group(purpose)))
            assertEquals(clear.record, outcome.record)
        }
    }

    @Test
    fun row4AWrongAnswerIsCountedAndTheFifthStartsAWait() {
        for (purpose in counted) {
            var record = base
            for (n in 1..9) {
                val (outcome, check, run) = attempt(record, purpose, "wrong", right = false)
                assertEquals(1, check.calls)
                val count = run.effects.single() as LockMachine.Effect.Count
                assertEquals(listOf(count), check.effectsBefore)
                assertEquals(Attempts(n, now.trustedMs), outcome.record.attempts(purpose, group(purpose)))
                assertEquals(count.record, outcome.record)
                val wait = AttemptPolicy.waitMs(n)
                val expected = if (wait == 0L) LockAnswer(Result.WRONG) else LockAnswer(Result.WRONG, now.trustedMs + wait)
                assertEquals("$purpose after $n", expected, outcome.answer)
                // The next try at this same instant: no wait for the first four, then WAIT.
                record = outcome.record
                if (wait > 0) {
                    assertEquals(Result.WAIT, attempt(record, purpose, Lx.PASS, right = true).first.answer.result)
                    // Let the wait pass on the record's own times: move the last failure back.
                    record = record.withAttempts(purpose, group(purpose), Attempts(n, now.trustedMs - wait))
                }
            }
        }
    }

    // ---- row 5: the count can't be written ----

    @Test
    fun row5ACountThatCantBeWrittenStopsTheAttemptUnchecked() {
        for (purpose in counted) {
            val run = Run(failCount = true)
            val check = Check(right = true, run = run)
            try {
                LockMachine.attempt(base, now, purpose, group(purpose), Lx.PASS.toCharArray(), check, run)
                fail("an unwritten count was checked")
            } catch (expected: IOException) {
            }
            assertEquals(0, check.calls)
            assertTrue(run.effects.isEmpty())
        }
    }

    // ---- rows 6 and 7: a locked link ----

    @Test
    fun rows6And7ALockedLinkIsNeverCountedNorHeldBackByAWait() {
        val record = base.withAttempts(LockPurpose.PASSCODE, null, Attempts(50, now.trustedMs))
        for (right in listOf(true, false)) {
            val (outcome, check, run) = attempt(record, LockPurpose.GROUP_LINK, Lx.GROUP_PASSWORD, right)
            assertEquals(if (right) LockAnswer.OPENED else LockAnswer(Result.WRONG), outcome.answer)
            assertNull(outcome.answer.waitUntilMs)
            assertEquals(1, check.calls)
            assertTrue(run.effects.isEmpty())
            assertSame(record, outcome.record)
        }
    }

    @Test
    fun aGroupOpenWithoutAGroupIsRefused() {
        try {
            LockMachine.attempt(base, now, LockPurpose.GROUP_OPEN, null, "x".toCharArray(), { true }, Run())
            fail("no group")
        } catch (expected: IllegalArgumentException) {
        }
    }

    @Test
    fun theTypedCodeIsOnlyRead() {
        val typed = Lx.PASS.toCharArray()
        LockMachine.attempt(base, now, LockPurpose.PASSCODE, null, typed, { it.contentEquals(Lx.PASS.toCharArray()) }, Run())
        assertTrue(typed.contentEquals(Lx.PASS.toCharArray()))
    }
}
