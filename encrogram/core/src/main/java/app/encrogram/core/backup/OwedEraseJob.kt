package app.encrogram.core.backup

/**
 * The system job that sends what an erase with [app.encrogram.core.api.WipeReach.EVERYTHING] owes on our server while the
 * app is not open (F9, review rk6 B1), as a pure table. [OwedEraseBackground] is its Android shell, [OwedEraseJobService]
 * the job itself.
 *
 * "Owes": this build has a backup address and the note ([app.encrogram.core.wipe.OwedErase]) holds an id
 * ([OwedEraseSender.owesNow], or a round's answer).
 *
 * | Owes | The job now | [act]                                                                              |
 * |------|-------------|------------------------------------------------------------------------------------|
 * | no   | none        | NOTHING                                                                            |
 * | no   | waiting     | CANCEL (one left from before)                                                      |
 * | no   | running     | NOTHING: its end lets it go ([reschedule])                                         |
 * | yes  | none        | SCHEDULE: needs any network; persisted across a reboot when the app may hear it    |
 * | yes  | waiting     | NOTHING: scheduling again would restart its wait, and stop it if it already runs   |
 * | yes  | running     | NOTHING: its end asks for another run ([reschedule])                               |
 *
 * At its end, and when the system stops it, the job asks to run again exactly while the note still owes ([reschedule]);
 * the system then waits for a network and backs off by itself. A force-stop or a `cancelAll` drops the job: the next
 * process start's round puts it back ([OwedEraseBackground.install]).
 */
internal object OwedEraseJob {

    /**
     * Job ids are shared by the whole package. The other two job services in the merged manifest: Telegram's
     * `KeepAliveJob` (id 1000) and Google's datatransport `JobInfoSchedulerService`, whose ids are an Adler-32 checksum
     * (`JobInfoScheduler.getJobId`: `(int) Adler32.getValue()`). An Adler-32's low 16 bits are below 65521 (0xFFF1), so no
     * such id ends in 0xFFF5. Neither calls `JobScheduler.cancelAll` (checked 8 December 2026); if one ever does, the next
     * process start schedules this job again.
     */
    const val JOB_ID = 0x456E_FFF5

    /** The job as the system holds it now: none, waiting (scheduled, not running), or running in this process. */
    enum class Job { NONE, WAITING, RUNNING }

    enum class Act { SCHEDULE, CANCEL, NOTHING }

    /** The table in the class comment. */
    fun act(owes: Boolean, job: Job): Act = when (job) {
        Job.NONE -> if (owes) Act.SCHEDULE else Act.NOTHING
        Job.WAITING -> if (owes) Act.NOTHING else Act.CANCEL
        Job.RUNNING -> Act.NOTHING
    }

    /** At the job's end, or when the system stops it: run again (after the system's back-off) exactly while it owes. */
    fun reschedule(owes: Boolean): Boolean = owes
}
