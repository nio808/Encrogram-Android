package app.encrogram.core.api

import android.content.Context
import app.encrogram.core.lock.LockService
import app.encrogram.core.lock.LockWiring
import java.io.File

/**
 * Factory for the process-wide lock ([SecuredLock]), the same shape as [SecuredPlans]. The app's bootstrap builds it after
 * the wipe and the plan, before the engine, and hands the engine [accessOf] of it:
 *
 * ```
 * SecuredWipes.install(context, uiPrefsNames);
 * SecuredPlan plan = SecuredPlans.create(context, planConfig);
 * SecuredLock lock = SecuredLocks.create(context);
 * SecuredEngine engine = SecuredEngines.create(context, relayConfig, SecuredPlans.accessOf(plan), SecuredLocks.accessOf(lock));
 * ```
 *
 * Creating it is cheap: the lock file (`noBackupFilesDir/encrogram_lock/lock.bin`) is read on the lock's own thread, and
 * the first [SecuredLock.status] waits for that read. It works whatever state the engine is in.
 */
object SecuredLocks {

    private var instance: SecuredLock? = null

    /** Returns the single lock, creating it on the first call (which also hands its part to the wipe). */
    @JvmStatic
    @Synchronized
    fun create(context: Context): SecuredLock {
        instance?.let { return it }
        val app = context.applicationContext ?: context
        val lock = build(app.noBackupFilesDir, LockWiring.PRODUCTION)
        instance = lock
        return lock
    }

    /** [create]'s lock, without the process-wide instance: tests pass their own folder and wiring. */
    internal fun build(noBackupDir: File, wiring: LockWiring): LockService = LockService(File(noBackupDir, LockService.DIR), wiring)

    /** The lock if [create] has been called in this process, else null. */
    @JvmStatic
    @Synchronized
    fun current(): SecuredLock? = instance

    /**
     * What the engine may know of [lock] (pass it to `SecuredEngines.create`): the lock itself, behind its narrow
     * [LockAccess] view. Any other [SecuredLock] (a screen's fake) is refused rather than trusted.
     */
    @JvmStatic
    fun accessOf(lock: SecuredLock): LockAccess = when (lock) {
        is LockService -> lock
        else -> throw IllegalArgumentException("not a lock from SecuredLocks.create")
    }
}
