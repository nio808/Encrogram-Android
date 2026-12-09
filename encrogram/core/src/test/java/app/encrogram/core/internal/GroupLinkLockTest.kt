package app.encrogram.core.internal

import app.encrogram.core.api.LinkCheck
import app.encrogram.core.backup.Kdf
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * K5 part 2: "password to join" = a locked group link (research/locks-and-duress.md §3.3). Most tests use few rounds
 * (the seam [GroupLinkLock.lock] and [GroupLinkLock.open] keep for tests); one runs the real 210 000.
 */
class GroupLinkLockTest {

    private val host = "encrogram.nytmanager.com"
    private val allowed = setOf(host, "engrogramapi.nytmanager.com")
    private val linkKey = "x7Yk_9-Qw3ErTyUiOpAsDfGhJkLzXcVbNm123456789"  // 32 bytes, base64url
    private val fp = "7fc79ge_ADax0g_Lwu6YYwI1hFH6KwOG0y11w1YVORg"
    private val smp = listOf("smp://$fp=@$host:5223")

    private val plain = "https://$host/g#$linkKey"
    private val plainWithRelay = "https://$host/g#$linkKey?p=5223&c=$fp"

    private val password = "correct horse 1"
    private val fast = 1_000

    private fun lock(link: String = plain, pw: String = password, random: (ByteArray) -> Unit = { java.security.SecureRandom().nextBytes(it) }) =
        GroupLinkLock.lock(link, pw.toCharArray(), random, fast)

    private fun open(locked: String, pw: String = password) = GroupLinkLock.open(locked, pw.toCharArray(), fast)

    @Test
    fun theRightPasswordOpensTheLinkWithTheRealRounds() {
        assertEquals(210_000, GroupLinkLock.ITERATIONS)
        val locked = GroupLinkLock.lock(plain, password.toCharArray())
        assertEquals(plain, GroupLinkLock.open(locked, password.toCharArray()))
    }

    @Test
    fun roundTripsAndTheLinkChecks() {
        for (link in listOf(plain, plainWithRelay)) {
            val locked = lock(link)
            assertTrue(locked.startsWith("https://$host/g#p1."))
            // What the joiner's phone sees: a link that needs the password, never one the core reads.
            assertEquals(LinkCheck.NeedsPassword, LinkChecker.check(locked, allowed))
            assertEquals(LinkCheck.NeedsPassword, LinkChecker.check(locked, allowed, smp))
            assertEquals(LinkCheck.NeedsPassword, LinkChecker.check(LinkChecker.expand(locked, smp), allowed, smp))
            assertEquals(locked, LinkChecker.analyze(locked, allowed, smp).normalized)
            // What the password opens: exactly the link that was locked, which checks as any plain link does.
            val opened = open(locked)
            assertEquals(link, opened)
            assertEquals(LinkCheck.Approved, LinkChecker.check(LinkChecker.expand(opened!!, smp), allowed, smp))
        }
    }

    @Test
    fun aWrongPasswordOpensNothing() {
        val locked = lock()
        for (wrong in listOf("correct horse 2", "Correct horse 1", "correct horse 1 ", "", "x")) assertNull(wrong, open(locked, wrong))
        assertNull(GroupLinkLock.open(locked, charArrayOf('a', '\uD800'), fast))
    }

    @Test
    fun everyChangedByteOpensNothing() {
        val locked = lock()
        val payload = LinkChecker.lockedGroupLink(locked)!!.payload
        assertEquals(GroupLinkLock.SALT_BYTES + GroupLinkLock.NONCE_BYTES + linkKey.length + GroupLinkLock.TAG_BYTES, payload.size)
        for (i in payload.indices) {
            val changed = payload.copyOf().also { it[i] = (it[i].toInt() xor 0x01).toByte() }
            assertNull("byte $i", open(LinkChecker.lockedGroupLinkText(host, changed)))
        }
        // Cut short or grown: not a whole payload, or a tag that no longer verifies.
        assertNull(open(LinkChecker.lockedGroupLinkText(host, payload.copyOf(payload.size - 1))))
        assertNull(open(LinkChecker.lockedGroupLinkText(host, payload + byteArrayOf(0))))
    }

    @Test
    fun twoLocksOfOneLinkDiffer() {
        val a = lock()
        val b = lock()
        assertNotEquals(a, b)
        val pa = LinkChecker.lockedGroupLink(a)!!.payload
        val pb = LinkChecker.lockedGroupLink(b)!!.payload
        assertFalse("fresh salt", pa.copyOfRange(0, 16).contentEquals(pb.copyOfRange(0, 16)))
        assertFalse("fresh nonce", pa.copyOfRange(16, 28).contentEquals(pb.copyOfRange(16, 28)))
        assertEquals(plain, open(a))
        assertEquals(plain, open(b))
    }

