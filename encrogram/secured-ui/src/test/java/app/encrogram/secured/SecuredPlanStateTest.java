package app.encrogram.secured;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.GuestPass;
import app.encrogram.core.api.GuestPasses;
import app.encrogram.core.api.PlanKind;
import app.encrogram.core.api.PlanLimits;
import app.encrogram.core.api.PlanState;
import app.encrogram.core.api.PlanStatus;
import app.encrogram.secured.SecuredPlanState.Headline;
import app.encrogram.secured.SecuredPlanState.Include;
import app.encrogram.secured.SecuredPlanState.Load;
import app.encrogram.secured.SecuredPlanState.MakePass;
import app.encrogram.secured.SecuredPlanState.Name;
import app.encrogram.secured.SecuredPlanState.Passes;
import app.encrogram.secured.SecuredPlanState.Row;

/** The Plan screen's decisions: status line, names, includes, the guest-pass block's states, the code button. */
public class SecuredPlanStateTest {

    private static final PlanLimits BOUGHT = new PlanLimits(true, 100L * 1024 * 1024, true, null, true, 3);
    private static final PlanLimits GUEST = new PlanLimits(false, 0, false, 0, false, 0);

    private static PlanStatus plan(PlanState state, PlanKind kind, String id, PlanLimits limits) {
        return new PlanStatus(state, kind, id, 1L, 2L, limits);
    }

