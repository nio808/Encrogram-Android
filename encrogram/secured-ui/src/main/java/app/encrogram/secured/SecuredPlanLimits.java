package app.encrogram.secured;

import app.encrogram.core.api.PlanLimits;

/**
 * The one place that answers "does this plan include X" for the UI. The engine and the file server enforce the same
 * limits; the screens only reflect them (hide the entry point), never decide. Pure Java.
 */
final class SecuredPlanLimits {

    enum Feature { SEND_FILES, CREATE_GROUPS, CLAIM_NAME }

    private SecuredPlanLimits() {}

    /** Null limits mean a build with no gate: everything is included. */
    static boolean allows(PlanLimits limits, Feature feature) {
        if (limits == null) return true;
        switch (feature) {
            case SEND_FILES:
                return limits.getCanSendFiles();
            case CREATE_GROUPS:
                return limits.getCanCreateGroups();
            case CLAIM_NAME:
                return limits.getCanClaimName();
            default:
                return false;
        }
    }
}
