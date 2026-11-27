package app.encrogram.core.internal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** One short link written two ways, and the personal-link shape (`@names`, [LinkChecker.sameShortLink]). */
class SameShortLinkTest {

    private val fp = "7fc79ge_ADax0g_Lwu6YYwI1hFH6KwOG0y11w1YVORg"
    private val key = MyLinkSamples.KEY
    private val host = "encrogram.nytmanager.com"

    @Test
    fun theHttpsAndAppForms_compactOrNot_areOneLink() {
        val forms = listOf(
            "https://$host/a#$key?p=5223&c=$fp",
            "https://$host/a#$key",
            "https://Encrogram.NytManager.com./a#$key",
            "  https://$host/a#$key  ",
            "HTTPS://$host/a#$key",
            "simplex:/a#$key?h=$host",
            "simplex:/a#$key?h=$host&p=5223&c=$fp",
            "https://$host/a#$key=",
        )
        for (a in forms) for (b in forms) assertTrue("$a ~ $b", LinkChecker.sameShortLink(a, b))
    }

    @Test
    fun hostsCompareAsASet() {
        assertTrue(LinkChecker.sameShortLink("simplex:/a#$key?h=$host,b.example.com", "simplex:/a#$key?h=b.example.com,$host"))
        assertTrue(LinkChecker.sameShortLink("https://$host/a#$key?h=b.example.com", "simplex:/a#$key?h=b.example.com,$host"))
        assertFalse(LinkChecker.sameShortLink("https://$host/a#$key?h=b.example.com", "https://$host/a#$key"))
    }

    @Test
    fun anotherKeyHostOrKindIsAnotherLink() {
        val mine = "https://$host/a#$key"
        assertFalse(LinkChecker.sameShortLink(mine, "https://$host/a#y" + key.drop(1)))
        assertFalse(LinkChecker.sameShortLink(mine, "https://smp.simplex.im/a#$key"))
        assertFalse(LinkChecker.sameShortLink(mine, "simplex:/a#$key?h=smp.simplex.im"))
        assertFalse(LinkChecker.sameShortLink(mine, "https://$host/g#$key"))
        assertFalse(LinkChecker.sameShortLink(mine, "https://$host/i#AbCdEfGhIjKlMnOpQrStUvWxYz012345/$key"))
        // Key characters are case sensitive.
        assertFalse(LinkChecker.sameShortLink(mine, "https://$host/a#" + key.uppercase()))
    }

    @Test
    fun anythingButAShortLinkMatchesNothing() {
        val mine = "https://$host/a#$key"
        listOf(null, "", "alice", "https://$host/a", "simplex:/a#$key", MyLinkSamples.FULL_ADDRESS, "https://user@$host/a#$key",
            "https://$host:443/a#$key", "https://$host/a#$key?x=1", "https://$host/a#short", "ftp://$host/a#$key")
            .forEach {
                assertFalse("$it", LinkChecker.sameShortLink(mine, it))
                assertFalse("$it", LinkChecker.sameShortLink(it, it))
            }
    }

    @Test
    fun aPersonalLinkByItsShape() {
        assertTrue(LinkChecker.isShortContactLink("https://$host/a#$key"))
        assertTrue(LinkChecker.isShortContactLink("simplex:/a#$key?h=$host"))
        listOf(null, "", "https://$host/i#AbCdEfGhIjKlMnOpQrStUvWxYz012345/$key", "https://$host/g#$key", "simplex:/g#$key?h=$host",
            MyLinkSamples.FULL_ADDRESS, FakeCore.FULL_INVITE, "alice").forEach { assertFalse("$it", LinkChecker.isShortContactLink(it)) }
    }
}
