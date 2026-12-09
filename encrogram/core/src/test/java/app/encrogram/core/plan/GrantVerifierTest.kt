package app.encrogram.core.plan

import app.encrogram.core.api.PlanKind
import app.encrogram.core.api.PlanLimits
import app.encrogram.core.internal.RelayAddresses
import app.encrogram.core.plan.GrantVerifier.Reason
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrantVerifierTest {

    private val signer = TestSigner("k1")
    private val verifier = GrantVerifier(signer.keys)
    private val device = Fx.device()
    private val tag = Fx.tag(device)

    /** An answer whose grant is [grant] (JSON text), signed by [by] and named [kid]. */
    private fun answer(
        grant: String = Fx.grantJson(tag),
        smp: Any? = Fx.SMP,
        xftp: Any? = Fx.XFTP,
        by: TestSigner = signer,
        kid: String = signer.kid,
    ): SignedGrant {
        val bytes = grant.toByteArray(Charsets.UTF_8)
        return SignedGrant(Fx.url(bytes), Fx.url(by.sign(bytes)), kid, smp, xftp)
    }

    private fun reason(r: GrantVerifier.Result): Reason = (r as GrantVerifier.Result.Refused).reason

    private fun ok(r: GrantVerifier.Result): GrantVerifier.Result.Ok = r as GrantVerifier.Result.Ok

    @Test
    fun aGrantSignedByTheBuildsKeyForThisPhoneIsAcceptedWithEveryFieldRead() {
        val grantText = Fx.grantJson(tag)
        val a = answer(grantText)
        val r = ok(verifier.verify(a, tag))
        assertEquals(PlanKind.PLAN, r.grant.kind)
        assertEquals("plus-30", r.grant.planId)
        assertEquals(tag, r.grant.deviceTag)
        assertEquals(Fx.T0, r.grant.iatMs)
        assertEquals(Fx.EXP, r.grant.expMs)
        assertEquals(Fx.GRACE, r.grant.graceMs)
        assertEquals(Fx.DAY, r.grant.refreshMs)
        assertEquals(PlanLimits(true, 104_857_600, true, 20, true, 3), r.grant.limits)
        assertArrayEquals("kept exactly as signed", grantText.toByteArray(Charsets.UTF_8), r.grantBytes)
        assertArrayEquals(PlanJson.fromUrl(a.sig), r.sig)
        assertEquals("k1", r.kid)
        assertEquals(Fx.SMP, r.smp)
        assertEquals(Fx.XFTP, r.xftp)
    }

    @Test
    fun aGrantSignedByAnotherKeyUnderAKnownKeyIdIsRefused() {
        val impostor = TestSigner("k1")
        assertEquals(Reason.BAD_SIGNATURE, reason(verifier.verify(answer(by = impostor), tag)))
    }

    @Test
    fun aKeyIdTheBuildDoesNotKnowIsRefusedBeforeAnythingIsDecoded() {
        val a = SignedGrant("%%% not base64 %%%", "%%%", "k9", Fx.SMP, Fx.XFTP)
        assertEquals(Reason.UNKNOWN_KID, reason(verifier.verify(a, tag)))
        assertEquals(Reason.UNKNOWN_KID, reason(verifier.verify(answer(kid = "k2"), tag)))
    }

    @Test
    fun aGrantChangedAfterSigningIsRefused() {
        val original = Fx.grantJson(tag).toByteArray(Charsets.UTF_8)
        val longer = Fx.grantJson(tag, exp = Fx.EXP + 365 * Fx.DAY).toByteArray(Charsets.UTF_8)
        val a = SignedGrant(Fx.url(longer), Fx.url(signer.sign(original)), signer.kid, Fx.SMP, Fx.XFTP)
        assertEquals(Reason.BAD_SIGNATURE, reason(verifier.verify(a, tag)))

        val flipped = original.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
        val b = SignedGrant(Fx.url(flipped), Fx.url(signer.sign(original)), signer.kid, Fx.SMP, Fx.XFTP)
        assertEquals(Reason.BAD_SIGNATURE, reason(verifier.verify(b, tag)))
    }

    @Test
    fun aMalformedSignatureIsABadSignatureNotACrash() {
        val bytes = Fx.grantJson(tag).toByteArray(Charsets.UTF_8)
        for (sig in listOf(byteArrayOf(1, 2, 3), ByteArray(72), ByteArray(0))) {
            assertEquals(Reason.BAD_SIGNATURE, reason(verifier.verifyBytes(bytes, sig, signer.kid, tag, Fx.SMP, Fx.XFTP)))
        }
    }

    @Test
    fun aGrantMadeForAnotherPhonesTokenIsRefused() {
        val otherTag = Fx.tag(Fx.device(fill = 9))
        assertEquals(Reason.WRONG_DEVICE, reason(verifier.verify(answer(Fx.grantJson(otherTag)), tag)))
        assertEquals(Reason.WRONG_DEVICE, reason(verifier.verify(answer(Fx.grantJson(tag.uppercase())), tag)))
        val noDevice = """{"v":1,"kind":"plan","plan":"plus-30","iat":${Fx.T0},"exp":${Fx.EXP},"graceMs":0,"refreshMs":1,"limits":${Fx.LIMITS}}"""
        assertEquals(Reason.WRONG_DEVICE, reason(verifier.verify(answer(noDevice), tag)))
    }

    @Test
    fun relayPasswordsWithAnythingButAsciiLettersAndDigitsAreRefused() {
        val bad = listOf<Any?>(
            "pass:word", "pass@host", "pass/word", "pass word", "pass%40", "päss", "пароль", "pass\u0000", "a\nb",
            "", "a".repeat(RelayAddresses.MAX_PASSWORD + 1), 12345, true, JSONObject.NULL, null,
        )
        for (smp in bad) {
            assertEquals("smp=$smp", Reason.BAD_PASSWORD, reason(verifier.verify(answer(smp = smp), tag)))
        }
        for (xftp in bad.filter { it != null && it != JSONObject.NULL }) {
            assertEquals("xftp=$xftp", Reason.BAD_PASSWORD, reason(verifier.verify(answer(xftp = xftp), tag)))
        }
        val longest = "a".repeat(RelayAddresses.MAX_PASSWORD)
        assertEquals(longest, ok(verifier.verify(answer(smp = longest), tag)).smp)
    }

    @Test
    fun theLongestRelayPasswordIsTheOneTheRelayAddressesAcceptAndNotOneCharacterMore() {
        // The grant's passwords go into the relay addresses: one limit for both, so a password the grant accepts is never
        // one the addresses then refuse.
        assertEquals(255, RelayAddresses.MAX_PASSWORD)
        val at = "a".repeat(255)
        assertEquals(at, ok(verifier.verify(answer(smp = at, xftp = at), tag)).smp)
        assertEquals(at, ok(verifier.verify(answer(smp = at, xftp = at), tag)).xftp)
        val over = "a".repeat(256)
        assertEquals(Reason.BAD_PASSWORD, reason(verifier.verify(answer(smp = over), tag)))
        assertEquals(Reason.BAD_PASSWORD, reason(verifier.verify(answer(xftp = over), tag)))
    }

    @Test
    fun noFileRelayPasswordIsAcceptedAsNull() {
        assertNull(ok(verifier.verify(answer(xftp = JSONObject.NULL), tag)).xftp)
        assertNull(ok(verifier.verify(answer(xftp = null), tag)).xftp)
    }

    @Test
    fun unknownFieldsInTheGrantAndInItsLimitsAreIgnored() {
        val limits = """{"files":true,"maxFileBytes":104857600,"groups":true,"maxGroupMembers":20,"names":true,"passes":3,"calls":true,"x":{"y":[1,2]}}"""
        val grant = Fx.grantJson(tag, limits = limits, extra = ""","region":"eu","future":{"a":1},"list":[1,"two",null]""")
        val r = ok(verifier.verify(answer(grant), tag))
        assertEquals(PlanLimits(true, 104_857_600, true, 20, true, 3), r.grant.limits)
    }

    @Test
    fun theChecksRunInTheProtocolsOrderAndTheFirstFailureNamesTheReason() {
        val otherTag = Fx.tag(Fx.device(fill = 9))
        val everythingWrong = Fx.grantJson(otherTag, iat = Fx.EXP + Fx.GRACE + 1)
        assertEquals(Reason.UNKNOWN_KID, reason(verifier.verify(answer(everythingWrong, smp = "x:y", kid = "k2"), tag)))
        assertEquals(Reason.BAD_SIGNATURE, reason(verifier.verify(answer(everythingWrong, smp = "x:y", by = TestSigner("k1")), tag)))
        val v2 = everythingWrong.replace("\"v\":1", "\"v\":2")
        assertEquals(Reason.BAD_VERSION, reason(verifier.verify(answer(v2, smp = "x:y"), tag)))
        val trial = everythingWrong.replace("\"kind\":\"plan\"", "\"kind\":\"trial\"")
        assertEquals(Reason.BAD_KIND, reason(verifier.verify(answer(trial, smp = "x:y"), tag)))
        assertEquals(Reason.WRONG_DEVICE, reason(verifier.verify(answer(everythingWrong, smp = "x:y"), tag)))
        val lateForMe = Fx.grantJson(tag, iat = Fx.EXP + Fx.GRACE + 1)
        assertEquals(Reason.BAD_TIMES, reason(verifier.verify(answer(lateForMe, smp = "x:y"), tag)))
    }

    @Test
    fun aGrantSignedAtExactlyTheEndOfGraceIsAcceptedAndOneMillisecondLaterIsNot() {
        assertTrue(verifier.verify(answer(Fx.grantJson(tag, iat = Fx.EXP + Fx.GRACE)), tag) is GrantVerifier.Result.Ok)
        assertEquals(Reason.BAD_TIMES, reason(verifier.verify(answer(Fx.grantJson(tag, iat = Fx.EXP + Fx.GRACE + 1)), tag)))
    }

    @Test
    fun theGrantAndSignatureMustBeUnpaddedBase64Url() {
        val bytes = Fx.grantJson(tag).toByteArray(Charsets.UTF_8)
        val sig = signer.sign(bytes)
        val grant = Fx.url(bytes)
        val cases = listOf(
            SignedGrant("$grant=", Fx.url(sig), signer.kid, Fx.SMP, Fx.XFTP),
            SignedGrant(grant, Fx.url(sig) + "==", signer.kid, Fx.SMP, Fx.XFTP),
            SignedGrant(grant, "ab+c/def", signer.kid, Fx.SMP, Fx.XFTP),
            SignedGrant("", Fx.url(sig), signer.kid, Fx.SMP, Fx.XFTP),
            SignedGrant(grant, "a", signer.kid, Fx.SMP, Fx.XFTP),
        )
        for (c in cases) assertEquals(Reason.BAD_ENCODING, reason(verifier.verify(c, tag)))
    }

    @Test
    fun aGrantThatIsNotStrictJsonOrMissesAFieldOrHasOneOfTheWrongTypeIsRefused() {
        val t = Fx.T0
        val e = Fx.EXP
        val l = Fx.LIMITS
        val bad = listOf(
            "not json",
            "[1,2]",
            """{"v":1,"kind":"plan","plan":"plus-30","device":"$tag","exp":$e,"graceMs":0,"refreshMs":1,"limits":$l}""",
            """{"v":1,"kind":"plan","plan":"plus-30","device":"$tag","iat":$t,"exp":$e,"graceMs":0,"limits":$l}""",
            """{"v":1,"kind":"plan","plan":"plus-30","device":"$tag","iat":$t,"exp":$e,"graceMs":0,"refreshMs":1}""",
            """{"v":1,"kind":"plan","device":"$tag","iat":$t,"exp":$e,"graceMs":0,"refreshMs":1,"limits":$l}""",
            Fx.grantJson(tag, plan = "plus 30"),
            Fx.grantJson(tag, plan = ""),
            Fx.grantJson(tag, plan = "p".repeat(GrantVerifier.MAX_PLAN_ID_CHARS + 1)),
            Fx.grantJson(tag).replace("\"exp\":$e", "\"exp\":\"$e\""),
            Fx.grantJson(tag).replace("\"iat\":$t", "\"iat\":1.5"),
            Fx.grantJson(tag).replace("\"iat\":$t", "\"iat\":0"),
            Fx.grantJson(tag).replace("\"exp\":$e", "\"exp\":-1"),
            Fx.grantJson(tag, grace = -1),
            Fx.grantJson(tag, refresh = 0),
            Fx.grantJson(tag).replace("\"exp\":$e", "\"exp\":99999999999999999999"),
            Fx.grantJson(tag, limits = l.replace("\"files\":true", "\"files\":\"true\"")),
            Fx.grantJson(tag, limits = l.replace("\"files\":true", "\"files\":1")),
            Fx.grantJson(tag, limits = l.replace("\"maxFileBytes\":104857600", "\"maxFileBytes\":-1")),
            Fx.grantJson(tag, limits = l.replace("\"maxGroupMembers\":20", "\"maxGroupMembers\":0")),
            Fx.grantJson(tag, limits = l.replace("\"maxGroupMembers\":20", "\"maxGroupMembers\":3000000000")),
            Fx.grantJson(tag, limits = l.replace("\"passes\":3", "\"passes\":-1")),
            Fx.grantJson(tag, limits = l.replace(",\"names\":true", "")),
            Fx.grantJson(tag, limits = "[]"),
        )
        for (g in bad) assertEquals(g, Reason.BAD_GRANT, reason(verifier.verify(answer(g), tag)))
    }

    @Test
    fun theVersionMustBeTheNumberOne() {
        for (v in listOf("2", "0", "\"1\"", "1.0", "null")) {
            val g = Fx.grantJson(tag).replace("\"v\":1", "\"v\":$v")
            assertEquals(v, Reason.BAD_VERSION, reason(verifier.verify(answer(g), tag)))
        }
        val noVersion = Fx.grantJson(tag).replace("\"v\":1,", "")
        assertEquals(Reason.BAD_VERSION, reason(verifier.verify(answer(noVersion), tag)))
    }

    @Test
    fun onlyThePlanAndGuestKindsAreKnown() {
        assertEquals(PlanKind.GUEST, ok(verifier.verify(answer(Fx.grantJson(tag, kind = "guest", limits = Fx.GUEST_LIMITS)), tag)).grant.kind)
        for (k in listOf("trial", "PLAN", "")) {
            assertEquals(k, Reason.BAD_KIND, reason(verifier.verify(answer(Fx.grantJson(tag, kind = k)), tag)))
        }
    }

    @Test
    fun aMissingOrNullGroupLimitMeansTheProductsOwnLimit() {
        val nullMembers = Fx.LIMITS.replace("\"maxGroupMembers\":20", "\"maxGroupMembers\":null")
        assertNull(ok(verifier.verify(answer(Fx.grantJson(tag, limits = nullMembers)), tag)).grant.limits.maxGroupMembers)
        val noMembers = Fx.LIMITS.replace(",\"maxGroupMembers\":20", "")
        assertNull(ok(verifier.verify(answer(Fx.grantJson(tag, limits = noMembers)), tag)).grant.limits.maxGroupMembers)
    }

    @Test
    fun grantBytesThatAreNotUtf8AreRefusedEvenWhenSigned() {
        // 0xC3 starts a two-byte sequence; '(' (0x28) can't continue it.
        val broken = Fx.grantJson(tag).toByteArray(Charsets.UTF_8).also { it[10] = 0xC3.toByte(); it[11] = 0x28 }
        assertEquals(Reason.BAD_GRANT, reason(verifier.verifyBytes(broken, signer.sign(broken), signer.kid, tag, Fx.SMP, Fx.XFTP)))
    }

    @Test
    fun keysThatAreNotP256PublicKeysAreDroppedSoTheirGrantsFailClosed() {
        val p384 = TestSigner("k3", curve = "secp384r1")
        val v = GrantVerifier(mapOf("k1" to signer.publicB64, "k3" to p384.publicB64, "k4" to "not a key", "k5" to ""))
        assertEquals(setOf("k1"), v.kids())
        assertEquals(Reason.UNKNOWN_KID, reason(v.verify(answer(by = p384, kid = "k3"), tag)))
        assertTrue(v.verify(answer(), tag) is GrantVerifier.Result.Ok)
        assertTrue("no keys at all: every grant fails", GrantVerifier(emptyMap()).verify(answer(), tag) is GrantVerifier.Result.Refused)
    }

    @Test
    fun aConfigKeyWithoutBase64PaddingStillParses() {
        val unpadded = signer.publicB64.trimEnd('=')
        assertEquals(setOf("k1"), GrantVerifier(mapOf("k1" to unpadded)).kids())
    }

    @Test
    fun aStoredRecordAndAFreshAnswerAreJudgedByTheSameChecks() {
        val bytes = Fx.grantJson(tag).toByteArray(Charsets.UTF_8)
        val sig = signer.sign(bytes)
        val fresh = verifier.verify(SignedGrant(Fx.url(bytes), Fx.url(sig), signer.kid, Fx.SMP, JSONObject.NULL), tag)
        val stored = verifier.verifyBytes(bytes, sig, signer.kid, tag, Fx.SMP, JSONObject.NULL)
        assertEquals(ok(fresh).grant.expMs, ok(stored).grant.expMs)
        assertEquals(Reason.WRONG_DEVICE, reason(verifier.verifyBytes(bytes, sig, signer.kid, "0000000000000000", Fx.SMP, null)))
    }

    @Test
    fun nothingTheVerifierReturnsPrintsAPasswordOrTheGrant() {
        val r = verifier.verify(answer(), tag)
        val printed = listOf(r.toString(), ok(r).grant.toString(), answer().toString(), verifier.toString())
        for (p in printed) {
            assertFalse(p, p.contains(Fx.SMP) || p.contains(Fx.XFTP) || p.contains(tag) || p.contains("plus-30"))
        }
    }
}
