package app.encrogram.core.internal

import app.encrogram.core.api.GROUP_CHAT_ID_BASE
import app.encrogram.core.api.GroupProtection
import app.encrogram.core.lock.CodeCheck
import app.encrogram.core.plan.PlanJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * K5 part 3: the group's password settings in its profile's `fullName` (research/locks-and-duress.md §3.3): the format,
 * the strict reading (damaged is never "no password"), the carrier switch, and the profile edit the owner sends.
 */
class GroupLockTest {

    @Before
    fun quiet() {
        SecuredLog.enabled = false
    }

    private fun value(seed: Int, iterations: Int = 210_000) =
        CodeCheck.Value(ByteArray(CodeCheck.SALT_BYTES) { (it * 7 + seed).toByte() }, iterations, ByteArray(CodeCheck.VALUE_BYTES) { (it * 13 + seed).toByte() })

    /** Every kind of settings, with a few different check values. */
    private val samples: List<GroupLock.Settings>
        get() = listOf(
            GroupLock.Settings(join = true, check = null),
            GroupLock.Settings(join = false, check = value(1)),
            GroupLock.Settings(join = true, check = value(2)),
            // The two edges of the rounds a carried value may ask for (GroupLock.ROUNDS).
            GroupLock.Settings(join = false, check = value(255, CodeCheck.ITERATIONS)),
            GroupLock.Settings(join = true, check = value(128, 2 * CodeCheck.ITERATIONS)),
        )

    // ---- format ----------------------------------------------------------------------------------------------------

    @Test
    fun everySettingRoundTrips() {
        assertEquals("", GroupLock.format(GroupLock.Settings.NONE))
        assertEquals(GroupLock.Settings.NONE, GroupLock.parse(GroupLock.format(GroupLock.Settings.NONE)))
        for (s in samples) {
            val text = GroupLock.format(s)
            assertTrue(text, text.startsWith("enc1:"))
            assertEquals(s.toString(), s, GroupLock.parse(text))
        }
    }

    @Test
    fun theBytesAreVersionFlagsAndOnlyWithOpenTheCheckValue() {
        // version 1, flags 1 (join only): no check value is published.
        assertEquals("enc1:" + PlanJson.url(byteArrayOf(1, 1)), GroupLock.format(GroupLock.Settings(true, null)))
        val v = value(9, 300_000)
        val bytes = PlanJson.fromUrl(GroupLock.format(GroupLock.Settings(false, v)).removePrefix("enc1:"))!!
        assertEquals(2 + 16 + 4 + 32, bytes.size)
        assertEquals(1, bytes[0].toInt())
        assertEquals(GroupLock.FLAG_OPEN, bytes[1].toInt())
        assertTrue(bytes.copyOfRange(2, 18).contentEquals(v.salt))
        assertEquals(300_000, java.nio.ByteBuffer.wrap(bytes, 18, 4).int)
        assertTrue(bytes.copyOfRange(22, 54).contentEquals(v.value))
        assertEquals(3, PlanJson.fromUrl(GroupLock.format(GroupLock.Settings(true, v)).removePrefix("enc1:"))!![1].toInt())
        // Fits the 90 characters the device proof checks.
        assertTrue(GroupLock.format(GroupLock.Settings(true, v)).length <= 90)
    }

    @Test
    fun everyTruncationIsDamagedNeverNone() {
        // From the bare prefix up: once "enc1:" is there, a cut value is damaged. Cut into the prefix, it is no value at all.
        for (s in samples) {
            val text = GroupLock.format(s)
            for (n in "enc1:".length until text.length) assertNull("cut to $n of <$text>", GroupLock.parse(text.take(n)))
        }
    }

    @Test
    fun anythingWithoutThePrefixIsNoPassword() {
        for (t in listOf(null, "", "The team", "enc1", "ENC1:AQE", " enc1:AQE", "enc2:AQE", "enc")) {
            assertEquals("<$t>", GroupLock.Settings.NONE, GroupLock.parse(t))
        }
    }

