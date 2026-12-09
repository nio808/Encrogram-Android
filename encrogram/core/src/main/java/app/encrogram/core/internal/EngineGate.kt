package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredResult

/**
 * The one place that answers "may this call run now" (G3). Each engine call states what it [Needs]; [refusal] maps the
 * engine's state to null (go ahead) or the error to answer with. Pure: the engine passes its state and whether its
 * database is open.
 *
 * | Needs          | RUNNING  | NEEDS_PLAN                         | NEEDS_PROFILE, NOT_STARTED, STARTING, FAILED |
 * |----------------|----------|------------------------------------|----------------------------------------------|
 * | [Needs.RELAY]  | go       | NEEDS_PLAN (enter code)            | [ErrorMapper.notRunning]                     |
 * | [Needs.STARTED]| go       | go; "not started" → locked read    | [ErrorMapper.notRunning]                     |
 * | [Needs.LOCAL]  | go       | go                                 | [ErrorMapper.notRunning]                     |
 *
 * With no plan gate (RelayAccess.OPEN) the engine never enters NEEDS_PLAN, so every row reads as before: run when
 * RUNNING with the database open, else [ErrorMapper.notRunning].
 */
internal object EngineGate {

    enum class Needs {
        /** Sends or receives through a relay, or changes what the core holds for one: everything that isn't a read. */
        RELAY,
        /**
         * A read from the phone that some core versions answer only once the chat is started (`/_get chat`, item info,
         * members: simplex-chat 7.0's `withUser`). Let through while locked; the core's own answer decides, and a
         * "chat not started" becomes [ErrorMapper.lockedRead] ([lockedReadAnswer]). Never sends anything to a relay.
         */
        STARTED,
        /** A read the core answers with its database open and the chat stopped (`/_get chats`, `/_ttl`, `/u`). */
        LOCAL,
    }

    /** Null when a call that [needs] this may run in [state]; else the error to answer it with. */
    fun refusal(state: EngineState, storeOpen: Boolean, needs: Needs): SecuredError? = when (state) {
        EngineState.RUNNING -> if (storeOpen) null else ErrorMapper.notRunning(state)
        EngineState.NEEDS_PLAN -> when {
            !storeOpen -> ErrorMapper.needsPlan()
            needs == Needs.RELAY -> ErrorMapper.needsPlan()
            else -> null
        }
        EngineState.NOT_STARTED, EngineState.STARTING, EngineState.NEEDS_PROFILE, EngineState.FAILED ->
            ErrorMapper.notRunning(state)
    }

    /**
     * A [Needs.STARTED] read's answer, with [state] as it is when the answer arrives: while locked, "not running" (the
     * core's `chatNotStarted`, or media stopped by the lock) is [ErrorMapper.lockedRead]; any other answer is unchanged.
     */
    fun <T> lockedReadAnswer(state: EngineState, result: SecuredResult<T>): SecuredResult<T> =
        if (state == EngineState.NEEDS_PLAN && result is SecuredResult.Err && result.error.kind == SecuredError.Kind.ENGINE_NOT_RUNNING) {
            SecuredResult.Err(ErrorMapper.lockedRead())
        } else {
            result
        }
}
