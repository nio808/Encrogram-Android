package app.encrogram.core.internal

import app.encrogram.core.backup.BackupStore
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.backup.KeyVault
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * D10 (a): "stopped for size" ([app.encrogram.core.api.BackupState.tooLarge]) shows what the saved record says, after
 * every attempt, including one whose result couldn't be saved. A manual attempt on the JVM ends at the backup key,
 * which the JVM's Keystore can't read ("keystore").
 */
class BackupStateEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var h: EngineHarness
    private val backupDir get() = File(dir, "encrogram-secured/backup")
    private val store get() = BackupStore(backupDir, PlainBox())

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("nobackup")
        // Backup on, and the last attempt was refused for size.
        File(backupDir, KeyVault.IDS_FILE).apply { parentFile!!.mkdirs() }.writeBytes(byteArrayOf(1) + ByteArray(92))
        assertTrue(store.update { it.copy(error = BackupStore.TOO_LARGE) })
        h = EngineHarness(dir, backup = BackupWiring({ FakeBackupServer() }, { PlainBox() }))
        h.startRunning()
    }

    @After
    fun tearDown() {
        backupDir.setWritable(true)
        h.close()
    }

    private fun backUpNow(): Answer<Unit> {
        val a = Answer<Unit>()
        h.engine.backupNow(a)
        h.waitFor("the attempt's answer") { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    @Test
    fun theSizeStopIsReadFromTheRecord() {
        assertTrue(h.engine.backupState().tooLarge)
    }

    @Test
    fun aLaterFailureThatIsSavedReplacesIt() {
        backUpNow().error()
        assertEquals("keystore", store.meta().error)
        assertFalse(h.engine.backupState().tooLarge)
        assertEquals(ErrorMapper.KEYSTORE, h.engine.backupState().lastError)
    }

    @Test
    fun aLaterFailureThatCannotBeSavedLeavesIt() {
        assertTrue(backupDir.setWritable(false))
        backUpNow().error()
        backupDir.setWritable(true)
        assertEquals("the record still says too large", BackupStore.TOO_LARGE, store.meta().error)
        assertTrue("and so does the screen", h.engine.backupState().tooLarge)
    }
}
