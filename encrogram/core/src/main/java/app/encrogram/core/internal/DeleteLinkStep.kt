package app.encrogram.core.internal

import app.encrogram.core.internal.AddressJson.LinkProbe
import java.util.concurrent.TimeUnit

/** What became of the personal link (P14b) when the profile was to be deleted ([DeleteLinkStep]). */
internal enum class MyLinkRemoval {
    /** There is none and no delete of one is remembered, on a phone whose profile could be read or that has none. */
    NONE,
    /** Deleted, and our relay answered that it has no such link any more (AUTH to the plan check, D8). */
    DELETED,
    /**
     * Not proven gone: offline, our relay not answering, a link it still has or can't be asked about, a profile that
     * can't be read. [SecuredDelete] stops unless the user chose "Delete anyway".
     */
    NOT_CONFIRMED,
}

/**
 * The personal link as this phone stores it (`/_show_address`, a local read; [SimplexSecuredEngine.storedLink]):
 * [Present] carries the core's own strings, unchecked. Public by design, still never logged.
 */
internal sealed class StoredLink {
    object None : StoredLink()
    object Unreadable : StoredLink()
    class Present(val shortLink: String?, val fullLink: String?) : StoredLink() {
        override fun toString() = "StoredLink.Present"
    }
}

/**
 * "Delete Secured profile" step 1 ([SecuredDelete], reviews of 28 Nov 2026): the personal link carries the user's name
 * and photo on our relay, so it must be proven gone before anything else is deleted. One decision table, run on the
 * backup thread; the engine supplies [Io], tests supply their own. Logs one fixed word per run, never a link.
 *
 * Inputs: the engine ([Engine]) and the link on this phone ([OnPhone]), read together on the engine thread; the delete
 * this phone remembers ([Remembered], [PendingLinkDelete]), judged against the current config each time it is read;
 * online; whether our relays answer `/_server test`; our relay's answers about each link.
 *
 * The static rows ([plan]), settled before any relay is contacted:
 *
 * | engine       | link on phone | remembered (not that link)        | outcome                         |
 * |--------------|---------------|-----------------------------------|---------------------------------|
 * | not readable | -             | -                                 | NOT_CONFIRMED                   |
 * | no profile   | -             | none                              | NONE                            |
 * | no profile   | -             | any other                         | NOT_CONFIRMED                   |
 * | running      | unreadable    | -                                 | NOT_CONFIRMED                   |
 * | running      | -             | unreadable                        | NOT_CONFIRMED                   |
 * | running      | -             | can't be asked about              | NOT_CONFIRMED (never sent)      |
 * | running      | none          | none                              | NONE                            |
 * | running      | none/present  | none/askable                      | the network rows below          |
 *
 * A remembered link that is the link still on this phone ([sameLink]) is that link's row: its delete was refused, so it
 * is sent again. The network rows ([work]), in order, each stopping at NOT_CONFIRMED:
 * 1. offline, or our relays don't answer: nothing is sent;
 * 2. a remembered link: our relay is asked first, then after each queue deletion and once when the wait is over; only
 *    AUTH proves it gone, and only then is it forgotten;
 * 3. the link on this phone: remembered before its delete is sent (a link that can't be asked about too), deleted, then
 *    proven as the core reports queue deletions (the first question after the first event: 3.2 s on a device) and
 *    forgotten. One that can't be asked about (another relay's, no short form) is never proven: NOT_CONFIRMED.
 * Only our configured relays are ever asked ([Io.ourShortLink] decides which link may be asked about).
 */
