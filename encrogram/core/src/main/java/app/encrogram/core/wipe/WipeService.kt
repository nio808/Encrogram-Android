package app.encrogram.core.wipe

import app.encrogram.core.api.SecuredCallback
import app.encrogram.core.api.SecuredError
import app.encrogram.core.api.SecuredResult
import app.encrogram.core.api.SecuredWipe
import app.encrogram.core.api.WipeListener
import app.encrogram.core.api.WipeReach
import app.encrogram.core.api.WipeState
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.SafeDelivery
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * [SecuredWipe] over [WipeMachine]: its steps on [disk] from the one table ([WipeTargets]) and the marker
 * ([WipeMarker]), run on one thread of its own ([thread]: `encrogram-wipe` in production), so a wipe never waits behind
 * the engine, the plan or a backup upload, and they never wait for it. Callbacks and listener calls go to [main], like
 * the plan's ([app.encrogram.core.plan.PlanWiring.main]).
 *
 * The parts are whatever is registered at each step of a wipe ([parts]: `SecuredWipes.register` in production).
 * [unfinishedAtStart]: the start found a marker it couldn't finish ([app.encrogram.core.api.SecuredWipes.install]), so
 * [state] answers UNFINISHED until a wipe gets everything ([WipeMachine.State.UNFINISHED]). [state] is the machine's
 * ([WipeMachine.wipeState]) and [wiping] is read from it: one source.
 *
 * [wipe] writes the marker with its reach on the caller's thread before it returns (one small synced write), and with
 * [WipeReach.EVERYTHING] the note of what is owed on our server ([OwedErase], read from [disk] before any key goes) and
 * then [owedNoted] (production: the system job that sends it is scheduled there, F9), then hands the rest to [thread].
 */
internal class WipeService(
    private val disk: WipeTargets.Disk,
    private val uiPrefs: List<String>,
    private val main: MainThread,
    thread: Executor,
    parts: () -> List<WipePart>,
    partWaitMs: Long = WipeMachine.PART_WAIT_MS,
    unfinishedAtStart: Boolean = false,
    /** After each note step, on its thread (the duress caller's): [app.encrogram.core.backup.OwedEraseBackground.noted]. */
    private val owedNoted: () -> Unit = {},
) : SecuredWipe {

    private val marker = WipeMarker.at(disk.noBackupDir)
    private val listeners = CopyOnWriteArrayList<WipeListener>()

    private val steps = object : WipeMachine.Steps {
        override fun writeMarker(reach: WipeReach) = marker.write(reach)
        override fun noteOwed() = noteOwedOnServer()
        override fun hasMarker() = marker.exists()
        override fun started() = main.post { SafeDelivery.each(listeners) { it.onWipeStarted() } }
        override fun destroyKeys() = WipeTargets.destroyKeys(disk)
        override fun deleteFiles() = WipeTargets.deleteFiles(disk, uiPrefs)
        override fun removeMarker() = marker.remove()
        override fun ended(error: SecuredError?) = main.post { SafeDelivery.each(listeners) { it.onWipeEnded(error) } }
    }

    private val machine = WipeMachine({ thread.execute(it) }, steps, parts, partWaitMs, unfinishedAtStart)

    override fun state(): WipeState = machine.wipeState

    override fun wiping(): Boolean = state() != WipeState.IDLE

    /**
     * The step [WipeMachine.Steps.noteOwed]: the backup's server ids read from the disk and added to the note
     * ([WipeTargets.noteOwed], no engine needed), then [owedNoted], which never throws into the wipe (B1: scheduled
     * before WIPED, the job outlives this process). The wipe goes on either way.
     */
    private fun noteOwedOnServer(): Boolean {
        val noted = WipeTargets.noteOwed(disk)
        try {
            owedNoted()
        } catch (t: Throwable) {
            WipeLog.crash(t)
            WipeLog.e("owed_job")
        }
        return noted
    }

    /** One entry for both reaches; the one-argument [SecuredWipe.wipe] is THIS_PHONE (the contract's default). */
    override fun wipe(reach: WipeReach, callback: SecuredCallback<Unit>) {
        machine.wipe(reach) { error ->
            val result: SecuredResult<Unit> = if (error == null) SecuredResult.Ok(Unit) else SecuredResult.Err(error)
            main.post { SafeDelivery.one { callback.onResult(result) } }
        }
    }

    override fun addListener(listener: WipeListener) {
        listeners.addIfAbsent(listener)
    }

    override fun removeListener(listener: WipeListener) {
        listeners.remove(listener)
    }

    override fun toString() = "WipeService"
}
