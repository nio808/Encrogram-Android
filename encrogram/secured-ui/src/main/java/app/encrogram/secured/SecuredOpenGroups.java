package app.encrogram.secured;

import java.util.HashMap;

/**
 * How many live screens each group has that opened it with its "password to open" (today: its chat screens). The one
 * owner of "is this the group's last screen": a group is closed (its password asked again) only when that count falls
 * to zero, never because one of several instances went (another way into the same group, or a tablet's pane re-layout,
 * which destroys and re-creates the same instance in one turn).
 * <pre>
 * open(g) ............ count + 1
 * close(g), count 1 .. removed; true: that was the last screen (the caller closes the group, after checking
 *                      {@link #isOpen} again when it runs: a re-layout opens it again in the same turn)
 * close(g), count > 1  count - 1; false
 * close(g), never opened (or already closed) ... false: nothing to close
 * </pre>
 * Pure Java, main thread only (no locking).
 */
final class SecuredOpenGroups {

    private final HashMap<Long, Integer> live = new HashMap<>();

    void open(long groupId) {
        final Integer n = live.get(groupId);
        live.put(groupId, n == null ? 1 : n + 1);
    }

    /** True when this was the group's last live screen. */
    boolean close(long groupId) {
        final Integer n = live.get(groupId);
        if (n == null) return false;
        if (n <= 1) {
            live.remove(groupId);
            return true;
        }
        live.put(groupId, n - 1);
        return false;
    }

    boolean isOpen(long groupId) {
        return live.containsKey(groupId);
    }
}
