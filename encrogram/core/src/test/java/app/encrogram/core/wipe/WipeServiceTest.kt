package app.encrogram.core.wipe

import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredWipes
import app.encrogram.core.api.WipeListener
import app.encrogram.core.api.WipeReach
import app.encrogram.core.api.WipeState
import app.encrogram.core.backup.KeyVault
import app.encrogram.core.internal.Answer
import app.encrogram.core.internal.CountingThread
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.TestContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/**
 * The wipe on a disk ([FakeDisk]): the whole run through [WipeService], and [SecuredWipes.finishPending] after a process
 * that died after each step.
 */
class WipeServiceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var disk: FakeDisk
    private val log: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val wipeThread = CountingThread("test-wipe")
    private val mainThread = CountingThread("test-main")
    private val main = object : MainThread {
        override fun post(task: Runnable) = mainThread.execute(task)
        override fun postDelayed(task: Runnable, delayMs: Long) = mainThread.execute(task)
    }

    private val marker get() = File(dir, WipeTargets.MARKER_FILE)

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("nobackup")
        disk = FakeDisk(dir)
    }

    @After
    fun tearDown() {
        wipeThread.shutdownNow()
        mainThread.shutdownNow()
        WipeLatch.open()
    }

    private fun awaitIdle() {
        val end = System.nanoTime() + 10_000_000_000L
        var quiet = 0
        while (quiet < 3) {
            check(System.nanoTime() < end) { "never went idle" }
            quiet = if (wipeThread.pending.get() == 0 && mainThread.pending.get() == 0) quiet + 1 else 0
            Thread.sleep(2)
        }
    }

    /** Checks the disk as each step leaves it, from inside the part's two calls. */
    private inner class DiskCheckingPart : WipePart {
        override val name = "engine"

        override fun quiesce(done: () -> Unit) {
            log.add("quiesce marker=${marker.isFile} keys=${disk.aliases.size} files=${File(dir, "encrogram-secured").exists()} latch=${WipeLatch.closed}")
            done()
        }

        override fun reopen(done: (SecuredError?) -> Unit) {
            log.add("reopen marker=${marker.exists()} keys=${disk.aliases.size} files=${File(dir, "encrogram-secured").exists()} latch=${WipeLatch.closed}")
            done(null)
        }
    }

    /** The parts are asked for at each step, so a test hands the same one each time. */
    private val part = DiskCheckingPart()

    @Test
    fun aWipeErasesEverythingInOrderAndTellsTheScreensOnMain() {
        disk.fillLikeAPhone()
        val service = WipeService(disk, FakeDisk.UI_PREFS, main, wipeThread, { listOf(part) })
        val heard = CopyOnWriteArrayList<String>()
        service.addListener(object : WipeListener {
            override fun onWipeStarted() {
                heard.add("started@" + Thread.currentThread().name)
            }

            override fun onWipeEnded(error: SecuredError?) {
                heard.add("ended:$error@" + Thread.currentThread().name)
            }
        })
        val answer = Answer<Unit>()
        service.wipe(answer)
        awaitIdle()

        assertEquals(
            listOf(
                "quiesce marker=true keys=0 files=true latch=true",
                "reopen marker=false keys=0 files=false latch=false",
            ),
            log.toList(),
        )
        assertEquals(Unit, answer.value())
        assertEquals(listOf("test-main"), answer.threads.toList())
        assertEquals(listOf("started@test-main", "ended:null@test-main"), heard.toList())
        assertTrue(disk.empty())
        assertFalse(marker.exists())
        assertFalse(service.wiping())
    }

    @Test
    fun aWipeThatCouldNotDeleteEverythingSaysSoAndLeavesTheMarker() {
        disk.fillLikeAPhone()
        disk.aliasFails = WipeTargets.LOCK_ALIAS
        val service = WipeService(disk, FakeDisk.UI_PREFS, main, wipeThread, { listOf(part) })
        val answer = Answer<Unit>()
        service.wipe(answer)
        awaitIdle()
        assertEquals(SecuredError.Kind.STORAGE, answer.error().kind)
        assertTrue("the next start tries again", marker.isFile)
        assertTrue("and until then the screens keep their cover", service.wiping())
        assertTrue("the files went all the same", WipeTargets.FOLDERS.none { File(dir, it).exists() })
        assertTrue(log.last().startsWith("reopen"))
        assertFalse(WipeLatch.closed)

        // That next start: the Keystore works again, and the pending wipe ends.
        disk.aliasFails = null
        assertTrue(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))
        assertFalse(marker.exists())
        assertTrue(disk.empty())
    }

    // ---- a process that died after step N: the next start's install finishes the wipe ----

    /** The disk as a wipe leaves it when the process dies right after [state]. */
    private fun diedAfter(state: WipeMachine.State) {
        disk.fillLikeAPhone()
        assertTrue(WipeMarker.at(dir).write())
        if (state == WipeMachine.State.MARKED) return
        assertTrue(WipeTargets.destroyKeys(disk))
        // Quiesce leaves nothing new on disk but an emptied archive file, written before the files step.
        if (state == WipeMachine.State.QUIET) FakeDisk.write(File(dir, "encrogram-secured/archived_chats"), "")
        if (state == WipeMachine.State.KEYS_GONE || state == WipeMachine.State.QUIET) return
        assertTrue(WipeTargets.deleteFiles(disk, FakeDisk.UI_PREFS))
    }

    @Test
    fun aWipeCutAfterAnyStepIsFinishedAtTheNextStart() {
        val steps = listOf(WipeMachine.State.MARKED, WipeMachine.State.KEYS_GONE, WipeMachine.State.QUIET, WipeMachine.State.FILES_GONE)
        for (state in steps) {
            dir = tmp.newFolder("nobackup-$state")
            disk = FakeDisk(dir)
            diedAfter(state)
            assertTrue(state.name, marker.isFile)

            assertTrue(state.name, SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))

            assertTrue(state.name, disk.empty())
            assertFalse(state.name, marker.exists())
            assertEquals("nothing else in the folder: $state", emptyList<String>(), dir.list()!!.toList())
        }
    }

    @Test
    fun aMarkerLeftEmptyByAPowerCutStillCounts() {
        disk.fillLikeAPhone()
        assertTrue(marker.createNewFile())
        assertTrue(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))
        assertTrue(disk.empty())
        assertFalse(marker.exists())
    }

    @Test
    fun withNoMarkerTheStartTouchesNothing() {
        disk.fillLikeAPhone()
        assertTrue(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))
        assertTrue(disk.log.isEmpty())
        assertTrue(WipeTargets.FOLDERS.all { File(dir, it).isDirectory })
        assertEquals(WipeTargets.ALIASES.toSet(), disk.aliases.toSet())

        // Nothing ever stored at all: still fine.
        val fresh = FakeDisk(tmp.newFolder("fresh"))
        assertTrue(SecuredWipes.finishPending(fresh, FakeDisk.UI_PREFS))
        assertTrue(fresh.log.isEmpty())
    }

    /**
     * The app's main thread at a start: what [SecuredWipes.build] posts waits until [turn] (the bootstrap builds the plan,
     * the lock and the engine in the same turn); after that, posts run on "test-main".
     */
    private inner class TurningMain : MainThread {
        private val held = ArrayList<Runnable>()
        private var turned = false

        override fun post(task: Runnable) {
            synchronized(this) {
                if (!turned) {
                    held.add(task)
                    return
                }
            }
            mainThread.execute(task)
        }

        override fun postDelayed(task: Runnable, delayMs: Long) = post(task)

        fun waiting(): Int = synchronized(this) { held.size }

        fun turn() {
            val due = synchronized(this) {
                turned = true
                ArrayList(held).also { held.clear() }
            }
            for (t in due) mainThread.execute(t)
        }
    }

    /** Review rk1: the start no longer ignores a pending wipe it couldn't finish; rk4: nor leaves it a dead end. */
    @Test
    fun aStartThatCannotFinishThePendingWipeKeepsTheScreensCoveredAndTriesOnceMore() {
        diedAfter(WipeMachine.State.MARKED)
        disk.aliasFails = WipeTargets.LOCK_ALIAS
        val turning = TurningMain()
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, turning, wipeThread) { emptyList() }
        assertEquals("what is left is never shown", WipeState.UNFINISHED, service.state())
        assertTrue(service.wiping())
        assertTrue(marker.isFile)
        assertTrue("the lock folder went after the others: its key is the one left", WipeTargets.FOLDERS.none { File(dir, it).exists() })
        assertEquals("the retry waits for the main thread to turn", 1, turning.waiting())

        // The Keystore still refuses: the retry's passes run and the wipe stays unfinished.
        val triesBefore = disk.log.count { it == "alias:${WipeTargets.LOCK_ALIAS}" }
        turning.turn()
        awaitIdle()
        assertTrue("every pass tried the key", disk.log.count { it == "alias:${WipeTargets.LOCK_ALIAS}" } - triesBefore >= WipeMachine.MAX_PASSES)
        assertEquals(WipeState.UNFINISHED, service.state())
        assertTrue(marker.isFile)
        assertFalse(WipeLatch.closed)

        // "Erase" again once the Keystore answers: everything goes, and the cover lifts.
        disk.aliasFails = null
        val answer = Answer<Unit>()
        service.wipe(answer)
        awaitIdle()
        assertEquals(Unit, answer.value())
        assertEquals(WipeState.IDLE, service.state())
        assertFalse(service.wiping())
        assertFalse(marker.exists())
        assertTrue(disk.empty())
    }

    @Test
    fun aStartThatCannotFinishThePendingWipeEndsItOnceTheMainThreadTurns() {
        diedAfter(WipeMachine.State.MARKED)
        disk.aliasFails = WipeTargets.LOCK_ALIAS
        val parts = CopyOnWriteArrayList<WipePart>()
        val turning = TurningMain()
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, turning, wipeThread) { parts.toList() }
        assertEquals(WipeState.UNFINISHED, service.state())
        val heard = CopyOnWriteArrayList<String>()
        service.addListener(object : WipeListener {
            override fun onWipeStarted() {
                heard.add("started")
            }

            override fun onWipeEnded(error: SecuredError?) {
                heard.add("ended:$error:${service.state()}")
            }
        })

        // The bootstrap, in the same turn: the parts register, and the Keystore answers now.
        parts.add(part)
        disk.aliasFails = null
        turning.turn()
        awaitIdle()

        assertTrue("the part registered after the start is stopped and reopened", log.any { it.startsWith("quiesce") } && log.last().startsWith("reopen"))
        assertEquals(listOf("started", "ended:null:IDLE"), heard.toList())
        assertEquals(WipeState.IDLE, service.state())
        assertFalse(marker.exists())
        assertTrue(disk.empty())
        assertFalse(WipeLatch.closed)
    }

    @Test
    fun aStartWithNothingPendingIsNotWipingAndPostsNothing() {
        disk.fillLikeAPhone()
        val turning = TurningMain()
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, turning, wipeThread) { emptyList() }
        assertEquals(WipeState.IDLE, service.state())
        assertFalse(service.wiping())
        assertEquals(0, turning.waiting())
        assertTrue(disk.log.isEmpty())
    }

    @Test
    fun aPendingWipeThatStillCannotFinishKeepsItsMarker() {
        diedAfter(WipeMachine.State.MARKED)
        disk.aliasFails = WipeTargets.LOCK_ALIAS
        assertFalse(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))
        assertTrue(marker.isFile)
        assertTrue("the rest went", WipeTargets.FOLDERS.none { File(dir, it).exists() })
    }

    @Test
    fun theMarkerHoldsAVersionByteAndTheReachAndNothingElse() {
        assertTrue(WipeMarker.at(dir).write())
        assertEquals(listOf(WipeMarker.VERSION, WipeMarker.THIS_PHONE_BYTE), marker.readBytes().toList())
        assertEquals(WipeReach.THIS_PHONE, WipeMarker.at(dir).reach())
        assertTrue(WipeMarker.at(dir).write())
        assertEquals(2L, marker.length())
        assertTrue(WipeMarker.at(dir).write(WipeReach.EVERYTHING))
        assertEquals(listOf(WipeMarker.VERSION, WipeMarker.EVERYTHING_BYTE), marker.readBytes().toList())
        assertEquals(WipeReach.EVERYTHING, WipeMarker.at(dir).reach())
        assertEquals("written through a temp file, renamed: nothing else left", listOf(WipeTargets.MARKER_FILE), dir.list()!!.toList())
        assertTrue(WipeMarker.at(dir).remove())
        assertTrue("already gone", WipeMarker.at(dir).remove())
        assertFalse(WipeMarker.at(dir).exists())
        assertEquals("none: THIS_PHONE", WipeReach.THIS_PHONE, WipeMarker.at(dir).reach())
    }

    /** rk6 S1: what the duress code asked for is never narrowed by a later write (a THIS_PHONE wipe, a pass, a retry). */
    @Test
    fun theMarkersReachOnlyWidens() {
        assertTrue(WipeMarker.at(dir).write(WipeReach.EVERYTHING))
        assertTrue(WipeMarker.at(dir).write(WipeReach.THIS_PHONE))
        assertEquals(WipeReach.EVERYTHING, WipeMarker.at(dir).reach())
        assertTrue(WipeMarker.at(dir).write())
        assertEquals(listOf(WipeMarker.VERSION, WipeMarker.EVERYTHING_BYTE), marker.readBytes().toList())
    }

    @Test
    fun anOlderOrDamagedMarkerReadsThisPhoneAndStillCounts() {
        val forms = listOf(
            byteArrayOf(1), // builds before F9: one version byte
            byteArrayOf(),
            byteArrayOf(WipeMarker.VERSION),
            byteArrayOf(WipeMarker.VERSION, 7),
            byteArrayOf(WipeMarker.VERSION, WipeMarker.EVERYTHING_BYTE, 0),
            byteArrayOf(3, WipeMarker.EVERYTHING_BYTE),
        )
        for (bytes in forms) {
            marker.writeBytes(bytes)
            assertTrue(WipeMarker.at(dir).exists())
            assertEquals(bytes.toList().toString(), WipeReach.THIS_PHONE, WipeMarker.at(dir).reach())
        }
        // An old marker widened by a join of this build.
        marker.writeBytes(byteArrayOf(1))
        assertTrue(WipeMarker.at(dir).write(WipeReach.EVERYTHING))
        assertEquals(WipeReach.EVERYTHING, WipeMarker.at(dir).reach())
    }

    // ---- EVERYTHING (the duress code): the note of what is owed on our server (F7) ----

    private val owedFile get() = File(dir, WipeTargets.OWED_FILE)

    private fun owedIds(): List<String> = (OwedErase.at(dir).read() as OwedErase.Read.Ids).ids

    @Test
    fun everythingNotesTheBackupsServerIdsBeforeTheKeysAndTheNoteOutlivesTheWipe() {
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT, queued = listOf(OLD_1, CURRENT, OLD_2))
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, main, wipeThread) { listOf(part) }
        val answer = Answer<Unit>()
        service.wipe(WipeReach.EVERYTHING, answer)
        awaitIdle()

        // Read through the keys, so noted before they went; the current backup's last.
        assertEquals(listOf(OLD_1, OLD_2, CURRENT), owedIds())
        assertEquals(
            "a version byte and the ids: nothing else",
            listOf(OwedErase.VERSION) + "$OLD_1\n$OLD_2\n$CURRENT\n".toByteArray(Charsets.US_ASCII).toList(),
            owedFile.readBytes().toList(),
        )
        assertEquals(Unit, answer.value())
        assertTrue("everything else went", disk.empty())
        assertFalse(marker.exists())
        assertEquals("the note alone stays", listOf(WipeTargets.OWED_FILE), dir.list()!!.toList())
        assertFalse(service.wiping())
    }

    @Test
    fun thisPhoneAndNothingStoredWriteNoNote() {
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT, queued = listOf(OLD_1))
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, main, wipeThread) { listOf(part) }
        val forgot = Answer<Unit>()
        service.wipe(forgot)
        awaitIdle()
        assertEquals(Unit, forgot.value())
        assertFalse("THIS_PHONE: the recovery phrase still restores", owedFile.exists())
        assertTrue(disk.empty())

        // Backup off, nothing queued: EVERYTHING has nothing to note.
        val everything = Answer<Unit>()
        service.wipe(WipeReach.EVERYTHING, everything)
        awaitIdle()
        assertEquals(Unit, everything.value())
        assertFalse(owedFile.exists())
    }

    @Test
    fun aRetryAStartOrAThisPhoneWipeNeverNarrowsTheNote() {
        assertTrue(OwedErase.at(dir).note(listOf(EARLIER)))

        // A process died mid-wipe: the start finishes it, and leaves the note alone.
        diedAfter(WipeMachine.State.MARKED)
        assertTrue(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))
        assertEquals(listOf(EARLIER), owedIds())

        // "Forgot passcode" over a new profile with its own backup.
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT)
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, main, wipeThread) { listOf(part) }
        service.wipe(Answer())
        awaitIdle()
        assertEquals(listOf(EARLIER), owedIds())

        // The duress code over a newer one: added, never in place of.
        disk.fillLikeAPhone()
        disk.storeBackup(OLD_1)
        val answer = Answer<Unit>()
        service.wipe(WipeReach.EVERYTHING, answer)
        awaitIdle()
        assertEquals(Unit, answer.value())
        assertEquals(listOf(EARLIER, OLD_1), owedIds())
    }

    @Test
    fun anIdTheKeystoreCannotOpenIsLoggedAndTheRestIsStillNotedAndErased() {
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT, queued = listOf(OLD_1))
        // The current id's key is gone (a screen lock reset): its copy can't be named, the queue still can.
        disk.aliases.remove(KeyVault.IDS_ALIAS)
        val lines = CopyOnWriteArrayList<String>()
        SecuredLog.testSink = { lines.add(it) }
        try {
            val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, main, wipeThread) { listOf(part) }
            val answer = Answer<Unit>()
            service.wipe(WipeReach.EVERYTHING, answer)
            awaitIdle()
            assertEquals("the phone's wipe doesn't fail for it", Unit, answer.value())
        } finally {
            SecuredLog.testSink = null
        }
        assertEquals(listOf(OLD_1), owedIds())
        assertTrue(lines.any { it.contains("wipe_owed_unreadable") })
        assertTrue("never an id in the log", lines.none { it.contains(OLD_1) || it.contains(CURRENT) })
        assertTrue(disk.empty())
    }

    // ---- F9: the start that finds an EVERYTHING marker, the join, and the job's hook ----

    /** rk6 S1: the process died between the marker and the note; the start notes before the keys go. */
    @Test
    fun aStartThatFindsAnEverythingMarkerNotesWhatIsOwedBeforeTheKeysGo() {
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT, queued = listOf(OLD_1))
        assertTrue(WipeMarker.at(dir).write(WipeReach.EVERYTHING))
        assertFalse(owedFile.exists())

        assertTrue(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))

        // Read through the keys, so noted before they went.
        assertEquals(listOf(OLD_1, CURRENT), owedIds())
        assertEquals("on the main thread: no wait for a missing key", listOf(false), disk.vaultWaits.toList())
        assertTrue(disk.empty())
        assertFalse(marker.exists())
        assertEquals("the note alone stays", listOf(WipeTargets.OWED_FILE), dir.list()!!.toList())
    }

    @Test
    fun aStartThatFindsAThisPhoneOrAnOldMarkerWritesNoNote() {
        for (bytes in listOf(byteArrayOf(WipeMarker.VERSION, WipeMarker.THIS_PHONE_BYTE), byteArrayOf(1))) {
            dir = tmp.newFolder()
            disk = FakeDisk(dir)
            disk.fillLikeAPhone()
            disk.storeBackup(CURRENT)
            marker.writeBytes(bytes)
            assertTrue(SecuredWipes.finishPending(disk, FakeDisk.UI_PREFS))
            assertFalse("the recovery phrase still restores", owedFile.exists())
            assertTrue("nothing read", disk.vaultWaits.isEmpty())
            assertTrue(disk.empty())
        }
    }

    /** The duress code during an "Erase" from Settings, before that wipe's keys went: the marker says EVERYTHING first. */
    @Test
    fun anEverythingThatJoinsWidensTheMarkerAndNotesBeforeTheKeysGo() {
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT)
        val gate = CountDownLatch(1)
        // The wipe's thread is held, so the first wipe stands at MARKED when the duress code joins.
        wipeThread.execute { gate.await() }
        val service = SecuredWipes.build(disk, FakeDisk.UI_PREFS, main, wipeThread) { listOf(part) }
        val erase = Answer<Unit>()
        service.wipe(erase)
        assertEquals(WipeReach.THIS_PHONE, WipeMarker.at(dir).reach())
        assertFalse(owedFile.exists())

        val duress = Answer<Unit>()
        service.wipe(WipeReach.EVERYTHING, duress)
        assertEquals("a death now still notes at the next start", WipeReach.EVERYTHING, WipeMarker.at(dir).reach())
        assertEquals(listOf(CURRENT), owedIds())

        gate.countDown()
        awaitIdle()
        assertEquals(Unit, erase.value())
        assertEquals(Unit, duress.value())
        assertTrue(disk.empty())
        assertFalse(marker.exists())
        assertEquals(listOf(CURRENT), owedIds())
    }

    /** B1: the job is scheduled on the duress caller's thread once the note is written; a hook that throws stops nothing. */
    @Test
    fun theNoteHookRunsOnTheCallersThreadAfterTheNoteAndNeverStopsTheWipe() {
        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT)
        val calls = CopyOnWriteArrayList<String>()
        val service = SecuredWipes.build(
            disk, FakeDisk.UI_PREFS, main, wipeThread,
            owedNoted = {
                calls.add("${Thread.currentThread().name} noted=${owedFile.exists()} keys=${disk.aliases.size}")
                throw IllegalStateException("scheduler")
            },
        ) { listOf(part) }

        val forgot = Answer<Unit>()
        service.wipe(forgot)
        awaitIdle()
        assertEquals(Unit, forgot.value())
        assertTrue("THIS_PHONE: no note, no job", calls.isEmpty())

        disk.fillLikeAPhone()
        disk.storeBackup(CURRENT)
        val duress = Answer<Unit>()
        service.wipe(WipeReach.EVERYTHING, duress)
        assertEquals(
            "before wipe returned, after the note, before any key went",
            listOf("${Thread.currentThread().name} noted=true keys=${WipeTargets.ALIASES.size}"), calls.toList(),
        )
        awaitIdle()
        assertEquals(Unit, duress.value())
        assertTrue(disk.empty())
        assertEquals(listOf(CURRENT), owedIds())
    }

    @Test
    fun installRefusesAPreferencesNameThatIsNotSecureds() {
        try {
            SecuredWipes.install(TestContext(dir), listOf("telegram_prefs"))
            fail("installed with a Telegram name")
        } catch (e: IllegalArgumentException) {
            // The wall: a wipe never deletes another preferences file.
        }
        assertNull(SecuredWipes.current())
    }

    private companion object {
        val CURRENT = "c".repeat(64)
        val OLD_1 = "a1".repeat(32)
        val OLD_2 = "b2".repeat(32)
        val EARLIER = "e0".repeat(32)
    }
}
