package app.encrogram.core.internal.media

import app.encrogram.core.api.MediaInput
import app.encrogram.core.api.MediaKind
import app.encrogram.core.api.PreparedMedia
import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.internal.ErrorMapper
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.media.prep.Preparer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.Executor

/**
 * G3: the plan's file cap in [MediaCoordinator.prepare]. The check gets the prepared file's plaintext size; a refusal
 * is the answer and the sealed file is deleted at once, so nothing waits for a send that can't happen.
 */
class MediaPlanCheckTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var data: File
    private lateinit var vault: MediaVault
    private val sizesAsked: MutableList<Long> = Collections.synchronizedList(ArrayList())
    private var sealedFile: File? = null

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        data = tmp.newFolder("encrogram-secured")
    }

    private fun coordinator(planSays: (Long) -> SecuredError?): MediaCoordinator {
        val native = FakeNativeFiles()
        vault = MediaVault(File(data, "files"), File(data, "media"), native)
        val ledger = MediaLedger(File(data, "media_ledger"))
        val host = FakeMediaHost(1_700_000_000_000L)
        val preparer = Preparer {
            val sealed = vault.sealBytes(PLAIN)
            sealedFile = sealed.file
            Prepared(MediaKind.FILE, "report.pdf", "application/pdf", null, null, true, sealed)
        }
        val c = MediaCoordinator(
            host, FakeTransport(), vault, ledger, preparer, DescriptionSamples.ourServers,
            Executor { it.run() }, Executor { it.run() },
            sendCheck = { size -> sizesAsked += size; planSays(size) },
        )
        host.coordinator = c
        return c
    }

    private fun prepare(c: MediaCoordinator): SecuredResult<PreparedMedia> {
        val results: MutableList<SecuredResult<PreparedMedia>> = Collections.synchronizedList(ArrayList())
        c.prepare(MediaInput.Picked("content://picker/plan"), SecuredCallback<PreparedMedia> { results += it })
        return results.single()
    }

    @Test
    fun withinThePlanTheFileIsPreparedAsBefore() {
        val r = prepare(coordinator { null })
        assertTrue(r is SecuredResult.Ok)
        assertEquals(PLAIN.size.toLong(), (r as SecuredResult.Ok).value.sizeBytes)
        assertEquals(listOf(PLAIN.size.toLong()), sizesAsked)
        assertTrue(sealedFile!!.exists())
    }

    @Test
    fun aFileAboveThePlansCapIsRefusedAndItsSealedCopyDeleted() {
        val refusal = ErrorMapper.planFileSize(100)
        val r = prepare(coordinator { size -> if (size > 100) refusal else null })
        assertEquals(refusal, (r as SecuredResult.Err).error)
        assertEquals(listOf(PLAIN.size.toLong()), sizesAsked)
        assertFalse(sealedFile!!.exists())
    }

    private companion object {
        val PLAIN: ByteArray = ByteArray(4096) { (it * 7).toByte() }
    }
}