    @Test
    fun damagedValues() {
        fun enc(vararg b: Int) = "enc1:" + PlanJson.url(ByteArray(b.size) { b[it].toByte() })
        fun open(iterations: Int, extra: Int = 0, flags: Int = GroupLock.FLAG_OPEN): String {
            val buf = java.nio.ByteBuffer.allocate(2 + 16 + 4 + 32 + extra).put(1.toByte()).put(flags.toByte())
            buf.put(ByteArray(16) { 1.toByte() }).putInt(iterations).put(ByteArray(32) { 2.toByte() })
            return "enc1:" + PlanJson.url(buf.array())
        }
        val damaged = listOf(
            "enc1:",
            "enc1:AQE=",                       // padded
            "enc1:AQ+",                        // not the url alphabet
            "enc1:A",                          // not base64 at all
            enc(2, 1),                         // a version this build can't read
            enc(0, 1),
            enc(1, 4), enc(1, 0x81),           // unknown flag bits
            enc(1),                            // no flags
            enc(1, 1, 0),                      // join only, with bytes after
            enc(1, 2), enc(1, 3),              // open without its check value
            open(210_000, extra = 1),          // a byte too many
            open(0), open(-1), open(CodeCheck.MAX_ITERATIONS + 1),   // rounds out of range
            open(CodeCheck.ITERATIONS - 1), open(2 * CodeCheck.ITERATIONS + 1), open(CodeCheck.MAX_ITERATIONS),
            open(210_000, flags = GroupLock.FLAG_OPEN or 8),
        )
        for (t in damaged) assertNull("<$t>", GroupLock.parse(t))
        // The well-formed neighbours do read.
        assertNotNull(GroupLock.parse(enc(1, 1)))
        assertNotNull(GroupLock.parse(open(210_000)))
        assertNotNull(GroupLock.parse(open(2 * CodeCheck.ITERATIONS)))
    }

    /** Review rk3, finding 5: a hostile owner can't make every try a slow one. Both edges of [GroupLock.ROUNDS], each side. */
    @Test
    fun aCarriedValueAsksForTodaysRoundsUpToTwiceThat() {
        assertEquals(CodeCheck.ITERATIONS..2 * CodeCheck.ITERATIONS, GroupLock.ROUNDS)
        fun carried(iterations: Int) = GroupLock.format(GroupLock.Settings(join = false, check = value(11, iterations)))
        for (n in listOf(CodeCheck.ITERATIONS, CodeCheck.ITERATIONS + 1, 2 * CodeCheck.ITERATIONS - 1, 2 * CodeCheck.ITERATIONS)) {
            assertEquals("$n", n, GroupLock.parse(carried(n))!!.check!!.iterations)
        }
        for (n in listOf(1, 1_000, CodeCheck.ITERATIONS - 1, 2 * CodeCheck.ITERATIONS + 1, CodeCheck.MAX_ITERATIONS)) {
            assertNull("$n", GroupLock.parse(carried(n)))
            // Damaged: covered, and nothing opens it.
            assertTrue(GroupLock.openOn(GroupLock.read(carried(n), carrier = true)))
        }
        // The test seam reads cheap values.
        assertNotNull(GroupLock.parse(carried(1_000), rounds = 1_000..1_000))
    }

    @Test
    fun oneValueHasOneSpelling() {
        // base64url leaves spare bits in the last character: only the spelling our own encoder writes is read.
        val canonical = GroupLock.format(GroupLock.Settings(true, null))
        assertEquals("enc1:AQE", canonical)
        for (other in listOf("enc1:AQF", "enc1:AQG", "enc1:AQH")) assertNull(other, GroupLock.parse(other))
    }

    @Test
    fun damagedNeverOpensAndCountsAsBothOn() {
        assertTrue(GroupLock.openOn(null))
        assertTrue(GroupLock.joinOn(null))
        assertFalse(GroupLock.opens("anything".toCharArray(), null))
        assertFalse(GroupLock.openOn(GroupLock.Settings.NONE))
        assertFalse(GroupLock.joinOn(GroupLock.Settings.NONE))
        assertTrue(GroupLock.joinOn(GroupLock.Settings(true, null)))
        assertFalse(GroupLock.openOn(GroupLock.Settings(true, null)))
        assertTrue(GroupLock.openOn(GroupLock.Settings(false, value(1))))
        assertFalse(GroupLock.joinOn(GroupLock.Settings(false, value(1))))
    }

