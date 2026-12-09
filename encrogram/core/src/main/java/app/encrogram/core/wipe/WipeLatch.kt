package app.encrogram.core.wipe

import java.util.concurrent.atomic.AtomicLong

/**
 * The one latch every Secured store honours while "Erase Secured on this phone" runs
 * ([app.encrogram.core.api.SecuredWipe]): closed before the wipe's marker is written, opened only after the files are
 * gone. While it is closed no store writes a Secured file or makes a Keystore key, so a timer or a retry that fires
 * mid-wipe cannot put back what the wipe just destroyed.
 *
 * The latch alone can't stop work that outlasts the wipe (an upload whose answer comes after the latch opened again), so
 * it also counts wipes ([generation]): a store that noted the generation when its work began drops results that come
 * back under a newer one ([app.encrogram.core.backup.BackupStore]).
 *
 * Process-wide on purpose: the stores are built by different owners (engine, plan, lock) and a wipe must reach all of
 * them without knowing them. Only the wipe machine calls [close] and [open].
 */
internal object WipeLatch {

    @Volatile
    private var isClosed = false

    private val wipes = AtomicLong()

    /** True while a wipe runs. Stores check it right before every write and every key creation. */
    val closed: Boolean get() = isClosed

    /** Moves on at every [close]: work noted under an older one began before a wipe and must not write after it. */
    val generation: Long get() = wipes.get()

    internal fun close() {
        // Before the latch reads closed: whoever later sees it open again also sees the new generation.
        wipes.incrementAndGet()
        isClosed = true
    }

    internal fun open() {
        isClosed = false
    }
}
