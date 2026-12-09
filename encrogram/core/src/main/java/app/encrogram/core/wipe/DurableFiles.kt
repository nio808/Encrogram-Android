package app.encrogram.core.wipe

import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/**
 * A file synced to disk can still be lost by a power cut while its folder's entry (the create, or the rename into
 * place) is only in memory. Shared by the two small files whose loss matters: the wipe's marker ([WipeMarker]) and the
 * lock record ([app.encrogram.core.lock.LockStore]), whose counted attempt must survive a cut (review rk1, finding 4).
 */
internal object DurableFiles {

    /** Syncs [dir]'s entries to disk. Best effort: not every file system lets a folder be opened for it. */
    fun syncFolder(dir: File) {
        try {
            FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (e: Exception) {
            // Best effort: the file itself is synced.
        }
    }
}
