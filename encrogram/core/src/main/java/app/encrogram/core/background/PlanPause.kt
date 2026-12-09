package app.encrogram.core.background

import android.content.Context
import app.encrogram.core.api.EngineState
import app.encrogram.core.api.SecuredEngine
import app.encrogram.core.api.SecuredListener

/**
 * Background receiving while Secured is locked (G3, [EngineState.NEEDS_PLAN]). A locked engine sends and receives
 * nothing, so the foreground service, its notification and its restarts pause; once the engine is up again
 * ([resumes]) the service starts as after a normal start, if background receiving is still on.
 *
 * [serviceWanted] is the one decision: [SecuredService] asks it on every state change and stops itself when it says no;
 * [SecuredBackground.start] doesn't start the service while a pause is waiting ([paused]). The watch is one engine
 * listener, never a timer or a retry loop.
 */
internal object PlanPause {

    /** Whether the foreground service should run in [state]. Every state but NEEDS_PLAN, as before plans existed. */
    fun serviceWanted(state: EngineState): Boolean = state != EngineState.NEEDS_PLAN

    /** States that end a pause: the engine is up again, as after a normal start. */
    fun resumes(state: EngineState): Boolean = state == EngineState.RUNNING || state == EngineState.NEEDS_PROFILE

    @Volatile private var watch: UnlockWatch? = null

    /** A pause is waiting and its engine is still locked: starting the service now would only stop it again. */
    fun paused(): Boolean = watch?.engine?.state() == EngineState.NEEDS_PLAN

    /**
     * Main thread: watches [engine] until it is up again, then starts the service if background receiving is still on.
     * One watch at a time: a second call for the same engine does nothing.
     */
    fun resumeWhenUnlocked(context: Context, engine: SecuredEngine) {
        val app = context.applicationContext
        watchFor(engine) { if (BackgroundState.isEnabled(app)) SecuredBackground.start(app) }
    }

    /** [resumeWhenUnlocked] with its action given (tests). */
    fun watchFor(engine: SecuredEngine, resume: () -> Unit) {
        val old: UnlockWatch?
        val w: UnlockWatch
        synchronized(this) {
            if (watch?.engine === engine) return
            old = watch
            w = UnlockWatch(engine, resume)
            watch = w
        }
        old?.let { it.engine.removeListener(it) }
        engine.addListener(w)
    }

    /** Ends a pause from outside (tests, or an engine replaced). */
    fun cancel() {
        val w = synchronized(this) { watch.also { watch = null } } ?: return
        w.engine.removeListener(w)
    }

    /** Hears the engine's state (on main, the current one first) and resumes once, at the first state that [resumes]. */
    class UnlockWatch(val engine: SecuredEngine, private val resume: () -> Unit) : SecuredListener {
        override fun onStateChanged(state: EngineState) {
            if (!resumes(state)) return
            val mine = synchronized(PlanPause) { (watch === this).also { if (it) watch = null } }
            engine.removeListener(this)
            if (mine) resume()
        }
    }
}
