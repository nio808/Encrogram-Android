package app.encrogram.core.wipe

import app.encrogram.core.internal.SecuredLog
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
import java.util.concurrent.CopyOnWriteArrayList

/** The note of what an erase with EVERYTHING still owes on our server (F7): its format, merge, cap and drop rules. */
class OwedEraseTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var note: OwedErase
    private val file get() = File(dir, WipeTargets.OWED_FILE)
    private val lines = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { lines.add(it) }
        dir = tmp.newFolder("nobackup")
        note = OwedErase.at(dir)
    }

    @After
    fun tearDown() {
        SecuredLog.testSink = null
        WipeLatch.open()
    }

    private fun ids(): List<String> = (note.read() as OwedErase.Read.Ids).ids

    @Test
    fun aNoteIsAVersionByteAndTheIdsNothingElseBesideTheMarker() {
        assertSame(OwedErase.Read.Absent, note.read())
        assertTrue(note.note(listOf(A, B)))
        assertEquals(File(dir, "encrogram-erase.owed"), file)
        assertEquals(listOf(OwedErase.VERSION) + "$A\n$B\n".toByteArray(Charsets.US_ASCII).toList(), file.readBytes().toList())
        assertEquals(listOf(A, B), ids())
        assertFalse("no temp file left", File(dir, file.name + ".tmp").exists())
        assertEquals(listOf(file.name), dir.list()!!.toList())
        assertTrue("never an id in the log", lines.none { it.contains(A) || it.contains(B) })
    }

    @Test
    fun aNoteIsMergedNeverNarrowedNewestLast() {
        assertTrue(note.note(listOf(A, B)))
        assertTrue(note.note(listOf(C, A)))
        assertEquals("A noted again moves to the end", listOf(B, C, A), ids())
        assertTrue("the same rule for any id noted again", note.note(listOf(B)))
        assertEquals(listOf(C, A, B), ids())
        assertTrue("already the newest: nothing changes", note.note(listOf(B)))
        assertEquals(listOf(C, A, B), ids())
        assertTrue("nothing at all: nothing written", note.note(emptyList()))
        assertEquals(listOf(C, A, B), ids())
        // Another instance over the same file (the wipe's and the engine's) sees the same note.
        assertEquals(listOf(C, A, B), (OwedErase.at(dir).read() as OwedErase.Read.Ids).ids)
    }

    @Test
    fun atMost32IdsAreKeptTheNewest() {
        val many = (0 until 40).map { "%064x".format(it) }
        assertTrue(note.note(many.take(20)))
        assertTrue(note.note(many.drop(20)))
        assertEquals(OwedErase.MAX_IDS, ids().size)
        assertEquals(many.takeLast(OwedErase.MAX_IDS), ids())
    }

    @Test
    fun anIdOfAnotherShapeIsRefusedTheOthersNoted() {
        assertTrue(note.note(listOf(A, "A".repeat(64), "abc", "$B\n$C", "g".repeat(64), B)))
        assertEquals(listOf(A, B), ids())
        assertTrue(lines.any { it.contains("wipe_owed_id_refused") })
    }

    @Test
    fun aDamagedNoteYieldsTheIdsThatParse() {
        file.writeBytes(byteArrayOf(OwedErase.VERSION) + "$A\nnot an id\n${B.take(40)}\n$C\n".toByteArray(Charsets.US_ASCII))
        val read = note.read() as OwedErase.Read.Ids
        assertEquals(listOf(A, C), read.ids)
        assertTrue(read.damaged)
        assertTrue(lines.any { it.contains("wipe_owed_note_damaged") })
        // A later note keeps them and writes a clean file.
        assertTrue(note.note(listOf(B)))
        assertEquals(listOf(A, C, B), ids())
        assertFalse((note.read() as OwedErase.Read.Ids).damaged)
    }

    @Test
    fun aNoteThatCannotBeParsedIsLeftInPlaceAndLogged() {
        for (bytes in listOf(ByteArray(0), byteArrayOf(9) + "$A\n".toByteArray(Charsets.US_ASCII))) {
            lines.clear()
            file.writeBytes(bytes)
            assertSame(OwedErase.Read.Unreadable, note.read())
            assertEquals("left in place", bytes.toList(), file.readBytes().toList())
            assertTrue(lines.any { it.contains("wipe_owed_note_unreadable") })
            assertSame("nothing taken out of it", OwedErase.Drop.FAILED, note.drop(A, WipeLatch.generation))
            assertEquals(bytes.toList(), file.readBytes().toList())
        }
        // An erase that must note something writes its own ids over it (it can't be merged), and says so.
        assertTrue(note.note(listOf(B)))
        assertEquals(listOf(B), ids())
        assertTrue(lines.any { it.contains("wipe_owed_note_replaced") })
    }

    @Test
    fun anIdIsTakenOutOnlyWhileNoWipeRunsOrRanSinceTheWorkBegan() {
        assertTrue(note.note(listOf(A, B)))
        val since = WipeLatch.generation

        WipeLatch.close()
        assertSame("a wipe runs", OwedErase.Drop.REFUSED, note.drop(A, since))
        WipeLatch.open()
        assertSame("a wipe came since", OwedErase.Drop.REFUSED, note.drop(A, since))
        assertEquals(listOf(A, B), ids())

        val now = WipeLatch.generation
        assertSame(OwedErase.Drop.DROPPED, note.drop(A, now))
        assertEquals(listOf(B), ids())
        assertSame(OwedErase.Drop.NOT_NOTED, note.drop(A, now))
        assertSame(OwedErase.Drop.DROPPED, note.drop(B, now))
        assertFalse("the last one out: the file goes", file.exists())
        assertSame(OwedErase.Read.Absent, note.read())
        assertSame(OwedErase.Drop.NOT_NOTED, note.drop(B, now))
    }

    @Test
    fun theWipeNotesEvenWhileItsLatchIsClosed() {
        WipeLatch.close()
        assertTrue("the wipe's own write", note.note(listOf(A)))
        assertEquals(listOf(A), ids())
    }

    private companion object {
        val A = "a".repeat(64)
        val B = "0123456789abcdef".repeat(4)
        val C = "c".repeat(64)
    }
}
