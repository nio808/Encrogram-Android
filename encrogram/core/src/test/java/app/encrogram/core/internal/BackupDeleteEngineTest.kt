package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.SecuredError
import app.encrogram.core.backup.BackupClient
import app.encrogram.core.backup.BackupServer
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.internal.FakeCore.Companion.storeError
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * D9: "Delete Secured profile" through the engine with a fake backup server ([BackupWiring]): older server copies a past
 * "turn off backup" queued go first, and a failed delete stops everything with the queue kept for the next try.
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

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("nobackup")
        h = EngineHarness(dir, backup = BackupWiring({ server }, { box }))
        h.startRunning()
        // No personal link: step 1 has nothing to remove, offline or not.
        h.core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
    }

    @After
    fun tearDown() = h.close()

    private fun deleteProfile(): Answer<Unit> {
        val a = Answer<Unit>()
        h.engine.deleteSecured(a)
        h.waitFor("the delete's answer", 10_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        return a
    }

    @Test
    fun aQueuedOldCopyThatCannotBeDeletedStopsTheDeleteAndStaysQueued() {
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
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        server.head = BackupClient.Probe.Found("\"tag-1\"")

        deleteProfile().value()

        assertEquals(listOf("HEAD", "DELETE"), server.calls)
        assertTrue(store.pendingDeletes().isEmpty())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    @Test
    fun anOldCopyAnotherPhoneUploadedIsLeftAloneAndTheDeleteGoesOn() {
        assertTrue(store.addPendingDelete(OLD_ID, "\"tag-1\""))
        server.head = BackupClient.Probe.Found("\"tag-2\"")

        deleteProfile().value()

        assertEquals("never deleted: R6.3", listOf("HEAD"), server.calls)
        assertTrue(store.pendingDeletes().isEmpty())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
    }

    private companion object {
        val OLD_ID = "ab".repeat(32)
    }
}

/** A backup server that answers HEAD with [head] and DELETE with [deleteFailure] (null: deleted). Records each call. */
internal class FakeBackupServer : BackupServer {
    @Volatile var head: BackupClient.Probe = BackupClient.Probe.Missing
    @Volatile var deleteFailure: BackupClient.HttpFailure? = null
    val calls = CopyOnWriteArrayList<String>()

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
        deleteFailure?.let { throw it }
    }
}

/** A box that seals nothing: the JVM has no Android Keystore. Test files only. */
internal class PlainBox : BackupStore.Box {
    override fun seal(plain: ByteArray): ByteArray = plain.copyOf()
    override fun open(sealed: ByteArray): ByteArray = sealed.copyOf()
}