    @Test
    public void headlineForEveryState() {
        assertEquals(Headline.ACTIVE, SecuredPlanState.headline(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertEquals(Headline.GRACE, SecuredPlanState.headline(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertEquals(Headline.ENDED, SecuredPlanState.headline(plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", GUEST)));
        assertEquals(Headline.NONE, SecuredPlanState.headline(PlanStatus.NO_PLAN));
        assertEquals(Headline.NONE, SecuredPlanState.headline(PlanStatus.NOT_REQUIRED));
        assertEquals(Headline.NONE, SecuredPlanState.headline(null));
    }

    @Test
    public void planNames() {
        assertEquals(Name.BASIC, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.PLAN, "basic-30", BOUGHT)));
        assertEquals(Name.PLUS, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-365", BOUGHT)));
        assertEquals(Name.GUEST, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.GUEST, "guest-14", GUEST)));
        assertEquals(Name.GUEST, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.GUEST, "plus-30", GUEST)));   // kind wins
        assertEquals(Name.OTHER, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.PLAN, "team-1", BOUGHT)));
        assertEquals(Name.NONE, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.PLAN, null, BOUGHT)));
        assertEquals(Name.NONE, SecuredPlanState.nameOf(PlanStatus.NO_PLAN));
    }

    @Test
    public void codeActionsNeedAStoredCode() {
        assertTrue(SecuredPlanState.hasCode(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertTrue(SecuredPlanState.hasCode(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertTrue(SecuredPlanState.hasCode(plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", GUEST)));
        assertFalse(SecuredPlanState.hasCode(PlanStatus.NO_PLAN));
        assertFalse(SecuredPlanState.hasCode(PlanStatus.NOT_REQUIRED));
    }

    @Test
    public void includesFollowTheLimits() {
        final List<SecuredPlanState.Line> bought = SecuredPlanState.includes(BOUGHT, true);
        assertEquals(Include.FILES, bought.get(0).kind);
        assertEquals(100L * 1024 * 1024, bought.get(0).arg);
        assertEquals(Include.GROUPS, bought.get(1).kind);
        assertEquals(Include.NAME, bought.get(2).kind);
        assertEquals(Include.PASSES, bought.get(3).kind);
        assertEquals(3, bought.get(3).arg);

        final List<SecuredPlanState.Line> guest = SecuredPlanState.includes(GUEST, true);
        assertEquals(3, guest.size());
        assertEquals(Include.NO_FILES, guest.get(0).kind);
        assertEquals(Include.NO_GROUPS, guest.get(1).kind);
        assertEquals(Include.NO_NAME, guest.get(2).kind);

        final List<SecuredPlanState.Line> small = SecuredPlanState.includes(new PlanLimits(true, 5, true, 20, false, 0), true);
        assertEquals(Include.GROUPS_UP_TO, small.get(1).kind);
        assertEquals(20, small.get(1).arg);
        assertTrue(SecuredPlanState.includes(null, true).isEmpty());
        assertFalse(SecuredPlanState.showsIncludes(PlanStatus.NO_PLAN));
    }

    @Test
    public void withNamesOffNoLineMentionsAnAtName() {
        for (PlanLimits l : new PlanLimits[]{BOUGHT, GUEST}) {
            for (SecuredPlanState.Line line : SecuredPlanState.includes(l, false)) {
                assertFalse(line.kind == Include.NAME || line.kind == Include.NO_NAME);
            }
            assertEquals(SecuredPlanState.includes(l, true).size() - 1, SecuredPlanState.includes(l, false).size());
        }
    }

    @Test
    public void theLastChecksReasonIsDrawnInEveryState() {
        final PlanStatus active = plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT);
        final PlanStatus ended = plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", GUEST);
        assertEquals(SecuredPlanState.CheckReason.NONE, SecuredPlanState.checkReason(active, null));
        assertEquals(SecuredPlanState.CheckReason.NONE, SecuredPlanState.checkReason(PlanStatus.NO_PLAN, null));
        assertEquals(SecuredPlanState.CheckReason.PREFIXED, SecuredPlanState.checkReason(active, "why"));
        assertEquals(SecuredPlanState.CheckReason.PREFIXED, SecuredPlanState.checkReason(ended, "why"));
        assertEquals("the check removed the plan", SecuredPlanState.CheckReason.BARE, SecuredPlanState.checkReason(PlanStatus.NO_PLAN, "why"));
    }

    @Test
    public void makePassSaysWhyItCannot() {
        final PlanStatus active = plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT);
        final PlanStatus ended = plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", BOUGHT);
        final GuestPasses some = new GuestPasses(Collections.<GuestPass>emptyList(), 2, 3, 14);
        final GuestPasses spent = new GuestPasses(Collections.<GuestPass>emptyList(), 0, 3, 14);
        assertEquals(MakePass.READY, SecuredPlanState.makePass(active, Passes.EMPTY, some, false));
        assertEquals(MakePass.BUSY, SecuredPlanState.makePass(active, Passes.EMPTY, some, true));
        assertEquals(MakePass.NOT_LOADED, SecuredPlanState.makePass(active, Passes.LOADING, null, false));
        assertEquals(MakePass.NONE_LEFT, SecuredPlanState.makePass(active, Passes.LISTED, spent, false));
        assertEquals("the plan is asked about first", MakePass.PLAN_NOT_ACTIVE, SecuredPlanState.makePass(ended, Passes.LISTED, spent, false));
        assertEquals(MakePass.PLAN_NOT_ACTIVE, SecuredPlanState.makePass(PlanStatus.NO_PLAN, Passes.EMPTY, some, false));
        assertEquals("grace has ended: the reason line shows", MakePass.PLAN_NOT_ACTIVE,
                SecuredPlanState.makePass(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT), Passes.LISTED, some, false));
    }

    @Test
    public void settingsRowDoesNotSayEndedWhileGraceStillWorks() {
        assertEquals(Row.ACTIVE, SecuredPlanState.rowOf(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertEquals(Row.WORKS_UNTIL, SecuredPlanState.rowOf(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertEquals(Row.ENDED, SecuredPlanState.rowOf(new PlanStatus(PlanState.GRACE, PlanKind.PLAN, "plus-30", 1L, null, BOUGHT)));
        assertEquals(Row.ENDED, SecuredPlanState.rowOf(plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", GUEST)));
        assertEquals(Row.NONE, SecuredPlanState.rowOf(PlanStatus.NO_PLAN));
        assertEquals(Row.NONE, SecuredPlanState.rowOf(null));
    }

    @Test
    public void showsIncludesOnlyWhileThePlanWorks() {
        assertTrue(SecuredPlanState.showsIncludes(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertTrue(SecuredPlanState.showsIncludes(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertFalse(SecuredPlanState.showsIncludes(plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", BOUGHT)));
    }

    @Test
    public void nameOfGraceExpiredAndEmptyId() {
        assertEquals(Name.PLUS, SecuredPlanState.nameOf(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertEquals(Name.BASIC, SecuredPlanState.nameOf(plan(PlanState.EXPIRED, PlanKind.PLAN, "basic-30", GUEST)));
        assertEquals(Name.NONE, SecuredPlanState.nameOf(plan(PlanState.ACTIVE, PlanKind.PLAN, "", BOUGHT)));
    }

    @Test
    public void hasCodeWithNoStatus() {
        assertFalse(SecuredPlanState.hasCode(null));
    }

    @Test
    public void passesForAGracePlanAreOfferedButNotMakeable() {
        final PlanStatus grace = plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT);
        final GuestPasses none = new GuestPasses(Collections.<GuestPass>emptyList(), 3, 3, 14);
        assertEquals(Passes.LOADING, SecuredPlanState.passes(grace, Load.IDLE, null));
        assertEquals(Passes.EMPTY, SecuredPlanState.passes(grace, Load.LOADED, none));
        assertFalse(SecuredPlanState.canMakePass(grace, Passes.EMPTY, none, false));
    }

    @Test
    public void canMakePassWithNothingKnown() {
        final GuestPasses some = new GuestPasses(Collections.<GuestPass>emptyList(), 2, 3, 14);
        assertFalse(SecuredPlanState.canMakePass(null, Passes.EMPTY, some, false));
        assertFalse(SecuredPlanState.canMakePass(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT), Passes.EMPTY, null, false));
    }

    @Test
    public void staleCheckWithNoEndDates() {
        final PlanStatus a = new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", null, null, BOUGHT);
        final PlanStatus b = new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", null, null, BOUGHT);
        assertFalse(SecuredPlanState.listIsStale(a, b));
        assertTrue(SecuredPlanState.listIsStale(a, new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", 5L, null, BOUGHT)));
    }

    @Test
    public void passBlockOnlyForAWorkingBoughtPlanWithAllowance() {
        assertTrue(SecuredPlanState.offersPasses(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertTrue(SecuredPlanState.offersPasses(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertFalse(SecuredPlanState.offersPasses(plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", BOUGHT)));
        assertFalse(SecuredPlanState.offersPasses(plan(PlanState.ACTIVE, PlanKind.GUEST, "guest-14", GUEST)));
        assertFalse(SecuredPlanState.offersPasses(plan(PlanState.ACTIVE, PlanKind.PLAN, "basic-30", new PlanLimits(true, 5, true, null, true, 0))));
        assertFalse(SecuredPlanState.offersPasses(PlanStatus.NO_PLAN));
        assertFalse(SecuredPlanState.offersPasses(PlanStatus.NOT_REQUIRED));
        assertFalse(SecuredPlanState.offersPasses(null));
    }

    @Test
    public void passBlockStates() {
        final PlanStatus p = plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT);
        final GuestPass unused = new GuestPass("ENCRO-AAAAA-BBBBB-CCCCC", GuestPass.State.UNUSED, 9L);
        final GuestPasses some = new GuestPasses(Collections.singletonList(unused), 2, 3, 14);
        final GuestPasses none = new GuestPasses(Collections.<GuestPass>emptyList(), 3, 3, 14);

        assertEquals(Passes.LOADING, SecuredPlanState.passes(p, Load.IDLE, null));
        assertEquals(Passes.LOADING, SecuredPlanState.passes(p, Load.LOADING, null));
        assertEquals(Passes.FAILED, SecuredPlanState.passes(p, Load.FAILED, null));
        assertEquals(Passes.EMPTY, SecuredPlanState.passes(p, Load.LOADED, none));
        assertEquals(Passes.EMPTY, SecuredPlanState.passes(p, Load.LOADED, null));
        assertEquals(Passes.LISTED, SecuredPlanState.passes(p, Load.LOADED, some));
        assertEquals(Passes.NOT_OFFERED, SecuredPlanState.passes(PlanStatus.NO_PLAN, Load.LOADED, some));

        assertTrue(SecuredPlanState.shouldLoad(p, Load.IDLE));
        assertFalse(SecuredPlanState.shouldLoad(p, Load.LOADING));
        assertFalse(SecuredPlanState.shouldLoad(p, Load.FAILED));   // only "Try again" asks again
        assertFalse(SecuredPlanState.shouldLoad(PlanStatus.NO_PLAN, Load.IDLE));
    }

    @Test
    public void makingAPassNeedsAnActivePlanAnAllowanceAndNoCallRunning() {
        final PlanStatus active = plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT);
        final PlanStatus grace = plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT);
        final GuestPasses some = new GuestPasses(Collections.<GuestPass>emptyList(), 2, 3, 14);
        final GuestPasses spent = new GuestPasses(Collections.<GuestPass>emptyList(), 0, 3, 14);
        assertTrue(SecuredPlanState.canMakePass(active, Passes.EMPTY, some, false));
        assertTrue(SecuredPlanState.canMakePass(active, Passes.LISTED, some, false));
        assertFalse(SecuredPlanState.canMakePass(active, Passes.LISTED, some, true));
        assertFalse(SecuredPlanState.canMakePass(active, Passes.LISTED, spent, false));
        assertFalse(SecuredPlanState.canMakePass(active, Passes.LOADING, some, false));
        assertFalse(SecuredPlanState.canMakePass(active, Passes.FAILED, some, false));
        assertFalse(SecuredPlanState.canMakePass(grace, Passes.LISTED, some, false));
    }

    @Test
    public void checkAndRemoveWaitForAnyActionInFlight() {
        assertTrue(SecuredPlanState.canCheckOrRemove(false, false, false));
        assertFalse(SecuredPlanState.canCheckOrRemove(true, false, false));
        assertFalse(SecuredPlanState.canCheckOrRemove(false, true, false));
        assertFalse(SecuredPlanState.canCheckOrRemove(false, false, true));
    }

    @Test
    public void onlyTheActivatedCodeCountsAsOursOnTheClipboard() {
        final String typed = "encro 7k2m9-abcde fghjk";
        assertTrue(SecuredPlanState.isSameCode(" ENCRO-7K2M9-ABCDE-FGHJK\n", typed));
        assertFalse(SecuredPlanState.isSameCode("ENCRO-7K2M9-ABCDE-FGHJM", typed));
        assertFalse(SecuredPlanState.isSameCode("Code: ENCRO-7K2M9-ABCDE-FGHJK", typed));
        assertFalse(SecuredPlanState.isSameCode("something else", typed));
        assertFalse(SecuredPlanState.isSameCode("something else", "not a code"));
        assertFalse(SecuredPlanState.isSameCode(null, typed));
    }

    @Test
    public void codeButtonNeedsACompleteCodeAndNoCallRunning() {
        assertTrue(SecuredPlanState.canSubmit("encro 7k2m9-abcde fghjk", false));
        assertTrue(SecuredPlanState.canSubmit("ENCRO-7K2M9-ABCDE-FGHJK", false));
        assertFalse(SecuredPlanState.canSubmit("ENCRO-7K2M9-ABCDE-FGHJK", true));
        assertFalse(SecuredPlanState.canSubmit("ENCRO-7K2M9", false));
        assertFalse(SecuredPlanState.canSubmit("", false));
        assertFalse(SecuredPlanState.canSubmit(null, false));
    }

    @Test
    public void limitsHelperAnswersEveryFeature() {
        for (SecuredPlanLimits.Feature f : SecuredPlanLimits.Feature.values()) {
            assertTrue(f.name(), SecuredPlanLimits.allows(PlanLimits.OPEN, f));
            assertFalse(f.name(), SecuredPlanLimits.allows(PlanLimits.NONE, f));
            assertFalse(f.name(), SecuredPlanLimits.allows(GUEST, f));
            assertTrue(f.name(), SecuredPlanLimits.allows(null, f));
        }
        final PlanLimits noName = new PlanLimits(true, 5, true, null, false, 0);
        assertTrue(SecuredPlanLimits.allows(noName, SecuredPlanLimits.Feature.SEND_FILES));
        assertFalse(SecuredPlanLimits.allows(noName, SecuredPlanLimits.Feature.CLAIM_NAME));
    }

    @Test
    public void theLoadedListIsStaleWhenThePlanChanges() {
        final PlanStatus now = new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", 100L, 200L, BOUGHT);
        assertFalse("nothing loaded yet", SecuredPlanState.listIsStale(null, now));
        assertFalse("the same plan", SecuredPlanState.listIsStale(now, new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", 100L, 200L, BOUGHT)));
        assertFalse("grace of the same plan keeps its list", SecuredPlanState.listIsStale(now, new PlanStatus(PlanState.GRACE, PlanKind.PLAN, "plus-30", 100L, 200L, BOUGHT)));
        assertTrue("a renewal: another end date", SecuredPlanState.listIsStale(now, new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", 999L, 1000L, BOUGHT)));
        assertTrue("another code: another id", SecuredPlanState.listIsStale(now, new PlanStatus(PlanState.ACTIVE, PlanKind.PLAN, "plus-365", 100L, 200L, BOUGHT)));
        assertTrue("another kind", SecuredPlanState.listIsStale(now, new PlanStatus(PlanState.ACTIVE, PlanKind.GUEST, "plus-30", 100L, 200L, GUEST)));
        assertTrue("removed", SecuredPlanState.listIsStale(now, PlanStatus.NO_PLAN));
        assertTrue(SecuredPlanState.listIsStale(now, null));
    }

    @Test
    public void codeFieldIsShownWithNoPlanAnEndedPlanOrWhenAsked() {
        assertTrue(SecuredPlanState.showsCodeField(PlanStatus.NO_PLAN, false));
        assertTrue(SecuredPlanState.showsCodeField(null, false));
        assertTrue(SecuredPlanState.showsCodeField(plan(PlanState.EXPIRED, PlanKind.PLAN, "plus-30", GUEST), false));
        assertFalse(SecuredPlanState.showsCodeField(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT), false));
        assertFalse(SecuredPlanState.showsCodeField(plan(PlanState.GRACE, PlanKind.PLAN, "plus-30", BOUGHT), false));
        assertTrue(SecuredPlanState.showsCodeField(plan(PlanState.ACTIVE, PlanKind.PLAN, "plus-30", BOUGHT), true));
    }
}
