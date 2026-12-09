package app.encrogram.core.internal

import app.encrogram.core.api.PlanLimits
import app.encrogram.core.api.SecuredError

/**
 * What the plan's [PlanLimits] allow, one rule per limit (G3). Each answers null (allowed) or the [SecuredError] to
 * refuse with (kind PLAN_LIMIT, a fixed sentence from [ErrorMapper]). Pure. With [PlanLimits.OPEN] every rule allows
 * everything the engine allowed before plans existed.
 *
 * Only what we send is limited. Receiving, auto-download thresholds and joining groups never are: a contact's file or
 * invitation must still arrive whatever this phone's plan.
 */
internal object PlanLimitRules {

    /** Photos, videos, voice messages and files. A profile or group photo is not a file (it travels in the profile). */
    fun sendFiles(l: PlanLimits): SecuredError? = if (l.canSendFiles) null else ErrorMapper.planNoFiles()

    /**
     * A prepared file of [sizeBytes]. The product cap ([productCapBytes], 100 MB) is checked by the media code with its
     * own sentence; this refuses only above a plan cap that is lower than it.
     */
    fun fileSize(l: PlanLimits, sizeBytes: Long, productCapBytes: Long): SecuredError? = when {
        !l.canSendFiles -> ErrorMapper.planNoFiles()
        l.maxFileBytes < productCapBytes && sizeBytes > l.maxFileBytes -> ErrorMapper.planFileSize(l.maxFileBytes)
        else -> null
    }

    fun createGroup(l: PlanLimits): SecuredError? = if (l.canCreateGroups) null else ErrorMapper.planNoGroups()

    /** A group that would hold [membersAfter] people (us included) after an add. Null max: no limit. */
    fun groupSize(l: PlanLimits, membersAfter: Int): SecuredError? {
        val max = l.maxGroupMembers ?: return null
        return if (membersAfter > max) ErrorMapper.planGroupSize(max) else null
    }

    /**
     * Making or showing a group's link, with [members] people in it now. A link lets anyone join without our check, so it
     * is offered only while the group still has room under the plan's size. An existing link keeps working: the core
     * accepts joins through it without asking us.
     */
    fun groupLink(l: PlanLimits, members: Int): SecuredError? {
        val max = l.maxGroupMembers ?: return null
        return if (members >= max) ErrorMapper.planGroupSize(max) else null
    }

    /** Claiming an `@name`. Forgetting a requested one is always allowed. */
    fun claimName(l: PlanLimits): SecuredError? = if (l.canClaimName) null else ErrorMapper.planNoName()
}
