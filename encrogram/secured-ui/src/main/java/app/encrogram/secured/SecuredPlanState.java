package app.encrogram.secured;

import java.util.ArrayList;
import java.util.List;

import app.encrogram.core.api.GuestPasses;
import app.encrogram.core.api.PlanCodes;
import app.encrogram.core.api.PlanKind;
import app.encrogram.core.api.PlanLimits;
import app.encrogram.core.api.PlanState;
import app.encrogram.core.api.PlanStatus;

/**
 * The view-state decisions of the Plan screen and its code field, as pure functions: what the status line says, what the
 * plan includes, whether the guest-pass block is offered and in which state, which buttons are live, and the Settings row.
 * {@link SecuredPlanActivity} (and for the row, Settings) only draws what these return. Pure Java: no Android, no Telegram;
 * strings are chosen by the screen.
 * <pre>
 * Passes: NOT_OFFERED (guest pass, no allowance, or not unlocked) | LOADING | FAILED | EMPTY | LISTED
 * Load (what the async call did): IDLE -> LOADING -> LOADED | FAILED;  FAILED --Try again--> LOADING
 * Make (first match): not ACTIVE (grace too): PLAN_NOT_ACTIVE | call running: BUSY | no list: NOT_LOADED | none left: NONE_LEFT | READY
 * Check reason: no error: NONE | a code stored: PREFIXED (under the row) | no code any more: BARE (under the status)
 * Row: ACTIVE: ACTIVE | GRACE with its end date: WORKS_UNTIL | GRACE without, EXPIRED: ENDED | else NONE
 * Check again, Remove plan: live only while no check, no removal and no code from the field is in flight
 * </pre>
 */
final class SecuredPlanState {

    private SecuredPlanState() {}

    enum Headline { ACTIVE, GRACE, ENDED, NONE }

    static Headline headline(PlanStatus s) {
        if (s == null) return Headline.NONE;
        switch (s.getState()) {
            case ACTIVE:
                return Headline.ACTIVE;
            case GRACE:
                return Headline.GRACE;
            case EXPIRED:
                return Headline.ENDED;
            default:
                return Headline.NONE;   // NOT_REQUIRED, NO_PLAN
        }
    }

    /** The plan's display name: the ids the app knows, a guest pass, or the server's id as it is. */
    enum Name { NONE, BASIC, PLUS, GUEST, OTHER }

    static Name nameOf(PlanStatus s) {
        if (s == null || headline(s) == Headline.NONE) return Name.NONE;
        if (s.getKind() == PlanKind.GUEST) return Name.GUEST;
        final String id = s.getPlanId();
        if (id == null || id.isEmpty()) return Name.NONE;
        if (id.startsWith("basic-")) return Name.BASIC;
        if (id.startsWith("plus-")) return Name.PLUS;
        return Name.OTHER;
    }

    /** A code is stored on this phone (so "Check again" and "Remove plan from this phone" have something to act on). */
    static boolean hasCode(PlanStatus s) {
        final Headline h = headline(s);
        return h == Headline.ACTIVE || h == Headline.GRACE || h == Headline.ENDED;
    }

    /** What the plan includes: shown only while it works. */
    static boolean showsIncludes(PlanStatus s) {
        final Headline h = headline(s);
        return h == Headline.ACTIVE || h == Headline.GRACE;
    }

    enum Include { FILES, NO_FILES, GROUPS, GROUPS_UP_TO, NO_GROUPS, NAME, NO_NAME, PASSES }

    static final class Line {
        final Include kind;
        /** FILES: largest file in bytes; GROUPS_UP_TO: members; PASSES: passes per 30 days; else 0. */
        final long arg;

        Line(Include kind, long arg) {
            this.kind = kind;
            this.arg = arg;
        }
    }

    /** @param namesOn this build has @names; when not, neither the @name line nor "No @name" is listed. */
    static List<Line> includes(PlanLimits l, boolean namesOn) {
        final List<Line> out = new ArrayList<>();
        if (l == null) return out;
        out.add(l.getCanSendFiles() ? new Line(Include.FILES, l.getMaxFileBytes()) : new Line(Include.NO_FILES, 0));
        if (!l.getCanCreateGroups()) {
            out.add(new Line(Include.NO_GROUPS, 0));
        } else if (l.getMaxGroupMembers() != null) {
            out.add(new Line(Include.GROUPS_UP_TO, l.getMaxGroupMembers()));
        } else {
            out.add(new Line(Include.GROUPS, 0));
        }
        if (namesOn) out.add(new Line(l.getCanClaimName() ? Include.NAME : Include.NO_NAME, 0));
        if (l.getGuestPassesPerPeriod() > 0) out.add(new Line(Include.PASSES, l.getGuestPassesPerPeriod()));
        return out;
    }

    // ---- the last "Check again" ----------------------------------------------------------------------------

    /**
     * Where the last check's reason is drawn. PREFIXED: "Could not check: …" under the row. BARE: the engine's sentence
     * alone under the status, because the plan is gone (the server did answer, and its answer removed it).
     */
    enum CheckReason { NONE, PREFIXED, BARE }

