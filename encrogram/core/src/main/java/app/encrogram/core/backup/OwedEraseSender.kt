package app.encrogram.core.backup

import app.encrogram.core.internal.SecuredLog
import app.encrogram.core.internal.SecuredLog.Ev
import app.encrogram.core.wipe.OwedErase
import app.encrogram.core.wipe.WipeLatch
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sends what an erase with [app.encrogram.core.api.WipeReach.EVERYTHING] owes on our server ([OwedErase], F7): a DELETE
 * for each noted backup id, without condition (no HEAD, no tag check: unlike [BackupClient.deleteDecision], whoever holds
 * the id now no longer counts; a phone that still holds the profile uploads again by itself).
 *
 * One per process (F9): [OwedEraseBackground] owns it, on a thread of its own ([worker]) with a [BackupClient] on the
 * address the engine uses, so nothing of the engine or the SimpleX core starts for it. Rounds are asked for ([send]) at
 * every process start, by the system job while the note owes ([sendThen]), when a wipe has written the note, and by the
 * engine (when it is built, after each wipe, at each RUNNING). An engine built in a process where none was installed
 * (tests) makes its own, on its backup thread.
 *
 * Newest first (review rk6 S2): the current backup's id is noted last and holds the newest data, and our server's rate
 * limit (6 a minute with a burst of 5, per address; nginx answers 503) refuses the later requests of a long note first.
 *
 * | A round ends                                                     | [failures] | Next round while the process lives          |
 * |------------------------------------------------------------------|------------|---------------------------------------------|
 * | nothing left to send (no note, none readable, no backup address) | 0          | none                                        |
 * | a wipe runs, or came since the round began (`erase_owed_wait`)   | unchanged  | after [latchRetryMs]; the wipe's end asks too |
 * | 429/503 (BUSY)                                                   | unchanged  | after [busyRetryMs] (15 s)                  |
 * | an id left: no connection, another HTTP error, a note write      | +1         | after [retryMs]: 15 s doubling, at most 15 min |
 *
 * Per id: 2xx, 404 and 410 take it out of the note (`erase_owed_gone`); no connection or BUSY keeps it and ends the round
 * (the others would fail the same way); any other answer keeps it and the next id is tried (`erase_owed_failed`, with the
 * HTTP code or 0). An id is never taken out after a wipe came since the round began ([OwedErase.drop]). After every round
 * [afterRound] hears whether the note still owes anything (the system job follows it). [release] takes an id out when the
 * user brought that profile back (a restore, an upload under it). Logs fixed words and counts only, never an id.
 *
 * Many triggers, or two senders over one note, are safe: each round reads the note again, a DELETE of a copy already gone
 * answers 404 (gone), and [OwedErase.drop] re-reads the note under its one process-wide lock, so an id leaves only after
 * its own DELETE was answered and nothing but a wipe ([OwedErase.note]) ever writes one back.
 *
 * Threads: [sendNow] on [worker] only ([failures] and [retry] are its own); [send], [sendThen], [owesNow] and [release]
 * from any thread ([release] touches only the note, under its lock).
 */
