package app.encrogram.core.plan

import app.encrogram.core.api.GuestPass
import app.encrogram.core.api.GuestPasses
import app.encrogram.core.internal.jsonKeys
import app.encrogram.core.plan.PlanClient.Answer
import app.encrogram.core.plan.PlanClient.Why
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.InputStream

class PlanClientTest {

    private val device = Fx.device()

    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8)

    private fun json(body: ByteArray) = JSONObject(String(body, Charsets.UTF_8))

    // ---- requests ----

    @Test
    fun theActivateBodyCarriesOnlyTheVersionTheCodeAndTheDeviceToken() {
        val body = PlanClient.activateBody(Fx.CODE, device)
        val o = json(body)
        assertEquals(setOf("v", "code", "device"), jsonKeys(o))
        assertEquals(1, o.get("v"))
        assertEquals(Fx.CODE, o.get("code"))
        val token = o.get("device") as String
        assertEquals("32 bytes as unpadded base64url", 43, token.length)
        assertTrue(token.none { it == '=' || it == '+' || it == '/' })
        assertTrue(device.contentEquals(PlanJson.fromUrl(token)))
        assertTrue(body.size < PlanClient.MAX_REQUEST_BYTES)
    }

    @Test
    fun thePassesBodyAddsOnlyTheActionAndTheReleaseBodyIsTheActivateBody() {
        val list = json(PlanClient.passesBody(Fx.CODE, device, create = false))
        assertEquals(setOf("v", "code", "device", "action"), jsonKeys(list))
        assertEquals("list", list.get("action"))
        assertEquals("create", json(PlanClient.passesBody(Fx.CODE, device, create = true)).get("action"))

        val release = json(PlanClient.releaseBody(Fx.CODE, device))
        assertEquals(setOf("v", "code", "device"), jsonKeys(release))
        assertEquals(Fx.CODE, release.get("code"))
        assertEquals(Fx.url(device), release.get("device"))
    }

    // ---- activate answers ----

    @Test
    fun aGrantAnswerIsReadWithItsPasswordsPassedOnRawForTheVerifier() {
        val body = bytes("""{"grant":"Z3I","sig":"c2ln","kid":"k1","smp":"abc","xftp":null,"extra":1}""")
        val a = PlanClient.grantAnswer(200, body) as Answer.Ok
        assertEquals("Z3I", a.value.grant)
        assertEquals("c2ln", a.value.sig)
        assertEquals("k1", a.value.kid)
        assertEquals("abc", a.value.smp)
        assertSame(JSONObject.NULL, a.value.xftp)

        val noXftp = PlanClient.grantAnswer(200, bytes("""{"grant":"Z3I","sig":"c2ln","kid":"k1","smp":5}""")) as Answer.Ok
        assertNull(noXftp.value.xftp)
        assertEquals("the verifier refuses a number, not the parser", 5, noXftp.value.smp)
    }

    @Test
    fun aGrantAnswerWithoutItsThreeStringsOrThatIsNotStrictJsonIsNoAnswer() {
        val bad = listOf(
            """{"sig":"c2ln","kid":"k1","smp":"abc"}""",
            """{"grant":"","sig":"c2ln","kid":"k1","smp":"abc"}""",
            """{"grant":"Z3I","kid":"k1","smp":"abc"}""",
            """{"grant":"Z3I","sig":"c2ln","smp":"abc"}""",
            """{"grant":"Z3I","sig":"c2ln","kid":"","smp":"abc"}""",
            """{"grant":1,"sig":"c2ln","kid":"k1","smp":"abc"}""",
            """{"grant":null,"sig":"c2ln","kid":"k1","smp":"abc"}""",
            """["grant"]""",
            "",
            "<html>ok</html>",
        )
        for (b in bad) assertEquals(b, Answer.NoAnswer(Why.BAD_ANSWER, 200), PlanClient.grantAnswer(200, bytes(b)))
        assertEquals(Answer.NoAnswer(Why.BAD_ANSWER, 200), PlanClient.grantAnswer(200, null))
        val notUtf8 = byteArrayOf('{'.code.toByte(), '"'.code.toByte(), 0xFF.toByte(), '"'.code.toByte(), ':'.code.toByte(), '1'.code.toByte(), '}'.code.toByte())
        assertEquals(Answer.NoAnswer(Why.BAD_ANSWER, 200), PlanClient.grantAnswer(200, notUtf8))
    }

    @Test
    fun everyErrorCodeOfTheProtocolIsARefusalAtItsOwnStatus() {
        val table = listOf(
            400 to ServerError.BAD_REQUEST,
            404 to ServerError.UNKNOWN_CODE,
            403 to ServerError.REVOKED,
            403 to ServerError.UNKNOWN_DEVICE,
            409 to ServerError.DEVICE_LIMIT,
            410 to ServerError.ENDED,
            410 to ServerError.PASS_UNUSED_TOO_LONG,
            403 to ServerError.NOT_ALLOWED,
            409 to ServerError.NO_PASSES_LEFT,
        )
        assertEquals("every code is in the table", ServerError.entries.toSet(), table.map { it.second }.toSet())
        for ((status, error) in table) {
            val body = bytes("""{"error":"${error.wire}"}""")
            assertEquals(error.wire, Answer.Refused(error), PlanClient.grantAnswer(status, body))
            assertEquals(error.wire, Answer.Refused(error), PlanClient.passesAnswer(status, body))
            assertEquals(error.wire, Answer.Refused(error), PlanClient.releaseAnswer(status, body))
        }
    }

    @Test
    fun withinTheFourHundredsTheCodeDecidesNotTheStatus() {
        assertEquals(Answer.Refused(ServerError.ENDED), PlanClient.errorAnswer(400, bytes("""{"error":"ended"}""")))
        assertEquals(Answer.Refused(ServerError.UNKNOWN_DEVICE), PlanClient.errorAnswer(410, bytes("""{"error":"unknown_device","detail":"x"}""")))
    }

    @Test
    fun slowDownAndBusyAreNoAnswerNeverARefusal() {
        assertEquals(Answer.NoAnswer(Why.BUSY, 429), PlanClient.errorAnswer(429, bytes("""{"error":"slow_down"}""")))
        assertEquals(Answer.NoAnswer(Why.BUSY, 429), PlanClient.errorAnswer(429, null))
        assertEquals(Answer.NoAnswer(Why.BUSY, 409), PlanClient.errorAnswer(409, bytes("""{"error":"busy"}""")))
        assertEquals(Answer.NoAnswer(Why.BUSY, 503), PlanClient.errorAnswer(503, bytes("""{"error":"busy"}""")))
        assertEquals(Answer.NoAnswer(Why.BUSY, 503), PlanClient.errorAnswer(503, bytes("<html>maintenance</html>")))
    }

    @Test
    fun aFourHundredWithoutOneOfOurCodesIsAServerProblemSoAProxyPageCanNeverRemoveAPlan() {
        val bodies = listOf(
            bytes("<html><body>404 Not Found</body></html>"),
            bytes(""),
            bytes("{}"),
            bytes("""{"error":"new_code_from_later"}"""),
            bytes("""{"error":403}"""),
            bytes("""{"error":null}"""),
            bytes("""{"message":"unknown_device"}"""),
            bytes("""["unknown_device"]"""),
            null,
        )
        for (status in listOf(400, 403, 404, 409, 410)) {
            for (b in bodies) {
                assertEquals("$status ${b?.let { String(it) }}", Answer.NoAnswer(Why.SERVER, status), PlanClient.errorAnswer(status, b))
            }
        }
    }

    @Test
    fun redirectsAndFiveHundredsAreNoAnswerEvenWithOneOfOurCodesInTheBody() {
        val ended = bytes("""{"error":"unknown_device"}""")
        for (status in listOf(201, 204, 301, 302, 303, 307, 308, 500, 502, 504)) {
            assertEquals("$status", Answer.NoAnswer(Why.SERVER, status), PlanClient.grantAnswer(status, ended))
        }
    }

    // ---- size caps ----

    @Test
    fun anAnswerDeclaredLargerThanSixteenKilobytesIsNotRead() {
        val stream = object : InputStream() {
            override fun read(): Int = throw AssertionError("a body declared too large was read")
        }
        val a = PlanClient.answer(200, PlanClient.MAX_ANSWER_BYTES + 1L, stream) { s, b -> PlanClient.grantAnswer(s, b) }
        assertEquals(Answer.NoAnswer(Why.TOO_LARGE, 200), a)
    }

    @Test
    fun anUndeclaredAnswerIsCutAtSixteenKilobytesAndExactlySixteenIsRead() {
        val over = ByteArray(PlanClient.MAX_ANSWER_BYTES + 1) { ' '.code.toByte() }
        assertEquals(Answer.NoAnswer(Why.TOO_LARGE, 403), PlanClient.answer(403, -1, over.inputStream()) { s, b -> PlanClient.grantAnswer(s, b) })

        val prefix = bytes("""{"error":"revoked","pad":"""")
        val suffix = bytes("\"}")
        val exact = prefix + ByteArray(PlanClient.MAX_ANSWER_BYTES - prefix.size - suffix.size) { 'a'.code.toByte() } + suffix
        assertEquals(PlanClient.MAX_ANSWER_BYTES, exact.size)
        assertEquals(Answer.Refused(ServerError.REVOKED), PlanClient.answer(403, -1, exact.inputStream()) { s, b -> PlanClient.grantAnswer(s, b) })
        assertEquals(Answer.Refused(ServerError.REVOKED), PlanClient.answer(403, exact.size.toLong(), exact.inputStream()) { s, b -> PlanClient.grantAnswer(s, b) })
    }

    @Test
    fun anErrorStatusWithNoBodyAtAllIsReadAsAServerProblem() {
        assertEquals(Answer.NoAnswer(Why.SERVER, 404), PlanClient.answer(404, -1, null) { s, b -> PlanClient.grantAnswer(s, b) })
    }

    // ---- passes answers ----

    @Test
    fun theProtocolsPassesExampleIsReadNewestFirst() {
        val body = bytes(
            """{"passes":[
                {"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"unused","exp":1799000000000},
                {"code":null,"state":"used","exp":1797700000000},
                {"code":null,"state":"ended","exp":1796000000000}
              ],"left":2,"per":3,"guestDays":14}""",
        )
        val expected = GuestPasses(
            listOf(
                GuestPass("ENCRO-AAAAA-BBBBB-CCCCC", GuestPass.State.UNUSED, 1_799_000_000_000),
                GuestPass(null, GuestPass.State.USED, 1_797_700_000_000),
                GuestPass(null, GuestPass.State.ENDED, 1_796_000_000_000),
            ),
            left = 2, perPeriod = 3, guestDays = 14,
        )
        assertEquals(expected, (PlanClient.passesAnswer(200, body) as Answer.Ok).value)
    }

    @Test
    fun aPassInAStateThisVersionDoesNotKnowIsLeftOutAndAUsedPassNeverShowsItsCode() {
        val body = bytes(
            """{"passes":[
                {"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"paused","exp":1},
                {"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"used","exp":2}
              ],"left":0,"per":3,"guestDays":14,"future":true}""",
        )
        val passes = (PlanClient.passesAnswer(200, body) as Answer.Ok).value.passes
        assertEquals(listOf(GuestPass(null, GuestPass.State.USED, 2)), passes)
        assertEquals(GuestPasses(emptyList(), 0, 0, 0), (PlanClient.passesAnswer(200, bytes("""{"passes":[],"left":0,"per":0,"guestDays":0}""")) as Answer.Ok).value)
    }

    @Test
    fun aPassesAnswerThatDoesNotReadExactlyIsNoAnswer() {
        val good = """{"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"unused","exp":1}"""
        val bad = listOf(
            """{"passes":[{"code":null,"state":"unused","exp":1}],"left":1,"per":3,"guestDays":14}""",
            """{"passes":[{"code":"encro-aaaaa-bbbbb-ccccc","state":"unused","exp":1}],"left":1,"per":3,"guestDays":14}""",
            """{"passes":[{"code":"ENCRO-AAAAA-BBBBB","state":"unused","exp":1}],"left":1,"per":3,"guestDays":14}""",
            """{"passes":[{"code":null,"state":"used"}],"left":1,"per":3,"guestDays":14}""",
            """{"passes":[{"code":null,"state":"used","exp":-1}],"left":1,"per":3,"guestDays":14}""",
            """{"passes":[{"code":null,"state":"used","exp":"1"}],"left":1,"per":3,"guestDays":14}""",
            """{"passes":["x"],"left":1,"per":3,"guestDays":14}""",
            """{"passes":{},"left":1,"per":3,"guestDays":14}""",
            """{"left":1,"per":3,"guestDays":14}""",
            """{"passes":[$good],"per":3,"guestDays":14}""",
            """{"passes":[$good],"left":-1,"per":3,"guestDays":14}""",
            """{"passes":[$good],"left":1,"per":"3","guestDays":14}""",
            """{"passes":[$good],"left":1,"per":3,"guestDays":1.5}""",
            """{"passes":[$good],"left":1,"per":3,"guestDays":3000000000}""",
            "nope",
        )
        for (b in bad) assertEquals(b, Answer.NoAnswer(Why.BAD_ANSWER, 200), PlanClient.passesAnswer(200, bytes(b)))
        assertTrue(PlanClient.passesAnswer(200, bytes("""{"passes":[$good],"left":1,"per":3,"guestDays":14}""")) is Answer.Ok)
    }

    // ---- release answers ----

    @Test
    fun onlyOkTrueIsAReleasedAnswer() {
        assertTrue(PlanClient.releaseAnswer(200, bytes("""{"ok":true}""")) is Answer.Ok)
        for (b in listOf("""{"ok":false}""", """{"ok":"true"}""", """{"ok":1}""", "{}", "x")) {
            assertEquals(b, Answer.NoAnswer(Why.BAD_ANSWER, 200), PlanClient.releaseAnswer(200, bytes(b)))
        }
        assertEquals(Answer.NoAnswer(Why.BAD_ANSWER, 200), PlanClient.releaseAnswer(200, null))
    }

    // ---- protocol §1, §3, §5 and §6 details ----

    @Test
    fun theSizeLimitsAreTwoAndSixteenKilobytesAndEveryRequestFitsTheFirst() {
        assertEquals(2 * 1024, PlanClient.MAX_REQUEST_BYTES)
        assertEquals(16 * 1024, PlanClient.MAX_ANSWER_BYTES)
        for (body in listOf(
            PlanClient.activateBody(Fx.CODE, device),
            PlanClient.passesBody(Fx.CODE, device, create = true),
            PlanClient.passesBody(Fx.CODE, device, create = false),
            PlanClient.releaseBody(Fx.CODE, device),
        )) {
            assertTrue(body.size < PlanClient.MAX_REQUEST_BYTES)
        }
    }

    @Test
    fun aDeviceTokenFromTheProductionSourceIsThirtyTwoFreshRandomBytes() {
        assertEquals(32, PlanRecord.DEVICE_BYTES)
        val a = ByteArray(PlanRecord.DEVICE_BYTES).also(PlanWiring.PRODUCTION.random)
        val b = ByteArray(PlanRecord.DEVICE_BYTES).also(PlanWiring.PRODUCTION.random)
        assertFalse("two tokens are never the same", a.contentEquals(b))
        assertFalse("not left empty", a.all { it == 0.toByte() })
        assertEquals(43, PlanJson.url(a).length)
    }

    @Test
    fun aStatusTheProtocolDoesNotListIsReadByItsCodeAndWithoutOneIsNoAnswer() {
        assertEquals(Answer.Refused(ServerError.REVOKED), PlanClient.errorAnswer(418, bytes("""{"error":"revoked"}""")))
        assertEquals(Answer.NoAnswer(Why.SERVER, 418), PlanClient.errorAnswer(418, bytes("""{"error":"teapot"}""")))
        assertEquals(Answer.NoAnswer(Why.SERVER, 451), PlanClient.errorAnswer(451, bytes("<html>blocked</html>")))
        assertEquals(Answer.NoAnswer(Why.SERVER, 499), PlanClient.errorAnswer(499, null))
        assertEquals(Answer.NoAnswer(Why.SERVER, 600), PlanClient.errorAnswer(600, bytes("""{"error":"revoked"}""")))
    }

    @Test
    fun aPassKeepsItsCodeOnlyWhileItIsUnused() {
        val body = bytes(
            """{"passes":[
                {"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"unused","exp":3},
                {"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"ended","exp":2},
                {"code":"ENCRO-AAAAA-BBBBB-CCCCC","state":"used","exp":1}
              ],"left":0,"per":3,"guestDays":14}""",
        )
        val passes = (PlanClient.passesAnswer(200, body) as Answer.Ok).value.passes
        assertEquals(
            listOf(
                GuestPass("ENCRO-AAAAA-BBBBB-CCCCC", GuestPass.State.UNUSED, 3),
                GuestPass(null, GuestPass.State.ENDED, 2),
                GuestPass(null, GuestPass.State.USED, 1),
            ),
            passes,
        )
    }

    // ---- through a host ----

    @Test
    fun eachCallPostsItsBodyToItsOwnPathAndReadsTheAnswer() {
        val host = FakePlanHost()
        host.answer = { r ->
            when (r.path) {
                PlanPath.ACTIVATE -> FakePlanHost.Reply(200, """{"grant":"Z3I","sig":"c2ln","kid":"k1","smp":"a","xftp":"b"}""")
                PlanPath.PASSES -> FakePlanHost.Reply(409, """{"error":"no_passes_left"}""")
                PlanPath.RELEASE -> FakePlanHost.Reply(200, """{"ok":true}""")
            }
        }
        val client = PlanClient(host)
        assertTrue(client.activate(Fx.CODE, device) is Answer.Ok)
        assertEquals(Answer.Refused(ServerError.NO_PASSES_LEFT), client.passes(Fx.CODE, device, create = true))
        assertTrue(client.release(Fx.CODE, device) is Answer.Ok)

        assertEquals(listOf(PlanPath.ACTIVATE, PlanPath.PASSES, PlanPath.RELEASE), host.requests.map { it.path })
        assertEquals(listOf("activate", "passes", "release"), host.requests.map { it.path.wire })
        assertEquals("create", host.requests[1].json.get("action"))
        for (r in host.requests) {
            assertEquals(Fx.CODE, r.json.get("code"))
            assertEquals(Fx.url(device), r.json.get("device"))
        }
    }

    @Test
    fun noAnswerAtAllAndAnAnswerThatBreaksWhileReadingAreNetworkFailures() {
        val host = FakePlanHost()
        val client = PlanClient(host)
        assertEquals(Answer.NoAnswer(Why.NETWORK), client.activate(Fx.CODE, device))

        val broken = object : PlanHost {
            override fun <T> post(path: PlanPath, body: ByteArray, read: (code: Int, declaredLength: Long, body: InputStream?) -> T): T {
                val stream = object : InputStream() {
                    override fun read(): Int = throw IOException("connection reset by https://chat.example.com")
                    override fun read(b: ByteArray, off: Int, len: Int): Int = read()
                }
                return read(200, -1, stream)
            }
        }
        assertEquals(Answer.NoAnswer(Why.NETWORK), PlanClient(broken).activate(Fx.CODE, device))
        assertEquals(Answer.NoAnswer(Why.NETWORK), PlanClient(broken).passes(Fx.CODE, device, create = false))
        assertEquals(Answer.NoAnswer(Why.NETWORK), PlanClient(broken).release(Fx.CODE, device))
    }

    @Test
    fun theHttpsHostRefusesABadAddressOrAnOversizedBodyBeforeConnectingAndNamesNeither() {
        val tooLarge = ByteArray(PlanClient.MAX_REQUEST_BYTES + 1)
        val cases = listOf(
            HttpsPlanHost("http://chat.example.com/v1/plan/") to ByteArray(10),
            HttpsPlanHost("https://chat.example.com/v1/plan") to ByteArray(10),
            HttpsPlanHost("https://user@chat.example.com/v1/plan/") to ByteArray(10),
            HttpsPlanHost(Fx.BASE) to tooLarge,
        )
        for ((host, body) in cases) {
            try {
                host.post(PlanPath.ACTIVATE, body) { _, _, _ -> fail("connected") }
                fail("no refusal")
            } catch (e: IOException) {
                val m = e.message ?: ""
                assertFalse(m, m.contains("example") || m.contains("http"))
            }
        }
        assertEquals("HttpsPlanHost", HttpsPlanHost(Fx.BASE).toString())
    }

    @Test
    fun aPlanAddressMustBeHttpsWithAPathEndingInASlashAndNothingElse() {
        assertTrue(PlanClient.validBase(Fx.BASE))
        assertTrue(PlanClient.validBase("https://chat.example.com:8443/v1/plan/"))
        for (b in listOf(
            null, "", "http://chat.example.com/v1/plan/", "https://chat.example.com/v1/plan", "https:///v1/plan/",
            "https://u:p@chat.example.com/v1/plan/", "https://chat.example.com/v1/plan/?x=1/", "https://chat.example.com/v1/plan/#a/",
            "https://chat.example.com/v1/pl an/", "ftp://chat.example.com/",
        )) {
            assertFalse("$b", PlanClient.validBase(b))
        }
    }

    @Test
    fun theUnknownWireCodeIsNoServerError() {
        assertNull(ServerError.of(null))
        assertNull(ServerError.of("slow_down"))
        assertNull(ServerError.of("busy"))
        assertNull(ServerError.of("ENDED"))
        for (e in ServerError.entries) assertEquals(e, ServerError.of(e.wire))
    }
}
