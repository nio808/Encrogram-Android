package app.encrogram.core.backup

import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.wipe.OwedErase
import app.encrogram.core.wipe.WipeLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The sender of what an erase with EVERYTHING owes on our server (F7, F9), on its own worker with a fake server: one
 * unconditional DELETE per id, newest first, what each answer does to the note, the waits between rounds, the latch,
 * what each round tells the system job, and two senders over one note.
 */
class OwedEraseSenderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var note: OwedErase
    private lateinit var worker: ScheduledExecutorService
    private val server = Server()
    private val lines = CopyOnWriteArrayList<String>()
    private val backoffAsked = CopyOnWriteArrayList<Int>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { lines.add(it) }
        note = OwedErase.at(tmp.newFolder("nobackup"))
        worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "test-backup").apply { isDaemon = true } }
    }

    @After
    fun tearDown() {
        worker.shutdownNow()
        SecuredLog.testSink = null
        WipeLatch.open()
    }

    private class Server : BackupServer {
        val calls = CopyOnWriteArrayList<String>()
        val deleted = CopyOnWriteArrayList<String>()
        /** What a DELETE of that id throws (absent: deleted). */
        val failures = ConcurrentHashMap<String, BackupClient.HttpFailure>()
        @Volatile var onDelete: (String) -> Unit = {}

        override fun put(id: String, body: ByteArray, dateSeconds: Long): String {
            calls.add("PUT")
            throw BackupClient.HttpFailure(BackupClient.Failure.SERVER, 500)
        }

        override fun get(id: String): BackupClient.Download {
            calls.add("GET")
            throw BackupClient.HttpFailure(BackupClient.Failure.NOT_FOUND, 404)
        }

        override fun head(id: String): BackupClient.Probe {
            calls.add("HEAD")
            return BackupClient.Probe.Missing
        }

        override fun delete(id: String) {
            calls.add("DELETE")
            deleted.add(id)
            onDelete(id)
            failures[id]?.let { throw it }
        }
    }

    /** [retryMs]: 50 ms after the first failed round (a retry the test sees), then a minute (none). BUSY: 50 ms. */
    private fun sender(
        server: BackupServer? = this.server,
        latchRetryMs: Long = 50L,
        busyRetryMs: Long = 50L,
        worker: ScheduledExecutorService = this.worker,
        afterRound: (Boolean) -> Unit = {},
    ) = OwedEraseSender(
        note, server, worker,
        retryMs = { n ->
            backoffAsked.add(n)
            if (n == 1) 50L else 60_000L
        },
        busyRetryMs = busyRetryMs,
        latchRetryMs = latchRetryMs,
        afterRound = afterRound,
    )

    private fun onWorker(block: () -> Unit) {
        worker.submit(Runnable { block() }).get(5, TimeUnit.SECONDS)
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!cond()) {
            check(System.nanoTime() < end) { "never: $what" }
            Thread.sleep(5)
        }
    }

    private fun ids(): List<String> = when (val read = note.read()) {
        OwedErase.Read.Absent -> emptyList()
        is OwedErase.Read.Ids -> read.ids
        OwedErase.Read.Unreadable -> throw AssertionError("unreadable")
    }

    private fun failure(kind: BackupClient.Failure, code: Int) = BackupClient.HttpFailure(kind, code)

    private fun logged(tag: String): Int = lines.count { it.contains("kind=$tag") }

    @Test
    fun everyIdIsDeletedNewestFirstWithoutAskingFirstAndTakenOutOfTheNote() {
        assertTrue(note.note(listOf(A, B)))
        val s = sender()
        onWorker { s.sendNow() }
        assertEquals("no HEAD, no tag check: unconditional", listOf("DELETE", "DELETE"), server.calls.toList())
        assertEquals("newest first (rk6 S2): the note keeps the current backup's last", listOf(B, A), server.deleted.toList())
        assertSame("the last one out: no note left", OwedErase.Read.Absent, note.read())
        assertTrue(lines.any { it.contains("kind=erase_owed_sent n=2") })
        assertEquals(2, logged("erase_owed_gone"))
        assertTrue("never an id in the log", lines.none { it.contains(A) || it.contains(B) })
        assertTrue("nothing to retry", backoffAsked.isEmpty())

        onWorker { s.sendNow() }
        assertEquals("nothing owed: nothing sent", 2, server.calls.size)
    }

    @Test
    fun alreadyGoneOnTheServerCountsAsGone() {
        assertTrue(note.note(listOf(A, B)))
        // 404 is a plain success in BackupClient.delete; 410 comes back as NOT_FOUND.
        server.failures[A] = failure(BackupClient.Failure.NOT_FOUND, 410)
        onWorker { sender().sendNow() }
        assertSame(OwedErase.Read.Absent, note.read())
        assertEquals(2, logged("erase_owed_gone"))
    }

    @Test
    fun aServerErrorKeepsThatIdTriesTheNextAndRetriesAfterTheWait() {
        assertTrue(note.note(listOf(A, B)))
        server.failures[B] = failure(BackupClient.Failure.SERVER, 500)
        onWorker { sender().sendNow() }
        assertEquals(listOf(B, A), server.deleted.toList())
        assertEquals("kept on a 5xx", listOf(B), ids())
        assertTrue(lines.any { it.contains("kind=erase_owed_failed n=500") })

        // The server mends: the retry after the wait takes it out.
        server.failures.clear()
        waitFor("the retry") { note.read() === OwedErase.Read.Absent }
        assertEquals(listOf(1), backoffAsked.toList())
        assertEquals(listOf(B, A, B), server.deleted.toList())
    }

    @Test
    fun noConnectionKeepsEveryIdStopsTheRoundAndTheWaitGrows() {
        assertTrue(note.note(listOf(A, B)))
        server.failures[B] = failure(BackupClient.Failure.NETWORK, 0)
        val s = sender()
        onWorker { s.sendNow() }
        assertEquals("the others would fail the same way", listOf(B), server.deleted.toList())
        assertEquals(listOf(A, B), ids())
        assertTrue(lines.any { it.contains("kind=erase_owed_failed n=0") })
        // Tried again by itself after the wait, which grows.
        waitFor("the second try") { backoffAsked.size == 2 }
        assertEquals(listOf(1, 2), backoffAsked.toList())
        assertEquals(listOf(B, B), server.deleted.toList())
        assertEquals(listOf(A, B), ids())
        // The next trigger (a start, the job, RUNNING) sends at once, whatever the wait.
        server.failures.clear()
        onWorker { s.sendNow() }
        assertSame(OwedErase.Read.Absent, note.read())
    }

    @Test
    fun aBusyServerIsAskedAgainSoonAndThatIsNotAFailure() {
        assertTrue(note.note(listOf(A, B)))
        server.failures[B] = failure(BackupClient.Failure.BUSY, 503)
        val s = sender()
        onWorker { s.sendNow() }
        assertEquals("the rate limit would refuse the others too", listOf(B), server.deleted.toList())
        assertEquals(listOf(A, B), ids())
        assertTrue(lines.any { it.contains("kind=erase_owed_failed n=503") })
        waitFor("two more tries after the short wait") { server.deleted.size >= 3 }
        assertTrue("BUSY never counts as a failed round", backoffAsked.isEmpty())

        // A real failure after BUSY rounds is the first one counted.
        server.failures[B] = failure(BackupClient.Failure.NETWORK, 0)
        waitFor("a counted failure") { backoffAsked.isNotEmpty() }
        assertEquals(1, backoffAsked.first())

        server.failures.clear()
        onWorker { s.sendNow() }
        assertSame(OwedErase.Read.Absent, note.read())
    }

    @Test
    fun theWaitStartsAt15SecondsDoublesAndStopsAt15Minutes() {
        val second = 1000L
        assertEquals(0L, OwedEraseSender.retryAfterMs(0))
        assertEquals(15 * second, OwedEraseSender.retryAfterMs(1))
        assertEquals(30 * second, OwedEraseSender.retryAfterMs(2))
        assertEquals(60 * second, OwedEraseSender.retryAfterMs(3))
        assertEquals(120 * second, OwedEraseSender.retryAfterMs(4))
        assertEquals(240 * second, OwedEraseSender.retryAfterMs(5))
        assertEquals(480 * second, OwedEraseSender.retryAfterMs(6))
        assertEquals(900 * second, OwedEraseSender.retryAfterMs(7))
        assertEquals(900 * second, OwedEraseSender.retryAfterMs(8))
        assertEquals(900 * second, OwedEraseSender.retryAfterMs(Int.MAX_VALUE))
        assertEquals(15 * second, OwedEraseSender.BUSY_RETRY_MS)
        assertEquals(900 * second, OwedEraseSender.MAX_RETRY_MS)
    }

    @Test
    fun nothingIsSentWhileAWipeRunsAndItIsSentOnceItEnds() {
        assertTrue(note.note(listOf(A)))
        WipeLatch.close()
        val s = sender()
        onWorker { s.sendNow() }
        assertTrue(server.calls.isEmpty())
        assertTrue(logged("erase_owed_wait") >= 1)
        Thread.sleep(150)
        assertTrue("still closed: still nothing", server.calls.isEmpty())
        assertTrue("a wait is not a failure", backoffAsked.isEmpty())

        WipeLatch.open()
        waitFor("sent once the latch opened") { note.read() === OwedErase.Read.Absent }
        assertEquals(listOf(A), server.deleted.toList())
    }

    @Test
    fun anIdIsNotTakenOutWhenAWipeCameDuringItsDelete() {
        assertTrue(note.note(listOf(A, B)))
        // A wipe runs between the DELETE and its answer (it may have noted B again).
        server.onDelete = { id ->
            if (id == B && server.deleted.size == 1) {
                WipeLatch.close()
                WipeLatch.open()
            }
        }
        val s = sender(latchRetryMs = 60_000L)
        onWorker { s.sendNow() }
        assertEquals("the round stops", listOf(B), server.deleted.toList())
        assertEquals(listOf(A, B), ids())

        // The wipe's end sends again ([WipePart.AfterWipe]).
        onWorker { s.sendNow() }
        assertSame(OwedErase.Read.Absent, note.read())
    }

    @Test
    fun aRestoreOrAnUploadUnderAnIdReleasesItUnlessAWipeCameSince() {
        assertTrue(note.note(listOf(A, B)))
        val s = sender()
        onWorker { s.release(A, WipeLatch.generation) }
        assertEquals(listOf(B), ids())
        assertEquals(1, logged("erase_owed_released"))

        val since = WipeLatch.generation
        WipeLatch.close()
        WipeLatch.open()
        onWorker { s.release(B, since) }
        assertEquals("a wipe came since: kept", listOf(B), ids())
        assertEquals(1, logged("erase_owed_release_refused"))

        // Any thread: the engine releases on its own thread, before RUNNING's send.
        s.release(B, WipeLatch.generation)
        assertSame(OwedErase.Read.Absent, note.read())
        s.release(B, WipeLatch.generation)
        assertTrue("a release sends nothing", server.calls.isEmpty())
    }

    @Test
    fun withoutABackupAddressOrWithAnUnreadableNoteNothingIsSent() {
        assertTrue(note.note(listOf(A)))
        val none = sender(server = null)
        assertFalse("no address: owes nothing it could send, so no job is kept", none.owesNow())
        var owes = true
        onWorker { owes = none.sendNow() }
        assertFalse(owes)
        assertEquals(listOf(A), ids())

        val file = File(tmp.root, "nobackup/encrogram-erase.owed")
        file.writeBytes(byteArrayOf(7, 7, 7))
        onWorker { sender().sendNow() }
        assertTrue(server.calls.isEmpty())
        assertEquals("left in place", listOf<Byte>(7, 7, 7), file.readBytes().toList())
    }

    @Test
    fun everyRoundSaysWhetherTheNoteStillOwes() {
        assertTrue(note.note(listOf(A)))
        val rounds = CopyOnWriteArrayList<Boolean>()
        // No retry of its own within the test: only the rounds the test asks for.
        val s = OwedEraseSender(note, server, worker, retryMs = { 60_000L }, afterRound = { rounds.add(it) })
        assertTrue(s.owesNow())

        server.failures[A] = failure(BackupClient.Failure.NETWORK, 0)
        var owes = false
        onWorker { owes = s.sendNow() }
        assertTrue(owes)
        assertEquals(listOf(true), rounds.toList())
        assertTrue(s.owesNow())

        server.failures.clear()
        onWorker { owes = s.sendNow() }
        assertFalse(owes)
        assertEquals(listOf(true, false), rounds.toList())
        assertFalse(s.owesNow())
    }

    @Test
    fun aRoundStoppedByAWipeSaysWhatTheNoteHolds() {
        val rounds = CopyOnWriteArrayList<Boolean>()
        val s = OwedEraseSender(note, server, worker, latchRetryMs = 60_000L, afterRound = { rounds.add(it) })
        WipeLatch.close()
        onWorker { s.sendNow() }
        assertTrue(note.note(listOf(A)))
        onWorker { s.sendNow() }
        assertEquals("a wipe alone keeps no job; a note does", listOf(false, true), rounds.toList())
        assertTrue(server.calls.isEmpty())
    }

    @Test
    fun sendThenAnswersOnceWithWhetherTheNoteStillOwes() {
        assertTrue(note.note(listOf(A)))
        val answers = CopyOnWriteArrayList<Boolean>()
        val s = OwedEraseSender(note, server, worker, retryMs = { 60_000L })

        server.failures[A] = failure(BackupClient.Failure.NETWORK, 0)
        s.sendThen { answers.add(it) }
        waitFor("the first answer") { answers.size == 1 }
        assertEquals("still owes: the job runs again", listOf(true), answers.toList())

        server.failures.clear()
        s.sendThen { answers.add(it) }
        waitFor("the second answer") { answers.size == 2 }
        assertEquals("sent: the job ends", listOf(true, false), answers.toList())

        // A worker that can't take the round: answered at once, owing (the system keeps the job).
        val dead = Executors.newSingleThreadScheduledExecutor()
        dead.shutdown()
        assertTrue(note.note(listOf(B)))
        OwedEraseSender(note, server, dead).sendThen { answers.add(it) }
        assertEquals(listOf(true, false, true), answers.toList())
    }

    @Test
    fun twoSendersOverOneNoteNeitherLoseNorBringBackAnId() {
        assertTrue(note.note(listOf(A, B)))
        val other = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "test-backup-2").apply { isDaemon = true } }
        try {
            // The engine's and the process's sender over the same file, rounds overlapping.
            val first = sender()
            val second = OwedEraseSender(OwedErase.at(File(tmp.root, "nobackup")), server, other, retryMs = { 60_000L })
            val notedMeanwhile = AtomicBoolean(false)
            server.onDelete = { id ->
                Thread.sleep(20)
                // A wipe on another thread notes C while the rounds run (the generation unchanged: a plain add).
                if (id == A && notedMeanwhile.compareAndSet(false, true)) note.note(listOf(C))
            }
            val a = worker.submit(Runnable { first.sendNow() })
            val b = other.submit(Runnable { second.sendNow() })
            a.get(5, TimeUnit.SECONDS)
            b.get(5, TimeUnit.SECONDS)

            assertTrue(notedMeanwhile.get())
            assertTrue("each id was asked to go", server.deleted.containsAll(listOf(A, B)))
            assertFalse("A and B never come back", ids().contains(A) || ids().contains(B))
            assertTrue("C noted meanwhile: deleted, or still owed", server.deleted.contains(C) || ids().contains(C))

            // The next round sends what is left.
            server.onDelete = {}
            onWorker { first.sendNow() }
            assertSame(OwedErase.Read.Absent, note.read())
            assertTrue(server.deleted.contains(C))
        } finally {
            other.shutdownNow()
        }
    }

    private companion object {
        val A = "a".repeat(64)
        val B = "0123456789abcdef".repeat(4)
        val C = "c".repeat(64)
    }
}
