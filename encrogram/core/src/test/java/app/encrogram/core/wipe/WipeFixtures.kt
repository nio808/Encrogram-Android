package app.encrogram.core.wipe

import app.encrogram.core.api.SecuredError
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.backup.KeyVault
import app.encrogram.core.internal.TestContext
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The phone as a wipe sees it ([WipeTargets.Disk]), on the JVM: [noBackupDir] is a temp folder; the Keystore is the set
 * [aliases] (every alias of the table present to begin with) and the preferences files the map [prefs]. [log] keeps every
 * call in order. [aliasFails] / [prefsThrow] / [folderFails]: a Keystore, preferences or folder failure (that folder is
 * left as it is).
 */
internal class FakeDisk(override val noBackupDir: File) : WipeTargets.Disk {
    val aliases: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet(WipeTargets.ALIASES))
    val prefs: MutableMap<String, String> = Collections.synchronizedMap(LinkedHashMap())
    val log = CopyOnWriteArrayList<String>()
    @Volatile var aliasFails: String? = null
    @Volatile var prefsThrow = false
    @Volatile var folderFails: String? = null

    override fun deleteTree(dir: File): Boolean {
        log.add("folder:${dir.name}")
        if (dir.name == folderFails) return false
        return super.deleteTree(dir)
    }

    override fun deleteAlias(alias: String): Boolean {
        log.add("alias:$alias")
        if (alias == aliasFails) return false
        aliases.remove(alias)
        return true
    }

    override fun deletePrefs(name: String): Boolean {
        log.add("prefs:$name")
        if (prefsThrow) throw IOException("prefs")
        prefs.remove(name)
        return true
    }

    /** What a phone with a Secured profile, a plan and a lock keeps: a file in each folder and both preferences files. */
    fun fillLikeAPhone(uiPrefs: List<String> = UI_PREFS) {
        aliases.addAll(WipeTargets.ALIASES)
        for (name in WipeTargets.FOLDERS) write(File(File(noBackupDir, name), "inner/data"))
        for (name in WipeTargets.CORE_PREFS + uiPrefs) prefs[name] = "x"
    }

    /** True when nothing of Secured is left: no folder, no alias, no preferences of the table or of [uiPrefs]. */
    fun empty(uiPrefs: List<String> = UI_PREFS): Boolean =
        WipeTargets.FOLDERS.none { File(noBackupDir, it).exists() } && aliases.isEmpty() &&
            (WipeTargets.CORE_PREFS + uiPrefs).none { it in prefs }

    /** What each [backupVault] call was asked: wait for a missing key or not. */
    val vaultWaits = CopyOnWriteArrayList<Boolean>()

    /** The vault over [dir] with [SOFT_KEY] for each alias still in [aliases] (the JVM has no Keystore), no retry pause. */
    override fun backupVault(dir: File, waitForKeys: Boolean): KeyVault {
        vaultWaits.add(waitForKeys)
        return KeyVault(TestContext(noBackupDir), dir, { alias -> SOFT_KEY.takeIf { alias in aliases } }, { })
    }

    /**
     * What the 12-word backup keeps on this phone, sealed as [KeyVault] seals it: the current backup [id] with its key
     * (`keys.bin`; null: backup off) and the ids [queued] for deletion on the server (`delete_queue.bin`).
     */
    fun storeBackup(id: String?, queued: List<String> = emptyList()) {
        val dir = WipeTargets.backupDir(this).apply { mkdirs() }
        if (id != null) File(dir, KeyVault.IDS_FILE).writeBytes(seal(hexBytes(id) + ByteArray(32) { 7 }))
        if (queued.isNotEmpty()) File(dir, BackupStore.DELETE_FILE).writeBytes(seal(queued.joinToString("\n").toByteArray(Charsets.UTF_8)))
    }

    companion object {
        val UI_PREFS = listOf("encrogram_secured_ui")

        /** The one key of the fake Keystore. */
        val SOFT_KEY: SecretKey = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")

        fun write(f: File, text: String = "x"): File = f.apply { parentFile!!.mkdirs(); writeText(text) }

        /** [KeyVault]'s format: format byte 1, the 12-byte IV, then AES-GCM under [SOFT_KEY]. */
        fun seal(plain: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SOFT_KEY, GCMParameterSpec(128, ByteArray(12).also { SecureRandom().nextBytes(it) }))
            return byteArrayOf(1) + cipher.iv + cipher.doFinal(plain)
        }

        private fun hexBytes(hex: String): ByteArray = ByteArray(hex.length / 2) { i -> hex.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
    }
}

/**
 * A part that records its two calls ([log], shared with the test's other recorders) and answers at once, or holds its
 * quiesce until [release] ([holdQuiesce]), or never answers it ([silent]).
 */
internal open class RecordingPart(
    override val name: String,
    private val log: MutableList<String>,
    private val holdQuiesce: Boolean = false,
    private val silent: Boolean = false,
    private val reopenError: SecuredError? = null,
) : WipePart {
    private val held = java.util.concurrent.CountDownLatch(1)
    val quiesced = java.util.concurrent.CountDownLatch(1)

    fun release() = held.countDown()

    override fun quiesce(done: () -> Unit) {
        log.add("quiesce:$name:latch=${WipeLatch.closed}")
        quiesced.countDown()
        if (silent) return
        if (holdQuiesce) {
            Thread {
                held.await(10, java.util.concurrent.TimeUnit.SECONDS)
                done()
            }.apply { isDaemon = true }.start()
        } else {
            done()
        }
    }

    override fun reopen(done: (SecuredError?) -> Unit) {
        log.add("reopen:$name:latch=${WipeLatch.closed}")
        done(reopenError)
    }
}

/** A [RecordingPart] with something to do once the whole wipe is over (the plan's release). */
internal class AfterPart(name: String, log: MutableList<String>) : RecordingPart(name, log), WipePart.AfterWipe {
    private val shared = log

    override fun afterWipe() {
        shared.add("after:$name")
    }
}