    static CheckReason checkReason(PlanStatus s, String error) {
        if (error == null) return CheckReason.NONE;
        return hasCode(s) ? CheckReason.PREFIXED : CheckReason.BARE;
    }

    // ---- "Check again" and "Remove plan from this phone" ---------------------------------------------------

    /**
     * One plan action at a time: calls run in order, so removing the plan while a new code is on its way would end with
     * no plan, although the screen showed the old one when the user confirmed.
     */
    static boolean canCheckOrRemove(boolean checking, boolean removing, boolean codeBusy) {
        return !checking && !removing && !codeBusy;
    }

    // ---- guest passes --------------------------------------------------------------------------------------

    enum Load { IDLE, LOADING, FAILED, LOADED }

    enum Passes { NOT_OFFERED, LOADING, FAILED, EMPTY, LISTED }

    /** Only a bought plan that still works, with an allowance, has the block (the server refuses a guest pass and an ended plan). */
    static boolean offersPasses(PlanStatus s) {
        return s != null && s.getKind() == PlanKind.PLAN && showsIncludes(s) && s.getLimits().getGuestPassesPerPeriod() > 0;
    }

    /** Whether the screen should ask the server for the list now (once per time the block appears or after "Try again"). */
    static boolean shouldLoad(PlanStatus s, Load load) {
        return offersPasses(s) && load == Load.IDLE;
    }

    static Passes passes(PlanStatus s, Load load, GuestPasses data) {
        if (!offersPasses(s)) return Passes.NOT_OFFERED;
        switch (load) {
            case LOADED:
                return data == null || data.getPasses().isEmpty() ? Passes.EMPTY : Passes.LISTED;
            case FAILED:
                return Passes.FAILED;
            default:
                return Passes.LOADING;   // IDLE and LOADING
        }
    }

    /** Why "Make a guest pass" is live or not. Only PLAN_NOT_ACTIVE and NONE_LEFT have a reason line under the button. */
    enum MakePass { READY, BUSY, NOT_LOADED, PLAN_NOT_ACTIVE, NONE_LEFT }

    /**
     * Stricter than the server on purpose: the server refuses a pass only when the plan is not unlocked, but the screen
     * offers one only while the plan is ACTIVE. A plan in grace has ended; it should not hand out new passes, and the
     * reason line says so. Then: none left.
     */
    static MakePass makePass(PlanStatus s, Passes view, GuestPasses data, boolean busy) {
        if (s == null || s.getState() != PlanState.ACTIVE) return MakePass.PLAN_NOT_ACTIVE;
        if (busy) return MakePass.BUSY;
        if (data == null || (view != Passes.EMPTY && view != Passes.LISTED)) return MakePass.NOT_LOADED;
        return data.getLeft() > 0 ? MakePass.READY : MakePass.NONE_LEFT;
    }

    static boolean canMakePass(PlanStatus s, Passes view, GuestPasses data, boolean busy) {
        return makePass(s, view, data, busy) == MakePass.READY;
    }

    // ---- the Settings row ----------------------------------------------------------------------------------

    /** The status next to "Plan" in Settings. WORKS_UNTIL is grace: the plan has ended but Secured still works. */
    enum Row { ACTIVE, WORKS_UNTIL, ENDED, NONE }

    static Row rowOf(PlanStatus s) {
        switch (headline(s)) {
            case ACTIVE:
                return Row.ACTIVE;
            case GRACE:
                // No date to name (never from the engine): as the Plan screen's status line, "Ended".
                return s.getGraceEndsAtMs() != null ? Row.WORKS_UNTIL : Row.ENDED;
            case ENDED:
                return Row.ENDED;
            default:
                return Row.NONE;
        }
    }

    /**
     * The loaded list (or its allowance) was fetched for a plan that is not this one any more: a renewal (another end
     * date), another code (another id or kind), or none. Nothing loaded yet is never stale. Then the screen forgets the
     * list and asks again, so old codes and an old allowance are not shown for the new plan.
     */
    static boolean listIsStale(PlanStatus loadedFor, PlanStatus now) {
        if (loadedFor == null) return false;
        if (now == null) return true;
        return loadedFor.getKind() != now.getKind()
                || !java.util.Objects.equals(loadedFor.getPlanId(), now.getPlanId())
                || !java.util.Objects.equals(loadedFor.getEndsAtMs(), now.getEndsAtMs());
    }

    // ---- the code field ------------------------------------------------------------------------------------

    /** The code field is on the Plan screen: no plan or an ended one shows it, and "Enter another code" opens it. */
    static boolean showsCodeField(PlanStatus s, boolean entering) {
        final Headline h = headline(s);
        return entering || h == Headline.NONE || h == Headline.ENDED;
    }

    /** The clipboard still holds the code just activated, however it is spelled. Anything else is not ours to clear. */
    static boolean isSameCode(CharSequence clipText, String activated) {
        if (clipText == null) return false;
        final String code = PlanCodes.normalize(clipText.toString());
        return code != null && code.equals(PlanCodes.normalize(activated));
    }

    /** The button of the code field: live once the text could be a code and no call is running. */
    static boolean canSubmit(String typed, boolean busy) {
        return !busy && PlanCodes.looksComplete(typed);
    }
}
