package app.encrogram.core.api

import android.content.Context
import app.encrogram.core.backup.OwedEraseBackground
import app.encrogram.core.internal.HandlerMainThread
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.media.MediaCoordinator
import app.encrogram.core.wipe.WipeLog
import app.encrogram.core.wipe.WipeMarker
import app.encrogram.core.wipe.WipePart
import app.encrogram.core.wipe.WipeService
import app.encrogram.core.wipe.WipeTargets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * Factory for the process-wide wipe ([SecuredWipe]), the same shape as [SecuredPlans]. The app installs it FIRST, before
 * anything opens a Secured store, then builds the plan, the lock and the engine (each registers its part):
 *
 * ```
 * SecuredWipe wipe = SecuredWipes.install(context, Collections.singletonList("encrogram_secured_ui"));
 * SecuredPlan plan = SecuredPlans.create(context, planConfig);
 * SecuredLock lock = SecuredLocks.create(context);
 * SecuredEngine engine = SecuredEngines.create(context, relayConfig, SecuredPlans.accessOf(plan), SecuredLocks.accessOf(lock));
 * ```
 *
 * [install] finishes, on the calling thread, a wipe that a process left half done (its marker is there): the keys,
 * then the files, then the marker. On a phone with no marker it touches nothing but that one file name. When that
 * can't all be done, the marker stays and the wipe [install] returns reads [WipeState.UNFINISHED], so the screens keep
 * their "erasing" cover rather than show what is left; and it posts one whole wipe ([SecuredWipe.wipe], its passes
 * included) to the main thread. The app calls [install] on the main thread and builds the plan, the lock and the engine
 * right after it in the same turn, so that wipe runs once their parts are registered. A part registered later still is
 * stopped and reopened by the wipe it comes into, or by the next. If that wipe gets everything the state is IDLE;
 * otherwise UNFINISHED again, and the screens offer "Erase" again (the next start tries too).
 */
object SecuredWipes {

    private var instance: SecuredWipe? = null
    private var instancePrefs: List<String>? = null

    /** Registered by the stores' owners ([register]), in order; a wipe quiesces and reopens them in this order. */
    private val parts = CopyOnWriteArrayList<WipePart>()

    /**
     * Returns the single wipe, creating it on the first call; a wipe a dead process left is finished first. [uiPrefs]: the
     * screens' own preferences names (`encrogram_secured_ui`), deleted by a wipe; each must start with `encrogram_`
     * ([IllegalArgumentException] otherwise: a wipe never touches another file). A second call with the same names
     * returns the same wipe; other names throw [IllegalStateException].
     *
     * [backupBaseUrl]: our backup server's address (the engine's `RelayConfig.backupBaseUrl`), or null when the build has
     * none. The first call also starts the process's sender of what an erase with EVERYTHING owes there, and its system
     * job ([OwedEraseBackground], F9): one round now, with no engine and no Telegram.
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun install(context: Context, uiPrefs: List<String>, backupBaseUrl: String? = null): SecuredWipe {
        for (name in uiPrefs) require(name.startsWith(WipeTargets.PREFS_PREFIX)) { "not a Secured preferences name" }
        val prefs = uiPrefs.toList()
        instance?.let { existing ->
            check(instancePrefs == prefs) { "Secured wipe already installed with other preferences" }
            return existing
        }
        val app = context.applicationContext ?: context
        val wipe = build(
            WipeTargets.androidDisk(app), prefs, HandlerMainThread(), MediaCoordinator.lazyThread("encrogram-wipe"),
            owedNoted = { OwedEraseBackground.noted() },
        ) {
            parts.toList()
        }
        instance = wipe
        instancePrefs = prefs
        // After build: a pending wipe's note is written by then, and this round sends it (and puts the job back).
        OwedEraseBackground.install(app, backupBaseUrl)
        return wipe
    }

    /**
     * [install]'s wipe without the process-wide instance: tests pass their own disk, threads and parts. A start that
     * couldn't finish the pending wipe posts one more to [main] (after the bootstrap registered the parts). [owedNoted]:
     * [WipeService]'s.
     */
    internal fun build(
        disk: WipeTargets.Disk,
        uiPrefs: List<String>,
        main: MainThread,
        thread: Executor,
        owedNoted: () -> Unit = {},
        parts: () -> List<WipePart>,
    ): WipeService {
        // Not ignored: a wipe left unfinished keeps the screens covered until one gets everything.
        val finished = finishPending(disk, uiPrefs)
        val wipe = WipeService(disk, uiPrefs, main, thread, parts, unfinishedAtStart = !finished, owedNoted = owedNoted)
        if (!finished) {
            main.post {
                WipeLog.w("pending_retry")
                wipe.wipe { }
            }
        }
        return wipe
    }

    /** The wipe if [install] has been called in this process, else null. */
    @JvmStatic
    @Synchronized
    fun current(): SecuredWipe? = instance

    /** A store's owner takes part in every wipe from now on (the plan, the lock, the engine). Safe before [install]. */
    internal fun register(part: WipePart) {
        parts.addIfAbsent(part)
    }

    /**
     * [install]'s first step: when the marker is there, a wipe began and the process died before it ended. When the
     * marker says EVERYTHING the backup's server ids are noted first ([WipeTargets.noteOwed], while the keys that read
     * them are still there; without waiting for a missing key, on the main thread). Then the keys go, then the files, and
     * the marker only once both went. True when nothing is pending any more. Never throws.
     */
    internal fun finishPending(disk: WipeTargets.Disk, uiPrefs: List<String>): Boolean {
        val marker = WipeMarker.at(disk.noBackupDir)
        if (!marker.exists()) return true
        WipeLog.w("pending_found")
        // F9 (rk6 S1): the process may have died between the marker and the note; a note already written only grows.
        if (marker.reach() == WipeReach.EVERYTHING) WipeTargets.noteOwed(disk, waitForKeys = false)
        val keys = WipeTargets.destroyKeys(disk)
        val files = WipeTargets.deleteFiles(disk, uiPrefs)
        val done = keys && files && marker.remove()
        WipeLog.w(if (done) "pending_finished" else "pending_left")
        return done
    }
}
