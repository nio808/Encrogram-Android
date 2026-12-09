package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredProfile
import app.encrogram.core.api.WipeState
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.wipe.WipeLatch
import app.encrogram.core.wipe.WipeMachine
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The engine's part in "Erase Secured on this phone" ([SimplexSecuredEngine.wipePart]) on the fake core: the quiesce
 * stops everything and deletes nothing, the engine stays stopped until the reopen, which brings back an empty store.
 */
class EngineWipeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var h: EngineHarness

    private val data get() = File(dir, SimplexSecuredEngine.DATA_DIR)

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder()
        // As PlanGateEngineTest: no backup server and a plain box, so "Reset Secured" runs whole on the JVM.
        h = EngineHarness(dir, backup = BackupWiring({ null }, { PlainBox() }))
    }

    @After
    fun tearDown() {
        WipeLatch.open()
        h.close()
    }

    private fun quiesce() {
        val quiet = CountDownLatch(1)
        h.engine.wipePart.quiesce { quiet.countDown() }
        assertTrue("never quiet", quiet.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
    }

    private fun reopen(): SecuredError? {
        val back = CountDownLatch(1)
        val error = AtomicReference<SecuredError?>()
        h.engine.wipePart.reopen {
            error.set(it)
            back.countDown()
        }
        assertTrue("never reopened", back.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
        return error.get()
    }

    @Test
    fun theQuiesceStopsEverythingAndDeletesNothingThenTheReopenComesBackEmpty() {
        h.startRunning()
        assertTrue(data.isDirectory)
        WipeLatch.close()
        quiesce()
        assertEquals(EngineState.STARTING, h.engine.state())
        assertNull(h.engine.profile())
        assertEquals("the store closed", 1, h.core.closed.size)
        assertTrue("nothing deleted: the wipe does that", data.isDirectory)

        // Until the reopen: a start, a stop and "Reset Secured" change nothing.
        h.engine.start()
        h.engine.stop()
        val reset = Answer<Unit>()
        h.engine.resetSecured(reset)
        h.waitFor("the refusal") { reset.results.isNotEmpty() }
        h.awaitIdle()
        assertEquals(ErrorMapper.RESET_RUNNING, reset.error().message)
        assertEquals(EngineState.STARTING, h.engine.state())
        assertEquals("no store opened meanwhile", 1, h.core.closed.size)

        // The wipe deletes the files and opens the latch; then the engine comes back as after a first install.
        assertTrue(SecuredReset.deleteTree(data))
        WipeLatch.open()
        assertNull(reopen())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
        assertNull(h.engine.profile())
        assertTrue("a new, empty store", data.isDirectory)

        // And it is an engine like any other again: "Reset Secured" runs.
        val after = Answer<Unit>()
        h.engine.resetSecured(after)
        h.waitFor("the reset") { after.results.isNotEmpty() }
        assertEquals(Unit, after.value())
    }

    @Test
    fun aQuiesceThatComesDuringAResetBeginsWhenTheResetEnds() {
        h.startRunning()
        val stop = h.core.hold(Commands.STOP_CHAT)
        val reset = Answer<Unit>()
        h.engine.resetSecured(reset)
        stop.awaitEntered()
        val quiet = CountDownLatch(1)
        h.engine.wipePart.quiesce { quiet.countDown() }
        stop.release()
        assertTrue(quiet.await(5, TimeUnit.SECONDS))
        h.awaitIdle()

        assertEquals("the reset ended as before", Unit, reset.value())
        val states = h.listener.states.toList()
        assertTrue("reset reopened, then the wipe stopped it", states.lastIndexOf(EngineState.NEEDS_PROFILE) < states.lastIndexOf(EngineState.STARTING))
        assertEquals(EngineState.STARTING, h.engine.state())
        assertEquals("the reset's store and the reopened one both closed", 2, h.core.closed.size)

        assertNull(reopen())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    @Test
    fun aReopenThatComesBeforeTheQuiesceEndedWaitsForIt() {
        h.startRunning()
        val stop = h.core.hold(Commands.STOP_CHAT)
        val quiet = CountDownLatch(1)
        h.engine.wipePart.quiesce { quiet.countDown() }
        stop.awaitEntered()
        // The machine's wait ran out: it reopens while the quiesce is still stopping the chat.
        val back = CountDownLatch(1)
        val error = AtomicReference<SecuredError?>(ErrorMapper.engine("unset"))
        h.engine.wipePart.reopen {
            error.set(it)
            back.countDown()
        }
        Thread.sleep(50)
        assertEquals("not before the quiesce's end", 1L, back.count)
        stop.release()
        assertTrue(quiet.await(5, TimeUnit.SECONDS))
        assertTrue(back.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
        assertNull(error.get())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    /**
     * The wipe machine may make several passes (WipePart: both calls safe to repeat): quiesce (still stopping the chat),
     * reopen (its wait ran out), quiesce again, reopen. The first pass's reopen must not reopen the store under the second
     * pass, whose files are about to be deleted: it is answered as not reopened, and only the last reopen opens a store.
     */
    @Test
    fun aSecondPassDropsTheFirstPassesReopenAndEndsAsAfterAFirstInstall() {
        h.startRunning()
        val stop = h.core.hold(Commands.STOP_CHAT)
        WipeLatch.close()
        val firstQuiet = CountDownLatch(1)
        h.engine.wipePart.quiesce { firstQuiet.countDown() }
        stop.awaitEntered()
        val firstBack = CountDownLatch(1)
        val firstError = AtomicReference<SecuredError?>(null)
        h.engine.wipePart.reopen {
            firstError.set(it)
            firstBack.countDown()
        }
        val secondQuiet = CountDownLatch(1)
        h.engine.wipePart.quiesce { secondQuiet.countDown() }
        stop.release()
        assertTrue(firstQuiet.await(5, TimeUnit.SECONDS))
        assertTrue(secondQuiet.await(5, TimeUnit.SECONDS))
        assertTrue("the first pass's reopen is answered", firstBack.await(5, TimeUnit.SECONDS))
        h.awaitIdle()
        assertNotNull("it reopened nothing", firstError.get())
        assertEquals("still quiet for the second pass", EngineState.STARTING, h.engine.state())

        // The second pass deletes the files, opens the latch and reopens: as after a first install.
        assertTrue(SecuredReset.deleteTree(data))
        WipeLatch.open()
        assertNull(reopen())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
        assertNull(h.engine.profile())
        assertTrue("a new, empty store", data.isDirectory)
    }

    // ---- no profile while a wipe is owed (WipeState not IDLE) ----

    private fun needingAProfile(wipe: AtomicReference<WipeState>) {
        h.close()
        h = EngineHarness(tmp.newFolder(), backup = BackupWiring({ null }, { PlainBox() }), wipeState = { wipe.get() })
        h.core.exact(Commands.SHOW_ACTIVE_USER, Samples.NO_ACTIVE_USER)
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    private fun <T> answerOf(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        // restore answers from the backup thread, which the harness doesn't count.
        h.waitFor("the answer") { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    @Test
    fun noProfileIsMadeOrRestoredWhileAWipeIsOwed() {
        val wipe = AtomicReference(WipeState.UNFINISHED)
        needingAProfile(wipe)
        val unfinished = SecuredError(SecuredError.Kind.STORAGE, WipeMachine.INCOMPLETE)
        // A running wipe may follow a duress code: the answer is the engine's neutral "not running yet", never erasing.
        val running = ErrorMapper.notRunning(EngineState.STARTING)
        val words = List(12) { "abandon" }

        assertEquals(unfinished, answerOf<SecuredProfile> { h.engine.createProfile("Alice", it) }.error())
        assertEquals(unfinished, answerOf<Unit> { h.engine.restore(words, it) }.error())
        wipe.set(WipeState.RUNNING)
        assertEquals(running, answerOf<SecuredProfile> { h.engine.createProfile("Alice", it) }.error())
        assertEquals(running, answerOf<Unit> { h.engine.restore(words, it) }.error())
        assertTrue("no word of erasing", running.message != WipeMachine.INCOMPLETE)
        assertTrue("nothing sent to the core", h.core.sent("/_create user").isEmpty() && h.core.sent("/_db").isEmpty())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())

        // IDLE: both go past the check (this build has no backup server, so the restore stops at that).
        wipe.set(WipeState.IDLE)
        answerOf<SecuredProfile> { h.engine.createProfile("Alice", it) }
        assertEquals(1, h.core.sent("/_create user").size)
        assertEquals(ErrorMapper.BACKUP_NOT_CONFIGURED, answerOf<Unit> { h.engine.restore(words, it) }.error().message)
    }
}
