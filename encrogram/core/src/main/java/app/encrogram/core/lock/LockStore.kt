package app.encrogram.core.lock

import app.encrogram.core.backup.BackupStore
import app.encrogram.core.wipe.DurableFiles
import app.encrogram.core.wipe.WipeLatch
import java.io.File
import java.io.FileOutputStream

/**
 * The lock record on disk: one sealed file, `noBackupFilesDir/encrogram_lock/lock.bin` in production ([LockService.DIR]),
 * outside the Secured folder and outside Android backup. A small copy of `PlanStore`'s write path (temp file, synced,
 * renamed into place); its read differs on purpose.
 *
 * Reading has three outcomes ([Load]):
 * - [Load.Absent]: no file. No passcode, and the box is never asked.
 * - [Load.Loaded]: the file opened and is exactly a record ([LockRecord.read]).
 * - [Load.Unreadable]: a file is there, but the key or the bytes are not (no key, a Keystore error, not our format, not a
 *   record). The lock is BROKEN, never OFF, and the file is left exactly as it is: unlike the plan's store this one never
 *   removes what it can't read, because a removed lock file would read as "no passcode".
 *
 * Writes go to a temp file, synced to disk, then renamed into place, and the folder is synced after the rename
 * ([syncFolder]) before a save says yes, so a save never leaves the file empty and a counted attempt is still counted
 * after a power cut (review rk1, finding 4: otherwise a reboot could bring back the lower count). No write, and no seal
 * (which may make a Keystore key), while [WipeLatch] is closed. Synchronized.
 */
internal class LockStore(
    private val file: File,
    private val box: BackupStore.Box,
    /** Makes the rename reach the disk ([DurableFiles.syncFolder]); tests watch it. */
    private val syncFolder: (File) -> Unit = DurableFiles::syncFolder,
) {

    sealed class Load {
        object Absent : Load()

        class Loaded(val record: LockRecord) : Load() {
            override fun toString() = "LockStore.Load.Loaded"
        }

        object Unreadable : Load()
    }

    @Synchronized
    fun load(): Load {
        if (!file.exists()) return Load.Absent
        val sealed = try {
            file.readBytes()
        } catch (e: Exception) {
            LockLog.crash(e)
            return Load.Unreadable
        }
        val plain = try {
            box.open(sealed)
        } catch (e: Exception) {
            LockLog.crash(e)
            return Load.Unreadable
        }
        val record = try {
            LockRecord.read(plain)
        } finally {
            plain.fill(0)
        }
        if (record == null) {
            LockLog.w("record_not_ours")
            return Load.Unreadable
        }
        return Load.Loaded(record)
    }

    /** Seals and writes [record]. False when a wipe runs, or it couldn't be sealed or written (the old file, if any, stays). */
    @Synchronized
    fun save(record: LockRecord): Boolean {
        if (refusedByWipe()) return false
        val plain = record.encode()
        val sealed = try {
            box.seal(plain)
        } catch (e: Exception) {
            LockLog.crash(e)
            return false
        } finally {
            plain.fill(0)
        }
        return write(sealed)
    }

    private fun write(data: ByteArray): Boolean {
        val dir = file.parentFile ?: return false
        val tmp = File(dir, file.name + ".tmp")
        return try {
            // Checked again here and before the rename: a wipe may have started while the Keystore sealed.
            if (refusedByWipe()) return false
            if (!dir.isDirectory && !dir.mkdirs()) return false
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.fd.sync()
            }
            when {
                refusedByWipe() -> {
                    tmp.delete()
                    false
                }
                !tmp.renameTo(file) -> {
                    tmp.delete()
                    LockLog.w("rename_failed")
                    false
                }
                else -> {
                    syncFolder(dir)
                    true
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            LockLog.crash(e)
            false
        }
    }

    private fun refusedByWipe(): Boolean {
        if (!WipeLatch.closed) return false
        LockLog.w("save_refused_wiping")
        return true
    }

    override fun toString() = "LockStore"
}
