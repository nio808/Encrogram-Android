package app.encrogram.core.lock

import android.os.SystemClock
import app.encrogram.core.api.SecuredWipes
import app.encrogram.core.api.WipeReach
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.internal.HandlerMainThread
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.media.MediaCoordinator
import app.encrogram.core.wipe.WipePart
import java.security.SecureRandom
import java.util.concurrent.Executor

/**
 * The outside pieces of [LockService], chosen once when it is built, like `PlanWiring`:
 *
 * - [thread]: the one lock thread (`encrogram-lock`) the first read and every [app.encrogram.core.api.SecuredLock] call
 *   (key stretching, disk) run on, created at first use;
 * - [main]: where listener calls and callbacks run ([HandlerMainThread]);
 * - [box]: what seals the record ([LockKeystoreBox]); asked again after a wipe, so a box that saw the destroyed key
 *   doesn't wait for it;
 * - [wallMs], [elapsedMs]: the phone's wall clock and `SystemClock.elapsedRealtime`, joined into the lock's own clock by
 *   [LockClock]: a clock set forward or back never shortens a wait;
 * - [random]: fills each new salt;
 * - [registerWipePart]: hands the lock's [WipePart] to the wipe machine (`SecuredWipes.register`);
 * - [startWipe]: what the duress code runs (`SecuredWipes.current()?.wipe(reach)`, the lock asks for
 *   [WipeReach.EVERYTHING]); it returns once the wipe's marker and its note of what is owed on our server are written,
 *   without waiting for the rest;
 * - [iterations]: PBKDF2 rounds for a new check value ([CodeCheck.ITERATIONS]);
 * - [loadWaitMs]: how long the first [LockService.status] waits for the first read ([LockService.LOAD_WAIT_MS]);
 * - [canWipe]: a wipe is installed for [startWipe] to run (`SecuredWipes.current() != null`); without one the duress code
 *   is never answered WIPED ([LockMachine] row 1b);
 * - [wiping]: the installed wipe's [app.encrogram.core.api.SecuredWipe.wiping] (false with none): while it is true
 *   [LockService.contentLocked] is true whatever the session, from a wipe's first step (before the lock's own quiesce)
 *   until its callbacks are out, and while a wipe left unfinished at a start waits for the next one.
 *
 * Tests pass a counted thread, a test main thread, a plain box, two manual clocks, a predictable salt, recorders for the
 * wipe calls and few rounds.
 */
internal class LockWiring(
    val thread: () -> Executor,
    val main: () -> MainThread,
    val box: () -> BackupStore.Box,
    val wallMs: () -> Long,
    val elapsedMs: () -> Long,
    val random: (ByteArray) -> Unit,
    val registerWipePart: (WipePart) -> Unit,
    val startWipe: (WipeReach) -> Unit,
    val iterations: Int = CodeCheck.ITERATIONS,
    val loadWaitMs: Long = LockService.LOAD_WAIT_MS,
    val canWipe: () -> Boolean = { true },
    val wiping: () -> Boolean = { false },
) {
    companion object {
        private val secureRandom by lazy { SecureRandom() }

        val PRODUCTION = LockWiring(
            thread = { MediaCoordinator.lazyThread("encrogram-lock") },
            main = { HandlerMainThread() },
            box = { LockKeystoreBox() },
            wallMs = { System.currentTimeMillis() },
            elapsedMs = { SystemClock.elapsedRealtime() },
            random = { secureRandom.nextBytes(it) },
            registerWipePart = { SecuredWipes.register(it) },
            // Asked only after canWipe said yes, and an installed wipe is never removed.
            startWipe = { reach -> SecuredWipes.current()?.wipe(reach) { } },
            canWipe = { SecuredWipes.current() != null },
            wiping = { SecuredWipes.current()?.wiping() == true },
        )
    }
}