internal class DeleteLinkStep(
    private val io: Io,
    /** How long queue deletions are waited for before the last question. */
    private val waitMs: Long,
    /** What the last question may take on top of [waitMs]. */
    private val lastAskMs: Long,
    private val nanoTime: () -> Long = System::nanoTime,
) {

    /** The engine as the link step sees it. */
    enum class Engine {
        /** RUNNING: the profile and its link can be read. */
        RUNNING,
        /** NEEDS_PROFILE: there is no profile, so no link on this phone. */
        NO_PROFILE,
        /** Anything else (starting, failed, stopped, or no answer in time): a profile may exist but can't be read. */
        NOT_READABLE,
    }

    /** The engine and its link, read in one engine-thread hop; [link] is read only when [engine] is RUNNING. */
    class Phone(val engine: Engine, val link: StoredLink)

    interface Io {
        /** Engine thread: [Phone]. No answer in time: NOT_READABLE. */
        fun phone(): Phone
        fun remembered(): PendingLinkDelete.Read
        /** [link]'s short contact form on one of our current relays, normalized; null for anything else. Pure. */
        fun ourShortLink(link: String?): String?
        fun online(): Boolean
        /** Every relay of ours answers `/_server test`. */
        fun relayAnswers(): Boolean
        /** Remembers [link] before its delete is sent; false when that couldn't be written. */
        fun remember(link: String): Boolean
        fun forget(): Boolean
        /** `/_delete_address`; false when refused. */
        fun deleteLink(): Boolean
        /** Our relay's answer about [shortLink] (`/_connect plan`), within [timeoutMs]. */
        fun ask(shortLink: String, timeoutMs: Long): LinkProbe
        /** Waits up to [timeoutMs] for the core's next queue deletion (any address's: the event names none). */
        fun queueDeleted(timeoutMs: Long): Boolean
    }

    /** The link on this phone as the table reads it. */
    sealed class OnPhone {
        object None : OnPhone()
        object Unreadable : OnPhone()
        /** [key]: what is remembered for it; [probe]: its short form on our relay, or null: it can't be asked about. */
        class Present(val key: String, val probe: String?) : OnPhone() {
            override fun toString() = "OnPhone.Present(askable=${probe != null})"
        }
    }

    /** The remembered delete, judged against the current config when read. */
    sealed class Remembered {
        object None : Remembered()
        object Unreadable : Remembered()
        class Askable(val line: String, val probe: String) : Remembered() {
            override fun toString() = "Remembered.Askable"
        }
        /** A marker, a full link, or a link on a relay not in the current config. */
        class NotAskable(val line: String) : Remembered() {
            override fun toString() = "Remembered.NotAskable"
        }
    }

    sealed class Plan {
        /** Settled with no relay contacted; [why] is the log word. */
        data class Settled(val outcome: MyLinkRemoval, val why: String) : Plan()

        /** First [earlier] (a remembered link that isn't the one on this phone) proven gone, then [current] deleted and proven. */
        class Work(val earlier: String?, val current: OnPhone.Present?) : Plan() {
            override fun toString() = "Plan.Work(earlier=${earlier != null}, current=$current)"
        }
    }

    fun run(): MyLinkRemoval {
        val phone = io.phone()
        val onPhone = if (phone.engine == Engine.RUNNING) onPhone(phone.link) else OnPhone.None
        return when (val p = plan(phone.engine, onPhone, remembered(io.remembered()))) {
            is Plan.Settled -> {
                if (p.outcome == MyLinkRemoval.NOT_CONFIRMED) notConfirmed(p.why) else p.outcome
            }
            is Plan.Work -> work(p)
        }
    }

    private fun onPhone(link: StoredLink): OnPhone = when (link) {
        StoredLink.None -> OnPhone.None
        StoredLink.Unreadable -> OnPhone.Unreadable
        is StoredLink.Present -> {
            val probe = io.ourShortLink(link.shortLink)
            (probe ?: link.shortLink ?: link.fullLink)?.let { OnPhone.Present(it, probe) } ?: OnPhone.Unreadable
        }
    }

    private fun remembered(read: PendingLinkDelete.Read): Remembered = when (read) {
        PendingLinkDelete.Read.None -> Remembered.None
        PendingLinkDelete.Read.Unreadable -> Remembered.Unreadable
        is PendingLinkDelete.Read.Link -> io.ourShortLink(read.link)?.let { Remembered.Askable(read.link, it) } ?: Remembered.NotAskable(read.link)
    }

    /** The network rows, in order: see the class comment. */
    private fun work(p: Plan.Work): MyLinkRemoval {
        if (!io.online()) return notConfirmed("offline")
        if (!io.relayAnswers()) return notConfirmed("relay_unreachable")
        if (p.earlier != null) {
            proveGone(p.earlier, askFirst = true)?.let { return notConfirmed("earlier_$it") }
            if (!io.forget()) return notConfirmed("earlier_not_forgotten")
        }
        val current = p.current
        if (current != null) {
            if (!io.remember(current.key)) return notConfirmed("not_remembered")
            // Refused: the link may be here as well as there. The memory stays, and the next try sends it again.
            if (!io.deleteLink()) return notConfirmed("delete_refused")
            val probe = current.probe ?: return notConfirmed("not_askable")
            proveGone(probe, askFirst = false)?.let { return notConfirmed(it) }
            if (!io.forget()) return notConfirmed("not_forgotten")
        }
        SecuredLog.w(SecuredLog.Ev.RESET, "my_link_removed")
        return MyLinkRemoval.DELETED
    }

    /**
     * D8: null when our relay answers AUTH for [shortLink], else the log word for why not. [askFirst] (a delete sent by
     * an earlier Delete, whose events are long gone): asked at once. Then asked after each queue deletion the core
     * reports and once more when [waitMs] is over; the data still there after an event means another deletion's event,
     * so the next one is waited for. Any other answer proves nothing. At most [MAX_ASKS] questions after the first, all
     * within [waitMs] + [lastAskMs].
     */
    private fun proveGone(shortLink: String, askFirst: Boolean): String? {
        val waitEnd = nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        val end = waitEnd + TimeUnit.MILLISECONDS.toNanos(lastAskMs)
        val msLeft = { until: Long -> TimeUnit.NANOSECONDS.toMillis(until - nanoTime()) }
        val ask = { msLeft(end).let { if (it <= 0) LinkProbe.UNKNOWN else io.ask(shortLink, it) } }
        if (askFirst) {
            when (ask()) {
                LinkProbe.GONE -> return null
                LinkProbe.UNKNOWN -> return "relay_unclear"
                LinkProbe.STILL_THERE -> Unit
            }
        }
        repeat(MAX_ASKS) {
            val event = io.queueDeleted(msLeft(waitEnd).coerceAtLeast(0))
            when (ask()) {
                LinkProbe.GONE -> return null
                LinkProbe.UNKNOWN -> return "relay_unclear"
                LinkProbe.STILL_THERE -> if (!event) return "relay_still_has_it"
            }
        }
        return "relay_still_has_it"
    }

    private fun notConfirmed(why: String): MyLinkRemoval {
        SecuredLog.w(SecuredLog.Ev.RESET, "my_link_not_removed_$why")
        return MyLinkRemoval.NOT_CONFIRMED
    }

    companion object {
        /** Questions to our relay after the first event, at most (the time limits end them sooner). */
        const val MAX_ASKS = 3

        /** The static rows of the table (class comment): settled, or the network work still to do. Pure. */
        fun plan(engine: Engine, onPhone: OnPhone, remembered: Remembered): Plan {
            when (engine) {
                Engine.NOT_READABLE -> return stop("engine_not_running")
                // No profile, so no link here; a remembered one can't be asked about without a running core.
                Engine.NO_PROFILE -> return if (remembered == Remembered.None) nothing("no_profile") else stop("no_profile_remembered")
                Engine.RUNNING -> Unit
            }
            if (onPhone == OnPhone.Unreadable) return stop("link_unreadable")
            val line = when (remembered) {
                Remembered.None -> null
                Remembered.Unreadable -> return stop("earlier_unreadable")
                is Remembered.Askable -> remembered.line
                is Remembered.NotAskable -> remembered.line
            }
            // The link still on this phone is its own row (its delete was refused): not an earlier one.
            val earlier = remembered.takeUnless { line == null || (onPhone is OnPhone.Present && sameLink(line, onPhone.key)) }
            if (earlier is Remembered.NotAskable) return stop("earlier_not_askable")
            val current = onPhone as? OnPhone.Present
            if (earlier == null && current == null) return nothing("no_link")
            return Plan.Work((earlier as? Remembered.Askable)?.probe, current)
        }

        /** One link written two ways (a short link with or without its relay's query) or the very same string. */
        fun sameLink(a: String, b: String): Boolean = a == b || LinkChecker.sameShortLink(a, b)

        private fun nothing(why: String) = Plan.Settled(MyLinkRemoval.NONE, why)

        private fun stop(why: String) = Plan.Settled(MyLinkRemoval.NOT_CONFIRMED, why)
    }
}