    @Test
    fun theFormatIsHkdfOverPbkdf2AndAesGcmWithNoAssociatedData() {
        // Pins the wire format for the iOS app: salt | nonce | AES-256-GCM(key, nonce, token) | tag.
        var n = 0
        val locked = lock(random = { b -> for (i in b.indices) b[i] = (n++).toByte() })
        val payload = LinkChecker.lockedGroupLink(locked)!!.payload
        val salt = payload.copyOfRange(0, 16)
        val nonce = payload.copyOfRange(16, 28)
        assertArrayEquals(ByteArray(16) { it.toByte() }, salt)
        assertArrayEquals(ByteArray(12) { (it + 16).toByte() }, nonce)
        val stretched = Kdf.pbkdf2HmacSha512(password.toByteArray(Charsets.UTF_8), salt, fast, 32)
        val key = Kdf.hkdfSha256(stretched, null, "encrogram group link v1".toByteArray(Charsets.US_ASCII), 32)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        val token = cipher.doFinal(payload, 28, payload.size - 28)
        assertEquals(linkKey, String(token, Charsets.US_ASCII))
    }

    @Test
    fun theHostStaysOutsideAndAMovedLinkOpensOnlyOnItsNewHost() {
        val payload = LinkChecker.lockedGroupLink(lock())!!.payload
        val moved = LinkChecker.lockedGroupLinkText("evil.example", payload)
        assertEquals(LinkCheck.UnapprovedRelay("evil.example"), LinkChecker.check(moved, allowed))
        val opened = open(moved)
        assertEquals("https://evil.example/g#$linkKey", opened)
        assertEquals(LinkCheck.UnapprovedRelay("evil.example"), LinkChecker.check(opened, allowed))
    }

    @Test
    fun onlyAPlainHttpsGroupLinkCanBeLocked() {
        val fullGroupLink = "simplex:/contact#/?v=2-7&smp=" + java.net.URLEncoder.encode("smp://$fp@$host:5223/q1q2q3q4#/?v=1-4&dh=abc", "UTF-8")
        // A whole group link, but too long for a payload (many h= hosts).
        val tooLong = "https://$host/g#$linkKey?p=5223&c=$fp&h=" + (1..30).joinToString(",") { "relay$it.example" }
        assertNotNull(LinkChecker.plainGroupLink(tooLong))
        val notLockable = listOf(
            "simplex:/g#$linkKey?h=$host",                 // no host of its own
            "https://$host/a#$linkKey",                      // a personal link
            "https://$host/i#$linkKey/$linkKey",             // a one-time invite
            fullGroupLink,
            lock(),                                          // already locked
            tooLong,
            "https://$host/g#short",
            "hello",
        )
        for (link in notLockable) {
            assertFalse(link, GroupLinkLock.lockable(link))
            try {
                GroupLinkLock.lock(link, password.toCharArray(), { }, fast)
                fail("locked <$link>")
            } catch (e: IllegalArgumentException) {
                // Fixed words only: never the link.
                assertFalse(e.message.orEmpty().contains(host))
                assertFalse(e.message.orEmpty().contains(linkKey))
            }
        }
        assertTrue(GroupLinkLock.lockable(plain))
        assertTrue(GroupLinkLock.lockable(plainWithRelay))
    }

    @Test
    fun anEmptyOrBrokenPasswordLocksNothing() {
        for (pw in listOf(CharArray(0), charArrayOf('a', 'b', '\uD800'))) {
            try {
                GroupLinkLock.lock(plain, pw, { }, fast)
                fail("locked with an unusable password")
            } catch (expected: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun thePasswordIsOnlyRead() {
        val pw = password.toCharArray()
        val locked = GroupLinkLock.lock(plain, pw, { java.security.SecureRandom().nextBytes(it) }, fast)
        assertArrayEquals(password.toCharArray(), pw)
        assertNotNull(GroupLinkLock.open(locked, pw, fast))
        assertArrayEquals(password.toCharArray(), pw)
    }

    @Test
    fun garbageOpensNothing() {
        for (s in listOf("", "hello", plain, "https://$host/g#p1.", "https://$host/g#p1.AAAA", "https://$host/g#p2.AAAA")) {
            assertNull(s, open(s))
        }
    }
}
