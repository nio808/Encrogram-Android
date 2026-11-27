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

    /** Format byte, a 12-byte IV and 80 bytes of ciphertext with its tag: the shape the vault writes. */
    private fun wellFormed() = byteArrayOf(1) + ByteArray(12) + ByteArray(80)
}
