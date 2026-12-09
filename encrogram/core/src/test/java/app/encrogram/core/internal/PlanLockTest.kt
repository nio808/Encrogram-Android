package app.encrogram.core.internal

import app.encrogram.core.api.EngineState
import app.encrogram.core.internal.PlanLock.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/** G3: the plan lock's transition table ([PlanLock]). Pure. */
class PlanLockTest {

    @Test
    fun everyStateAndGrantHasOneAction() {
        val expected = mapOf(
            (EngineState.NEEDS_PLAN to true) to Action.UNLOCK,
            (EngineState.NEEDS_PLAN to false) to Action.NONE,
            (EngineState.RUNNING to true) to Action.REAPPLY,
            (EngineState.RUNNING to false) to Action.LOCK,
            (EngineState.NEEDS_PROFILE to true) to Action.NONE,
            (EngineState.NEEDS_PROFILE to false) to Action.LOCK,
            (EngineState.NOT_STARTED to true) to Action.NONE,
            (EngineState.NOT_STARTED to false) to Action.NONE,
            (EngineState.STARTING to true) to Action.NONE,
            (EngineState.STARTING to false) to Action.NONE,
            (EngineState.FAILED to true) to Action.NONE,
            (EngineState.FAILED to false) to Action.NONE,
        )
        assertEquals(EngineState.values().size * 2, expected.size)
        for ((key, action) in expected) assertEquals("$key", action, PlanLock.onGrantChange(key.first, key.second))
    }

    @Test
    fun aStartGoesWhereTheGrantAndProfileSay() {
        assertEquals(PlanLock.Next.LOCKED, PlanLock.afterOpen(granted = false, hasProfile = true))
        assertEquals(PlanLock.Next.LOCKED, PlanLock.afterOpen(granted = false, hasProfile = false))
        assertEquals(PlanLock.Next.NEEDS_PROFILE, PlanLock.afterOpen(granted = true, hasProfile = false))
        assertEquals(PlanLock.Next.RUN, PlanLock.afterOpen(granted = true, hasProfile = true))
    }

    @Test
    fun aLockedDeleteSettlesOnlyWhatThePhoneHolds() {
        val none = PendingLinkDelete.Read.None
        val remembered = PendingLinkDelete.Read.Link("https://encrogram.nytmanager.com/a#x")
        val link = StoredLink.Present("https://encrogram.nytmanager.com/a#x", null)
        assertEquals(MyLinkRemoval.NONE, PlanLock.lockedLinkStep(false, StoredLink.None, none))
        assertEquals(MyLinkRemoval.NONE, PlanLock.lockedLinkStep(true, StoredLink.None, none))
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, PlanLock.lockedLinkStep(true, link, none))
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, PlanLock.lockedLinkStep(true, StoredLink.Unreadable, none))
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, PlanLock.lockedLinkStep(false, StoredLink.None, remembered))
        assertEquals(MyLinkRemoval.NOT_CONFIRMED, PlanLock.lockedLinkStep(true, StoredLink.None, PendingLinkDelete.Read.Unreadable))
    }
}
