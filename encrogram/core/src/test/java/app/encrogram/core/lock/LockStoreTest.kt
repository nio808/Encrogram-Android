package app.encrogram.core.lock

import app.encrogram.core.wipe.WipeLatch
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.AEADBadTagException

class LockStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val record = LockRecord.empty(Lx.mark()).copy(passcode = Lx.check(Lx.PASS), joinLinks = mapOf(Lx.GROUP to Lx.LINK))

    private fun file() = File(tmp.root, "${LockService.DIR}/${LockService.FILE}")

    private fun store(box: LockTestBox = LockTestBox()) = LockStore(file(), box)

    @After
    fun openLatch() = WipeLatch.open()

    @Test
    fun noFileIsAbsentAndNeverTouchesTheBox() {
        val box = LockTestBox()
        assertSame(LockStore.Load.Absent, store(box).load())
        assertEquals(0, box.opens.get())
        assertFalse(file().parentFile!!.exists())
    }

    @Test
    fun aSavedRecordReadsBackThroughTheBoxAndLeavesNoTempFile() {
        val box = LockTestBox()
        val s = store(box)
        assertTrue(s.save(record))
        assertEquals("went through the box", LockTestBox.MARK, file().readBytes()[0])
        assertEquals(record, (s.load() as LockStore.Load.Loaded).record)
        assertEquals(listOf(LockService.FILE), file().parentFile!!.list()!!.toList())
        assertEquals("LockStore", s.toString())
        assertEquals("LockStore.Load.Loaded", s.load().toString())
    }

    /** Unlike the plan's store, nothing unreadable is ever removed: a removed lock file would read as "no passcode". */
    @Test
    fun aFileThatCantBeReadIsUnreadableAndStaysAsItIs() {
        assertTrue(store().save(record))
        val bytes = file().readBytes()
        for (failure in listOf(IllegalStateException("key_missing"), AEADBadTagException("tag"), RuntimeException("keystore busy"))) {
            val box = LockTestBox().apply { openFailure = failure }
            assertSame(failure.javaClass.simpleName, LockStore.Load.Unreadable, store(box).load())
            assertArrayEquals(bytes, file().readBytes())
        }
    }

    @Test
    fun bytesThatAreNotOursAreUnreadableAndStay() {
        file().parentFile!!.mkdirs()
        for (content in listOf(ByteArray(0), byteArrayOf(1, 2, 3), byteArrayOf(LockTestBox.MARK) + "{}".toByteArray(), byteArrayOf(LockTestBox.MARK))) {
            file().writeBytes(content)
            assertSame(LockStore.Load.Unreadable, store().load())
            assertArrayEquals(content, file().readBytes())
        }
    }

    @Test
    fun aFolderWhereTheFileShouldBeIsUnreadable() {
        file().mkdirs()
        assertSame(LockStore.Load.Unreadable, store().load())
    }

    @Test
    fun aFailedSealKeepsTheOldFile() {
        assertTrue(store().save(record))
        val bytes = file().readBytes()
        val box = LockTestBox().apply { sealFailure = RuntimeException("keystore busy") }
        assertFalse(store(box).save(record.copy(passcode = null)))
        assertArrayEquals(bytes, file().readBytes())
        assertFalse(File(file().parentFile, "${LockService.FILE}.tmp").exists())
    }

    /** Review rk1, finding 4: the counted attempt must survive a power cut, so the rename itself is synced. */
    @Test
    fun theRenameIsSyncedToDiskBeforeASaveSaysYes() {
        val synced = ArrayList<String>()
        val s = LockStore(file(), LockTestBox()) { dir ->
            synced.add("${dir.name} file=${file().isFile} tmp=${File(dir, "${LockService.FILE}.tmp").exists()}")
        }
        assertTrue(s.save(record))
        assertEquals(listOf("${LockService.DIR} file=true tmp=false"), synced)
        WipeLatch.close()
        assertFalse(s.save(record))
        assertEquals("nothing written, nothing synced", 1, synced.size)
    }

    @Test
    fun nothingIsSealedOrWrittenWhileAWipeRuns() {
        val box = LockTestBox()
        WipeLatch.close()
        assertFalse(store(box).save(record))
        assertEquals("no seal, so no Keystore key is made", 0, box.seals.get())
        assertFalse(file().parentFile!!.exists())
        WipeLatch.open()
        assertTrue(store(box).save(record))
    }
}
