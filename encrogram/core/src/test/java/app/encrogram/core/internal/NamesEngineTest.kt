package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.api.MyName
import app.encrogram.core.api.NameLookup
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.SecuredError.Kind
import app.encrogram.core.backup.BackupWiring
import app.encrogram.core.internal.FakeCore.Companion.storeError
import app.encrogram.core.names.NamesClient
import app.encrogram.core.names.NamesHost
import app.encrogram.core.names.RequestedNameStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * `@names`, route A, through the engine with a fake names host ([FakeNamesHost]): the status, body cap, record parsing and
 * record check run on the production path. Lookups run on the names thread and need no chat core; [MyName] goes through
 * its states in order; the requested label is local, refused when invalid, and gone after "Reset Secured" and "Delete
 * Secured profile". Nothing about a name ever reaches the log.
 */
class NamesEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var h: EngineHarness
    private val host = FakeNamesHost()
    private val logs = CopyOnWriteArrayList<String>()

    private val labelFile get() = File(dir, "encrogram-secured/requested_name")

    @Before
    fun setUp() {
        SecuredLog.enabled = false
        SecuredLog.testSink = { logs.add(it) }
        dir = tmp.newFolder("nobackup")
    }

    @After
    fun tearDown() {
        try {
            if (::h.isInitialized) h.close()
        } finally {
            SecuredLog.testSink = null
        }
        // The canary: no label, suffix, link key or relay host in any log line, whatever the test did.
        val leaks = logs.filter { line -> listOf("alice", "bob", SFX, MyLinkSamples.KEY, "nytmanager", "simplex").any { line.contains(it) } }
        assertTrue("logged: $leaks", leaks.isEmpty())
    }

    private fun harness(config: RelayConfig = NAMES_CONFIG, names: NamesHost? = host): EngineHarness =
        EngineHarness(dir, backup = BackupWiring({ null }, { PlainBox() }), namesHost = names, config = config).also { h = it }

    private fun running(config: RelayConfig = NAMES_CONFIG): EngineHarness = harness(config).also { it.startRunning() }

    private fun <T> answer(call: (Answer<T>) -> Unit): Answer<T> {
        val a = Answer<T>()
        call(a)
        h.awaitIdle()
        return a
    }

    private fun lookUp(input: String = "@alice") = answer<NameLookup> { h.engine.lookUpName(input, it) }

    private fun myName() = answer<MyName> { h.engine.myName(it) }

    private fun setLabel(label: String?) = answer<Unit> { h.engine.setRequestedName(label, it) }

    private fun hasMyLink() = h.core.exact("/_show_address 1", MyLinkSamples.shown())

    private fun record(name: String = "alice.$SFX", contact: String = MyLinkSamples.COMPACT_ADDRESS) = FakeNamesHost.Reply(
        200,
        """{"name":"$name","simplexContact":["$contact"],"simplexChannel":[],"nickname":"Alice","website":"","location":"",
           "owner":"","resolver":"","eth":null,"btc":null,"xmr":null,"dot":null}""",
    )

    // ---- lookUpName -----------------------------------------------------------------------------------------------------

    @Test
    fun aValidRecordIsFound_onTheNamesThread_withNoChatCore() {
        harness()
        host.reply = record()
        val a = lookUp("  @Alice ")
        assertEquals(NameLookup.Found("alice", MyLinkSamples.COMPACT_ADDRESS), a.value())
        assertEquals(listOf("alice.$SFX.json"), host.files)
        assertEquals(listOf("test-names"), host.threads)
        assertEquals(listOf("test-main"), a.threads)
        assertTrue("the engine was never started and the core never asked", h.core.calls.isEmpty())
        assertEquals(EngineState.NOT_STARTED, h.engine.state())
        assertTrue(logs.contains("NAMES kind=lookup_found"))
        // The link it hands out connects through the normal path.
        assertEquals(app.encrogram.core.api.LinkCheck.Approved, h.engine.checkLink((a.value() as NameLookup.Found).link))
    }

    @Test
    fun theFullFormAndTheAppSchemeLinkWorkToo() {
        harness()
        val app = "simplex:/a#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com"
        host.reply = record(contact = app)
        assertEquals(NameLookup.Found("alice", app), lookUp("alice.$SFX").value())
    }

    @Test
    fun notFoundIsFree() {
        harness()
        host.reply = FakeNamesHost.Reply(404)
        assertEquals(NameLookup.Free("alice"), lookUp().value())
        assertTrue(logs.contains("NAMES kind=lookup_free"))
    }

    @Test
    fun aRecordForAnotherNameIsRefused() {
        harness()
        host.reply = record(name = "bob.$SFX")
        assertRecordInvalid(lookUp())
        assertTrue(logs.contains("NAMES kind=lookup_fail_wrong_name"))
    }

    @Test
    fun aLinkOnAnotherRelayIsRefused() {
        harness()
        host.reply = record(contact = MyLinkSamples.FOREIGN_SHORT_ADDRESS)
        assertRecordInvalid(lookUp())
        assertTrue(logs.contains("NAMES kind=lookup_fail_foreign_link"))
    }

    @Test
    fun anInviteOrGroupLinkIsRefused() {
        harness()
        for (link in listOf(FakeCore.SHORT_INVITE, "https://encrogram.nytmanager.com/g#${MyLinkSamples.KEY}", MyLinkSamples.FULL_ADDRESS)) {
            host.reply = record(contact = link)
            assertRecordInvalid(lookUp())
        }
        assertEquals(3, logs.count { it == "NAMES kind=lookup_fail_not_a_contact_link" })
    }

    @Test
    fun anOversizedBodyIsRefused() {
        harness()
        val big = record().body + " ".repeat(NamesClient.MAX_BODY_BYTES)
        host.reply = FakeNamesHost.Reply(200, big, declared = false)
        assertRecordInvalid(lookUp())
        host.reply = FakeNamesHost.Reply(200, big, declared = true)
        assertRecordInvalid(lookUp())
        assertEquals(2, logs.count { it == "NAMES kind=lookup_fail_too_large n=200" })
    }

    @Test
    fun aBodyThatIsNotARecordIsRefused() {
        harness()
        host.reply = FakeNamesHost.Reply(200, "<html>hello</html>")
        assertRecordInvalid(lookUp())
    }

    @Test
    fun busyServerAndNoAnswerAreNetwork() {
        harness()
        host.reply = FakeNamesHost.Reply(429)
        assertEquals(Kind.NETWORK, lookUp().error().kind)
        assertEquals(ErrorMapper.NAMES_BUSY, lookUp().error().message)

        host.reply = FakeNamesHost.Reply(500)
        val server = lookUp().error()
        assertEquals(Kind.NETWORK, server.kind)
        assertTrue(server.message.contains("(error 500)"))

        host.reply = FakeNamesHost.Reply(302)
        assertEquals(Kind.NETWORK, lookUp().error().kind)

        host.reply = null
        val down = lookUp().error()
        assertEquals(Kind.NETWORK, down.kind)
        assertEquals(ErrorMapper.NAMES_NETWORK, down.message)
        assertTrue(logs.contains("NAMES kind=lookup_fail_busy n=429"))
        assertTrue(logs.contains("NAMES kind=lookup_fail_network"))
    }

    @Test
    fun whatIsNotANameNeverReachesTheHost() {
        harness()
        for (input in listOf("", "ab", "@", "al ice", "alice.other.com", MyLinkSamples.COMPACT_ADDRESS, "../alice", "a".repeat(64))) {
            val e = lookUp(input).error()
            assertEquals(input, Kind.INVALID_LINK, e.kind)
            assertEquals(ErrorMapper.NAME_INVALID, e.message)
        }
        assertTrue(host.files.isEmpty())
    }

    // ---- names off ----------------------------------------------------------------------------------------------------

    @Test
    fun withoutANamesHostEverythingIsOff() {
        harness(config = EngineHarness.CONFIG, names = null)
        assertFalse(h.engine.namesEnabled())
        assertNull(h.engine.namesSuffix())
        val e = lookUp().error()
        assertEquals(Kind.NOT_ALLOWED, e.kind)
        assertEquals(ErrorMapper.NAMES_OFF, e.message)
        // Off is known without the core: the engine isn't even running.
        assertEquals(MyName.Off, myName().value())
        assertEquals(Kind.NOT_ALLOWED, setLabel("alice").error().kind)
        h.startRunning()
        setLabel(null).value()
        assertFalse(labelFile.exists())
    }

    @Test
    fun anInvalidAddressOrSuffixTurnsNamesOff_evenWithAHost() {
        listOf(
            namesConfig(base = "http://encrogram.nytmanager.com/names/"),
            namesConfig(base = "https://encrogram.nytmanager.com/names"),
            namesConfig(base = "https://user@encrogram.nytmanager.com/names/"),
            namesConfig(suffix = "na_mes.example.com"),
            namesConfig(suffix = ""),
            namesConfig(base = null),
        ).forEachIndexed { i, config ->
            if (i > 0) h.close() // the last one is closed by tearDown
            harness(config = config)
            assertFalse("$config", h.engine.namesEnabled())
            assertEquals(Kind.NOT_ALLOWED, lookUp().error().kind)
        }
        assertTrue(host.files.isEmpty())
    }

    @Test
    fun withANamesHostTheSuffixIsKnown() {
        harness(config = namesConfig(suffix = "Names.Example.COM."))
        assertTrue(h.engine.namesEnabled())
        assertEquals(SFX, h.engine.namesSuffix())
    }

    // ---- myName ---------------------------------------------------------------------------------------------------------

    @Test
    fun myNameNeedsTheEngineOnceNamesAreOn() {
        harness()
        assertEquals(Kind.ENGINE_NOT_RUNNING, myName().error().kind)
        assertTrue(host.files.isEmpty())
    }

    @Test
    fun noPersonalLinkIsNoLink_withoutAskingTheHost() {
        running()
        h.core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        setLabel("alice").value()
        assertEquals(MyName.NoLink, myName().value())
        assertTrue(host.files.isEmpty())
        // A local read on the engine thread, never the network thread.
        assertEquals("test-engine", h.core.sent("/_show_address 1").last().thread)
    }

    @Test
    fun noLabelIsNone_withoutAskingTheHost() {
        running()
        hasMyLink()
        assertEquals(MyName.None, myName().value())
        assertTrue(host.files.isEmpty())
    }

    @Test
    fun anUnreadableAddressIsAnError() {
        running()
        h.core.exact("/_show_address 1", FakeCore.ERROR_UNKNOWN)
        setLabel("alice").value()
        assertEquals(Kind.ENGINE, myName().error().kind)
        assertTrue(host.files.isEmpty())
    }

    @Test
    fun aLabelNobodyHasYetIsRequested() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = FakeNamesHost.Reply(404)
        assertEquals(MyName.Requested("alice"), myName().value())
        assertEquals(listOf("alice.$SFX.json"), host.files)
        assertEquals(listOf("test-names"), host.threads)
        assertTrue(logs.contains("NAMES kind=my_name_requested"))
    }

    @Test
    fun aRecordPointingAtMyLinkIsActive_inEitherForm() {
        running()
        hasMyLink()
        setLabel("alice").value()
        for (link in listOf(MyLinkSamples.COMPACT_ADDRESS, MyLinkSamples.SHORT_ADDRESS, "simplex:/a#${MyLinkSamples.KEY}?h=encrogram.nytmanager.com")) {
            host.reply = record(contact = link)
            assertEquals(link, MyName.Active("alice"), myName().value())
        }
    }

    @Test
    fun aRecordPointingElsewhereIsElsewhere() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = record(contact = "https://encrogram.nytmanager.com/a#y7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789")
        assertEquals(MyName.Elsewhere("alice"), myName().value())
        // My link on another relay never matches a record (which is always on ours).
        h.core.exact("/_show_address 1", MyLinkSamples.shown(short = MyLinkSamples.FOREIGN_SHORT_ADDRESS))
        host.reply = record()
        assertEquals(MyName.Elsewhere("alice"), myName().value())
    }

    @Test
    fun myNameWithNoAnswerIsNetwork_andABodyThatIsNoRecordIsInvalid() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = null
        assertEquals(Kind.NETWORK, myName().error().kind)
        host.reply = FakeNamesHost.Reply(429)
        assertEquals(Kind.NETWORK, myName().error().kind)
        // Not a record at all (the client's own check, not the rules): still no usable answer.
        host.reply = FakeNamesHost.Reply(200, "<html>hello</html>")
        assertRecordInvalid(myName())
        assertEquals("alice", labelFile.readText())
    }

    @Test
    fun aRecordTheRulesRefuseIsElsewhereInMyName_whileLookUpStillFailsClosed() {
        // Changed on purpose (28 Nov 2026): it doesn't validly point at my link, so it isn't an error for myName.
        running()
        hasMyLink()
        setLabel("alice").value()
        for (bad in listOf(record(name = "bob.$SFX"), record(contact = MyLinkSamples.FOREIGN_SHORT_ADDRESS), record(contact = MyLinkSamples.FULL_ADDRESS))) {
            host.reply = bad
            assertEquals(MyName.Elsewhere("alice"), myName().value())
            assertRecordInvalid(lookUp())
        }
        assertEquals("kept", "alice", labelFile.readText())
    }

    // ---- an approved name, later removed (seen active) ----------------------------------------------------------------

    @Test
    fun anApprovedNameThatIsRemovedIsNone_neverWaitingForApprovalAgain() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = FakeNamesHost.Reply(404)
        assertEquals("not approved yet", MyName.Requested("alice"), myName().value())
        host.reply = record()
        assertEquals(MyName.Active("alice"), myName().value())
        assertEquals("seen active, in the same file", "alice\nactive", labelFile.readText())
        assertTrue(logs.contains("NAMES kind=requested_seen_active"))

        // The owner removed it: not "waiting for approval", and the label is forgotten.
        host.reply = FakeNamesHost.Reply(404)
        assertEquals(MyName.None, myName().value())
        assertFalse(labelFile.exists())
        assertTrue(logs.contains("NAMES kind=requested_removed"))
        val asked = host.files.size
        assertEquals(MyName.None, myName().value())
        assertEquals("nothing left to look up", asked, host.files.size)
    }

    @Test
    fun aNameSeenActiveThenElsewhereIsForgottenOnceItIsFree() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = record()
        assertEquals(MyName.Active("alice"), myName().value())
        host.reply = record(contact = OTHER_LINK)
        assertEquals(MyName.Elsewhere("alice"), myName().value())
        assertEquals("alice\nactive", labelFile.readText())
        host.reply = FakeNamesHost.Reply(404)
        assertEquals(MyName.None, myName().value())
        assertFalse(labelFile.exists())
    }

    @Test
    fun aNewRequestStartsOver() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = record()
        assertEquals(MyName.Active("alice"), myName().value())
        setLabel("bob").value()
        host.reply = FakeNamesHost.Reply(404)
        assertEquals(MyName.Requested("bob"), myName().value())
        // Asking again for a label once seen: waiting for approval again, not removed.
        setLabel("alice").value()
        assertEquals(MyName.Requested("alice"), myName().value())
    }

    @Test
    fun forgettingTheLabelInEveryStateThatHoldsOneLeavesNone() {
        running()
        val paths = listOf(
            listOf(FakeNamesHost.Reply(404) to MyName.Requested("alice")),
            listOf(record() to MyName.Active("alice")),
            listOf(record(contact = OTHER_LINK) to MyName.Elsewhere("alice")),
            listOf(record(name = "bob.$SFX") to MyName.Elsewhere("alice")),
            listOf(record() to MyName.Active("alice"), record() to MyName.Active("alice")),
            listOf(record() to MyName.Active("alice"), record(contact = OTHER_LINK) to MyName.Elsewhere("alice")),
            listOf(record() to MyName.Active("alice"), record(name = "bob.$SFX") to MyName.Elsewhere("alice")),
        )
        for (path in paths) {
            hasMyLink()
            setLabel("alice").value()
            for ((reply, state) in path) {
                host.reply = reply
                assertEquals("$path", state, myName().value())
            }
            setLabel(null).value()
            assertFalse("$path", labelFile.exists())
            val asked = host.files.size
            host.reply = record()
            assertEquals("$path", MyName.None, myName().value())
            h.core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
            assertEquals("$path", MyName.NoLink, myName().value())
            assertEquals("the host isn't asked about a forgotten label", asked, host.files.size)
        }
    }

    @Test
    fun aResetWhileTheRecordIsReadWritesNothingIntoTheNextProfile() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = record()
        val gate = CountDownLatch(1)
        host.gate = gate
        val name = Answer<MyName>()
        h.engine.myName(name)
        h.waitFor("the lookup") { host.files.size == 1 }

        val reset = Answer<Unit>()
        h.engine.resetSecured(reset)
        h.waitFor("the reset", 10_000) { reset.results.isNotEmpty() }
        reset.value()
        gate.countDown()
        h.waitFor("the answer") { name.results.isNotEmpty() }
        h.awaitIdle()
        assertFalse("not marked seen in the new profile's folder", labelFile.exists())
    }

    @Test
    fun aNewRequestWhileTheRecordIsReadIsNotWrittenOver() {
        running()
        hasMyLink()
        setLabel("alice").value()
        host.reply = record()
        val gate = CountDownLatch(1)
        host.gate = gate
        val name = Answer<MyName>()
        h.engine.myName(name)
        h.waitFor("the lookup") { host.files.size == 1 }

        val bob = Answer<Unit>()
        h.engine.setRequestedName("bob", bob)
        h.waitFor("the new request") { bob.results.isNotEmpty() }
        gate.countDown()
        h.waitFor("the answer") { name.results.isNotEmpty() }
        h.awaitIdle()
        assertEquals("bob's request, not marked seen for alice's record", "bob", labelFile.readText())
    }

    // ---- setRequestedName -----------------------------------------------------------------------------------------------

    @Test
    fun theRequestedLabelIsStoredAndForgotten() {
        running()
        hasMyLink()
        setLabel("alice").value()
        assertEquals("alice", labelFile.readText())
        assertTrue("next to the databases, in the no-backup folder", labelFile.canonicalPath.startsWith(dir.canonicalPath))

        setLabel(null).value()
        assertFalse(labelFile.exists())
        assertEquals(MyName.None, myName().value())
        // Forgetting twice is fine.
        setLabel(null).value()
    }

    @Test
    fun anInvalidLabelIsRefusedAndChangesNothing() {
        running()
        setLabel("alice").value()
        for (bad in listOf("Alice", "@alice", "alice.$SFX", "ab", "", "a--b", "al/ce", " alice")) {
            val e = setLabel(bad).error()
            assertEquals(bad, Kind.INVALID_LINK, e.kind)
            assertEquals(ErrorMapper.NAME_INVALID, e.message)
        }
        assertEquals("alice", labelFile.readText())
    }

    @Test
    fun aLabelIsStoredOnlyWhileTheEngineRuns() {
        harness()
        assertEquals(Kind.ENGINE_NOT_RUNNING, setLabel("alice").error().kind)
        assertFalse(labelFile.exists())
    }

    @Test
    fun aDamagedLabelFileReadsAsNone() {
        running()
        hasMyLink()
        labelFile.parentFile!!.mkdirs()
        labelFile.writeText("../../etc")
        assertEquals(MyName.None, myName().value())
        assertNull(RequestedNameStore(labelFile).get())
    }

    @Test
    fun resetSecuredForgetsTheLabel() {
        running()
        setLabel("alice").value()
        assertTrue(labelFile.exists())
        val a = Answer<Unit>()
        h.engine.resetSecured(a)
        h.waitFor("the reset", 10_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        a.value()
        assertFalse(labelFile.exists())
        assertNull(RequestedNameStore(labelFile).get())
        assertEquals(EngineState.NEEDS_PROFILE, h.engine.state())
        // With no profile there is nothing to store it for.
        assertEquals(Kind.NO_PROFILE, setLabel("alice").error().kind)
        assertFalse(labelFile.exists())
    }

    @Test
    fun deleteSecuredProfileForgetsTheLabel() {
        running()
        setLabel("alice").value()
        h.core.exact("/_show_address 1", storeError("userContactLinkNotFound"))
        val a = Answer<Unit>()
        h.engine.deleteSecured(a)
        h.waitFor("the delete", 10_000) { a.results.isNotEmpty() }
        h.awaitIdle()
        a.value()
        assertFalse(labelFile.exists())
    }

    private fun assertRecordInvalid(a: Answer<*>) {
        val e = a.error()
        assertEquals(Kind.INVALID_LINK, e.kind)
        assertEquals(ErrorMapper.NAME_RECORD_INVALID, e.message)
    }

    companion object {
        const val SFX = "names.example.com"
        const val OTHER_LINK = "https://encrogram.nytmanager.com/a#y7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"
        const val BASE = "https://encrogram.nytmanager.com/names/"

        fun namesConfig(base: String? = BASE, suffix: String? = SFX) = EngineHarness.CONFIG.let {
            RelayConfig(it.smpServers, it.xftpServers, it.allowedHosts, null, base, suffix)
        }

        val NAMES_CONFIG = namesConfig()
    }
}

/**
 * Our names host as the engine sees it ([NamesHost]): each GET answers [reply] (null: no answer at all), and every file
 * asked for is kept with the thread that asked.
 */
internal class FakeNamesHost : NamesHost {
    /** A status and a body; [declared] false: no length header (a chunked reply), so only the read cap stops a big body. */
    class Reply(val code: Int, val body: String? = null, val declared: Boolean = true)

    @Volatile var reply: Reply? = Reply(404)
    /** When set, each GET waits for it (a slow host) once it is counted in [files]. */
    @Volatile var gate: CountDownLatch? = null
    val files = CopyOnWriteArrayList<String>()
    val threads = CopyOnWriteArrayList<String>()

    override fun <T> get(fileName: String, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T {
        files.add(fileName)
        threads.add(Thread.currentThread().name)
        gate?.let { check(it.await(10, TimeUnit.SECONDS)) { "gate never opened" } }
        val r = reply ?: throw IOException("no answer")
        val bytes = r.body?.toByteArray()
        val declared = if (r.declared && bytes != null) bytes.size.toLong() else -1L
        return read(r.code, declared, if (r.code == 200) bytes?.inputStream() else null)
    }
}
