package app.encrogram.core.wipe

import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.WipeReach
import app.encrogram.core.api.WipeState
import app.encrogram.core.internal.SecuredLog
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The wipe machine's order and rules, with recording steps and parts (no disk). */
class WipeMachineTest {

    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val pool: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "test-wipe").apply { isDaemon = true } }

    @Before
    fun setUp() {
        SecuredLog.enabled = false
    }

    @After
    fun tearDown() {
        pool.shutdownNow()
        WipeLatch.open()
    }

    /**
     * Records each step with the latch as it was then; [keys] / [files] / [marker] / [removes]: what each answers, or
     * throws. [markerOn]: the marker as these steps left it. [onStep]: called at each step (a test reads the machine there).
     */
    private inner class Steps : WipeMachine.Steps {
        @Volatile var keys: () -> Boolean = { true }
        @Volatile var files: () -> Boolean = { true }
        @Volatile var marker: () -> Boolean = { true }
        @Volatile var removes: () -> Boolean = { true }
        @Volatile var markerOn = false
        @Volatile var onStep: (String) -> Unit = {}
        /** What [noteOwed] answers, or throws; [owedOn]: the threads it ran on. */
        @Volatile var owed: () -> Boolean = { true }
        val owedOn = CopyOnWriteArrayList<Thread>()
        /** The reach each marker write asked for, in order. */
        val reaches = CopyOnWriteArrayList<WipeReach>()
        val ended = CopyOnWriteArrayList<SecuredError?>()

        private fun note(step: String) {
            log.add("$step:latch=${WipeLatch.closed}")
            onStep(step)
        }

        override fun writeMarker(reach: WipeReach): Boolean = marker().also {
            markerOn = it
            reaches.add(reach)
            note("marker")
        }
        override fun noteOwed(): Boolean {
            owedOn.add(Thread.currentThread())
            return owed().also { note("owed") }
        }
        override fun hasMarker(): Boolean = markerOn
        override fun started() = note("started")
        override fun destroyKeys(): Boolean = keys().also { note("keys") }
        override fun deleteFiles(): Boolean = files().also { note("files") }
        override fun removeMarker(): Boolean = removes().also { if (it) markerOn = false; note("marker_remove") }
        override fun ended(error: SecuredError?) {
            note("ended")
            ended.add(error)
        }
    }

    private class Result {
        val answers = CopyOnWriteArrayList<SecuredError?>()
        val done = CountDownLatch(1)
        fun take(e: SecuredError?) {
            answers.add(e)
            done.countDown()
        }
        fun await() = assertTrue("the wipe never ended", done.await(10, TimeUnit.SECONDS))
    }

    private fun machine(steps: Steps, parts: List<WipePart>, waitMs: Long = 5_000) =
        WipeMachine({ pool.execute(it) }, steps, { parts }, waitMs)

    private fun wipe(m: WipeMachine, reach: WipeReach = WipeReach.THIS_PHONE): Result = Result().also { r -> m.wipe(reach) { r.take(it) } }

    /** Waits until the machine's thread has nothing left (the after-wipe calls run after the callback). */
    private fun drain() = pool.submit {}.get(5, TimeUnit.SECONDS)

    @Test
    fun markerKeysQuiesceFilesMarkerReopenInThatOrderWithTheLatchClosedUntilTheFilesAreGone() {
        val steps = Steps()
        val m = machine(steps, listOf(RecordingPart("engine", log), AfterPart("plan", log)))
        val r = wipe(m)
        r.await()
        drain()
        assertEquals(
            listOf(
                "marker:latch=true", "started:latch=true", "keys:latch=true",
                "quiesce:engine:latch=true", "quiesce:plan:latch=true",
                "files:latch=true", "marker_remove:latch=true",
                "reopen:engine:latch=false", "reopen:plan:latch=false",
                "ended:latch=false", "after:plan",
            ),
            log.toList(),
        )
        assertEquals(listOf<SecuredError?>(null), r.answers.toList())
        assertEquals(listOf<SecuredError?>(null), steps.ended.toList())
        assertFalse(m.wiping)
        assertSame(WipeMachine.State.IDLE, m.state)
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun keysThatDidNotAllGoKeepTheMarkerAndStillReopen() {
        for (failure in listOf<() -> Boolean>({ false }, { throw IllegalStateException("keystore") })) {
            log.clear()
            val steps = Steps().apply { keys = failure }
            val r = wipe(machine(steps, listOf(RecordingPart("engine", log))))
            r.await()
            assertFalse("the marker stays for the next start", log.any { it.startsWith("marker_remove") })
            assertTrue("the files step still ran", log.any { it.startsWith("files") })
            assertTrue("and the part came back", log.contains("reopen:engine:latch=false"))
            assertEquals(SecuredError.Kind.STORAGE, r.answers.single()!!.kind)
            assertEquals(WipeMachine.INCOMPLETE, r.answers.single()!!.message)
            assertFalse(WipeLatch.closed)
        }
    }

    @Test
    fun filesThatDidNotAllGoKeepTheMarkerAndStillReopen() {
        for (failure in listOf<() -> Boolean>({ false }, { throw IllegalStateException("io") })) {
            log.clear()
            val steps = Steps().apply { files = failure }
            val r = wipe(machine(steps, listOf(RecordingPart("engine", log))))
            r.await()
            assertFalse(log.any { it.startsWith("marker_remove") })
            assertTrue(log.contains("reopen:engine:latch=false"))
            assertEquals(SecuredError.Kind.STORAGE, r.answers.single()!!.kind)
            assertEquals(SecuredError.Kind.STORAGE, steps.ended.single()!!.kind)
        }
    }

    @Test
    fun aMarkerThatCouldNotBeWrittenDoesNotStopTheWipe() {
        val steps = Steps().apply { marker = { false } }
        val r = wipe(machine(steps, emptyList()))
        r.await()
        assertTrue(log.contains("keys:latch=true"))
        assertTrue(log.contains("files:latch=true"))
        assertNull("keys and files went: done", r.answers.single())
    }

    /**
     * Was "passed, and the marker removed" before review rk1 (finding 3): a part still busy (an upload in flight) may write
     * after the latch opens, so the wipe is incomplete, the marker stays for the next start, and the screens stay covered.
     */
    @Test
    fun aPartThatNeverAnswersIsPassedAfterItsWaitAndTheMarkerStays() {
        val silent = RecordingPart("lock", log, silent = true)
        val m = machine(Steps(), listOf(silent, RecordingPart("engine", log)), waitMs = 200)
        val r = wipe(m)
        r.await()
        val order = log.toList()
        assertTrue(order.indexOf("quiesce:lock:latch=true") < order.indexOf("quiesce:engine:latch=true"))
        assertTrue(order.indexOf("quiesce:engine:latch=true") < order.indexOf("files:latch=true"))
        assertFalse(order.any { it.startsWith("marker_remove") })
        assertTrue("every part comes back all the same", order.contains("reopen:lock:latch=false") && order.contains("reopen:engine:latch=false"))
        assertEquals(SecuredError.Kind.STORAGE, r.answers.single()!!.kind)
        assertEquals(WipeMachine.INCOMPLETE, r.answers.single()!!.message)
        assertTrue("the cover stays", m.wiping)
        assertSame(WipeMachine.State.UNFINISHED, m.state)
        assertFalse(WipeLatch.closed)
    }

    /** Review rk1: the duress code's answer must not come before the marker. */
    @Test
    fun theLatchAndTheMarkerComeOnTheCallersThreadBeforeWipeReturns() {
        val gate = CountDownLatch(1)
        val m = WipeMachine({ task -> pool.execute { gate.await(5, TimeUnit.SECONDS); task() } }, Steps(), { emptyList() }, 5_000)
        val r = wipe(m)
        // The machine's thread hasn't run yet.
        assertEquals(listOf("marker:latch=true"), log.toList())
        assertTrue(WipeLatch.closed)
        assertSame(WipeMachine.State.MARKED, m.state)
        assertSame(WipeState.RUNNING, m.wipeState)
        assertTrue(m.wiping)
        gate.countDown()
        r.await()
        assertTrue(log.contains("keys:latch=true"))
        assertNull(r.answers.single())
        assertFalse(WipeLatch.closed)
    }

    /** Review rk1, finding 3: work noted before a wipe can tell, after the latch opened again, that one came. */
    @Test
    fun eachWipeMovesTheLatchGenerationOnBeforeTheLatchCloses() {
        val before = WipeLatch.generation
        val gate = CountDownLatch(1)
        val m = WipeMachine({ task -> pool.execute { gate.await(5, TimeUnit.SECONDS); task() } }, Steps(), { emptyList() }, 5_000)
        val r = wipe(m)
        assertEquals(before + 1, WipeLatch.generation)
        assertTrue(WipeLatch.closed)
        val joined = wipe(m)
        assertEquals("a wipe that joins is the same wipe", before + 1, WipeLatch.generation)
        gate.countDown()
        r.await()
        joined.await()
        assertFalse(WipeLatch.closed)
        assertEquals("opening keeps it", before + 1, WipeLatch.generation)
    }

    @Test
    fun aWipeThreadThatRefusesTheWorkStillFinishesAndOpensTheLatch() {
        for (failure in listOf(RejectedExecutionException("gone"), IllegalStateException("broken"))) {
            log.clear()
            val engine = RecordingPart("engine", log)
            val m = WipeMachine({ throw failure }, Steps(), { listOf(engine) }, 5_000)
            val r = wipe(m)
            r.await()
            assertTrue(log.contains("reopen:engine:latch=false"))
            assertNull(r.answers.single())
            assertFalse(m.wiping)
            assertFalse(WipeLatch.closed)
        }
    }

    /** Review rk1: the engine is built lazily; one that registers while a wipe runs must not miss it. */
    @Test
    fun aPartRegisteredWhileThePartsStopIsStillQuiescedAndReopened() {
        val parts = CopyOnWriteArrayList<WipePart>()
        val engine = RecordingPart("engine", log)
        // The plan's quiesce is when the engine gets built, and registers its part.
        parts.add(object : RecordingPart("plan", log) {
            override fun quiesce(done: () -> Unit) {
                parts.add(engine)
                super.quiesce(done)
            }
        })
        val r = wipe(machine(Steps(), parts))
        r.await()
        assertEquals(listOf("quiesce:plan:latch=true", "quiesce:engine:latch=true"), log.filter { it.startsWith("quiesce") })
        assertTrue(log.indexOf("quiesce:engine:latch=true") < log.indexOf("files:latch=true"))
        assertTrue(log.contains("reopen:engine:latch=false"))
        assertNull(r.answers.single())
    }

    @Test
    fun aPartRegisteredAfterTheQuiesceStepIsQuiescedBeforeItsReopen() {
        val parts = CopyOnWriteArrayList<WipePart>()
        val engine = RecordingPart("engine", log)
        val steps = Steps().apply {
            files = {
                parts.add(engine)
                true
            }
        }
        val r = wipe(machine(steps, parts))
        r.await()
        val order = log.toList()
        val quiesced = order.indexOf("quiesce:engine:latch=false")
        assertTrue("stopped first", quiesced >= 0 && quiesced < order.indexOf("reopen:engine:latch=false"))
        assertNull("it came after the files: the wipe still got everything", r.answers.single())
    }

    @Test
    fun aMachineStartedUnfinishedReadsWipingUntilAWipeGetsEverything() {
        val steps = Steps().apply { keys = { false } }
        val m = WipeMachine({ pool.execute(it) }, steps, { emptyList() }, 5_000, unfinishedAtStart = true)
        assertTrue(m.wiping)
        assertSame(WipeMachine.State.UNFINISHED, m.state)
        assertSame(WipeState.UNFINISHED, m.wipeState)
        wipe(m).await()
        assertTrue("a key still there: still unfinished", m.wiping)
        steps.keys = { true }
        val done = wipe(m)
        done.await()
        assertNull(done.answers.single())
        assertFalse(m.wiping)
        assertSame(WipeMachine.State.IDLE, m.state)
    }

    @Test
    fun aPartThatCannotReopenIsTheAnswer() {
        val broken = SecuredError(SecuredError.Kind.ENGINE, "no store")
        val r = wipe(machine(Steps(), listOf(RecordingPart("engine", log, reopenError = broken), RecordingPart("plan", log))))
        r.await()
        assertSame(broken, r.answers.single())
        assertTrue("every part is reopened all the same", log.contains("reopen:plan:latch=false"))
        assertTrue("files went: the marker goes", log.contains("marker_remove:latch=true"))
    }

    @Test
    fun aSecondWipeWhileOneRunsJoinsIt() {
        val held = RecordingPart("engine", log, holdQuiesce = true)
        val m = machine(Steps(), listOf(held))
        val first = wipe(m)
        assertTrue(held.quiesced.await(5, TimeUnit.SECONDS))
        val second = wipe(m)
        assertTrue(m.wiping)
        held.release()
        first.await()
        second.await()
        drain()
        assertEquals(1, log.count { it.startsWith("keys") })
        assertEquals(1, log.count { it.startsWith("files") })
        assertEquals(listOf<SecuredError?>(null), first.answers.toList())
        assertEquals(listOf<SecuredError?>(null), second.answers.toList())

        // Once it is over, a wipe is a new one.
        val third = wipe(m)
        held.release()
        third.await()
        assertEquals(2, log.count { it.startsWith("keys") })
    }

    // ---- passes (review rk4, finding 2: an unfinished wipe is never a dead end) ----

    @Test
    fun aPassWhoseQuiesceTimedOutIsFollowedByAnotherThatEndsTheWipe() {
        val steps = Steps()
        val asked = AtomicInteger()
        val engine = object : RecordingPart("engine", log) {
            override fun quiesce(done: () -> Unit) {
                // The first quiesce never answers (an upload in flight); the next pass's does.
                if (asked.incrementAndGet() == 1) log.add("quiesce:engine:latch=${WipeLatch.closed}") else super.quiesce(done)
            }
        }
        val m = machine(steps, listOf(engine, AfterPart("plan", log)), waitMs = 200)
        val seen = CopyOnWriteArrayList<String>()
        steps.onStep = { step -> seen.add("$step:${m.wipeState}") }
        assertSame(WipeState.IDLE, m.wipeState)

        val r = wipe(m)
        r.await()
        drain()

        val order = log.toList()
        assertEquals(2, asked.get())
        assertEquals("one marker write: the second pass found it", 1, order.count { it.startsWith("marker:") })
        assertEquals(1, order.count { it.startsWith("started") })
        assertEquals(2, order.count { it.startsWith("keys") })
        assertEquals(2, order.count { it.startsWith("files") })
        assertEquals("removed by the pass that got everything only", 1, order.count { it.startsWith("marker_remove") })
        assertTrue(
            "the latch is closed in every pass's key and file steps",
            order.filter { it.startsWith("keys") || it.startsWith("files") }.all { it.endsWith("latch=true") },
        )
        assertEquals(listOf("reopen:engine:latch=false", "reopen:engine:latch=false"), order.filter { it.startsWith("reopen:engine") })
        assertTrue(
            "reopened at the end of the first pass, quiesced again in the second",
            order.indexOf("reopen:engine:latch=false") < order.lastIndexOf("quiesce:engine:latch=true"),
        )
        assertEquals(1, order.count { it.startsWith("ended") })
        assertEquals(listOf("after:plan"), order.filter { it.startsWith("after") })
        assertEquals("after the wipe, last", "after:plan", order.last())
        assertEquals(listOf<SecuredError?>(null), r.answers.toList())
        assertEquals(listOf<SecuredError?>(null), steps.ended.toList())
        assertTrue("running through both passes", seen.filter { !it.startsWith("ended") }.all { it.endsWith(":RUNNING") })
        assertEquals("whoever hears the end reads it", "ended:IDLE", seen.last())
        assertFalse(steps.markerOn)
        assertSame(WipeState.IDLE, m.wipeState)
        assertSame(WipeMachine.State.IDLE, m.state)
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun threePassesThatAllFailEndUnfinishedOnceAndALaterWipeCanEndIt() {
        val steps = Steps().apply { keys = { false } }
        val m = machine(steps, listOf(RecordingPart("engine", log), AfterPart("plan", log)))
        val r = wipe(m)
        r.await()
        drain()

        val passes = WipeMachine.MAX_PASSES
        assertEquals(passes, log.count { it == "keys:latch=true" })
        assertEquals(passes, log.count { it == "files:latch=true" })
        assertEquals(passes, log.count { it == "quiesce:engine:latch=true" })
        assertEquals(passes, log.count { it == "reopen:engine:latch=false" })
        assertFalse(log.any { it.startsWith("marker_remove") })
        assertEquals(1, log.count { it.startsWith("started") })
        assertEquals(1, log.count { it.startsWith("ended") })
        assertEquals(1, log.count { it == "after:plan" })
        assertEquals("after:plan", log.last())
        assertEquals(WipeMachine.INCOMPLETE, steps.ended.single()!!.message)
        assertEquals(SecuredError.Kind.STORAGE, r.answers.single()!!.kind)
        assertTrue("the marker stays", steps.markerOn)
        assertSame(WipeState.UNFINISHED, m.wipeState)
        assertSame(WipeMachine.State.UNFINISHED, m.state)
        assertTrue(m.wiping)
        assertFalse(WipeLatch.closed)

        // "Erase" again once the Keystore answers: a new wipe from UNFINISHED, and it ends.
        log.clear()
        steps.keys = { true }
        val again = wipe(m)
        again.await()
        drain()
        assertNull(again.answers.single())
        assertEquals(1, log.count { it.startsWith("keys") })
        assertFalse(steps.markerOn)
        assertSame(WipeState.IDLE, m.wipeState)
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun aWipeThatJoinsDuringTheSecondPassGetsTheSameEnd() {
        val asked = AtomicInteger()
        val inPass2 = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val engine = object : RecordingPart("engine", log) {
            override fun quiesce(done: () -> Unit) {
                log.add("quiesce:engine:latch=${WipeLatch.closed}")
                when (asked.incrementAndGet()) {
                    // Never answers: the first pass times out.
                    1 -> Unit
                    2 -> {
                        inPass2.countDown()
                        Thread {
                            letGo.await(5, TimeUnit.SECONDS)
                            done()
                        }.apply { isDaemon = true }.start()
                    }
                    else -> done()
                }
            }
        }
        val steps = Steps()
        val m = machine(steps, listOf(engine), waitMs = 500)
        val first = wipe(m)
        assertTrue(inPass2.await(5, TimeUnit.SECONDS))
        assertSame(WipeState.RUNNING, m.wipeState)
        assertTrue(WipeLatch.closed)

        val second = wipe(m)
        letGo.countDown()
        first.await()
        second.await()
        drain()

        assertEquals(listOf<SecuredError?>(null), first.answers.toList())
        assertEquals(listOf<SecuredError?>(null), second.answers.toList())
        assertEquals(listOf<SecuredError?>(null), steps.ended.toList())
        assertEquals(1, log.count { it.startsWith("started") })
        assertEquals("the join writes no marker", 1, log.count { it.startsWith("marker:") })
        assertSame(WipeState.IDLE, m.wipeState)
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun aMarkerThatCannotBeRemovedLeavesTheWipeUnfinished() {
        val steps = Steps().apply { removes = { false } }
        val r = wipe(machine(steps, listOf(RecordingPart("engine", log))))
        r.await()
        // Else the next start would erase a profile made over it.
        assertEquals(WipeMachine.MAX_PASSES, log.count { it.startsWith("marker_remove") })
        assertEquals(WipeMachine.INCOMPLETE, r.answers.single()!!.message)
        assertEquals(1, steps.ended.size)
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun aMarkerMissingBeforeALaterPassIsWrittenAgainWithTheLatchClosed() {
        val steps = Steps()
        val calls = AtomicInteger()
        steps.keys = {
            if (calls.incrementAndGet() == 1) {
                steps.markerOn = false
                false
            } else {
                true
            }
        }
        val r = wipe(machine(steps, emptyList()))
        r.await()
        assertEquals(listOf("marker:latch=true", "marker:latch=true"), log.filter { it.startsWith("marker:") })
        assertNull(r.answers.single())
        assertFalse(steps.markerOn)
    }

    // ---- EVERYTHING: the note of what is owed on our server (F7) ----

    /** Gated: the machine's thread waits for [gate], so a test sees what [WipeMachine.wipe] did before it returned. */
    private fun gatedMachine(steps: Steps, gate: CountDownLatch, parts: List<WipePart> = emptyList()) =
        WipeMachine({ task -> pool.execute { gate.await(5, TimeUnit.SECONDS); task() } }, steps, { parts }, 5_000)

    @Test
    fun everythingNotesWhatIsOwedOnTheCallersThreadAfterTheMarkerAndBeforeTheKeys() {
        val steps = Steps()
        val gate = CountDownLatch(1)
        val m = gatedMachine(steps, gate)
        val r = wipe(m, WipeReach.EVERYTHING)
        // Before wipe returned: so the duress code's WIPED never comes before the note either.
        assertEquals(listOf("marker:latch=true", "owed:latch=true"), log.toList())
        assertEquals("the marker carries the reach (rk6 S1)", listOf(WipeReach.EVERYTHING), steps.reaches.toList())
        assertEquals(listOf(Thread.currentThread()), steps.owedOn.toList())
        gate.countDown()
        r.await()
        val order = log.toList()
        assertTrue(order.indexOf("owed:latch=true") < order.indexOf("keys:latch=true"))
        assertEquals("noted once", 1, order.count { it.startsWith("owed") })
        assertNull(r.answers.single())
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun thisPhoneWritesNoNoteAndALaterEverythingWipeDoes() {
        val steps = Steps()
        val m = machine(steps, listOf(RecordingPart("engine", log)))
        wipe(m).await()
        assertFalse(log.any { it.startsWith("owed") })
        assertTrue(steps.owedOn.isEmpty())
        assertEquals(listOf(WipeReach.THIS_PHONE), steps.reaches.toList())

        // The first wipe's keys step doesn't make a later wipe's note too late.
        log.clear()
        val next = wipe(m, WipeReach.EVERYTHING)
        next.await()
        assertEquals(1, log.count { it == "owed:latch=true" })
        assertNull(next.answers.single())
    }

    @Test
    fun aNoteThatFailsOrThrowsDoesNotStopTheWipe() {
        for (failure in listOf<() -> Boolean>({ false }, { throw IllegalStateException("keystore") })) {
            log.clear()
            val steps = Steps().apply { owed = failure }
            val r = wipe(machine(steps, listOf(RecordingPart("engine", log))), WipeReach.EVERYTHING)
            r.await()
            assertTrue(log.contains("keys:latch=true"))
            assertTrue(log.contains("files:latch=true"))
            assertTrue("the phone's part got everything: the marker goes", log.contains("marker_remove:latch=true"))
            assertNull(r.answers.single())
            assertFalse(WipeLatch.closed)
        }
    }

    /**
     * The join rule: the duress code typed while an "Erase" from Settings runs, before its keys went. The marker is made
     * to say EVERYTHING before the note (rk6 S1: a process that dies now notes again at its next start).
     */
    @Test
    fun anEverythingThatJoinsBeforeTheKeysWidensTheMarkerAndNotesOnItsOwnThreadBeforeTheKeysGo() {
        val steps = Steps()
        val gate = CountDownLatch(1)
        val m = gatedMachine(steps, gate)
        val first = wipe(m)
        assertFalse("THIS_PHONE: no note", log.any { it.startsWith("owed") })
        val joined = wipe(m, WipeReach.EVERYTHING)
        assertEquals(
            "widened and noted before the join returned",
            listOf("marker:latch=true", "marker:latch=true", "owed:latch=true"), log.toList(),
        )
        assertEquals(listOf(WipeReach.THIS_PHONE, WipeReach.EVERYTHING), steps.reaches.toList())
        assertEquals(listOf(Thread.currentThread()), steps.owedOn.toList())

        // A second EVERYTHING join: the marker already says so; only the note again.
        val again = wipe(m, WipeReach.EVERYTHING)
        assertEquals(2, steps.reaches.size)
        assertEquals(2, steps.owedOn.size)
        gate.countDown()
        first.await()
        joined.await()
        again.await()
        val order = log.toList()
        assertTrue(order.indexOf("owed:latch=true") < order.indexOf("keys:latch=true"))
        assertEquals("one wipe", 1, order.count { it.startsWith("keys") })
        assertEquals(listOf<SecuredError?>(null), first.answers.toList())
        assertEquals(listOf<SecuredError?>(null), joined.answers.toList())
    }

    @Test
    fun aMarkerWrittenAgainInALaterPassKeepsTheWipesReach() {
        val steps = Steps()
        val calls = AtomicInteger()
        steps.keys = {
            if (calls.incrementAndGet() == 1) {
                steps.markerOn = false
                false
            } else {
                true
            }
        }
        wipe(machine(steps, emptyList()), WipeReach.EVERYTHING).await()
        assertEquals(listOf(WipeReach.EVERYTHING, WipeReach.EVERYTHING), steps.reaches.toList())
        assertEquals("the note is written once, by the first call", 1, steps.owedOn.size)
    }

    @Test
    fun anEverythingThatJoinsAfterTheKeysBeganNotesNothing() {
        val held = RecordingPart("engine", log, holdQuiesce = true)
        val steps = Steps()
        val m = machine(steps, listOf(held))
        val first = wipe(m)
        // The quiesce comes after the keys step.
        assertTrue(held.quiesced.await(5, TimeUnit.SECONDS))
        val joined = wipe(m, WipeReach.EVERYTHING)
        assertTrue("the ids' keys are gone: too late", steps.owedOn.isEmpty())
        held.release()
        first.await()
        joined.await()
        assertFalse(log.any { it.startsWith("owed") })
        assertFalse("nor is the marker widened", steps.reaches.contains(WipeReach.EVERYTHING))
        assertEquals("joined all the same", listOf<SecuredError?>(null), joined.answers.toList())
    }

    @Test
    fun theKeysStepWaitsForANoteBeingWritten() {
        val steps = Steps()
        val inNote = CountDownLatch(1)
        val letNoteGo = CountDownLatch(1)
        steps.owed = {
            inNote.countDown()
            letNoteGo.await(5, TimeUnit.SECONDS)
            true
        }
        val gate = CountDownLatch(1)
        val m = gatedMachine(steps, gate)
        val first = wipe(m)
        val joined = Result()
        Thread { m.wipe(WipeReach.EVERYTHING) { joined.take(it) } }.apply { isDaemon = true }.start()
        assertTrue(inNote.await(5, TimeUnit.SECONDS))
        // The machine's thread runs now, and must stop before the keys while the note is being written.
        gate.countDown()
        Thread.sleep(300)
        assertFalse("no key goes while the note is written", log.any { it.startsWith("keys") })
        letNoteGo.countDown()
        first.await()
        joined.await()
        val order = log.toList()
        assertTrue(order.indexOf("owed:latch=true") < order.indexOf("keys:latch=true"))
        assertNull(first.answers.single())
        assertNull(joined.answers.single())
    }
}