    @Test
    fun theOpenPasswordOpensOnlyWithItsCheckValue() {
        val check = GroupLock.newCheck("group-pass-1".toCharArray(), { it.fill(5) }, 1_000)
        val s = GroupLock.Settings(join = false, check = check)
        assertTrue(GroupLock.opens("group-pass-1".toCharArray(), s))
        for (wrong in listOf("group-pass-2", "", "group-pass-1 ")) assertFalse(wrong, GroupLock.opens(wrong.toCharArray(), s))
        // No open password: nothing to type, so it opens (the engine answers OPENED without asking).
        assertTrue(GroupLock.opens(CharArray(0), GroupLock.Settings.NONE))
        // Through the profile and back, as a member's phone reads it (few rounds: through the test seam).
        val read = GroupLock.parse(GroupLock.format(s), rounds = 1_000..1_000)
        assertTrue(GroupLock.opens("group-pass-1".toCharArray(), read))
        assertFalse(GroupLock.opens("group-pass-2".toCharArray(), read))
    }

    @Test
    fun theCarrierSwitchReadsNothingWhenOff() {
        val text = GroupLock.format(GroupLock.Settings(true, value(3)))
        assertEquals(GroupLock.Settings(true, value(3)), GroupLock.read(text, carrier = true))
        assertNull(GroupLock.read("enc1:", carrier = true))
        for (t in listOf(text, "enc1:", "The team", null)) assertEquals(GroupLock.Settings.NONE, GroupLock.read(t, carrier = false))
    }

    @Test
    fun anOwnersChangeStartsFromTheValueOrFromWhatThisPhoneKnows() {
        val s = GroupLock.Settings(true, value(4))
        assertEquals(s, GroupLock.editable(s, joinStored = false))
        assertEquals(GroupLock.Settings(true, null), GroupLock.editable(null, joinStored = true))
        assertEquals(GroupLock.Settings.NONE, GroupLock.editable(null, joinStored = false))
        // One switch changes, the other stays.
        assertEquals(GroupLock.Settings(false, value(4)), s.withJoin(false))
        assertEquals(GroupLock.Settings(true, null), s.withOpen(null))
        assertEquals(GroupLock.Settings(true, value(5)), s.withOpen(value(5)))
    }

    @Test
    fun protectionAsTheScreensShowIt() {
        assertEquals(GroupProtection(false, false, true), GroupLock.protection(GroupLock.Settings.NONE, joinLinkStored = false, owner = true))
        assertEquals(GroupProtection(true, false, true), GroupLock.protection(GroupLock.Settings.NONE, joinLinkStored = true, owner = true))
        assertEquals(GroupProtection(true, true, false), GroupLock.protection(GroupLock.Settings(true, value(1)), joinLinkStored = false, owner = false))
        assertEquals(GroupProtection(true, true, false), GroupLock.protection(null, joinLinkStored = false, owner = false))
    }

    @Test
    fun settingsPrintNoBytes() {
        val s = GroupLock.Settings(true, value(6))
        assertEquals("GroupLock.Settings(join=true, open=true)", s.toString())
    }

    // ---- the profile ---------------------------------------------------------------------------------------------

    /** GroupInfo.groupProfile as the core returns it, with fields we never touch. */
    private val groupProfile = """{"displayName":"Team","fullName":"","shortDescr":"short","description":"Welcome!",
        "image":"data:image/jpg;base64,QUJD",
        "groupPreferences":{"timedMessages":{"enable":"on","ttl":3600},"fullDelete":{"enable":"on"},"history":{"enable":"on"},
          "comments":{"enable":"on"},"futurePref":{"enable":"on","x":1}},
        "memberAdmission":{"review":"all"},"futureField":[1,2]}"""

    @Test
    fun theOwnersEditWritesOnlyTheFullName() {
        val current = JSONObject(groupProfile)
        val s = GroupLock.Settings(true, value(7))
        val update = CoreJson.groupLockUpdate(current, s, carrier = true)
        assertEquals(GroupLock.format(s), update.getString("fullName"))
        val before = JSONObject(groupProfile).apply { remove("fullName") }
        val after = JSONObject(update.toString()).apply { remove("fullName") }
        assertTrue(sameJson(before, after))
        // The read itself is left alone.
        assertEquals("", current.getString("fullName"))
        // Through the command and back, as the core will read it.
        val sent = JSONObject(Commands.updateGroupProfile(3, update).removePrefix("/_group_profile #3 "))
        assertTrue(sameJson(update, sent))
        assertEquals(s, CoreJson.groupLockInProfile(sent, carrier = true))
        // Both off: the empty fullName every group had before.
        assertEquals("", CoreJson.groupLockUpdate(update, GroupLock.Settings.NONE, carrier = true).getString("fullName"))
    }

