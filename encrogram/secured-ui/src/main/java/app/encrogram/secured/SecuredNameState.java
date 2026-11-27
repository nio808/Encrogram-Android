package app.encrogram.secured;

import app.encrogram.core.api.MyName;

/**
 * What the "Your @name" section on My link draws: one explicit view state, never a pile of booleans.
 * <pre>
 * (not asked yet) -> LOADING -> NONE | REQUESTED | ACTIVE | ELSEWHERE | CHECK_FAILED | HIDDEN
 * NONE -> (ask) -> REQUESTED;  REQUESTED/ELSEWHERE -> (cancel, forget) -> NONE;  any -> (Try again) -> LOADING
 * </pre>
 * ACTIVE turns into ELSEWHERE or NONE by itself after an approved removal (the next check says so). Pure Java.
 */
final class SecuredNameState {

    enum View { LOADING, NONE, REQUESTED, ACTIVE, ELSEWHERE, CHECK_FAILED, HIDDEN }

    final View view;
    /** The label for REQUESTED, ACTIVE and ELSEWHERE, else null. */
    final String label;

    private SecuredNameState(View view, String label) {
        this.view = view;
        this.label = label;
    }

    static final SecuredNameState LOADING = new SecuredNameState(View.LOADING, null);
    static final SecuredNameState CHECK_FAILED = new SecuredNameState(View.CHECK_FAILED, null);
    static final SecuredNameState HIDDEN = new SecuredNameState(View.HIDDEN, null);

    static SecuredNameState requested(String label) {
        return new SecuredNameState(View.REQUESTED, label);
    }

    /** The engine's answer as a view state. Off and NoLink hide the section; anything unknown fails closed (hidden). */
    static SecuredNameState of(MyName name) {
        if (name instanceof MyName.None) return new SecuredNameState(View.NONE, null);
        if (name instanceof MyName.Requested) return new SecuredNameState(View.REQUESTED, ((MyName.Requested) name).getLabel());
        if (name instanceof MyName.Active) return new SecuredNameState(View.ACTIVE, ((MyName.Active) name).getLabel());
        if (name instanceof MyName.Elsewhere) return new SecuredNameState(View.ELSEWHERE, ((MyName.Elsewhere) name).getLabel());
        return HIDDEN;
    }
}
