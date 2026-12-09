package app.encrogram.core.internal

import app.encrogram.core.api.MemberRole
import app.encrogram.core.api.MemberRole.ADMIN
import app.encrogram.core.api.MemberRole.MEMBER
import app.encrogram.core.api.MemberRole.MODERATOR
import app.encrogram.core.api.MemberRole.OBSERVER
import app.encrogram.core.api.MemberRole.OWNER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * K5: the group rules for passwords (research/locks-and-duress.md §3.3). The older link, role and removal rules are
 * pinned in GroupLinksTest, which these leave as they were.
 */
class GroupRulesTest {

    private fun g(role: MemberRole, status: String = "connected") = CoreGroup(3, "Team", role, status, 3)

    @Test
    fun withoutAJoinPasswordTheLinkRuleIsUnchanged() {
        for (role in listOf(OWNER, ADMIN)) {
            assertNull(GroupRules.linkRefusal(g(role)))
            assertNull(GroupRules.linkRefusal(g(role), joinPassword = false, lockedLinkHere = false))
            assertNull(GroupRules.linkRefusal(g(role), joinPassword = false, lockedLinkHere = true))
        }
        for (role in listOf(MODERATOR, MEMBER, OBSERVER)) assertEquals(ErrorMapper.ONLY_ADMINS_LINK, GroupRules.linkRefusal(g(role)))
    }

    @Test
    fun withAJoinPasswordOnlyTheOwnerWithTheLockedLinkGetsOne() {
        // Admins are refused in plain words; so is everyone below (the password sentence is the more exact one).
        for (role in listOf(ADMIN, MODERATOR, MEMBER, OBSERVER)) {
            for (here in listOf(false, true)) {
                assertEquals("$role", ErrorMapper.ONLY_OWNER_LINK_PASSWORD, GroupRules.linkRefusal(g(role), joinPassword = true, lockedLinkHere = here))
            }
        }
        // The owner whose phone keeps the locked link: allowed (the engine answers that link and makes nothing).
        assertNull(GroupRules.linkRefusal(g(OWNER), joinPassword = true, lockedLinkHere = true))
        // An owner without it (another owner set the password, or this phone was restored): a plain link would get round it.
        assertEquals(ErrorMapper.JOIN_LINK_NOT_KEPT, GroupRules.linkRefusal(g(OWNER), joinPassword = true, lockedLinkHere = false))
        // Membership comes first, as before.
        assertEquals(ErrorMapper.NOT_A_MEMBER, GroupRules.linkRefusal(g(OWNER, "left"), joinPassword = true, lockedLinkHere = true))
        assertEquals(ErrorMapper.NOT_JOINED, GroupRules.linkRefusal(g(ADMIN, "invited"), joinPassword = true, lockedLinkHere = false))
        assertEquals(ErrorMapper.GROUP_CONNECTING, GroupRules.linkRefusal(g(ADMIN, "accepted"), joinPassword = true, lockedLinkHere = false))
    }

    @Test
    fun theAdminSentenceIsPlain() {
        assertEquals("Only the owner can share this group's link while it has a password.", ErrorMapper.ONLY_OWNER_LINK_PASSWORD)
    }

    /** Review rk3, finding 1: any phone without the locked link, owners included, drops its own link. The table row by row. */
    @Test
    fun anyOwnLinkGoesWhileTheJoinPasswordIsOnUnlessItIsTheLockedOne() {
        for (role in listOf(OWNER, ADMIN, MODERATOR, MEMBER, OBSERVER)) {
            // Row 1: the bit off.
            for (here in listOf(false, true)) for (changing in listOf(false, true)) {
                assertFalse("$role", GroupRules.linkMustGo(g(role), joinPassword = false, lockedLinkHere = here, changing = changing))
            }
            // Row 5: on, nothing kept, nothing changing: it goes, whatever the role.
            assertTrue("$role", GroupRules.linkMustGo(g(role), joinPassword = true, lockedLinkHere = false, changing = false))
            // Row 3: this phone's link is the locked one.
            assertFalse("$role", GroupRules.linkMustGo(g(role), joinPassword = true, lockedLinkHere = true, changing = false))
            // Row 4: this phone is replacing it.
            assertFalse("$role", GroupRules.linkMustGo(g(role), joinPassword = true, lockedLinkHere = false, changing = true))
        }
        // Row 2: invited, or no longer a member.
        for (status in listOf("invited", "left", "removed")) {
            assertFalse(status, GroupRules.linkMustGo(g(ADMIN, status), joinPassword = true, lockedLinkHere = false, changing = false))
        }
    }

