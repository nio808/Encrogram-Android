package app.encrogram.core.wipe

import android.content.Context
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.backup.KeyVault
import app.encrogram.core.internal.DbKeyStore
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SecuredReset
import app.encrogram.core.internal.SimplexSecuredEngine
import app.encrogram.core.plan.PlanKeystoreBox
import app.encrogram.core.plan.PlanService
import java.io.File
import java.security.KeyStore

/**
 * The ONE table of what Secured keeps on this phone, and the two steps of a wipe that act on it
 * ([app.encrogram.core.api.SecuredWipe]). A store that adds a folder, a Keystore alias or a preferences file adds it
 * here; `WipeTargetsTest` pins each entry to the constant its store really uses.
 *
 * | What                  | Where                                    | Owner                                   |
 * |-----------------------|------------------------------------------|-----------------------------------------|
 * | folder                | `noBackupFilesDir/encrogram-secured`     | the engine (databases, files, backup)   |
 * | folder                | `noBackupFilesDir/encrogram_plan`        | the plan                                |
 * | folder                | `noBackupFilesDir/encrogram_lock`        | the lock (`lock.bin`)                   |
 * | Keystore alias        | `encrogram_secured_db_wrap`              | the database passphrase ([DbKeyStore])  |
 * | Keystore aliases      | `encrogram_secured_backup_{ids,phrase,meta}` | the 12-word backup ([KeyVault])     |
 * | Keystore alias        | `encrogram_secured_plan`                 | the plan ([PlanKeystoreBox])            |
 * | Keystore alias        | `encrogram_secured_lock`                 | the lock                                |
 * | preferences           | `encrogram_secured_keys`                 | the database passphrase ([DbKeyStore])  |
 * | preferences           | the names the app passes (`encrogram_secured_ui`) | the screens                    |
 *
 * The wipe's own marker ([MARKER_FILE]) sits in `noBackupFilesDir` beside the folders, never inside one, so deleting
 * them never takes it. Nothing here names a Telegram file, folder or preferences name, and a preferences name that
 * doesn't start with [PREFS_PREFIX] is never deleted.
 *
 * Not in the table, on purpose: the note of what an erase with [app.encrogram.core.api.WipeReach.EVERYTHING] still owes
 * on our server ([OWED_FILE], [OwedErase]), beside the marker. No wipe, no start that finishes one
 * ([app.encrogram.core.api.SecuredWipes.finishPending]) and no pass ever deletes it: only the sender takes its ids out
 * ([app.encrogram.core.backup.OwedEraseSender]), once our server answered. [backupIds] reads what it notes and
 * [noteOwed] writes it, before the keys step.
 *
 * The lock's folder goes last, and only once the engine's and the plan's folders went: its key is already gone, so a
 * lock file left behind reads BROKEN and keeps whatever else stayed covered, where a deleted one would read "no
 * passcode" (review rk1). The next start's [app.encrogram.core.api.SecuredWipes.install] deletes it with the rest.
 *
 * Both steps are idempotent, never throw, and say whether everything went. [backupIds] only reads, and never throws;
 * [noteOwed] only adds to the note, and never throws.
 */
internal object WipeTargets {

    /** The lock's folder and alias: the lock's own constants, so the table can't drift from what it writes. */
    const val LOCK_DIR = app.encrogram.core.lock.LockService.DIR
    const val LOCK_ALIAS = app.encrogram.core.lock.LockKeystoreBox.ALIAS

    /** "A wipe is pending" ([WipeMarker]), in `noBackupFilesDir`. */
    const val MARKER_FILE = "encrogram-wipe.pending"

    /** What an erase with EVERYTHING still owes on our server ([OwedErase]), in `noBackupFilesDir`. Never deleted by a wipe. */
    const val OWED_FILE = "encrogram-erase.owed"

    /** Every Secured preferences name starts so; the wall: no other name is ever deleted. */
    const val PREFS_PREFIX = "encrogram_"

    /** Folders under `noBackupFilesDir`, deleted whole without following links ([SecuredReset.deleteTree]); the lock's last. */
    val FOLDERS: List<String> = listOf(SimplexSecuredEngine.DATA_DIR, PlanService.DIR, LOCK_DIR)

