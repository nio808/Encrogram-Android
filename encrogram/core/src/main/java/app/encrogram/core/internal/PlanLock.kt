package app.encrogram.core.internal

import app.encrogram.core.api.EngineState

/**
 * The plan lock as one explicit transition table (G3). The engine asks [onGrantChange] on its own thread whenever the
 * plan's grant may have changed ([app.encrogram.core.api.RelayAccess.setListener]) and does what it answers; [afterOpen]
 * decides where a start goes once the database is open. Pure: no engine, no threads.
 *
 * | state         | grant now | action      | what the engine does                                                       |
 * |---------------|-----------|-------------|----------------------------------------------------------------------------|
 * | NEEDS_PLAN    | present   | [Action.UNLOCK]  | continue the start: NEEDS_PROFILE, or configure servers and RUNNING   |
 * | NEEDS_PLAN    | none      | [Action.NONE]    |                                                                       |
 * | RUNNING       | none      | [Action.LOCK]    | `/_stop` (database stays open), network work ended, NEEDS_PLAN        |
 * | RUNNING       | present   | [Action.REAPPLY] | servers re-applied if the passwords differ; limits are read per call  |
 * | NEEDS_PROFILE | none      | [Action.LOCK]    | NEEDS_PLAN (no chat is running yet)                                   |
 * | NEEDS_PROFILE | present   | [Action.NONE]    |                                                                       |
 * | NOT_STARTED, STARTING, FAILED | any | [Action.NONE] | a start reads the grant itself; a stop or failure stays put  |
 */
internal object PlanLock {

    enum class Action { NONE, UNLOCK, LOCK, REAPPLY }

    fun onGrantChange(state: EngineState, granted: Boolean): Action = when (state) {
        EngineState.NEEDS_PLAN -> if (granted) Action.UNLOCK else Action.NONE
        EngineState.RUNNING -> if (granted) Action.REAPPLY else Action.LOCK
        EngineState.NEEDS_PROFILE -> if (granted) Action.NONE else Action.LOCK
        EngineState.NOT_STARTED, EngineState.STARTING, EngineState.FAILED -> Action.NONE
    }

    /** Where a start goes with the database open and the receiver running. */
    enum class Next {
        /** No grant: the chat list is loaded from the phone, the core is not started, NEEDS_PLAN. */
        LOCKED,
        /** A grant and no profile yet. */
        NEEDS_PROFILE,
        /** A grant and a profile: configure our servers with the plan's passwords and start the chat. */
        RUN,
    }

    fun afterOpen(granted: Boolean, hasProfile: Boolean): Next = when {
        !granted -> Next.LOCKED
        !hasProfile -> Next.NEEDS_PROFILE
        else -> Next.RUN
    }

    /**
     * "Delete Secured profile" step 1 while locked. The core is stopped, so no link can be deleted from or asked about on
     * our relay ([DeleteLinkStep]'s network rows need a started chat and, for `/_server test`, the plan's password).
     * Only the static rows can be settled here, from what the phone holds:
     *
     * | profile | link on phone   | remembered delete | outcome       |
     * |---------|-----------------|-------------------|---------------|
     * | -       | -               | any (or unreadable) | NOT_CONFIRMED |
     * | none    | -               | none              | NONE          |
     * | present | none            | none              | NONE          |
     * | present | present/unreadable | none           | NOT_CONFIRMED |
     *
     * NOT_CONFIRMED stops the delete unless the user chose "Delete anyway" ([SecuredDelete]).
     */
    fun lockedLinkStep(hasProfile: Boolean, link: StoredLink, remembered: PendingLinkDelete.Read): MyLinkRemoval = when {
        remembered !is PendingLinkDelete.Read.None -> MyLinkRemoval.NOT_CONFIRMED
        !hasProfile -> MyLinkRemoval.NONE
        link is StoredLink.None -> MyLinkRemoval.NONE
        else -> MyLinkRemoval.NOT_CONFIRMED
    }
}