internal class OwedEraseSender(
    private val note: OwedErase,
    private val server: BackupServer?,
    private val worker: ScheduledExecutorService,
    private val retryMs: (Int) -> Long = { failures -> retryAfterMs(failures) },
    private val busyRetryMs: Long = BUSY_RETRY_MS,
    private val latchRetryMs: Long = LATCH_RETRY_MS,
    /** After every round, on [worker]: does the note still owe anything ([sendNow]'s answer). Must not throw. */
    private val afterRound: (owes: Boolean) -> Unit = {},
) {
    /** How a round ended: the rows of the table in the class comment. */
    enum class Round { DONE, WIPE, BUSY, FAILED }

    // ---- worker thread only ----
    /** Rounds in a row that left an id for a failure: the next waits [retryMs] of it. */
    private var failures = 0
    private var retry: ScheduledFuture<*>? = null

    /** Any thread: one round on [worker] now. Never throws. */
    fun send() {
        post { sendNow() }
    }

    /**
     * Any thread: one round on [worker], then [done] with whether the note still owes anything (the system job's end).
     * [done] comes exactly once: from [worker], or at once (owing) when the worker can't take the round. Never throws.
     */
    fun sendThen(done: (owes: Boolean) -> Unit) {
        val answered = AtomicBoolean(false)
        val once = { owes: Boolean -> if (answered.compareAndSet(false, true)) done(owes) }
        val queued = post {
            try {
                once(sendNow())
            } finally {
                once(true)
            }
        }
        if (!queued) once(true)
    }

    /** Any thread: this build has a backup address and the note holds an id to send. Reads the note; never throws. */
    fun owesNow(): Boolean = server != null && (note.read() as? OwedErase.Read.Ids)?.ids?.isNotEmpty() == true

    /** Worker thread: one round now (a retry still waiting is dropped). True when the note still owes. Never throws. */
    fun sendNow(): Boolean {
        retry?.cancel(false)
        retry = null
        val round = try {
            val client = server
            if (client == null) Round.DONE else sendAll(client)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
            Round.FAILED
        }
        when (round) {
            Round.DONE -> failures = 0
            Round.WIPE -> schedule(latchRetryMs)
            Round.BUSY -> schedule(busyRetryMs)
            Round.FAILED -> {
                failures++
                schedule(retryMs(failures))
            }
        }
        val owes = when (round) {
            Round.DONE -> false
            // The round stopped before it read the note (a wipe runs): what the note holds now.
            Round.WIPE -> owesNow()
            Round.BUSY, Round.FAILED -> true
        }
        try {
            afterRound(owes)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_FAILED, t)
        }
        return owes
    }

    /**
     * Any thread: the user brought [id] back since [since] ([WipeLatch.generation] when that work began): a restore
     * from its words, or an upload under it. Its server copy is theirs again, so the note no longer owes it. A wipe that
     * came since keeps it (that wipe noted again what it found). Touches only the note, under its lock. Never throws.
     */
    fun release(id: String, since: Long) {
        val drop = try {
            note.drop(id, since)
        } catch (t: Throwable) {
            SecuredLog.crash(Ev.BACKUP_IO_FAILED, t)
            OwedErase.Drop.FAILED
        }
        when (drop) {
            OwedErase.Drop.DROPPED -> SecuredLog.i(Ev.BACKUP_ENABLED, "erase_owed_released")
            OwedErase.Drop.NOT_NOTED -> Unit
            OwedErase.Drop.REFUSED -> SecuredLog.w(Ev.BACKUP_ENABLED, "erase_owed_release_refused")
            OwedErase.Drop.FAILED -> SecuredLog.e(Ev.BACKUP_IO_FAILED, "erase_owed_release")
        }
    }

    /** One round over what the note owes now: the row of the class comment's table it ends in. */
    private fun sendAll(client: BackupServer): Round {
        if (WipeLatch.closed) {
            SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_wait")
            return Round.WIPE
        }
        val since = WipeLatch.generation
        val ids = when (val read = note.read()) {
            OwedErase.Read.Absent -> return Round.DONE
            // Logged by the note and left in place; nothing in it can be sent. The next start reads it again.
            OwedErase.Read.Unreadable -> return Round.DONE
            is OwedErase.Read.Ids -> read.ids
        }
        if (ids.isEmpty()) return Round.DONE
        SecuredLog.w(Ev.BACKUP_DISABLED, "erase_owed_sent", ids.size)
        var left = false
        // Newest first: the note keeps them oldest first, the current backup's last (review rk6 S2).
        for (id in ids.asReversed()) {
            // A wipe began: it notes again what it finds and asks for a round at its end.
            if (WipeLatch.closed || WipeLatch.generation != since) {
                SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_wait")
                return Round.WIPE
            }
            val failure = try {
                client.delete(id)
                null
            } catch (e: BackupClient.HttpFailure) {
                e
            }
            if (failure == null || failure.failure == BackupClient.Failure.NOT_FOUND) {
                when (note.drop(id, since)) {
                    OwedErase.Drop.DROPPED, OwedErase.Drop.NOT_NOTED -> SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_gone")
                    OwedErase.Drop.REFUSED -> {
                        SecuredLog.i(Ev.BACKUP_DISABLED, "erase_owed_wait")
                        return Round.WIPE
                    }
                    OwedErase.Drop.FAILED -> {
                        SecuredLog.e(Ev.BACKUP_IO_FAILED, "erase_owed_not_dropped")
                        left = true
                    }
                }
                continue
            }
            SecuredLog.w(Ev.BACKUP_FAILED, "erase_owed_failed", failure.code)
            // The server asks to wait (its rate limit): soon, and not a failure.
            if (failure.failure == BackupClient.Failure.BUSY) return Round.BUSY
            left = true
            // No connection: the other ids would fail the same way.
            if (failure.failure == BackupClient.Failure.NETWORK) break
        }
        return if (left) Round.FAILED else Round.DONE
    }

    /** True when [block] was queued on [worker]; it never throws there. */
    private fun post(block: () -> Unit): Boolean = try {
        worker.execute {
            try {
                block()
            } catch (t: Throwable) {
                SecuredLog.crash(Ev.BACKUP_FAILED, t)
            }
        }
        true
    } catch (e: RejectedExecutionException) {
        false
    }

    private fun schedule(ms: Long) {
        retry?.cancel(false)
        retry = try {
            // A Runnable: sendNow answers a Boolean, which would otherwise pick the Callable overload.
            worker.schedule(Runnable { sendNow() }, ms, TimeUnit.MILLISECONDS)
        } catch (e: RejectedExecutionException) {
            null
        }
    }

    companion object {
        /** How soon a round that found a wipe running looks again (the wipe's end asks for one as well). */
        const val LATCH_RETRY_MS = 30_000L

        /** After the first failed round in a row; it doubles with each, up to [MAX_RETRY_MS]. */
        const val FIRST_RETRY_MS = 15_000L

        /** The longest wait between two rounds while the process lives (the system job does the rest). */
        const val MAX_RETRY_MS = 15L * 60 * 1000

        /** 429/503 from our server's rate limit (6 a minute): a request 15 s later fits it again. */
        const val BUSY_RETRY_MS = 15_000L

        /** The wait after [failures] failed rounds in a row: 15 s, 30 s, 1, 2, 4, 8 min, then 15 min. */
        fun retryAfterMs(failures: Int): Long {
            if (failures <= 0) return 0L
            val shift = minOf(failures - 1, 10)
            return minOf(FIRST_RETRY_MS shl shift, MAX_RETRY_MS)
        }
    }
}
