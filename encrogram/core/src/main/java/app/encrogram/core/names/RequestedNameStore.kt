package app.encrogram.core.names

import app.encrogram.core.api.SecuredNames
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SecuredLog.Ev
import java.io.File

/**
 * The `@name` this phone asked for ([app.encrogram.core.api.SecuredEngine.setRequestedName]): one label in one small file
 * in the engine's no-backup folder (`noBackupFilesDir/encrogram-secured/requested_name`), so "Reset Secured" and "Delete
 * Secured profile" delete it with the folder, and it is never in a backup. Not SharedPreferences: Telegram's manifest
 * lets Android back those up. No copy in memory: the file is the only state, so a reset can't leave a stale one behind.
 *
 * Engine thread only. Writes go to a temp file first and are then renamed, as `RetentionSetting` does (its few lines
 * copied: that one holds a number of days for the media work).
 */
internal class RequestedNameStore(private val file: File) {

    /** The stored label, or null: none, unreadable, or not a label (a damaged file reads as none). */
    fun get(): String? = try {
        if (!file.isFile || file.length() > MAX_FILE_BYTES) null
        else file.readText().trim().takeIf { SecuredNames.label(it, null) == it }
    } catch (e: Exception) {
        SecuredLog.crash(Ev.NAMES, e)
        null
    }

    /** Stores [label] (already a label) or, for null, deletes the file. False when that failed: the old state stays. */
    fun set(label: String?): Boolean {
        if (label == null) {
            return try {
                !file.exists() || file.delete()
            } catch (e: SecurityException) {
                false
            }
        }
        require(SecuredNames.label(label, null) == label) { "not a label" }
        val tmp = File(file.parentFile, file.name + ".tmp")
        return try {
            file.parentFile?.let { if (!it.isDirectory) it.mkdirs() }
            tmp.writeText(label)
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
        /** A label is at most 63 characters. */
        const val MAX_FILE_BYTES = 256L
    }
}
