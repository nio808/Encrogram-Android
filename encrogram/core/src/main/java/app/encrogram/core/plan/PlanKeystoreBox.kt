package app.encrogram.core.plan

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.internal.DbKeyStore
import app.encrogram.core.wipe.WipeLatch
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Seals the plan record ([PlanStore]) with AES-256-GCM under its own Android Keystore key, [ALIAS], made without user
 * authentication so the plan works before the phone is unlocked. A small copy of `KeyVault.metaBox` and its key lookup
 * (that box is bound to the backup's alias and folder): `[FORMAT][12-byte IV][ciphertext + tag]`.
 *
 * Neither "Reset Secured" nor "Delete Secured profile" deletes this alias (they delete the database key's and the
 * backup's by name), so a plan survives both, as the file does. "Erase Secured on this phone" destroys it with every
 * other Secured key ([app.encrogram.core.wipe.WipeTargets]).
 *
 * [open] follows [BackupStore.Box]'s rules: IllegalArgumentException for bytes not in this format, IllegalStateException
 * when the Keystore still has no key under [ALIAS] after [DbKeyStore.RETRY_PAUSES_MS] (on Android 8-11 a restarting
 * Keystore daemon also answers "no key" for a moment, so one miss is never taken as gone for good); any other failure
 * is judged by [DbKeyStore.readLost]. Once this box has seen the key ([keySeen]), [seal] looks it up with the same
 * retries before it may make one; a box that never saw a key (a first activation: no file, so [open] was never asked)
 * makes it at once. Synchronized: the plan thread is its only user, the lock is for safety.
 */
internal class PlanKeystoreBox internal constructor(
    /** The key under an alias, or null when the Keystore has none. A seam for tests (the JVM has no Keystore). */
    private val lookUpKey: ((String) -> SecretKey?)?,
    private val pause: (Long) -> Unit,
) : BackupStore.Box {

    constructor() : this(null, Thread::sleep)

    /** The Keystore has handed this box the key at least once, so a later "no key" is a restart's moment, not an absence. */
    private var keySeen = false

    @Synchronized
    override fun seal(plain: ByteArray): ByteArray {
        // "Erase Secured on this phone" runs ([WipeLatch]): no key is looked up or made, so a write that slips past the
        // store's own check can't put back the key the wipe just destroyed.
        if (WipeLatch.closed) throw IllegalStateException(WIPING)
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.ENCRYPT_MODE, aesKey())
        return byteArrayOf(FORMAT) + cipher.iv + cipher.doFinal(plain)
    }

    @Synchronized
    override fun open(sealed: ByteArray): ByteArray {
        if (sealed.size < 1 + GCM_IV_BYTES + GCM_TAG_BYTES || sealed[0] != FORMAT) throw IllegalArgumentException("format")
        val key = existingKey() ?: throw IllegalStateException("key_missing")
        val cipher = Cipher.getInstance(AES_GCM)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BYTES * 8, sealed, 1, GCM_IV_BYTES))
        return cipher.doFinal(sealed, 1 + GCM_IV_BYTES, sealed.size - 1 - GCM_IV_BYTES)
    }

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun lookUp(alias: String): SecretKey? {
        val seam = lookUpKey
        return if (seam != null) seam(alias) else keyStore().getKey(alias, null) as? SecretKey
    }

    /** The key for reading and sealing, or null when the Keystore still has none after the retries (about 3 s). */
    private fun existingKey(): SecretKey? {
        val pauses = DbKeyStore.RETRY_PAUSES_MS
        for (attempt in 0..pauses.size) {
            val key = lookUp(ALIAS)
            if (key != null) {
                keySeen = true
                return key
            }
            if (attempt < pauses.size) pause(pauses[attempt])
        }
        PlanLog.w("key_missing_after_retries")
        return null
    }

    /**
     * The key for sealing. A box that has seen the key retries a miss like [existingKey] before it may make one: a key
     * made on a single miss would replace the one the file on disk is sealed with (the same alias), and that file could
     * never be opened again. A box that never saw one has no such file to protect (a load opens the file first, with the
     * retries), so it makes the key at once and a first activation doesn't wait.
     */
    private fun aesKey(): SecretKey {
        val found = if (keySeen) existingKey() else lookUp(ALIAS)?.also { keySeen = true }
        found?.let { return it }
        if (lookUpKey != null) throw IllegalStateException("no test key")
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey().also { keySeen = true }
    }

    override fun toString() = "PlanKeystoreBox"

    companion object {
        const val ALIAS = "encrogram_secured_plan"
        /** What [seal] throws while a wipe runs. */
        const val WIPING = "wiping"
        private const val FORMAT: Byte = 1
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BYTES = 16
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM = "AES/GCM/NoPadding"
    }
}
