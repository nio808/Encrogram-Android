package app.encrogram.secured;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * The actions each {@link SecuredNameState.View} of the "Your @name" section offers, as data, in the order drawn.
 * {@link SecuredNameSection#draw} draws exactly these rows. One rule is tested in {@code SecuredNameActionsTest}: every view that holds a label can be forgotten on this phone, with or without a mail address
 * (except ACTIVE, which turns into NONE by itself once a removal is approved). Pure Java.
 */
final class SecuredNameActions {

    enum Action { GET, SEND_AGAIN, ASK_AGAIN, FORGET, TRY_AGAIN, COPY, ASK_REMOVE }

    private SecuredNameActions() {}

    static List<Action> of(SecuredNameState.View view) {
        switch (view) {
            case NONE: return Collections.singletonList(Action.GET);
            case REQUESTED: return Arrays.asList(Action.SEND_AGAIN, Action.FORGET);
            case ACTIVE: return Arrays.asList(Action.COPY, Action.ASK_REMOVE);
            case ELSEWHERE: return Arrays.asList(Action.ASK_AGAIN, Action.FORGET);
            case CHECK_FAILED: return Arrays.asList(Action.TRY_AGAIN, Action.FORGET);
            default: return Collections.emptyList();   // LOADING, HIDDEN
        }
    }

    /** Whether [action] opens the user's mail app, so it is drawn only when an address is set. Forget never does. */
    static boolean needsMail(Action action) {
        return action == Action.GET || action == Action.SEND_AGAIN || action == Action.ASK_AGAIN || action == Action.ASK_REMOVE;
    }

    /** Whether [view] holds a label the user must be able to drop. ACTIVE is the one exception (see class note). */
    static boolean needsForget(SecuredNameState.View view) {
        return view == SecuredNameState.View.REQUESTED || view == SecuredNameState.View.ELSEWHERE
                || view == SecuredNameState.View.CHECK_FAILED;
    }
}
