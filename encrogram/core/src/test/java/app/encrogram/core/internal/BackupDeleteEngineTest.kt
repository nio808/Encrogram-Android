package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.SecuredError
import app.encrogram.core.backup.BackupClient
import app.encrogram.core.backup.BackupServer
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.backup.KeyVault
import app.encrogram.core.internal.FakeCore.Companion.storeError
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Delete Secured profile" and "turn off backup" through the engine with a fake backup server ([BackupWiring]).
 * D9: older server copies a past "turn off backup" queued go first, and a failed delete stops everything with the
 * queue kept for the next try. D5: a backup key the Keystore can't read just now stops both with nothing changed; one
 * that is gone for good doesn't.
 */
class BackupDeleteEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var h: EngineHarness
    private val server = FakeBackupServer()
    private val box = PlainBox()

    /** The engine's backup folder, read through a second store on the same files and box. */
    private val store get() = BackupStore(File(dir, "encrogram-secured/backup"), box)

    private val keysFile get() = File(dir, "encrogram-secured/backup/" + KeyVault.IDS_FILE)

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("nobackup")
    }

    @After
    fun tearDown() {
        if (::h.isInitialized) h.close()
    }

    /** Starts the engine; [keys]: backup is on with these stored id+key bytes (the JVM's Keystore can't open them). */
    private fun start(keys: ByteArray? = null) {
        if (keys != null) keysFile.apply { parentFile!!.mkdirs() }.writeBytes(keys)
        h = EngineHarness(dir, backup = BackupWiring({ server }, { box }))
        h.startRunning()
        // No personal link: step 1 has nothing to remove, offline or not.
        h.core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        // The start's own retry of queued deletes runs on the backup thread first: wait for it (wrong words answer there).
        val drained = Answer<app.encrogram.core.api.BackupInfo>()
        h.engine.findBackup(listOf("x"), drained)
        h.waitFor("the backup thread") { drained.results.isNotEmpty() }
    }

    private fun deleteProfile(linkMayStay: Boolean = false): Answer<Unit> {
        val a = Answer<Unit>()
        h.engine.deleteSecured(linkMayStay, a)
        h.waitFor("the delete's answer", 10_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    @Test
    fun aQueuedOldCopyThatCannotBeDeletedStopsTheDeleteAndStaysQueued() {
        start()
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        server.head = BackupClient.Probe.Found("\"tag-1\"")
        server.deleteFailure = BackupClient.HttpFailure(BackupClient.Failure.NETWORK, 0)

        val error = deleteProfile().error()

        assertEquals(SecuredError.Kind.NETWORK, error.kind)
        assertEquals(ErrorMapper.DELETE_SERVER_COPY_FAILED, error.message)
        assertEquals(listOf("HEAD", "DELETE"), server.calls)
        assertEquals("kept for the next try", listOf(OLD_ID), store.pendingDeletes())
        assertEquals("nothing on this phone was deleted", EngineState.RUNNING, h.engine.state())
        assertTrue(h.core.sent(Commands.STOP_CHAT).isEmpty())
    }

    @Test
    fun aQueuedOldCopyThatIsDeletedLetsTheDeleteFinish() {
        start()
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        server.head = BackupClient.Probe.Found("\"tag-1\"")

        deleteProfile().value()

        assertEquals(listOf("HEAD", "DELETE"), server.calls)
        assertTrue(store.pendingDeletes().isEmpty())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    @Test
    fun anOldCopyAnotherPhoneUploadedIsLeftAloneAndTheDeleteGoesOn() {
        start()
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        server.head = BackupClient.Probe.Found("\"tag-2\"")

        deleteProfile().value()

        assertEquals("never deleted: R6.3", listOf("HEAD"), server.calls)
        assertTrue(store.pendingDeletes().isEmpty())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    // ---- D5: the backup key ----

    @Test
    fun aBackupKeyTheKeystoreCannotReadJustNowStopsTheDeleteWithNothingChanged() {
        start(keys = WELL_FORMED)
        assertTrue(h.engine.backupState().enabled)

        val error = deleteProfile().error()

        assertEquals(ErrorMapper.keystoreBusy(), error)
        assertTrue("the server was never asked", server.calls.isEmpty())
        assertTrue("backup still on", keysFile.isFile)
        assertEquals(EngineState.RUNNING, h.engine.state())
        assertTrue(h.core.sent(Commands.STOP_CHAT).isEmpty())
    }

    @Test
    fun aBackupKeyGoneForGoodLetsTheDeleteFinishAndSaysACopyMayStay() {
        start(keys = byteArrayOf(9, 9, 9))

        val error = deleteProfile().error()

        assertEquals(ErrorMapper.SERVER_COPY_UNREACHABLE, error.message)
        assertTrue(server.calls.isEmpty())
        assertFalse(keysFile.exists())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    @Test
    fun deleteAnywayWithACopyAndALinkThatStayedSaysBoth() {
        start(keys = byteArrayOf(9, 9, 9))
        // A personal link, and no network to prove it gone: the user chose "Delete anyway".
        h.core.exact("/_show_address 1", MyLinkSamples.shown())
        h.engine.onNetworkReport(NetInfo.NONE)
        h.awaitIdle()

        val error = deleteProfile(linkMayStay = true).error()

        assertEquals(ErrorMapper.SERVER_COPY_UNREACHABLE + " " + ErrorMapper.MY_LINK_ALSO_STAYED, error.message)
        assertEquals(SecuredError.Kind.ENGINE, error.kind)
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
        assertTrue(h.core.sent("/_delete_address").isEmpty())
    }

    @Test
    fun aQueuedOldCopyIsNotTriedWhileTheCurrentKeyCannotBeRead() {
        start(keys = WELL_FORMED)
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        server.head = BackupClient.Probe.Found("\"tag-1\"")

        assertEquals(ErrorMapper.keystoreBusy(), deleteProfile().error())
        assertTrue("the current copy can't be told apart: none is touched", server.calls.isEmpty())
        assertEquals(listOf(OLD_ID), store.pendingDeletes())
    }

    @Test
    fun aDeleteQueueTheKeystoreCannotOpenJustNowStopsTheDelete() {
        // D5: an unreadable queue is not an empty one; Delete going on would forget the old copies it holds.
        start()
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        box.openFailure = java.security.ProviderException("keystore")

        assertEquals(ErrorMapper.keystoreBusy(), deleteProfile().error())
        assertTrue(server.calls.isEmpty())
        assertEquals(EngineState.RUNNING, h.engine.state())
        box.openFailure = null
        assertEquals("still queued", listOf(OLD_ID), store.pendingDeletes())
    }

    @Test
    fun turningBackupOffWithAKeyTheKeystoreCannotReadJustNowChangesNothing() {
        start(keys = WELL_FORMED)
        val a = Answer<Unit>()
        h.engine.disableBackup(a)
        h.waitFor("the answer") { a.results.isNotEmpty() }

        assertEquals(ErrorMapper.keystoreBusy(), a.error())
        assertTrue(keysFile.isFile)
        assertTrue(h.engine.backupState().enabled)
        assertTrue(store.pendingDeletes().isEmpty())
    }

    @Test
    fun turningBackupOffWithAKeyGoneForGoodGoesOnAndSaysACopyMayStay() {
        start(keys = byteArrayOf(9, 9, 9))
        val a = Answer<Unit>()
        h.engine.disableBackup(a)
        h.waitFor("the answer") { a.results.isNotEmpty() }

        assertEquals(ErrorMapper.SERVER_COPY_UNREACHABLE, a.error().message)
        assertFalse(keysFile.exists())
        assertFalse(h.engine.backupState().enabled)
    }

    private companion object {
        val OLD_ID = "ab".repeat(32)

        /** The shape the vault writes: format byte, 12-byte IV, ciphertext with its tag. */
        val WELL_FORMED = byteArrayOf(1) + ByteArray(12) + ByteArray(80)
    }
}

/** A backup server that answers HEAD with [head] and DELETE with [deleteFailure] (null: deleted). Records each call. */
internal class FakeBackupServer : BackupServer {
    @Volatile var head: BackupClient.Probe = BackupClient.Probe.Missing
    @Volatile var deleteFailure: BackupClient.HttpFailure? = null
    val calls = CopyOnWriteArrayList<String>()
    /** The id of each DELETE, in order (asserted against, never printed). */
    val deletedIds = CopyOnWriteArrayList<String>()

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
        return head
    }

    override fun delete(id: String) {
        calls.add("DELETE")
        deletedIds.add(id)
        deleteFailure?.let { throw it }
    }
}

/** A box that seals nothing: the JVM has no Android Keystore. Test files only. [openFailure]: what open throws, when set. */
internal class PlainBox : BackupStore.Box {
    @Volatile var openFailure: Exception? = null
    override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
    override fun open(sealed: ByteArray): ByteArray {
        openFailure?.let { throw it }
        return sealed.copyOf()
    }
}
