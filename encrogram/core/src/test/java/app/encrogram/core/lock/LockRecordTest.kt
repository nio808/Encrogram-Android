package app.encrogram.core.lock

import app.encrogram.core.api.LockPurpose
import app.encrogram.core.internal.jsonKeys
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LockRecordTest {

    private val full = LockRecord(
        passcode = Lx.check(Lx.PASS, 1),
        duress = Lx.check(Lx.DURESS, 2),
        lockAfterSeconds = 300,
        passcodeAttempts = Attempts(3, Lx.T0 - 5),
        groupAttempts = mapOf(Lx.GROUP to Attempts(5, Lx.T0 + 1), -7L to Attempts(1, Lx.T0)),
        clock = Lx.mark(Lx.T0 + 9, Lx.UPTIME + 3),
        joinLinks = mapOf(Lx.GROUP to Lx.LINK),
    )

    private fun json(r: LockRecord = full): JSONObject = JSONObject(String(r.encode(), Charsets.UTF_8))

    private fun read(o: JSONObject): LockRecord? = LockRecord.read(o.toString().toByteArray(Charsets.UTF_8))

    @Test
    fun aRecordReadsBackEqual() {
        assertEquals(full, LockRecord.read(full.encode()))
        val empty = LockRecord.empty(Lx.mark())
        assertEquals(empty, LockRecord.read(empty.encode()))
        assertEquals("LockRecord", full.toString())
    }

    @Test
    fun theStoredFormHoldsOnlyCheckValuesNeverTheCodes() {
        // Codes with spaces: they can't turn up by chance in base64url or in a number.
        val codes = listOf("my pass code", "my duress code")
        val r = full.copy(passcode = Lx.check(codes[0], 1), duress = Lx.check(codes[1], 2))
        val text = String(r.encode(), Charsets.UTF_8)
        for (secret in codes) assertTrue(secret, !text.contains(secret))
        assertTrue(r.passcode!!.matches(codes[0].toCharArray()))
        assertEquals(
            setOf("f", "passcode", "duress", "lockAfter", "tries", "groupTries", "clock", "clockElapsed", "joinLinks"),
            jsonKeys(json()),
        )
    }

    /** One way to spoil the stored JSON; [change] edits it in place (what it returns is ignored). */
    private fun case(name: String, change: (JSONObject) -> Any?): Pair<String, (JSONObject) -> Any?> = name to change

    @Test
    fun anythingUnexpectedIsNotARecord() {
        val cases = listOf(
            case("unknown key") { it.put("extra", 1) },
            case("missing key") { it.remove("joinLinks") },
            case("missing null key") { it.remove("duress") },
            case("another format") { it.put("f", 2) },
            case("format as text") { it.put("f", "1") },
            case("duress without passcode") { it.put("passcode", JSONObject.NULL) },
            case("lockAfter not a choice") { it.put("lockAfter", 61) },
            case("lockAfter a fraction") { it.put("lockAfter", 60.5) },
            case("salt short") { it.getJSONObject("passcode").put("salt", "AAAA") },
            case("salt padded") { it.getJSONObject("passcode").put("salt", "AAAAAAAAAAAAAAAAAAAAAA==") },
            case("rounds zero") { it.getJSONObject("passcode").put("iter", 0) },
            case("rounds too many") { it.getJSONObject("passcode").put("iter", CodeCheck.MAX_ITERATIONS + 1) },
            case("rounds as text") { it.getJSONObject("passcode").put("iter", "1000") },
            case("value short") { it.getJSONObject("duress").put("value", "AAAA") },
            case("check extra key") { it.getJSONObject("duress").put("x", 1) },
            case("tries negative") { it.getJSONObject("tries").put("failed", -1) },
            case("tries extra key") { it.getJSONObject("tries").put("x", 1) },
            case("group tries zero") { it.getJSONObject("groupTries").put("44", JSONObject().put("failed", 0).put("at", 1)) },
            case("group id not canonical") { it.getJSONObject("groupTries").put("042", JSONObject().put("failed", 1).put("at", 1)) },
            case("group id plus") { it.getJSONObject("joinLinks").put("+44", Lx.LINK) },
            case("group id not a number") { it.getJSONObject("joinLinks").put("g", Lx.LINK) },
            case("link empty") { it.getJSONObject("joinLinks").put("44", "") },
            case("link not text") { it.getJSONObject("joinLinks").put("44", 5) },
            case("link too long") { it.getJSONObject("joinLinks").put("44", "x".repeat(LockRecord.MAX_LINK_CHARS + 1)) },
            case("elapsed negative") { it.put("clockElapsed", -1) },
            case("clock missing") { it.remove("clock") },
            case("tries not an object") { it.put("tries", 3) },
        )
        for ((name, change) in cases) {
            val o = json()
            change(o)
            assertNull(name, read(o))
        }
        assertNotNull("the unchanged record reads", read(json()))
    }

    @Test
    fun bytesThatAreNotJsonOrNotUtf8AreNotARecord() {
        for (bytes in listOf(ByteArray(0), "not json".toByteArray(), "[]".toByteArray(), "{}".toByteArray(), byteArrayOf(0x7B, 0xC3.toByte(), 0x28, 0x7D))) {
            assertNull(LockRecord.read(bytes))
        }
    }

    @Test
    fun countsArePerPurposeAndAGroupWithNoneHasNoEntry() {
        val r = LockRecord.empty(Lx.mark())
        val g = r.withAttempts(LockPurpose.GROUP_OPEN, Lx.GROUP, Attempts(2, Lx.T0))
        assertEquals(Attempts(2, Lx.T0), g.attempts(LockPurpose.GROUP_OPEN, Lx.GROUP))
        assertEquals(Attempts.NONE, g.attempts(LockPurpose.GROUP_OPEN, Lx.GROUP2))
        assertEquals(Attempts.NONE, g.attempts(LockPurpose.PASSCODE, null))
        assertEquals(Attempts.NONE, g.attempts(LockPurpose.GROUP_LINK, null))
        assertTrue(g.withAttempts(LockPurpose.GROUP_OPEN, Lx.GROUP, Attempts.NONE).groupAttempts.isEmpty())
        assertSame("a locked link is never counted", g, g.withAttempts(LockPurpose.GROUP_LINK, null, Attempts(9, Lx.T0)))
        val p = g.withAttempts(LockPurpose.PASSCODE, null, Attempts(1, Lx.T0))
        assertEquals(Attempts(1, Lx.T0), p.attempts(LockPurpose.PASSCODE, null))
    }

    @Test
    fun joinLinksAreSetAndForgotten() {
        val r = LockRecord.empty(Lx.mark()).withJoinLink(Lx.GROUP, Lx.LINK)
        assertEquals(mapOf(Lx.GROUP to Lx.LINK), r.joinLinks)
        assertTrue(r.withJoinLink(Lx.GROUP, null).joinLinks.isEmpty())
        assertEquals(r, LockRecord.read(r.encode()))
    }
}
