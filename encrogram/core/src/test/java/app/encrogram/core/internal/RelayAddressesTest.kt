package app.encrogram.core.internal

import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.RelayGrant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G3: the plan's passwords written into our build's relay addresses ([RelayAddresses]). Pure. */
class RelayAddressesTest {

    private val smp = PlanTestData.BARE_SMP
    private val xftp = PlanTestData.BARE_XFTP

    @Test
    fun aNullPasswordLeavesTheAddressAsWritten() {
        assertEquals(smp, RelayAddresses.withPassword(smp, null))
        // An address that already carries one (OPEN builds) is handed over untouched too.
        assertEquals(Samples.SMP, RelayAddresses.withPassword(Samples.SMP, null))
    }

    @Test
    fun aPasswordGoesBetweenTheFingerprintAndTheHost() {
        assertEquals(
            "smp://7fc79ge_ADax0g_Lwu6YYwI1hFH6KwOG0y11w1YVORg=:p4ss-W0rd@encrogram.nytmanager.com:5223",
            RelayAddresses.withPassword(smp, "p4ss-W0rd"),
        )
        assertEquals(
            "xftp://sySVgvyI926QYrbpVtwz-SqLumN-LcYUKRFBYBW-5bM=:x@engrogramapi.nytmanager.com:5443",
            RelayAddresses.withPassword(xftp, "x"),
        )
    }

    @Test
    fun hostsAndPortStayExactlyAsWritten() {
        val multi = "smp://abc=@a.example.com,b.example.com"
        assertEquals("smp://abc=:pw@a.example.com,b.example.com", RelayAddresses.withPassword(multi, "pw"))
        val out = RelayAddresses.withPassword(multi, "pw")!!
        assertTrue(ServerAddress.parse(out)!!.sameRelayExact(ServerAddress.parse(multi)!!))
    }

    @Test
    fun aPasswordAlreadyWrittenIsReplaced() {
        val out = RelayAddresses.withPassword(Samples.SMP, "fresh")!!
        assertEquals("fresh", RelayAddresses.passwordOf(out))
        assertFalse(out.contains("secretpass"))
    }

    @Test
    fun passwordsTheCoreCantReadAreRefused() {
        for (bad in listOf("", "with space", "a@b", "a:b", "a/b", "tab\tin", "café", "x".repeat(RelayAddresses.MAX_PASSWORD + 1))) {
            assertFalse(bad, RelayAddresses.validPassword(bad))
            assertNull(bad, RelayAddresses.withPassword(smp, bad))
        }
        assertTrue(RelayAddresses.validPassword("!#\$%&'()*+,-.;<=>?[]^_`{|}~AZaz09"))
        assertTrue(RelayAddresses.validPassword("x".repeat(RelayAddresses.MAX_PASSWORD)))
    }

    @Test
    fun anAddressThatDoesNotParseGetsNoPassword() {
        assertNull(RelayAddresses.withPassword("not an address", "pw"))
        assertNull(RelayAddresses.withPassword("https://example.com", "pw"))
    }

    @Test
    fun passwordOfReadsOnlyTheAuthPart() {
        assertEquals("secretpass", RelayAddresses.passwordOf(Samples.SMP))
        assertNull(RelayAddresses.passwordOf(smp))
        assertNull(RelayAddresses.passwordOf("smp://abc=:@host.example.com"))
        assertNull(RelayAddresses.passwordOf(null))
        assertTrue(RelayAddresses.hasPassword(Samples.XFTP))
        assertFalse(RelayAddresses.hasPassword(xftp))
    }

    @Test
    fun effectiveAddressesTakeEachProtocolsOwnPassword() {
        val config = RelayConfig(listOf(smp), listOf(xftp), listOf("encrogram.nytmanager.com"))
        val e = RelayAddresses.effective(config, RelayGrant("s1", "x1", PlanLimits.OPEN))!!
        assertEquals(listOf("s1"), e.smp.map { RelayAddresses.passwordOf(it) })
        assertEquals(listOf("x1"), e.xftp.map { RelayAddresses.passwordOf(it) })
        // A guest pass: no file password, so the file relay refuses uploads; the chat relay still gets its own.
        val guest = RelayAddresses.effective(config, RelayGrant("s1", null, PlanLimits.NONE))!!
        assertEquals(listOf(xftp), guest.xftp)
        assertEquals(listOf("s1"), guest.smp.map { RelayAddresses.passwordOf(it) })
    }

    @Test
    fun oneUnreadablePasswordMakesNoAddressesAtAll() {
        val config = RelayConfig(listOf(smp), listOf(xftp), listOf("encrogram.nytmanager.com"))
        assertNull(RelayAddresses.effective(config, RelayGrant("ok", "not ok", PlanLimits.OPEN)))
    }

    @Test
    fun theResultNeverPrintsAnAddress() {
        val config = RelayConfig(listOf(smp), listOf(xftp), listOf("encrogram.nytmanager.com"))
        val text = RelayAddresses.effective(config, RelayGrant("TOPSECRET", "TOPSECRET", PlanLimits.OPEN)).toString()
        assertFalse(text.contains("TOPSECRET"))
        assertFalse(text.contains("nytmanager"))
        assertEquals("Effective(smp=1, xftp=1)", text)
    }
}

/** Shared by the G3 tests: our sample relays as a gate-on build writes them (no password). */
internal object PlanTestData {
    val BARE_SMP: String = Samples.SMP.replace(":secretpass@", "@")
    val BARE_XFTP: String = Samples.XFTP.replace(":secretpass@", "@")
    val PLAN_CONFIG = RelayConfig(listOf(BARE_SMP), listOf(BARE_XFTP), EngineHarness.CONFIG.allowedHosts)
}
