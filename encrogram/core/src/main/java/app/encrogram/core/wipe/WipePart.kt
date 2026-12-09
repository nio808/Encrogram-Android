package app.encrogram.core.wipe

import app.encrogram.core.api.SecuredError

/**
 * One owner of Secured state (the engine, the plan, the lock) taking part in a wipe
 * ([app.encrogram.core.api.SecuredWipe]). A part never deletes its own files or keys here: the wipe machine does that
 * for everyone from its one table of what is on disk. A part only gets out of the way and comes back empty.
 *
 * Both calls may arrive on any thread, are safe to repeat, and never throw.
 */
internal interface WipePart {

    /** For logs only ("engine", "plan", "lock"). */
    val name: String

    /**
     * Stop everything that reads or writes this part's files, close them, and drop what is held in memory (the keys are
     * already destroyed when this is called). Call [done] exactly once, from any thread, when nothing of this part
     * touches the disk any more.
     */
    fun quiesce(done: () -> Unit)

    /**
     * The files and keys are gone and the latch is open: come back as after a first install. [done] gets null, or why
     * the part could not reopen.
     */
    fun reopen(done: (SecuredError?) -> Unit)

    /**
     * A part that has one thing left to do once the whole wipe is over (the plan frees this phone's place on our
     * activation server from values it kept in memory in [quiesce]). Called last, once, best effort.
     */
    interface AfterWipe {
        fun afterWipe()
    }
}
