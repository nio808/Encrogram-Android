package app.encrogram.core.backup

import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.TestContext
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

/**
 * D5: why stored backup secrets can't be read. The JVM has no Android Keystore, so a well-formed file meets a Keystore
 * that fails (a failure that may pass) and a malformed one is gone for good, without any fake.
 */
class KeyVaultTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var vault: KeyVault

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        dir = tmp.newFolder("backup")
        vault = KeyVault(TestContext(tmp.root), dir)
    }

    private fun unavailable(): KeyVault.Unavailable = try {
        vault.loadSecrets()
        fail("expected Unavailable")
        throw AssertionError()
    } catch (e: KeyVault.Unavailable) {
        e
    }

    @Test
    fun nothingStoredIsBackupOff() {
        assertNull(vault.loadSecrets())
    }

    @Test
    fun aKeystoreThatFailsMayPass() {
        File(dir, KeyVault.IDS_FILE).writeBytes(wellFormed())
        val e = unavailable()
        assertFalse("a retry can work", e.forGood)
        assertEquals("keystore_busy", e.reason)
    }

    @Test
    fun aFileNotInOurFormatIsGoneForGood() {
        File(dir, KeyVault.IDS_FILE).writeBytes(wellFormed().also { it[0] = 9 })
        assertTrue(unavailable().forGood)
        File(dir, KeyVault.IDS_FILE).writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(unavailable().forGood)
    }

    // ---- a key the Keystore doesn't find at once (review of the D batch, 28 Nov 2026) ----

    private val softKey = javax.crypto.spec.SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

    /** A vault whose Keystore answers "no key" [misses] times, then has [softKey]; pauses are recorded, not slept. */
    private fun flaky(misses: Int, pauses: MutableList<Long>): KeyVault {
        var left = misses
        return KeyVault(TestContext(tmp.root), dir, { if (left-- > 0) null else softKey }, { pauses.add(it) })
    }

    /** The ids file as the vault writes it, sealed with [softKey]: a 64-hex id and a 32-byte key. */
    private fun sealedIds(): ByteArray {
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, softKey)
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(ByteArray(32) { 0xAB.toByte() } + ByteArray(32) { 7 })
    }

    @Test
    fun aKeyMissingForAMomentIsReadOnARetry() {
        File(dir, KeyVault.IDS_FILE).writeBytes(sealedIds())
        val pauses = ArrayList<Long>()
        val secrets = flaky(misses = 2, pauses = pauses).loadSecrets()!!
        assertEquals("ab".repeat(32), secrets.id)
        assertEquals(listOf(300L, 1_000L), pauses)
    }

    @Test
    fun onlyAKeyStillMissingAfterTheRetriesIsGoneForGood() {
        File(dir, KeyVault.IDS_FILE).writeBytes(sealedIds())
        val pauses = ArrayList<Long>()
        vault = flaky(misses = Int.MAX_VALUE, pauses = pauses)
        val e = unavailable()
        assertTrue(e.forGood)
        assertEquals("key_missing", e.reason)
        assertEquals(listOf(300L, 1_000L, 2_000L), pauses)
    }

    @Test
    fun theBookkeepingBoxRetriesAMissingKeyToo() {
        val pauses = ArrayList<Long>()
        val box = flaky(misses = 1, pauses = pauses).metaBox()
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, softKey)
        val sealed = byteArrayOf(1) + cipher.iv + cipher.doFinal("tag".toByteArray())
        assertEquals("tag", String(box.open(sealed)))
        assertEquals(listOf(300L), pauses)
        try {
            flaky(misses = Int.MAX_VALUE, pauses = ArrayList()).metaBox().open(sealed)
            fail("expected key_missing")
        } catch (e: IllegalStateException) {
            assertEquals("key_missing", e.message)
        }
    }

    /** Format byte, a 12-byte IV and 80 bytes of ciphertext with its tag: the shape the vault writes. */
    private fun wellFormed() = byteArrayOf(1) + ByteArray(12) + ByteArray(80)
}