    /** Android Keystore aliases: destroyed first, so what a failed delete leaves on disk can't be read. */
    val ALIASES: List<String> = listOf(
        DbKeyStore.KEY_ALIAS, KeyVault.IDS_ALIAS, KeyVault.PHRASE_ALIAS, KeyVault.META_ALIAS, PlanKeystoreBox.ALIAS, LOCK_ALIAS,
    )

    /** The core's own preferences: the wrapped database passphrase. Destroyed with the keys (it is one). */
    val CORE_PREFS: List<String> = listOf(DbKeyStore.PREFS_NAME)

    /** Where the steps act: the Android one in production ([androidDisk]), a temp folder and fakes in tests. */
    interface Disk {
        val noBackupDir: File

        /** Deletes [alias] from the Keystore; true when it isn't there afterwards. May throw. */
        fun deleteAlias(alias: String): Boolean

        /** Empties preferences [name] through its live instance, then deletes its file; true when it was emptied. May throw. */
        fun deletePrefs(name: String): Boolean

        /** Deletes [dir] whole without following links; true when it isn't there afterwards. Tests make one fail. */
        fun deleteTree(dir: File): Boolean = SecuredReset.deleteTree(dir)

        /**
         * The 12-word backup's vault over [dir] ([backupDir]), built for one read of its server ids ([backupIds]): the
         * Android Keystore's in production, a soft key in tests. Built here rather than taken from the engine, which may
         * not exist yet in this process (it is built lazily, and the passcode cover can take the duress code first).
         * [waitForKeys] false: a missing key is looked up once, without [KeyVault]'s retry pauses (about 3 s a key).
         */
        fun backupVault(dir: File, waitForKeys: Boolean): KeyVault
    }

    fun androidDisk(context: Context): Disk = AndroidDisk(context)

    /** The engine's backup folder, `noBackupFilesDir/encrogram-secured/backup`, as the engine builds it. */
    fun backupDir(disk: Disk): File = File(File(disk.noBackupDir, SimplexSecuredEngine.DATA_DIR), SimplexSecuredEngine.BACKUP_DIR)

    /** What [backupIds] read: [ids] oldest first (the current backup's last); [complete] false when a part couldn't be read. */
    class ServerIds(val ids: List<String>, val complete: Boolean) {
        override fun toString() = "ServerIds(${ids.size}, complete=$complete)"
    }

    /**
     * The 12-word backup's server ids this phone holds now, for an erase that reaches our server: every id still queued
     * for deletion ([BackupStore.deleteQueue]), then the current backup's ([KeyVault.loadSecrets]). Read through a vault
     * and a store built for this read over the engine's own folder ([Disk.backupVault], the box the engine uses,
     * [KeyVault.metaBox]), so it needs no engine; nothing is written. The backup key that comes with the id is overwritten
     * at once: only the id leaves. A part the Keystore can't open now (or a key that is gone) makes [ServerIds.complete]
     * false and the rest is still read. Called before the keys step (reading needs the keys): by a wipe while the latch is
     * closed, and by a start that finishes one ([noteOwed]). [waitForKeys]: see [Disk.backupVault].
     */
    fun backupIds(disk: Disk, waitForKeys: Boolean = true): ServerIds {
        val dir = backupDir(disk)
        val vault = disk.backupVault(dir, waitForKeys)
        var complete = true
        val queued: List<String> = try {
            val queue = BackupStore(dir, vault.metaBox()).deleteQueue()
            if (queue.busy) complete = false
            queue.entries.map { it.id }
        } catch (t: Throwable) {
            WipeLog.crash(t)
            complete = false
            emptyList()
        }
        val current: String? = try {
            vault.loadSecrets()?.let { secrets ->
                val id = secrets.id
                secrets.wipe()
                id
            }
        } catch (e: KeyVault.Unavailable) {
            complete = false
            null
        } catch (t: Throwable) {
            WipeLog.crash(t)
            complete = false
            null
        }
        return ServerIds(queued.filter { it != current } + listOfNotNull(current), complete)
    }

