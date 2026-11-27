package app.encrogram.core.internal

import app.encrogram.core.api.SecuredError

/**
 * What became of this phone's backup copy on our server when it was to be deleted: the outcome of the engine's one
 * delete (R6.3: HEAD, then DELETE only for this phone's own last upload), shared by "turn off backup" and "Delete
 * Secured profile".
 */
internal enum class ServerCopy {
    /** Nothing to delete (no words on this phone). */
    NONE,
    /** Deleted, or already gone. */
    DELETED,
    /** Another phone's copy, or one this phone can't prove is its own: left for that phone (R6.3). */
    KEPT,
    /** The key that names the copy can never be read on this phone ([app.encrogram.core.backup.KeyVault.Unavailable.forGood]), so it can't be found from here. */
    UNREADABLE,
    /**
     * D5: the key is there, but the Keystore failed in a way that may pass. Nothing was changed: the caller stops, and a
     * retry can work.
     */
    KEY_BUSY,
    /** The server couldn't be reached or refused, and nothing remembers the copy for a later try. */
    FAILED,
    /** The same, but the copy is queued for a later try ("turn off backup" only). */
    FAILED_QUEUED,
    /** This build has no backup server. */
    NOT_CONFIGURED;

    /** What stayed on the server once this phone's words are gone, as the sentence to show; null when nothing did. */
    fun stayed(): SecuredError? = when (this) {
        KEPT -> SecuredError(SecuredError.Kind.NOT_ALLOWED, ErrorMapper.SERVER_COPY_KEPT)
        UNREADABLE -> SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.SERVER_COPY_UNREACHABLE)
        FAILED_QUEUED -> SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.SERVER_COPY_NOT_DELETED)
        NONE, DELETED, FAILED, KEY_BUSY, NOT_CONFIGURED -> null
    }
}

/** What became of the personal link (P14b) when the profile was to be deleted. */
internal enum class MyLinkRemoval {
    /** There was none (or the engine isn't running, so there is no profile to read it from). */
    NONE,
    /**
     * Deleted, and proven gone (D8): our relay answers that it has no such link any more; for a link on a relay we don't
     * run, the core reported its queue deleted.
     */
    DELETED,
    /** Not proven gone: offline, our relay not answering, refused, or no proof in time. Nothing else may be deleted. */
    FAILED,
}

/** Older server copies a past "turn off backup" queued for deletion, when the profile was to be deleted. */
internal enum class OldCopies {
    /** None queued, or all gone (deleted, already gone, or another phone's and left alone). */
    NONE_LEFT,
    /** A delete failed, as the current copy's can (step 3): nothing else may be deleted, and a retry may work. */
    LEFT_FOR_NOW,
    /** Queued, but this build has no backup server to ask: the deletion goes on, and the result says a copy may stay. */
    LEFT_FOR_GOOD,
    /**
     * D5: queued, but the backup's own key failed in a way that may pass, so the current copy (never deleted) can't be told
     * apart from the old ones: none was tried, and a retry can work.
     */
    KEY_BUSY,
}

/**
 * The order of "Delete Secured profile" ([app.encrogram.core.api.SecuredEngine.deleteSecured], product v1, P11), run
 * on the backup thread, where uploads also run, so none can slip in between:
 *
 * 1. the personal link first ([Steps.removeMyLink], review 28 Nov 2026): it carries the user's name and photo on our
 *    relay, and a profile deleted while it stays would leave a door with their name on it that nobody answers. If it
 *    can't be deleted, or our relay doesn't confirm it, stop: nothing else is touched;
 * 2. older copies a past "turn off backup" couldn't delete ([Steps.removeOldCopies], review 28 Nov 2026): the reset
 *    deletes the list that remembers them, so they go now or the deletion stops, like step 3;
 * 3. with backup on, delete this phone's copy on our server first ([Steps.removeServerCopy], the same delete as
 *    "turn off backup" but with nothing queued for later). If that fails, stop: nothing on this phone is touched;
 * 4. turn backup off on this phone ([Steps.turnOffBackup]: words, keys and state, as "turn off backup" does), so an
 *    upload already queued behind this task finds nothing to seal;
 * 5. everything "Reset Secured" does ([Steps.reset]): ends in NEEDS_PROFILE.
 *
 * A server copy this phone can't delete for a reason the network won't fix (another phone's copy, or the key that
 * names it is gone for good) doesn't stop the deletion: the phone is wiped and the result says what stayed
 * ([ServerCopy.stayed], the sentences "turn off backup" uses). A Keystore failure that may pass stops it like a network
 * failure, with its own sentence (D5). Pure: the engine supplies the steps, tests supply their own.
 */
internal class SecuredDelete(private val steps: Steps) {

    interface Steps {
        fun removeMyLink(): MyLinkRemoval
        fun backupOn(): Boolean
        /** Must never queue a later retry: a failure leaves everything as it was. */
        fun removeServerCopy(): ServerCopy
        /** [stayed]: what stayed on the server, for the backup state's last error (null: nothing). */
        fun turnOffBackup(stayed: SecuredError?)
        /** Every queued older copy, tried now ([OldCopies]). */
        fun removeOldCopies(): OldCopies
        /** "Reset Secured"; [done] gets null when it finished, else why not. */
        fun reset(done: (SecuredError?) -> Unit)
    }

    /** [done] runs exactly once: null when the profile is gone and nothing stayed behind, else the error. */
    fun run(done: (SecuredError?) -> Unit) {
        if (steps.removeMyLink() == MyLinkRemoval.FAILED) {
            return done(SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.DELETE_MY_LINK_FAILED))
        }
        val old = steps.removeOldCopies()
        when (old) {
            OldCopies.LEFT_FOR_NOW -> return done(SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.DELETE_SERVER_COPY_FAILED))
            OldCopies.KEY_BUSY -> return done(ErrorMapper.keystoreBusy())
            OldCopies.NONE_LEFT, OldCopies.LEFT_FOR_GOOD -> Unit
        }
        var stayed: SecuredError? =
            if (old == OldCopies.LEFT_FOR_GOOD) SecuredError(SecuredError.Kind.ENGINE, ErrorMapper.OLD_COPY_STAYED) else null
        if (steps.backupOn()) {
            val copy = steps.removeServerCopy()
            when (copy) {
                ServerCopy.FAILED, ServerCopy.FAILED_QUEUED ->
                    return done(SecuredError(SecuredError.Kind.NETWORK, ErrorMapper.DELETE_SERVER_COPY_FAILED))
                ServerCopy.KEY_BUSY -> return done(ErrorMapper.keystoreBusy())
                ServerCopy.NOT_CONFIGURED -> return done(ErrorMapper.notAllowed(ErrorMapper.BACKUP_NOT_CONFIGURED))
                else -> stayed = copy.stayed() ?: stayed
            }
            steps.turnOffBackup(stayed)
        }
        val left = stayed
        steps.reset { error -> done(error ?: left) }
    }
}
