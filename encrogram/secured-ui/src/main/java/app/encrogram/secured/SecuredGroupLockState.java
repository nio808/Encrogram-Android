package app.encrogram.secured;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import app.encrogram.core.api.GroupProtection;

/**
 * Group info's "Passwords" section as one table (owner, 7 December 2026; research/locks-and-duress.md section 3.3): which
 * rows show and what each one does, from (the group's {@link GroupProtection}, the call that runs). The engine enforces
 * both passwords; this only decides what the screen offers. Pure Java: no Android, no Telegram; the screen picks the
 * strings and the cells ({@link SecuredGroupInfoActivity}).
 * <pre>
 * Rows, in this order:
 *   protection not known (null: not read yet, or this build has no group passwords) ... none
 *   this phone is the owner (canChange) ... HEADER, JOIN, JOIN_HELP, JOIN_CHANGE (join on),
 *                                           OPEN, OPEN_HELP, OPEN_CHANGE (open on)
 *   anyone else ........................... JOIN_INFO (join on), OPEN_INFO (open on); neither on: none
 * Tap (first match):
 *   a call runs .................................. NOTHING (every switch and Change row is off)
 *   a row that is not the owner's ............... NOTHING
 *   JOIN or OPEN, that password off ............. ASK_NEW      (the password twice, then set it)
 *   JOIN or OPEN, that password on .............. CONFIRM_OFF  (one sentence, then set it to none)
 *   JOIN_CHANGE or OPEN_CHANGE .................. ASK_NEW
 *   HEADER, help and info lines ................. NOTHING
 * A switch shows: checked = where its own running call goes, else that password on; enabled = owner and no call runs;
 *   "Changing…" = its own call runs. An Err leaves the protection as it was, so the switch goes back by itself.
 * After an Ok ({@link #applied}): the protection with the call's result, until the re-read arrives.
 * </pre>
 */
final class SecuredGroupLockState {

    private SecuredGroupLockState() {}

    /** The two passwords. */
    enum Lock { JOIN, OPEN }

    enum Row {
        HEADER(null), JOIN(Lock.JOIN), JOIN_HELP(Lock.JOIN), JOIN_CHANGE(Lock.JOIN),
        OPEN(Lock.OPEN), OPEN_HELP(Lock.OPEN), OPEN_CHANGE(Lock.OPEN),
        JOIN_INFO(Lock.JOIN), OPEN_INFO(Lock.OPEN);

        /** The password this row is about; null for the header. */
        final Lock lock;

        Row(Lock lock) {
            this.lock = lock;
        }

        /** A switch (TextCheckCell). */
        boolean isSwitch() {
            return this == JOIN || this == OPEN;
        }

        /** The "Change password" row under a switch. */
        boolean isChange() {
            return this == JOIN_CHANGE || this == OPEN_CHANGE;
        }

        /** A plain line: the help under a switch, or a member's line. */
        boolean isLine() {
            return this == JOIN_HELP || this == OPEN_HELP || this == JOIN_INFO || this == OPEN_INFO;
        }
    }

    enum Action { NOTHING, ASK_NEW, CONFIRM_OFF }

    /** The call that runs: which password, and whether it turns it on (or changes it) or off. */
    static final class Busy {
        final Lock lock;
        final boolean turnsOn;

        Busy(Lock lock, boolean turnsOn) {
            this.lock = lock;
            this.turnsOn = turnsOn;
        }
    }

    static boolean on(Lock lock, GroupProtection p) {
        if (p == null || lock == null) return false;
        return lock == Lock.JOIN ? p.getJoinPassword() : p.getOpenPassword();
    }

    static boolean owner(GroupProtection p) {
        return p != null && p.getCanChange();
    }

    static List<Row> rows(GroupProtection p) {
        if (p == null) return Collections.emptyList();
        final List<Row> rows = new ArrayList<>();
        if (p.getCanChange()) {
            rows.add(Row.HEADER);
            rows.add(Row.JOIN);
            rows.add(Row.JOIN_HELP);
            if (p.getJoinPassword()) rows.add(Row.JOIN_CHANGE);
            rows.add(Row.OPEN);
            rows.add(Row.OPEN_HELP);
            if (p.getOpenPassword()) rows.add(Row.OPEN_CHANGE);
        } else {
            if (p.getJoinPassword()) rows.add(Row.JOIN_INFO);
            if (p.getOpenPassword()) rows.add(Row.OPEN_INFO);
        }
        return rows;
    }

    static Action tap(Row row, GroupProtection p, Busy busy) {
        if (row == null || !enabled(row, p, busy)) return Action.NOTHING;
        if (row.isChange()) return Action.ASK_NEW;
        return on(row.lock, p) ? Action.CONFIRM_OFF : Action.ASK_NEW;
    }

    /** Tappable now: the owner's switches and Change rows while no call runs. Lines and the header never. */
    static boolean enabled(Row row, GroupProtection p, Busy busy) {
        if (row == null || busy != null || !owner(p)) return false;
        return row.isSwitch() || (row.isChange() && on(row.lock, p));
    }

    /** The switch's position: where its own running call goes, else the password as it is. */
    static boolean checked(Row row, GroupProtection p, Busy busy) {
        if (row == null || row.lock == null) return false;
        if (busy != null && busy.lock == row.lock) return busy.turnsOn;
        return on(row.lock, p);
    }

    /** The switch shows "Changing…": its own call runs. */
    static boolean progress(Row row, Busy busy) {
        return row != null && row.isSwitch() && busy != null && busy.lock == row.lock;
    }

    /** The protection after [done] answered Ok, until the re-read arrives (so the switch does not jump back). */
    static GroupProtection applied(GroupProtection p, Busy done) {
        if (p == null || done == null) return p;
        final boolean join = done.lock == Lock.JOIN ? done.turnsOn : p.getJoinPassword();
        final boolean open = done.lock == Lock.OPEN ? done.turnsOn : p.getOpenPassword();
        return new GroupProtection(join, open, p.getCanChange());
    }
}