    /**
     * The note step of an erase with EVERYTHING, for the wipe ([WipeMachine.Steps.noteOwed]) and for a start that finishes
     * one ([app.encrogram.core.api.SecuredWipes.finishPending]): the ids [backupIds] reads, added to the note
     * ([OwedErase.note]). What can't be read is logged (`wipe_owed_unreadable`) and the rest is still noted. True when
     * everything was read and written. Never throws.
     */
    fun noteOwed(disk: Disk, waitForKeys: Boolean = true): Boolean {
        val read = try {
            backupIds(disk, waitForKeys)
        } catch (t: Throwable) {
            WipeLog.crash(t)
            ServerIds(emptyList(), complete = false)
        }
        if (!read.complete) WipeLog.e("owed_unreadable")
        val written = try {
            OwedErase.at(disk.noBackupDir).note(read.ids)
        } catch (t: Throwable) {
            WipeLog.crash(t)
            false
        }
        if (!written) WipeLog.e("owed_not_written")
        WipeLog.w("owed_noted", read.ids.size)
        return read.complete && written
    }

    /** Every Keystore alias and the core's preferences. */
    fun destroyKeys(context: Context): Boolean = destroyKeys(androidDisk(context))

    /** The folders and the screens' preferences [uiPrefs], then the keys once more. */
    fun deleteFiles(context: Context, uiPrefs: List<String>): Boolean = deleteFiles(androidDisk(context), uiPrefs)

    fun destroyKeys(disk: Disk): Boolean {
        var ok = true
        for (alias in ALIASES) if (!attempt("alias") { disk.deleteAlias(alias) }) ok = false
        for (name in CORE_PREFS) if (!attempt("core_prefs") { disk.deletePrefs(name) }) ok = false
        return ok
    }

    fun deleteFiles(disk: Disk, uiPrefs: List<String>): Boolean {
        // Diagnostics appends every log line (this wipe's too) to `encrogram-secured/diag` and makes its folder again:
        // it stops before the folder goes, and stays off (a first install has it off).
        try {
            SecuredLog.diagStop()
        } catch (t: Throwable) {
            WipeLog.crash(t)
        }
        var folders = true
        for (name in FOLDERS) {
            if (name == LOCK_DIR) continue
            if (!attempt("folder") { disk.deleteTree(File(disk.noBackupDir, name)) }) folders = false
        }
        var ok = folders
        for (name in uiPrefs) {
            if (!name.startsWith(PREFS_PREFIX)) {
                WipeLog.e("prefs_name_refused")
                continue
            }
            if (!attempt("ui_prefs") { disk.deletePrefs(name) }) ok = false
        }
        // Last, and only when the other folders went (see the class).
        if (!folders) {
            WipeLog.e("lock_kept")
            ok = false
        } else if (!attempt("folder") { disk.deleteTree(File(disk.noBackupDir, LOCK_DIR)) }) {
            ok = false
        }
        // Once more: a key made between the keys step and now (a writer that missed the latch) goes too.
        if (!destroyKeys(disk)) ok = false
        return ok
    }

    private inline fun attempt(tag: String, block: () -> Boolean): Boolean {
        val ok = try {
            block()
        } catch (t: Throwable) {
            WipeLog.crash(t)
            false
        }
        if (!ok) WipeLog.e(tag)
        return ok
    }

    private class AndroidDisk(private val context: Context) : Disk {
        override val noBackupDir: File get() = context.noBackupFilesDir

        override fun backupVault(dir: File, waitForKeys: Boolean): KeyVault =
            if (waitForKeys) KeyVault(context, dir) else KeyVault(context, dir, null) { }

        override fun deleteAlias(alias: String): Boolean {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
            return !ks.containsAlias(alias)
        }

        override fun deletePrefs(name: String): Boolean {
            // Emptied through the live instance first: one the app holds in its cache would otherwise write its old
            // values back. Then the file (and the instance) go.
            val cleared = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            context.deleteSharedPreferences(name)
            return cleared
        }
    }

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
}
