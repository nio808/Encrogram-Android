package app.encrogram.core.wipe

import app.encrogram.core.api.WipeReach
import java.io.File
import java.io.FileOutputStream

/**
 * "A wipe is pending": written and synced before the first key is destroyed, removed only once keys and files are all
 * gone ([WipeMachine]). Found at a start, it makes [app.encrogram.core.api.SecuredWipes.install] finish the wipe before
 * any store opens.
 *
 * It holds a version byte and the wipe's reach, nothing else: never a code, a token, a link or a reason. The reach (review
 * rk6 S1) lets a start that finishes an EVERYTHING wipe note what it owes on our server before any key goes. Any file of
 * that name counts, an empty one too (a write cut by a power loss): a wipe that began is finished. Only a whole EVERYTHING
 * marker reads EVERYTHING ([reach]); the one-byte marker of earlier builds, an empty one or anything else reads THIS_PHONE.
 *
 * The reach only widens until the marker is removed: [write] keeps EVERYTHING over THIS_PHONE, so a THIS_PHONE wipe, a
 * later pass or the start's retry never narrows what the duress code asked for. Each write replaces the file whole (a
 * synced temp file renamed into place, then the folder synced), so a rewrite cut by a power loss leaves the old marker,
 * never an empty one. Every instance shares one lock (the wipe's and the start's are different objects over one file).
 */
internal class WipeMarker(private val file: File) {

    /**
     * Writes the marker with [reach] (EVERYTHING kept if it says so already) and syncs it and its folder. False when it
     * couldn't be written.
     */
    fun write(reach: WipeReach = WipeReach.THIS_PHONE): Boolean = synchronized(LOCK) { writeLocked(reach) }

    fun exists(): Boolean = file.exists()

    /** What the marker says (the class comment); THIS_PHONE when there is none, or it can't be read. */
    fun reach(): WipeReach = synchronized(LOCK) { readLocked() }

    /** True when no marker is left. */
    fun remove(): Boolean = synchronized(LOCK) {
        file.parentFile?.let { File(it, file.name + TMP_SUFFIX).delete() }
        !file.exists() || file.delete() || !file.exists()
    }

    private fun writeLocked(reach: WipeReach): Boolean {
        val wide = if (reach == WipeReach.EVERYTHING || readLocked() == WipeReach.EVERYTHING) EVERYTHING_BYTE else THIS_PHONE_BYTE
        val dir = file.parentFile ?: return false
        val tmp = File(dir, file.name + TMP_SUFFIX)
        return try {
            if (!dir.isDirectory) dir.mkdirs()
            FileOutputStream(tmp).use { out ->
                out.write(byteArrayOf(VERSION, wide))
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                WipeLog.e("marker_rename")
                return false
            }
            // The new name must reach the disk too, or a power cut could lose a synced file.
            DurableFiles.syncFolder(dir)
            true
        } catch (e: Exception) {
            tmp.delete()
            WipeLog.crash(e)
            false
        }
    }

    private fun readLocked(): WipeReach {
        val bytes = try {
            if (!file.isFile) return WipeReach.THIS_PHONE
            file.readBytes()
        } catch (e: Exception) {
            WipeLog.crash(e)
            return WipeReach.THIS_PHONE
        }
        val everything = bytes.size == 2 && bytes[0] == VERSION && bytes[1] == EVERYTHING_BYTE
        return if (everything) WipeReach.EVERYTHING else WipeReach.THIS_PHONE
    }

    companion object {
        /** 2: a version byte and a reach byte. Builds before F9 wrote version 1 alone (read as THIS_PHONE). */
        const val VERSION: Byte = 2

        const val THIS_PHONE_BYTE: Byte = 0
        const val EVERYTHING_BYTE: Byte = 1

        private const val TMP_SUFFIX = ".tmp"

        /** One lock for every instance: the wipe's and the start's are different objects over the same file. */
        private val LOCK = Any()

        /** The marker in [noBackupDir] ([WipeTargets.MARKER_FILE]). */
        fun at(noBackupDir: File): WipeMarker = WipeMarker(File(noBackupDir, WipeTargets.MARKER_FILE))
    }
}
