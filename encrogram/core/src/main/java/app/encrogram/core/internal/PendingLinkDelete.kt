package app.encrogram.core.internal

import java.io.File

/**
 * "Delete Secured profile" step 1's memory (review of the D batch, 28 Nov 2026; [DeleteLinkStep]): the personal link
 * whose delete was sent but not yet proven gone. `/_delete_address` removes the link from this phone at once, so without
 * this a second Delete would find no link and go on while the relay may still hold it, with the user's name. Every delete
 * is remembered before it is sent and forgotten only once our relay answers that the link is gone.
 *
 * One line in `noBackupFilesDir/encrogram-secured/` (outside Android backup, wiped with the rest by the reset): the link
 * as the link step had it, its short form on our relay when it has one, else as stored (another relay's short link, a
 * full link). Whether it can be asked about is judged against the current config each time it is read, never here. A
 * personal link is public by design, so the file is plain; it is never logged. Thread-safe. Writes go to a temp file and
 * are renamed into place.
 */
internal class PendingLinkDelete(private val file: File) {

    /** The remembered link, or null. A file that can't be read counts as one that can't be checked: [Read.Unreadable]. */
    sealed class Read {
        object None : Read()
        class Link(val link: String) : Read() {
            override fun toString() = "PendingLinkDelete.Link(redacted)"
        }
        object Unreadable : Read()
    }

    @Synchronized
    fun read(): Read = try {
        if (!file.exists()) Read.None
        else file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() && '\n' !in it }?.let { Read.Link(it) } ?: Read.Unreadable
    } catch (e: Exception) {
        SecuredLog.crash(SecuredLog.Ev.RESET, e)
        Read.Unreadable
    }

    /** Remembers [link] (one line) before its delete is sent. False when it couldn't be written: then nothing may be sent. */
    @Synchronized
    fun remember(link: String): Boolean {
        if (link.isBlank() || '\n' in link) return false
        val tmp = File(file.parentFile, file.name + ".tmp")
        return try {
            file.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) return false }
            tmp.writeText(link, Charsets.UTF_8)
            if (tmp.renameTo(file)) true else {
                tmp.delete()
                false
            }
        } catch (e: Exception) {
            tmp.delete()
            SecuredLog.crash(SecuredLog.Ev.RESET, e)
            false
        }
    }

    /** Forgets the link once our relay answered that it is gone. False when the file stays. */
    @Synchronized
    fun forget(): Boolean = !file.exists() || file.delete() || !file.exists()
}
