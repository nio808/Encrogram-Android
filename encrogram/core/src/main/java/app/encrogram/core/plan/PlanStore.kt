package app.encrogram.core.plan

import app.encrogram.core.backup.BackupStore
import app.encrogram.core.internal.DbKeyStore
import app.encrogram.core.wipe.WipeLatch
import java.io.File
import java.io.FileOutputStream

/**
 * The plan record on disk: one sealed file, `noBackupFilesDir/encrogram_plan/plan.bin` in production ([PlanService.DIR]).
 *
 * It lives outside the Secured folder (`noBackupFilesDir/encrogram-secured`) on purpose: "Reset Secured" and "Delete
 * Secured profile" delete that whole folder, and a plan is the user's purchase, not part of their Secured profile. It is
 * outside Android backup too (`noBackupFilesDir`), so a device token never moves to another phone. Only "Erase Secured on
 * this phone" deletes the folder ([app.encrogram.core.wipe.WipeTargets]).
 *
 * Sealed through a [BackupStore.Box] (production: [PlanKeystoreBox]; tests: a plain box). Reading has six outcomes
 * ([Load]), because "can't read it" is three different things (the D5 lesson of the backup store):
 * - [Load.Lost]: it never will open, or what opens isn't our record (not our format, the Keystore key is gone, a field
 *   that doesn't read exactly: [PlanRecord.read]). The file is removed; the phone has no plan. Never a crash, never FAILED.
 * - [Load.Stale]: everything reads exactly, but the grant inside no longer passes [GrantVerifier] (for example a later
 *   build dropped its key id). The file stays: its code and token are still this phone's place on the code, and
 *   [PlanService] asks the server again with them instead of making the user find the code and take a second place.
 * - [Load.Busy]: the Keystore failed in a way that may pass. The file stays, and nothing is written over it until the
 *   user acts; [PlanService] reads it again later.
 * - [Load.Wiped]: an empty file, what [remove] leaves of a record whose file couldn't be deleted. No plan, and the box
 *   is never asked.
 *
 * Writes go to a temp file, synced to disk, then renamed into place, so a save never leaves the file empty, not even
 * after a power cut. Removing deletes the file, or,
 * when that fails, empties it in place ([remove]), so a later start can't read a removed plan back. Synchronized; the
 * plan thread is the only user.
 */
internal class PlanStore(private val file: File, private val box: BackupStore.Box) {

    sealed class Load {
        object Absent : Load()

        /** An empty file: a plan removed here whose file couldn't be deleted then ([Removal.WIPED]). No plan; it is deleted now when it can be. */
        object Wiped : Load()
        class Found(val record: PlanRecord) : Load() {
            override fun toString() = "PlanStore.Load.Found"
        }

        /** The file's code and token, whose grant no longer verifies. Holds both: never printed. */
        class Stale(val code: String, device: ByteArray) : Load() {
            private val token = device.copyOf()
            val device: ByteArray get() = token.copyOf()
            override fun toString() = "PlanStore.Load.Stale"
        }
        object Lost : Load()
        object Busy : Load()
    }

    /** What [remove] left on disk. */
    enum class Removal {
        /** No file is left. */
        DELETED,

        /** The file couldn't be deleted, so it was emptied in place: [load] reads it as [Load.Wiped] (no plan) and deletes it then. */
        WIPED,

        /** The file could be neither deleted nor emptied: it still holds the record. */
        KEPT,
    }

    /** Reads the record. Touches the Keystore only when a file with something in it is there (a phone with no plan never does). */
    @Synchronized
    fun load(verifier: GrantVerifier): Load {
        if (!file.isFile) return Load.Absent
        val sealed = try {
            file.readBytes()
        } catch (e: Exception) {
            PlanLog.crash(e)
            return Load.Busy
        }
        if (sealed.isEmpty()) {
            removeFile()
            return Load.Wiped
        }
        val plain = try {
            box.open(sealed)
        } catch (e: Exception) {
            PlanLog.crash(e)
            val forGood = e is IllegalArgumentException || e is IllegalStateException || DbKeyStore.readLost(e)
            if (!forGood) return Load.Busy
            removeFile()
            return Load.Lost
        }
        val stored = try {
            PlanRecord.read(plain)
        } finally {
            plain.fill(0)
        }
        if (stored == null) {
            removeFile()
            return Load.Lost
        }
        val record = stored.verify(verifier) ?: return Load.Stale(stored.code, stored.device)
        return Load.Found(record)
    }

    /**
     * Seals and writes [record]. False when it couldn't be sealed or written (the old file, if any, stays), and while
     * "Erase Secured on this phone" runs ([WipeLatch]): then nothing is sealed (no Keystore key is made) or written.
     */
    @Synchronized
    fun save(record: PlanRecord): Boolean {
        if (WipeLatch.closed) {
            PlanLog.w("save_refused_wiping")
            return false
        }
        val plain = record.encode()
        val sealed = try {
            box.seal(plain)
        } catch (e: Exception) {
            PlanLog.crash(e)
            return false
        } finally {
            plain.fill(0)
        }
        return write(sealed)
    }

    /**
     * Takes the record off this phone: deletes the file, or, when that fails, empties it in place, so a later [load]
     * reads no plan instead of the record. Emptying writes into the file itself (no temp file renamed into place), so it
     * needs no more of the folder than the file already has. Never writes anything when the delete works.
     */
    @Synchronized
    fun remove(): Removal = when {
        removeFile() -> Removal.DELETED
        wipe() -> Removal.WIPED
        else -> Removal.KEPT
    }

    private fun removeFile(): Boolean {
        val gone = !file.exists() || file.delete() || !file.exists()
        if (!gone) PlanLog.w("delete_failed")
        return gone
    }

    /** Cuts the file to nothing and syncs it to disk. False when it can't be opened for writing or synced. */
    private fun wipe(): Boolean = try {
        FileOutputStream(file).use { it.fd.sync() }
        PlanLog.w("wiped")
        true
    } catch (e: Exception) {
        PlanLog.crash(e)
        PlanLog.w("wipe_failed")
        false
    }

    private fun write(data: ByteArray): Boolean {
        val dir = file.parentFile ?: return false
        val tmp = File(dir, file.name + ".tmp")
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            // Synced before the rename, as [wipe] syncs: a power cut after an unsynced rename can leave an empty or
            // zero-filled file, which reads as no plan and is deleted, and typing the code again spends a device swap.
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                PlanLog.w("rename_failed")
                false
            } else {
                true
            }
        } catch (e: Exception) {
            tmp.delete()
            PlanLog.crash(e)
            false
        }
    }

    override fun toString() = "PlanStore"
}