    /** Review rk4, finding 4: a failed drop waits [GroupRules.LINK_DROP_RETRY_MS] of elapsedRealtime, not one list load. */
    @Test
    fun aFailedDropIsDueAgainOnlyAfterItsBackOff() {
        val failed = 5_000_000L
        assertEquals(10 * 60 * 1000L, GroupRules.LINK_DROP_RETRY_MS)
        assertFalse(GroupRules.linkDropRetryDue(failed, failed))
        assertFalse(GroupRules.linkDropRetryDue(failed, failed + GroupRules.LINK_DROP_RETRY_MS - 1))
        assertTrue(GroupRules.linkDropRetryDue(failed, failed + GroupRules.LINK_DROP_RETRY_MS))
        assertTrue("a clock before the failure (a new process) counts as due", GroupRules.linkDropRetryDue(failed, failed - 1))
    }

    @Test
    fun theNotKnownSentenceIsPlain() {
        assertEquals("Secured can't read this group's link right now. Try again in a moment.", ErrorMapper.JOIN_LINK_UNKNOWN)
    }

    @Test
    fun theOwnersSentenceFitsEveryWayThere() {
        assertEquals(
            "This group's link has a password that isn't kept on this phone. Set the password to join again to get a new link.",
            ErrorMapper.JOIN_LINK_NOT_KEPT,
        )
    }

    @Test
    fun onlyTheConnectedOwnerChangesThePasswords() {
        assertNull(GroupRules.passwordRefusal(g(OWNER, "creator")))
        assertNull(GroupRules.passwordRefusal(g(OWNER, "connected")))
        for (role in listOf(ADMIN, MODERATOR, MEMBER, OBSERVER)) assertEquals(ErrorMapper.ONLY_OWNERS_PASSWORD, GroupRules.passwordRefusal(g(role)))
        assertEquals(ErrorMapper.NOT_JOINED, GroupRules.passwordRefusal(g(OWNER, "invited")))
        assertEquals(ErrorMapper.GROUP_CONNECTING, GroupRules.passwordRefusal(g(OWNER, "accepted")))
        assertEquals(ErrorMapper.NOT_A_MEMBER, GroupRules.passwordRefusal(g(OWNER, "left")))
        assertEquals(ErrorMapper.NOT_A_MEMBER, GroupRules.passwordRefusal(g(OWNER, "deleted")))
    }

    @Test
    fun aNewPasswordIs8To64CharactersOfValidText() {
        assertNull("turning it off", GroupRules.newPasswordRefusal(null))
        assertNull(GroupRules.newPasswordRefusal("12345678".toCharArray()))
        assertNull(GroupRules.newPasswordRefusal("x".repeat(64).toCharArray()))
        assertEquals(ErrorMapper.GROUP_PASSWORD_SHORT, GroupRules.newPasswordRefusal("1234567".toCharArray()))
        assertEquals(ErrorMapper.GROUP_PASSWORD_SHORT, GroupRules.newPasswordRefusal(CharArray(0)))
        assertEquals(ErrorMapper.GROUP_PASSWORD_LONG, GroupRules.newPasswordRefusal("x".repeat(65).toCharArray()))
        // Counted in characters as people see them: 8 emoji are 8, not 16.
        assertNull(GroupRules.newPasswordRefusal("😀".repeat(8).toCharArray()))
        assertEquals(ErrorMapper.GROUP_PASSWORD_SHORT, GroupRules.newPasswordRefusal("😀".repeat(7).toCharArray()))
        // A broken character can't be turned into the same bytes twice.
        assertEquals(ErrorMapper.GROUP_PASSWORD_UNUSABLE, GroupRules.newPasswordRefusal("abcdefgh\uD800".toCharArray()))
        // Only read.
        val pw = "12345678".toCharArray()
        GroupRules.newPasswordRefusal(pw)
        assertEquals("12345678", String(pw))
        assertEquals("Use at least 8 characters.", ErrorMapper.GROUP_PASSWORD_SHORT)
        assertEquals("Use at most 64 characters.", ErrorMapper.GROUP_PASSWORD_LONG)
    }
}
