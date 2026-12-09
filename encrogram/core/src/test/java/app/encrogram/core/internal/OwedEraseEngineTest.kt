package app.encrogram.core.internal

import app.encrogram.core.api.BackupInfo
import app.encrogram.core.api.EngineState
import app.encrogram.core.api.RelayAccess
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.backup.BackupClient
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.backup.OwedEraseSender
import app.encrogram.core.wipe.OwedErase
import app.encrogram.core.wipe.WipeLatch
import app.encrogram.core.wipe.WipePart
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * F7 through the engine with a fake backup server: what an erase with EVERYTHING noted ([OwedErase]) is sent as one
 * unconditional DELETE per id when the engine is built, at RUNNING and after a wipe, in every state (NEEDS_PLAN
 * included), never while a wipe runs; the note goes only once our server answered.
 */
class OwedEraseEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var h: EngineHarness
    private val server = FakeBackupServer()
    private val note get() = OwedErase.at(dir)
    private val lines = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { lines.add(it) }
        dir = tmp.newFolder("nobackup")
    }

    @After
    fun tearDown() {
        SecuredLog.testSink = null
        WipeLatch.open()
        if (::h.isInitialized) h.close()
    }

    private fun harness(access: RelayAccess = RelayAccess.OPEN, config: RelayConfig = EngineHarness.CONFIG): EngineHarness =
        EngineHarness(dir, backup = BackupWiring({ server }, { PlainBox() }), config = config, access = access).also { h = it }

    /** Waits until the backup thread has run what was queued on it before (wrong words are answered there). */
    private fun drainBackupThread() {
        val drained = Answer<BackupInfo>()
        h.engine.findBackup(listOf("x"), drained)
        h.waitFor("the backup thread") { drained.results.isNotEmpty() }
    }

    private fun ids(): List<String> = (note.read() as OwedErase.Read.Ids).ids

    private fun afterWipe() = (h.engine.wipePart as WipePart.AfterWipe).afterWipe()

    @Test
    fun whatAnEraseOwesIsDeletedWhenTheEngineIsBuiltWithoutAskingFirst() {
        assertTrue(note.note(listOf(A, B)))
        harness()
        h.waitFor("both deletes") { server.deletedIds.size == 2 }
        drainBackupThread()
        assertEquals("no HEAD: unconditional", listOf("DELETE", "DELETE"), server.calls.toList())
        assertEquals("newest first (rk6 S2)", listOf(B, A), server.deletedIds.toList())
        assertSame("our server answered: the note goes", OwedErase.Read.Absent, note.read())
        assertTrue(lines.any { it.contains("kind=erase_owed_sent n=2") })
        assertTrue("never an id in the log", lines.none { it.contains(A) || it.contains(B) })
    }

    @Test
    fun aFailedSendKeepsTheNoteAndRunningSendsAgain() {
        assertTrue(note.note(listOf(A)))
        server.deleteFailure = BackupClient.HttpFailure(BackupClient.Failure.NETWORK, 0)
        harness()
        h.waitFor("the first try") { server.deletedIds.size == 1 }
        drainBackupThread()
        assertEquals("kept while offline", listOf(A), ids())
        assertTrue(lines.any { it.contains("kind=erase_owed_failed n=0") })

        server.deleteFailure = null
        h.startRunning()
        h.waitFor("sent again at RUNNING") { note.read() === OwedErase.Read.Absent }
        assertEquals(listOf(A, A), server.deletedIds.toList())
    }

    @Test
    fun alreadyGoneCountsAsGone() {
        assertTrue(note.note(listOf(A)))
        server.deleteFailure = BackupClient.HttpFailure(BackupClient.Failure.NOT_FOUND, 410)
        harness()
        h.waitFor("the note gone") { note.read() === OwedErase.Read.Absent }
        assertEquals(listOf(A), server.deletedIds.toList())
    }

    @Test
    fun nothingIsSentWhileAWipeRunsAndTheWipesEndSends() {
        assertTrue(note.note(listOf(A)))
        WipeLatch.close()
        harness()
        drainBackupThread()
        assertTrue("the latch is closed: nothing sent", server.calls.isEmpty())
        assertEquals(listOf(A), ids())

        WipeLatch.open()
        afterWipe()
        h.waitFor("sent after the wipe") { note.read() === OwedErase.Read.Absent }
        assertEquals(listOf(A), server.deletedIds.toList())
    }

    @Test
    fun withNoPlanTheEraseIsStillSent() {
        assertTrue(note.note(listOf(A)))
        server.deleteFailure = BackupClient.HttpFailure(BackupClient.Failure.NETWORK, 0)
        harness(access = FakeRelayAccess(true, null), config = PlanTestData.PLAN_CONFIG)
        h.listen()
        h.engine.start()
        h.awaitIdle()
        assertEquals(EngineState.NEEDS_PLAN, h.engine.state())
        drainBackupThread()
        assertEquals(listOf(A), ids())

        // The duress code's wipe ends in NEEDS_PLAN (a gate-on build after the plan went): its end sends all the same.
        server.deleteFailure = null
        afterWipe()
        h.waitFor("sent in NEEDS_PLAN") { note.read() === OwedErase.Read.Absent }
        assertEquals(listOf(A, A), server.deletedIds.toList())
    }

    /** F9: with the process's sender installed the engine sends through it, never through one of its own. */
    @Test
    fun theProcesssSenderIsUsedWhenOneIsInstalled() {
        assertTrue(note.note(listOf(A)))
        val processServer = FakeBackupServer()
        processServer.deleteFailure = BackupClient.HttpFailure(BackupClient.Failure.NETWORK, 0)
        val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "test-erase-owed").apply { isDaemon = true } }
        try {
            val process = OwedEraseSender(OwedErase.at(dir), processServer, worker, retryMs = { 60_000L })
            h = EngineHarness(dir, backup = BackupWiring({ server }, { PlainBox() }), owedSender = { process })
            h.waitFor("the start's round") { processServer.deletedIds.size == 1 }
            assertEquals(listOf(A), ids())

            processServer.deleteFailure = null
            afterWipe()
            h.waitFor("the wipe's end, through the same sender") { note.read() === OwedErase.Read.Absent }
            drainBackupThread()
            assertEquals(listOf(A, A), processServer.deletedIds.toList())
            assertTrue("the engine made no sender of its own", server.calls.isEmpty())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun withoutABackupAddressNothingIsSentAndTheNoteStays() {
        assertTrue(note.note(listOf(A)))
        h = EngineHarness(dir, backup = BackupWiring({ null }, { PlainBox() }))
        afterWipe()
        h.awaitIdle()
        assertEquals(listOf(A), ids())
    }

    private companion object {
        val A = "a".repeat(64)
        val B = "0123456789abcdef".repeat(4)
    }
}
