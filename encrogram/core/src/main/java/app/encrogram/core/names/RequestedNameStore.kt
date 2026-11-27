package app.encrogram.core.names

import app.encrogram.core.api.SecuredNames
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SecuredLog.Ev
import java.io.File

/**
 * The `@name` this phone asked for ([app.encrogram.core.api.SecuredEngine.setRequestedName]) and whether this phone ever
 * saw its record point at the personal link ([Entry.seenActive]): one small file in the engine's no-backup folder
 * (`noBackupFilesDir/encrogram-secured/requested_name`), so "Reset Secured" and "Delete Secured profile" delete it with
 * the folder, and it is never in a backup. Not SharedPreferences: Telegram's manifest lets Android back those up. No copy
 * in memory: the file is the only state, so a reset can't leave a stale one behind.
 *
 * The file is the label, then `active` on a second line once it was seen active: both change in one rename. A label
 * alone (every file written before the flag existed) is a label not seen active.
 *
 * Engine thread only. Writes go to a temp file first and are then renamed, as `RetentionSetting` does (its few lines
 * copied: that one holds a number of days for the media work).
 */
internal class RequestedNameStore(private val file: File) {

    /** The label asked for; [seenActive]: its record pointed at this phone's link at least once ([NameRules.afterRecord]). */
    data class Entry(val label: String, val seenActive: Boolean) {
        override fun toString() = "RequestedNameStore.Entry(seenActive=$seenActive)"
    }

    /** The stored entry, or null: none, unreadable, or not ours (a damaged file reads as none). */
    fun get(): Entry? = try {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) null else parse(file.readText())
    } catch (e: Exception) {
        SecuredLog.crash(Ev.NAMES, e)
        null
    }

    /**
     * Stores [label] (already a label) as a new request, not seen active, or, for null, deletes the file. False when that
     * failed: the old state stays.
     */
    fun set(label: String?): Boolean {
        if (label == null) return delete()
        require(SecuredNames.label(label, null) == label) { "not a label" }
        return write(label)
    }

    /** Marks [label] seen active, only while it is still the stored label. False when it isn't, or the write failed. */
    fun markSeenActive(label: String): Boolean {
        val entry = get() ?: return false
        if (entry.label != label) return false
        return entry.seenActive || write(label + "\n" + SEEN_ACTIVE)
    }

    /** Forgets [label], only while it is still the stored label. False when it isn't, or the file stays. */
    fun forget(label: String): Boolean = get()?.label == label && delete()

    private fun parse(text: String): Entry? {
        val lines = text.trim().lines().map { it.trim() }
        val label = lines.first().takeIf { SecuredNames.label(it, null) == it } ?: return null
        return when {
            lines.size == 1 -> Entry(label, seenActive = false)
            lines.size == 2 && lines[1] == SEEN_ACTIVE -> Entry(label, seenActive = true)
            else -> null
        }
    }

    private fun delete(): Boolean = try {
        !file.exists() || file.delete()
    } catch (e: SecurityException) {
        false
    }

    private fun write(text: String): Boolean {
        val tmp = File(file.parentFile, file.name + ".tmp")
        return try {
            file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            tmp.writeText(text)
            if (tmp.renameTo(file)) true else {
                tmp.delete()
                SecuredLog.e(Ev.NAMES, "requested_rename")
                false
            }
        } catch (e: Exception) {
            tmp.delete()
            SecuredLog.crash(Ev.NAMES, e)
            false
        }
    }

    override fun toString() = "RequestedNameStore"

    private companion object {
        /** A label is at most 63 characters, plus the flag line. */
        const val MAX_FILE_BYTES = 256L
        const val SEEN_ACTIVE = "active"
    }
}
