package app.encrogram.core.internal

import app.encrogram.core.api.LinkCheck
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.internal.AddressJson.LinkProbe
import app.encrogram.core.internal.DeleteLinkStep.Engine
import app.encrogram.core.internal.DeleteLinkStep.OnPhone
import app.encrogram.core.internal.DeleteLinkStep.Plan
import app.encrogram.core.internal.DeleteLinkStep.Remembered
import app.encrogram.core.internal.MyLinkRemoval.DELETED
import app.encrogram.core.internal.MyLinkRemoval.NONE
import app.encrogram.core.internal.MyLinkRemoval.NOT_CONFIRMED
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * "Delete Secured profile" step 1 as one decision table ([DeleteLinkStep]): every static row ([DeleteLinkStep.plan]),
 * then every network row through a scripted [DeleteLinkStep.Io] whose call log proves what was (and wasn't) sent, asked
 * or remembered. Time is a fake clock: a wait with no event moves it by the whole wait.
 */
class DeleteLinkStepTest {

    private val logs = CopyOnWriteArrayList<String>()

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { logs.add(it) }
    }

    @After
    fun tearDown() {
        SecuredLog.testSink = null
        assertTrue("a link in the log: $logs", logs.none { it.contains(MyLinkSamples.KEY) || it.contains(OTHER_KEY) })
    }

    // ---- the static rows ([DeleteLinkStep.plan]) -------------------------------------------------------------------------

    private val askable = OnPhone.Present(A, A)
    private val notAskable = OnPhone.Present(FOREIGN, null)
    private val phones = listOf(OnPhone.None, OnPhone.Unreadable, askable, notAskable)
    private val memories = listOf(
        Remembered.None, Remembered.Unreadable, Remembered.Askable(A, A), Remembered.Askable(A_COMPACT, A),
        Remembered.Askable(B, B), Remembered.NotAskable(FOREIGN), Remembered.NotAskable(FULL),
    )

    private fun stop(why: String) = Plan.Settled(NOT_CONFIRMED, why)
    private fun nothing(why: String) = Plan.Settled(NONE, why)

    /** A [Plan.Work] as a comparable triple: the earlier probe, the current link's key and probe. */
    private fun Plan.shape(): Any = when (this) {
        is Plan.Settled -> this
        is Plan.Work -> Triple(earlier, current?.key, current?.probe)
    }

    @Test
    fun aProfileThatCantBeReadIsNeverNone() {
        for (p in phones) for (m in memories) {
            assertEquals("$p $m", stop("engine_not_running"), DeleteLinkStep.plan(Engine.NOT_READABLE, p, m))
        }
    }

    @Test
    fun noProfileIsNoneOnlyWithNothingRemembered() {
        for (p in phones) {
            assertEquals(nothing("no_profile"), DeleteLinkStep.plan(Engine.NO_PROFILE, p, Remembered.None))
            for (m in memories - Remembered.None) {
                assertEquals("$p $m", stop("no_profile_remembered"), DeleteLinkStep.plan(Engine.NO_PROFILE, p, m))
            }
        }
    }

    @Test
    fun everyRunningRow() {
        val rows = listOf(
            // link on phone, remembered -> plan
            Triple(OnPhone.None, Remembered.None, nothing("no_link")),
            Triple(OnPhone.None, Remembered.Unreadable, stop("earlier_unreadable")),
            Triple(OnPhone.None, Remembered.Askable(A, A), Triple(A, null, null)),
            Triple(OnPhone.None, Remembered.Askable(B, B), Triple(B, null, null)),
            Triple(OnPhone.None, Remembered.NotAskable(FOREIGN), stop("earlier_not_askable")),
            Triple(OnPhone.None, Remembered.NotAskable(FULL), stop("earlier_not_askable")),

            Triple(OnPhone.Unreadable, Remembered.None, stop("link_unreadable")),
            Triple(OnPhone.Unreadable, Remembered.Unreadable, stop("link_unreadable")),
            Triple(OnPhone.Unreadable, Remembered.Askable(A, A), stop("link_unreadable")),
            Triple(OnPhone.Unreadable, Remembered.NotAskable(FOREIGN), stop("link_unreadable")),

            Triple(askable, Remembered.None, Triple(null, A, A)),
            Triple(askable, Remembered.Unreadable, stop("earlier_unreadable")),
            // The remembered link is the one still here (its delete was refused), in either form: its own row.
            Triple(askable, Remembered.Askable(A, A), Triple(null, A, A)),
            Triple(askable, Remembered.Askable(A_COMPACT, A), Triple(null, A, A)),
            // Another link remembered: it goes first.
            Triple(askable, Remembered.Askable(B, B), Triple(B, A, A)),
            Triple(askable, Remembered.NotAskable(FOREIGN), stop("earlier_not_askable")),
            Triple(askable, Remembered.NotAskable(FULL), stop("earlier_not_askable")),

            Triple(notAskable, Remembered.None, Triple(null, FOREIGN, null)),
            Triple(notAskable, Remembered.Unreadable, stop("earlier_unreadable")),
            Triple(notAskable, Remembered.Askable(A, A), Triple(A, FOREIGN, null)),
            // Its own marker: the link is still here, so its delete is sent again (and still can't be proven).
            Triple(notAskable, Remembered.NotAskable(FOREIGN), Triple(null, FOREIGN, null)),
            Triple(notAskable, Remembered.NotAskable(FULL), stop("earlier_not_askable")),
        )
        for ((p, m, expected) in rows) assertEquals("$p $m", expected, DeleteLinkStep.plan(Engine.RUNNING, p, m).shape())
        // Every combination is in the table, so a new input kind can't slip through untested.
        val covered = rows.map { it.first to it.second::class }.toSet()
        for (p in phones) for (m in memories) {
            if (p == OnPhone.Unreadable) continue   // settled by the link alone, checked for four memories above
            assertTrue("$p $m", (p to m::class) in covered)
        }
    }

    @Test
    fun sameLinkIsOneLinkWrittenTwoWaysOrTheSameString() {
        assertTrue(DeleteLinkStep.sameLink(A, A_COMPACT))
        assertTrue(DeleteLinkStep.sameLink(FULL, FULL))
        assertFalse(DeleteLinkStep.sameLink(A, B))
        assertFalse(DeleteLinkStep.sameLink(A, FOREIGN))
        assertFalse(DeleteLinkStep.sameLink(FULL, A))
    }

    // ---- the whole step through [Io]: inputs read, nothing sent unless a network row says so -----------------------------

    @Test
    fun theStaticRowsContactNoRelayAndRememberNothing() {
        val cases = listOf(
            Io(engine = Engine.NOT_READABLE, link = shown(A)),
            Io(engine = Engine.NO_PROFILE, memory = PendingLinkDelete.Read.Link(A)),
            Io(link = StoredLink.Unreadable),
            Io(link = StoredLink.Present(null, null)),
            Io(memory = PendingLinkDelete.Read.Unreadable),
            Io(link = shown(A), memory = PendingLinkDelete.Read.Link(FOREIGN)),
            Io(memory = PendingLinkDelete.Read.Link(FULL)),
        )
        for (io in cases) {
            assertEquals("$io", NOT_CONFIRMED, io.run())
            assertEquals("only read: ${io.calls}", listOf("phone", "remembered"), io.calls)
        }
        for (io in listOf(Io(engine = Engine.NO_PROFILE), Io())) {
            assertEquals(NONE, io.run())
            assertEquals(listOf("phone", "remembered"), io.calls)
        }
    }

    @Test
    fun offlineOrOurRelayNotAnsweringSendsNothing() {
        val offline = Io(link = shown(A), online = false)
        assertEquals(NOT_CONFIRMED, offline.run())
        assertEquals(listOf("phone", "remembered", "online"), offline.calls)
        val silent = Io(memory = PendingLinkDelete.Read.Link(A), relay = false)
        assertEquals(NOT_CONFIRMED, silent.run())
        assertEquals(listOf("phone", "remembered", "online", "relay_test"), silent.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_offline"))
        assertTrue(logs.contains("RESET kind=my_link_not_removed_relay_unreachable"))
    }

    @Test
    fun aLiveLinkOnOurRelayIsDeletedThenProvenAfterTheFirstEvent() {
        val io = Io(link = shown(A), events = listOf(true), answers = listOf(LinkProbe.GONE))
        assertEquals(DELETED, io.run())
        assertEquals(
            listOf("phone", "remembered", "online", "relay_test", "remember", "delete", "wait", "ask", "forget"),
            io.calls,
        )
        assertEquals("remembered as our relay's short form", listOf(A), io.remembered)
        assertEquals(listOf(A), io.asked)
        assertTrue(logs.contains("RESET kind=my_link_removed"))
    }

    @Test
    fun anEventFromAnotherDeletionIsNotProofButTheNextOneCanBe() {
        val io = Io(link = shown(A), events = listOf(true, true), answers = listOf(LinkProbe.STILL_THERE, LinkProbe.GONE))
        assertEquals(DELETED, io.run())
        assertEquals(2, io.asked.size)
    }

    @Test
    fun noEventInTimeIsOneLastQuestion() {
        val gone = Io(link = shown(A), answers = listOf(LinkProbe.GONE))
        assertEquals(DELETED, gone.run())
        assertEquals("asked once, when the wait was over", 1, gone.asked.size)
        assertEquals(WAIT_MS, gone.waited.single())

        val still = Io(link = shown(A), answers = listOf(LinkProbe.STILL_THERE))
        assertEquals(NOT_CONFIRMED, still.run())
        assertEquals(1, still.asked.size)
        assertFalse("remembered for the next try", "forget" in still.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_relay_still_has_it"))
    }

    @Test
    fun anyOtherAnswerIsNotProof() {
        val io = Io(link = shown(A), events = listOf(true), answers = listOf(LinkProbe.UNKNOWN))
        assertEquals(NOT_CONFIRMED, io.run())
        assertFalse("forget" in io.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_relay_unclear"))
    }

    @Test
    fun theQuestionsEndWithTheTimeLimit() {
        // An event after every answer, and the relay never deleting: bounded by MAX_ASKS.
        val io = Io(link = shown(A), events = List(10) { true }, answers = listOf(LinkProbe.STILL_THERE))
        assertEquals(NOT_CONFIRMED, io.run())
        assertEquals(DeleteLinkStep.MAX_ASKS, io.asked.size)
        // No time left for a question: nothing proven, and nothing asked.
        val late = Io(link = shown(A), answers = listOf(LinkProbe.GONE), slowWaits = true)
        assertEquals(NOT_CONFIRMED, late.run())
        assertTrue(late.asked.isEmpty())
    }

    @Test
    fun nothingIsSentUnlessItIsRememberedFirst() {
        val io = Io(link = shown(A), canRemember = false)
        assertEquals(NOT_CONFIRMED, io.run())
        assertFalse("delete" in io.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_not_remembered"))
    }

    @Test
    fun aRefusedDeleteKeepsTheMemoryAndIsNotWaitedOn() {
        val io = Io(link = shown(A), deletes = false)
        assertEquals(NOT_CONFIRMED, io.run())
        assertEquals(listOf("phone", "remembered", "online", "relay_test", "remember", "delete"), io.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_delete_refused"))
    }

    @Test
    fun aMemoryThatCantBeForgottenIsNotProof() {
        val io = Io(link = shown(A), events = listOf(true), answers = listOf(LinkProbe.GONE), canForget = false)
        assertEquals(NOT_CONFIRMED, io.run())
        assertTrue(logs.contains("RESET kind=my_link_not_removed_not_forgotten"))
    }

    @Test
    fun aLinkThatCantBeAskedAboutIsSentRememberedAndNeverProven() {
        for ((link, key) in listOf(shown(FOREIGN) to FOREIGN, StoredLink.Present(null, FULL) to FULL)) {
            val io = Io(link = link, events = listOf(true), answers = listOf(LinkProbe.GONE))
            assertEquals(NOT_CONFIRMED, io.run())
            assertEquals(listOf("phone", "remembered", "online", "relay_test", "remember", "delete"), io.calls)
            assertEquals("a marker the next try finds", listOf(key), io.remembered)
            assertTrue("never asked", io.asked.isEmpty())
        }
        assertTrue(logs.contains("RESET kind=my_link_not_removed_not_askable"))
    }

    @Test
    fun aRememberedLinkIsAskedAboutFirst() {
        val io = Io(memory = PendingLinkDelete.Read.Link(A), answers = listOf(LinkProbe.GONE))
        assertEquals(DELETED, io.run())
        assertEquals(listOf("phone", "remembered", "online", "relay_test", "ask", "forget"), io.calls)
        assertTrue("no wait before the first question", io.waited.isEmpty())
    }

    @Test
    fun aRememberedLinkStillThereIsAskedOnceMoreAfterTheWait() {
        val gone = Io(memory = PendingLinkDelete.Read.Link(A), answers = listOf(LinkProbe.STILL_THERE, LinkProbe.GONE))
        assertEquals(DELETED, gone.run())
        assertEquals(listOf("phone", "remembered", "online", "relay_test", "ask", "wait", "ask", "forget"), gone.calls)

        val still = Io(memory = PendingLinkDelete.Read.Link(A), answers = listOf(LinkProbe.STILL_THERE))
        assertEquals(NOT_CONFIRMED, still.run())
        assertEquals(2, still.asked.size)
        assertFalse("forget" in still.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_earlier_relay_still_has_it"))

        val unclear = Io(memory = PendingLinkDelete.Read.Link(A), answers = listOf(LinkProbe.UNKNOWN))
        assertEquals(NOT_CONFIRMED, unclear.run())
        assertEquals("no wait after an answer that proves nothing", 1, unclear.asked.size)
    }

    @Test
    fun anEarlierLinkGoesBeforeTheOneOnThisPhone() {
        val io = Io(link = shown(A), memory = PendingLinkDelete.Read.Link(B), events = listOf(true), answers = listOf(LinkProbe.GONE))
        assertEquals(DELETED, io.run())
        assertEquals(
            listOf("phone", "remembered", "online", "relay_test", "ask", "forget", "remember", "delete", "wait", "ask", "forget"),
            io.calls,
        )
        assertEquals(listOf(B, A), io.asked)

        // Still there: the link on this phone isn't touched, and the earlier one stays remembered.
        val stuck = Io(link = shown(A), memory = PendingLinkDelete.Read.Link(B), answers = listOf(LinkProbe.STILL_THERE))
        assertEquals(NOT_CONFIRMED, stuck.run())
        assertFalse("remember" in stuck.calls || "delete" in stuck.calls || "forget" in stuck.calls)
    }

    @Test
    fun theLinkStillHereIsSentAgainNotAskedAboutFirst() {
        val io = Io(link = shown(A), memory = PendingLinkDelete.Read.Link(A_COMPACT), events = listOf(true), answers = listOf(LinkProbe.GONE))
        assertEquals(DELETED, io.run())
        assertEquals(
            listOf("phone", "remembered", "online", "relay_test", "remember", "delete", "wait", "ask", "forget"),
            io.calls,
        )
    }

    @Test
    fun aRememberedLinkIsJudgedByTheConfigItIsReadWith() {
        // The relay the link was made on is no longer ours: the same remembered line can't be asked about any more.
        val moved = Io(memory = PendingLinkDelete.Read.Link(A), config = MOVED)
        assertEquals(NOT_CONFIRMED, moved.run())
        assertEquals(listOf("phone", "remembered"), moved.calls)
        assertTrue(logs.contains("RESET kind=my_link_not_removed_earlier_not_askable"))
        // And a live link there is sent, remembered, never asked about.
        val live = Io(link = shown(A), config = MOVED)
        assertEquals(NOT_CONFIRMED, live.run())
        assertTrue(live.asked.isEmpty())
        assertEquals(listOf(A), live.remembered)
    }

    @Test
    fun theStepNeverLogsALink() {
        Io(link = shown(A), memory = PendingLinkDelete.Read.Link(B), answers = listOf(LinkProbe.STILL_THERE)).run()
        assertNull(logs.firstOrNull { it.contains("nytmanager") })
    }

    /** A scripted engine for the step: inputs as given, every call logged in order. */
    private class Io(
        val engine: Engine = Engine.RUNNING,
        val link: StoredLink = StoredLink.None,
        val memory: PendingLinkDelete.Read = PendingLinkDelete.Read.None,
        val online: Boolean = true,
        val relay: Boolean = true,
        val canRemember: Boolean = true,
        val canForget: Boolean = true,
        val deletes: Boolean = true,
        /** Each wait's outcome in turn (true: an event came); none left: the wait runs out. */
        events: List<Boolean> = emptyList(),
        /** Each answer in turn, the last for good. */
        answers: List<LinkProbe> = listOf(LinkProbe.UNKNOWN),
        /** Each wait takes the whole question time too, so no question is left in time. */
        val slowWaits: Boolean = false,
        val config: RelayConfig = EngineHarness.CONFIG,
    ) : DeleteLinkStep.Io {
        val calls = ArrayList<String>()
        val remembered = ArrayList<String>()
        val asked = ArrayList<String>()
        val waited = ArrayList<Long>()
        private val events = ArrayDeque(events)
        private val answers = ArrayDeque(answers)
        private var now = 0L

        fun run(): MyLinkRemoval = DeleteLinkStep(this, WAIT_MS, LAST_ASK_MS) { now }.run()

        override fun phone(): DeleteLinkStep.Phone {
            calls.add("phone")
            return DeleteLinkStep.Phone(engine, if (engine == Engine.RUNNING) link else StoredLink.None)
        }

        override fun remembered(): PendingLinkDelete.Read {
            calls.add("remembered")
            return memory
        }

        /** The engine's own check ([SimplexSecuredEngine.ourShortLink]) against [config]. */
        override fun ourShortLink(link: String?): String? {
            val short = link?.takeIf { LinkChecker.isShortContactLink(it) } ?: return null
            val a = LinkChecker.analyze(LinkChecker.expand(short, config.smpServers), config.allowedHosts, config.smpServers)
            return a.normalized?.takeIf { a.result == LinkCheck.Approved }
        }

        override fun online(): Boolean {
            calls.add("online")
            return online
        }

        override fun relayAnswers(): Boolean {
            calls.add("relay_test")
            return relay
        }

        override fun remember(link: String): Boolean {
            calls.add("remember")
            if (canRemember) remembered.add(link)
            return canRemember
        }

        override fun forget(): Boolean {
            calls.add("forget")
            return canForget
        }

        override fun deleteLink(): Boolean {
            calls.add("delete")
            return deletes
        }

        override fun ask(shortLink: String, timeoutMs: Long): LinkProbe {
            calls.add("ask")
            asked.add(shortLink)
            return if (answers.size > 1) answers.removeFirst() else answers.first()
        }

        override fun queueDeleted(timeoutMs: Long): Boolean {
            calls.add("wait")
            waited.add(timeoutMs)
            val event = events.removeFirstOrNull() ?: false
            if (!event) now += ms(timeoutMs)
            if (slowWaits) now += ms(WAIT_MS + LAST_ASK_MS)
            return event
        }

        override fun toString() = "Io(engine=$engine, link=$link, memory=$memory)"

        private fun ms(v: Long) = v * 1_000_000
    }

    private companion object {
        const val WAIT_MS = 20_000L
        const val LAST_ASK_MS = 10_000L
        val A = MyLinkSamples.SHORT_ADDRESS
        val A_COMPACT = MyLinkSamples.COMPACT_ADDRESS
        const val OTHER_KEY = "y7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"
        val B = "https://encrogram.nytmanager.com/a#$OTHER_KEY?p=5223&c=7fc79ge_ADax0g_Lwu6YYwI1hFH6KwOG0y11w1YVORg"
        val FOREIGN = MyLinkSamples.FOREIGN_SHORT_ADDRESS
        val FULL = MyLinkSamples.FULL_ADDRESS

        /** Our relays moved to another host: links made on the old one are another relay's now. */
        val MOVED = RelayConfig(listOf("smp://fp@new-relay.example.com:5223"), EngineHarness.CONFIG.xftpServers, listOf("new-relay.example.com"))

        fun shown(short: String) = StoredLink.Present(short, FULL)
    }
}
