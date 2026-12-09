package app.encrogram.core.plan

import android.os.SystemClock
import app.encrogram.core.backup.BackupStore
import app.encrogram.core.internal.HandlerMainThread
import app.encrogram.core.internal.MainThread
import app.encrogram.core.internal.media.MediaCoordinator
import java.security.SecureRandom
import java.util.concurrent.Executor

/**
 * The outside pieces of [PlanService], chosen once when it is built, like `NamesWiring` and `BackupWiring`:
 *
 * - [host]: our activation server on the configured base ([HttpsPlanHost]);
 * - [thread]: the one plan thread every request, load and write runs on, created at first use, so a request never waits
 *   behind a backup upload, a names lookup or a relay command;
 * - [main]: where listener calls, callbacks and the one timer run ([HandlerMainThread]);
 * - [box]: what seals the record ([PlanKeystoreBox]);
 * - [wallMs]: the phone's wall clock ([PlanClock] decides how far to trust it);
 * - [elapsedMs]: `SystemClock.elapsedRealtime`, time since boot counting deep sleep, which the user can't set: how
 *   [PlanClock] knows how much time really passed, and how far apart automatic asks are ([PlanService]);
 * - [random]: fills a new device token (protocol §3: random, from nothing on the phone);
 * - [loadWaitMs]: how long the first read waits for the load ([PlanService.LOAD_WAIT_MS]).
 *
 * Tests pass a fake host, counted threads, two manual clocks, a plain box, a predictable token and, where a slow load is
 * the point, a short wait.
 */
internal class PlanWiring(
    val host: (baseUrl: String) -> PlanHost,
    val thread: () -> Executor,
    val main: () -> MainThread,
    val box: () -> BackupStore.Box,
    val wallMs: () -> Long,
    val elapsedMs: () -> Long,
    val random: (ByteArray) -> Unit,
    val loadWaitMs: Long = PlanService.LOAD_WAIT_MS,
) {
    companion object {
        private val secureRandom by lazy { SecureRandom() }

        val PRODUCTION = PlanWiring(
            host = { HttpsPlanHost(it) },
            thread = { MediaCoordinator.lazyThread("encrogram-secured-plan") },
            main = { HandlerMainThread() },
            box = { PlanKeystoreBox() },
            wallMs = { System.currentTimeMillis() },
            elapsedMs = { SystemClock.elapsedRealtime() },
            random = { secureRandom.nextBytes(it) },
        )
    }
}
