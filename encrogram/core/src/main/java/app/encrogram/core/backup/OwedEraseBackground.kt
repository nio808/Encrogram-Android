package app.encrogram.core.backup

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SecuredLog.Ev
import app.encrogram.core.wipe.OwedErase
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * F9 (review rk6 B1): what an erase with EVERYTHING owes on our server goes out without the app being opened. The
 * Android shell of [OwedEraseJob]: the process's one [OwedEraseSender] and the system job that wakes it.
 *
 * - [install], once per process, from [app.encrogram.core.api.SecuredWipes.install]: the app's first Secured call, in
 *   `Application.onCreate`, so it also runs when the system starts the process for the job. The one sender, on a thread
 *   of its own (`encrogram-erase-owed`, ended while idle), with a [BackupClient] on the same fixed address as the engine's
 *   (no redirect, no cache, capped bodies). Nothing of the engine, the SimpleX core or Telegram starts for it: with no
 *   Telegram account Telegram stays asleep as at any other start (the app's `telegramAsleep` hooks; nothing here goes
 *   around them). Then one round: a force-stop or a `cancelAll` drops the job and Doze or a standby bucket can hold it
 *   back, so every start sends what is owed itself, and its round puts the job back.
 * - [noted]: a wipe has written the note, on the duress caller's thread before its WIPED: the job is scheduled there and
 *   then, so it outlives this process (and a reboot, when the app may hear BOOT_COMPLETED), and a round is queued (the
 *   wipe still runs: the round waits for the latch, or the engine's after-wipe call sends first).
 * - After every round the sender says whether the note still owes ([sync]); [OwedEraseJob.act] decides.
 * - [OwedEraseJobService] runs a round, and ends asking to run again exactly while the note still owes.
 *
 * Never throws to its caller. Logs fixed words only (`erase_owed_job…`), never an id.
 */
internal object OwedEraseBackground {

    private class Installed(val context: Context, val sender: OwedEraseSender)

    @Volatile
    private var installed: Installed? = null

    /** The job's run in this process now ([OwedEraseJob.Job.RUNNING]), or null. */
    private val running = AtomicReference<JobParameters?>(null)

    /** What the last round or note said; the job's answer when the system stops it. Owing until a round says not. */
    @Volatile
    private var owes = true

    /**
     * The process's one sender over the note in `noBackupFilesDir`, sending to [backupBaseUrl] (none: nothing is sent and
     * no job is kept), then one round. A second call does nothing. Never throws.
     */
    @Synchronized
    fun install(context: Context, backupBaseUrl: String?) {
        if (installed != null) return
        try {
            val app = context.applicationContext ?: context
            val worker = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "encrogram-erase-owed").apply { isDaemon = true } }
            // Cancelled retries leave the queue, and the thread ends once nothing waits: no idle thread kept per process.
            worker.removeOnCancelPolicy = true
            worker.setKeepAliveTime(IDLE_MS, TimeUnit.MILLISECONDS)
            worker.allowCoreThreadTimeOut(true)
            val sender = OwedEraseSender(
                OwedErase.at(app.noBackupFilesDir), BackupClient.create(backupBaseUrl), worker,
                afterRound = { owesNow -> sync(owesNow) },
            )
            installed = Installed(app, sender)
            sender.send()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
        }
    }

    /** The process's sender, or null before [install] (the engine then makes its own). */
    fun sender(): OwedEraseSender? = installed?.sender

    /** A wipe has written the note: the job is scheduled on this thread (the duress caller's), and a round queued. Never throws. */
    fun noted() {
        val sender = installed?.sender ?: return
        try {
            sync(sender.owesNow())
            sender.send()
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
            SecuredLog.e(Ev.BACKUP_FAILED, "erase_owed_job_failed")
        }
    }

    /** [OwedEraseJobService.onStartJob] (main thread): a round, then [finish] with "run again". False: none can run. */
    fun jobStarted(params: JobParameters, finish: (again: Boolean) -> Unit): Boolean {
        val sender = installed?.sender ?: return false
        running.set(params)
        SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_job_start")
        sender.sendThen { owesNow ->
            running.compareAndSet(params, null)
            val again = OwedEraseJob.reschedule(owesNow)
            SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_job_end", if (again) 1 else 0)
            finish(again)
        }
        return true
    }

    /** [OwedEraseJobService.onStopJob] (main thread): the system stopped the run; run again while the note owes. */
    fun jobStopped(@Suppress("UNUSED_PARAMETER") params: JobParameters?): Boolean {
        // One job id, so the stopped run is the running one (the system may not hand back the same object).
        running.set(null)
        val again = OwedEraseJob.reschedule(owes)
        SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_job_stopped", if (again) 1 else 0)
        return again
    }

    /** Puts the job in line with [owesNow] ([OwedEraseJob.act]). Any thread (a short call to the system). Never throws. */
    private fun sync(owesNow: Boolean) {
        owes = owesNow
        val context = installed?.context ?: return
        try {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val ours = ComponentName(context, OwedEraseJobService::class.java)
            val pending = scheduler.getPendingJob(OwedEraseJob.JOB_ID)
            if (pending != null && pending.service != ours) {
                // Another job holds the id (see JOB_ID): never replaced; the round at each start still sends.
                SecuredLog.e(Ev.BACKUP_FAILED, "erase_owed_job_id_taken")
                return
            }
            val job = when {
                running.get() != null -> OwedEraseJob.Job.RUNNING
                pending != null -> OwedEraseJob.Job.WAITING
                else -> OwedEraseJob.Job.NONE
            }
            when (OwedEraseJob.act(owesNow, job)) {
                OwedEraseJob.Act.SCHEDULE -> schedule(context, scheduler, ours)
                OwedEraseJob.Act.CANCEL -> {
                    scheduler.cancel(OwedEraseJob.JOB_ID)
                    SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_job_cancelled")
                }
                OwedEraseJob.Act.NOTHING -> Unit
            }
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
            SecuredLog.e(Ev.BACKUP_FAILED, "erase_owed_job_failed")
        }
    }

    private fun schedule(context: Context, scheduler: JobScheduler, ours: ComponentName) {
        // setPersisted needs RECEIVE_BOOT_COMPLETED or schedule() throws: asked at run time, since a release build's
        // permission cut decides what the merged manifest keeps. Without it the job lasts until a reboot, and the first
        // start after that schedules it again.
        val persisted = context.checkSelfPermission(Manifest.permission.RECEIVE_BOOT_COMPLETED) == PackageManager.PERMISSION_GRANTED
        val info = JobInfo.Builder(OwedEraseJob.JOB_ID, ours)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(persisted)
            .build()
        if (scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS) {
            SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_job_scheduled", if (persisted) 1 else 0)
        } else {
            SecuredLog.e(Ev.BACKUP_FAILED, "erase_owed_job_refused")
        }
    }

    /**
     * How long the sender's thread waits for work before it ends (a later round starts it again). No shorter than the
     * longest wait between rounds, so a retry in the queue never wakes the thread before it is due.
     */
    private const val IDLE_MS = OwedEraseSender.MAX_RETRY_MS
}

/**
 * The system job of [OwedEraseBackground] (declared in this module's manifest, `BIND_JOB_SERVICE`, not exported). A thin
 * shell: the round runs on the sender's own thread, never on main, with no wake lock of its own (the system holds one
 * while the job runs); the answer comes through [jobFinished].
 */
class OwedEraseJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val job = params ?: return false
        return OwedEraseBackground.jobStarted(job) { again -> jobFinished(job, again) }
    }

    override fun onStopJob(params: JobParameters?): Boolean = OwedEraseBackground.jobStopped(params)
}
