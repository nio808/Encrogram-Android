package app.encrogram.core.wipe

import app.encrogram.core.backup.BackupStore
import java.io.File
import java.io.FileOutputStream

/**
 * What an erase with [app.encrogram.core.api.WipeReach.EVERYTHING] (the duress code) still owes on our server: the
 * 12-word backup's server ids whose copy must be deleted there (F7, owner 8 December 2026: "erase shall erase everything
 * fully a to z, no way to get it at all"). File `noBackupFilesDir/encrogram-erase.owed` ([WipeTargets.OWED_FILE]),
 * beside the wipe's marker, outside the three Secured folders and in no row of the wipe's table: no wipe, no start that
 * finishes one and no pass ever deletes it.
 *
 * Two owners, one rule each:
 * - the wipe writes it ([note]) on the caller's thread before any key is destroyed ([WipeMachine]); ids are only ever
 *   added, so a wipe joined, run again or finished at a start never narrows what an earlier one owed;
 * - the engine sends it ([app.encrogram.core.backup.OwedEraseSender]) and takes an id out ([drop]) only when our server
 *   answered that its copy is gone, or when the user brought that profile back (a restore, an upload under that id).
 *   Nothing is taken out while a wipe runs or after one came since that work began.
 *
 * Content: one version byte, then each id as 64 lower-case hex characters and a line break; nothing else (no key, no
 * word, no tag: the delete is unconditional). Ids pass [BackupStore.isBackupId], the shape
 * [app.encrogram.core.backup.BackupClient.urlFor] checks before it builds a URL; at most [MAX_IDS], the newest kept.
 *
 * Reading a damaged note keeps the ids that parse. One that can't be parsed at all ([Read.Unreadable]: empty, or another
 * version byte) is left in place and logged, and sends nothing; a later [note] writes its own ids over it (it can't be
 * merged). Writes go to a synced temp file renamed into place, then the folder is synced ([DurableFiles]). The wipe's
 * instance and the engine's are different objects over one file: every read-and-write holds one process-wide lock.
 * Logs fixed words and counts only, never an id.
 */
internal class OwedErase(private val file: File) {

    /** What [read] found. */
    sealed class Read {
        object Absent : Read()

        /** The ids noted, oldest first. [damaged]: some lines didn't parse and were left out. */
        class Ids(val ids: List<String>, val damaged: Boolean) : Read() {
            override fun toString() = "Read.Ids(${ids.size}, damaged=$damaged)"
        }

        object Unreadable : Read()
    }

    /** What [drop] did. */
    enum class Drop {
        /** The id was noted and is not any more (with the last one the file went). */
        DROPPED,

        /** The id wasn't noted, or there is no note: nothing changed. */
        NOT_NOTED,

        /** A wipe runs, or ran since the work began: nothing changed (that wipe may have noted the id again). */
        REFUSED,

        /** The note couldn't be read or written: nothing changed. */
        FAILED,
    }

    fun read(): Read = synchronized(LOCK) { readLocked() }

    /**
     * Adds [ids] (the wipe's step): merged with what an earlier unfinished erase noted, never narrowed, newest last, at
     * most [MAX_IDS]. An id of another shape is refused (and counted in the log). Nothing to add writes nothing. True when
     * the note on disk holds them all. Never refused by [WipeLatch]: it is the wipe's own write.
     */
    fun note(ids: List<String>): Boolean = synchronized(LOCK) { noteLocked(ids) }

    /**
     * Takes [id] out (our server said its copy is gone, or the user brought it back). [since]: [WipeLatch.generation] when
     * that work began; while a wipe runs, or after one came since, nothing changes ([Drop.REFUSED]).
     */
    fun drop(id: String, since: Long): Drop = synchronized(LOCK) { dropLocked(id, since) }