    @Test
    fun otherProfileEditsKeepTheSettings() {
        val locked = CoreJson.groupLockUpdate(JSONObject(groupProfile), GroupLock.Settings(false, value(8)), carrier = true)
        val text = locked.getString("fullName")
        assertEquals(text, CoreJson.groupProfileUpdate(locked, null).getString("fullName"))
        assertEquals(text, CoreJson.groupTimerUpdate(locked, 60).getString("fullName"))
    }

    @Test
    fun withTheCarrierOffNothingIsWritten() {
        val withName = JSONObject(groupProfile).put("fullName", "The team")
        assertEquals("The team", CoreJson.groupLockUpdate(withName, GroupLock.Settings(true, value(1)), carrier = false).getString("fullName"))
        val bare = JSONObject("""{"displayName":"G"}""")
        assertEquals("", CoreJson.groupLockUpdate(bare, GroupLock.Settings(true, value(1)), carrier = false).getString("fullName"))
        assertEquals(GroupLock.Settings.NONE, CoreJson.groupLockInProfile(withName.put("fullName", GroupLock.format(GroupLock.Settings(true, null))), carrier = false))
    }

    private fun groupInfo(fullName: String, role: String = "member") = JSONObject(
        """{"groupId":3,"localDisplayName":"Team","groupProfile":{"displayName":"Team","fullName":${JSONObject.quote(fullName)}},
        "membership":{"groupMemberId":1,"memberId":"bWU=","memberRole":"$role","memberStatus":"connected"},
        "chatSettings":{"enableNtfs":"all","favorite":false},"groupSummary":{"currentMembers":3}}""",
    )

    @Test
    fun aMembersPhoneReadsTheSettingsAndNeverShowsThem() {
        val check = GroupLock.newCheck("group-pass-1".toCharArray(), { it.fill(9) }, 1_000)
        val text = GroupLock.format(GroupLock.Settings(join = true, check = check))
        val g = CoreJson.parseGroup(groupInfo(text))!!
        assertEquals(GROUP_CHAT_ID_BASE + 3, g.chatId)
        assertEquals(text, g.lockText)
        // Never part of a name.
        assertEquals("Team", g.displayName)
        assertEquals("Team", g.profileName)
        val s = CoreJson.groupLock(g, carrier = true, rounds = 1_000..1_000)
        assertTrue(GroupLock.openOn(s))
        assertTrue(GroupLock.joinOn(s))
        // The member's screen stays covered until the right password.
        assertTrue(ReadGate.locked(passcodeLocked = false, isGroup = true, openPassword = GroupLock.openOn(s), groupOpened = false))
        assertTrue(GroupLock.opens("group-pass-1".toCharArray(), s))
        assertFalse(GroupLock.opens("group-pass-2".toCharArray(), s))
        // A phone without the locked link drops its own link when the join bit arrives (the bit as read, not joinOn).
        assertTrue(GroupRules.linkMustGo(g, s?.join == true, lockedLinkHere = false, changing = false))
        // Carrier off: nothing read.
        assertEquals(GroupLock.Settings.NONE, CoreJson.groupLock(g, carrier = false))
    }

    @Test
    fun aDamagedValueOnAGroupLocksIt() {
        val g = CoreJson.parseGroup(groupInfo("enc1:AQ"))!!
        val s = CoreJson.groupLock(g, carrier = true)
        assertNull(s)
        assertTrue(ReadGate.locked(false, true, GroupLock.openOn(s), groupOpened = false))
        assertFalse(GroupLock.opens("anything at all".toCharArray(), s))
        // Links are refused while damaged, but members' phones don't delete theirs on an unreadable value.
        assertTrue(GroupLock.joinOn(s))
        assertFalse(GroupRules.linkMustGo(g, s?.join == true, lockedLinkHere = false, changing = false))
    }

    @Test
    fun aGroupFromBeforeHasNoPasswords() {
        for (name in listOf("", "The team")) {
            val g = CoreJson.parseGroup(groupInfo(name))!!
            assertEquals(GroupLock.Settings.NONE, CoreJson.groupLock(g, carrier = true))
        }
        val noProfileName = CoreJson.parseGroup(JSONObject("""{"groupId":4,"groupProfile":{"displayName":"G"},"membership":{"memberRole":"owner","memberStatus":"creator"}}"""))!!
        assertEquals("", noProfileName.lockText)
        assertEquals(GroupLock.Settings.NONE, CoreJson.groupLock(noProfileName, carrier = true))
    }
}
