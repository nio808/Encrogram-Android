package app.encrogram.core.internal

import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.RelayConfig
import app.encrogram.core.api.RelayGrant
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G3: [ServerConfigPlanner] with the plan's passwords: the build check, the update and the read-back proof. Pure. */
class ServerConfigPlannerPlanTest {

    private val config = PlanTestData.PLAN_CONFIG
    private val relays = RelayAddresses.effective(config, RelayGrant("s3cret", "f1les", PlanLimits.OPEN))!!

    private fun body(raw: String): JSONObject = (CoreJson.parseReply(raw) as CoreReply.Result).body

    /** A `userServers` body whose custom group is what [update] set (the core's read-back), next to a disabled operator. */
    private fun storedAs(update: JSONArray): JSONObject = JSONObject()
        .put("type", "userServers")
        .put("userServers", JSONArray().put(JSONObject(OP_DISABLED)).put(update.getJSONObject(0)))

    @Test
    fun aGateOnBuildMayHoldNoPassword() {
        assertNull(ServerConfigPlanner.configProblem(config, fromPlan = true))
        assertEquals("password_in_build", ServerConfigPlanner.configProblem(EngineHarness.CONFIG, fromPlan = true))
        val xftpOnly = RelayConfig(listOf(PlanTestData.BARE_SMP), listOf(Samples.XFTP), config.allowedHosts)
        assertEquals("password_in_build", ServerConfigPlanner.configProblem(xftpOnly, fromPlan = true))
        // No plan gate: passwords in the build are how it always worked.
        assertNull(ServerConfigPlanner.configProblem(EngineHarness.CONFIG))
        assertNull(ServerConfigPlanner.configProblem(EngineHarness.CONFIG, fromPlan = false))
        // Earlier problems keep their own tags.
        assertEquals("no_smp_server", ServerConfigPlanner.configProblem(RelayConfig(emptyList(), listOf(Samples.XFTP), config.allowedHosts), true))
    }

    @Test
    fun theUpdateCarriesThePlansPasswordsAndReadsBackAsOurRelays() {
        val update = ServerConfigPlanner.customServersUpdate(body(Samples.USER_SERVERS_FRESH), relays.smp, relays.xftp)
        val group = update.getJSONObject(0)
        assertEquals("s3cret", RelayAddresses.passwordOf(group.getJSONArray("smpServers").getJSONObject(0).getString("server")))
        assertEquals("f1les", RelayAddresses.passwordOf(group.getJSONArray("xftpServers").getJSONObject(0).getString("server")))
        val stored = storedAs(update)
        assertNull(ServerConfigPlanner.verifyUserServers(stored, relays.smp, relays.xftp))
        // The relays are the build's: identity ignores the password.
        assertNull(ServerConfigPlanner.verifyUserServers(stored, config))
        assertTrue(ServerConfigPlanner.passwordsApplied(stored, relays.smp, relays.xftp))
    }

    @Test
    fun anOldPasswordIsReplacedInPlace() {
        val old = storedAs(ServerConfigPlanner.customServersUpdate(body(Samples.USER_SERVERS_FRESH), relays.smp, relays.xftp))
        val renewed = RelayAddresses.effective(config, RelayGrant("n3w", "f1les", PlanLimits.OPEN))!!
        assertFalse(ServerConfigPlanner.passwordsApplied(old, renewed.smp, renewed.xftp))
        val update = ServerConfigPlanner.customServersUpdate(old, renewed.smp, renewed.xftp)
        val smp = update.getJSONObject(0).getJSONArray("smpServers")
        assertEquals(1, smp.length())
        assertEquals("n3w", RelayAddresses.passwordOf(smp.getJSONObject(0).getString("server")))
        assertTrue(ServerConfigPlanner.passwordsApplied(storedAs(update), renewed.smp, renewed.xftp))
    }

    @Test
    fun passwordsAppliedNeedsEveryRelayWithExactlyItsPassword() {
        val stored = storedAs(ServerConfigPlanner.customServersUpdate(body(Samples.USER_SERVERS_FRESH), relays.smp, relays.xftp))
        // The build's bare addresses (a lock that stripped them) don't hold the plan's passwords.
        assertFalse(ServerConfigPlanner.passwordsApplied(stored, config.smpServers, config.xftpServers))
        val bare = storedAs(ServerConfigPlanner.customServersUpdate(body(Samples.USER_SERVERS_FRESH), config))
        assertTrue(ServerConfigPlanner.passwordsApplied(bare, config.smpServers, config.xftpServers))
        assertFalse(ServerConfigPlanner.passwordsApplied(bare, relays.smp, relays.xftp))
        // No custom group at all, or our relay disabled: not applied.
        assertFalse(ServerConfigPlanner.passwordsApplied(JSONObject().put("userServers", JSONArray()), relays.smp, relays.xftp))
        val disabled = JSONObject(stored.toString())
        disabled.getJSONArray("userServers").getJSONObject(1).getJSONArray("smpServers").getJSONObject(0).put("enabled", false)
        assertFalse(ServerConfigPlanner.passwordsApplied(disabled, relays.smp, relays.xftp))
    }

    private companion object {
        const val OP_DISABLED = """{"operator":{"operatorId":1,"tradeName":"Op1","serverDomains":["simplex.im"],
            "conditionsAcceptance":{"type":"accepted","acceptedAt":null,"autoAccepted":true},"enabled":false,
            "smpRoles":{"storage":true,"proxy":true,"names":false},"xftpRoles":{"storage":true,"proxy":true,"names":false}},
            "smpServers":[],"xftpServers":[],"chatRelays":[]}"""
    }
}