    private fun noteLocked(ids: List<String>): Boolean {
        val refused = ids.count { !BackupStore.isBackupId(it) }
        if (refused > 0) WipeLog.e("owed_id_refused", refused)
        val adding = ids.filter { BackupStore.isBackupId(it) }.distinct()
        if (adding.isEmpty()) return true
        val earlier: List<String> = when (val read = readLocked()) {
            Read.Absent -> emptyList()
            is Read.Ids -> read.ids
            Read.Unreadable -> {
                WipeLog.e("owed_note_replaced")
                emptyList()
            }
        }
        // Newest last, so the cap keeps the latest erase's ids, the current backup's (last of all) above every other.
        val merged = earlier.filter { it !in adding } + adding
        if (merged.size > MAX_IDS) WipeLog.w("owed_capped", merged.size - MAX_IDS)
        val kept = merged.takeLast(MAX_IDS)
        if (kept == earlier) return true
        return write(kept)
    }

    private fun dropLocked(id: String, since: Long): Drop {
        if (WipeLatch.closed || WipeLatch.generation != since) return Drop.REFUSED
        val ids = when (val read = readLocked()) {
            Read.Absent -> return Drop.NOT_NOTED
            Read.Unreadable -> return Drop.FAILED
            is Read.Ids -> read.ids
        }
        if (id !in ids) return Drop.NOT_NOTED
        val left = ids.filter { it != id }
        val done = if (left.isEmpty()) removeFile() else write(left)
        return if (done) Drop.DROPPED else Drop.FAILED
    }

    private fun readLocked(): Read {
        if (!file.isFile) return Read.Absent
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            WipeLog.crash(e)
            return Read.Unreadable
        }
        if (bytes.isEmpty() || bytes[0] != VERSION) {
            WipeLog.e("owed_note_unreadable")
            return Read.Unreadable
        }
        val lines = bytes.copyOfRange(1, bytes.size).toString(Charsets.US_ASCII).split('\n').filter { it.isNotEmpty() }
        val bad = lines.count { !BackupStore.isBackupId(it) }
        if (bad > 0) WipeLog.w("owed_note_damaged", bad)
        val ids = lines.filter { BackupStore.isBackupId(it) }.distinct().takeLast(MAX_IDS)
        return Read.Ids(ids, damaged = bad > 0)
    }

    /** [ids] (non-empty) through a synced temp file renamed into place, then the folder synced. */
    private fun write(ids: List<String>): Boolean {
        val dir = file.parentFile ?: return false
        val tmp = File(dir, file.name + TMP_SUFFIX)
        return try {
            if (!dir.isDirectory && !dir.mkdirs()) return false
            val body = ids.joinToString(separator = "") { it + "\n" }.toByteArray(Charsets.US_ASCII)
            FileOutputStream(tmp).use { out ->
                out.write(byteArrayOf(VERSION))
                out.write(body)
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                tmp.delete()
                WipeLog.e("owed_note_rename")
                return false
            }
            // The rename must reach the disk too, or a power cut could bring the old note back (or none).
            DurableFiles.syncFolder(dir)
            true
        } catch (e: Exception) {
            tmp.delete()
            WipeLog.crash(e)
            false
        }
    }

    /** The last id went: the note goes (a temp file a cut write left with it). True when no note is left. */
    private fun removeFile(): Boolean {
        val dir = file.parentFile
        val gone = !file.exists() || file.delete() || !file.exists()
        if (dir != null) {
            File(dir, file.name + TMP_SUFFIX).delete()
            if (gone) DurableFiles.syncFolder(dir)
        }
        return gone
    }

    companion object {
        const val VERSION: Byte = 1

        /** Ids kept at most: one erase notes the current backup's id and at most [BackupStore.MAX_PENDING_DELETES] more. */
        const val MAX_IDS = 32

        private const val TMP_SUFFIX = ".tmp"

        /** One lock for every instance: the wipe's and the engine's are different objects over the same file. */
        private val LOCK = Any()

        /** The note in [noBackupDir] ([WipeTargets.OWED_FILE]). */
        fun at(noBackupDir: File): OwedErase = OwedErase(File(noBackupDir, WipeTargets.OWED_FILE))
    }
}
