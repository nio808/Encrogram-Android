package app.encrogram.secured;

import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;

import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Takes a covered screen off the view tree: the ONE helper of both covers, {@link SecuredLockCurtain} and the list
 * page's PASSCODE screen. Which parts go for which cover is {@link SecuredLockState#hides}; this only applies it.
 * <pre>
 * off --(apply(cover, keep))--> on: every child of [content] but [keep] (the cover itself), and the action bar's parts
 *     the cover hides (MENU: its ActionBarMenus, the menu and a selection's action mode; HEADER: every other child but
 *     the back arrow and [barKeep]), each one VISIBLE is made INVISIBLE, after its value is remembered
 * on --(the screen or Telegram sets one VISIBLE)--> remembered as what the screen wants now, INVISIBLE again before the
 *     next frame is drawn (a pre-draw check); a child added meanwhile (a menu built after createView) goes the same way
 * on --(one is set GONE)--> left GONE (out of the tree as well) and remembered; this never writes over GONE
 * on --(apply(another cover))--> a part the new cover keeps (the group's header after the passcode's) is put back
 * on --(release)--> each view this made INVISIBLE gets what the screen last wanted; the action mode follows the bar
 *     itself (VISIBLE only while ActionBar#isActionModeShowed), as its hide animation ends on INVISIBLE, which this
 *     can't tell from its own
 * The pre-draw check ({@link SecuredLockState#maskListens}): on the window's observer only while on AND [content] is
 *     attached. [content] attached --> added (after one sweep, before the first frame); detached --> removed from the
 *     window's observer, still reachable at that moment; apply / release add or remove it only while attached. Never on
 *     a detached view's temporary observer, which Android merges into the window's on attach and this could not reach
 *     again (it would keep the screen's views in memory).
 * </pre>
 * INVISIBLE, not alpha 0 or "not important": Android hands only VISIBLE children to any accessibility service, also to
 * one that asks for views not important for accessibility (ViewGroup#addChildrenForAccessibility); an INVISIBLE view
 * also drops its focus and takes no touch. Limit: a view this holds INVISIBLE that the screen sets INVISIBLE itself
 * looks unchanged, so it gets its older value back. The screens keep that from mattering: a covered area's direct
 * children are containers whose visibility only the screen's own table sets, to VISIBLE or GONE.
 */
final class SecuredCoverMask {

    /** What the screen last wanted for one view, and whether this mask made it INVISIBLE. */
    private static final class Held {
        int wanted;
        boolean ours;
    }

    private final ViewGroup content;
    private final ActionBar bar;
    private final View barKeep;
    /** Identity keys: View does not override equals. */
    private final Map<View, Held> held = new HashMap<>();
    private SecuredLockState.Cover cover = SecuredLockState.Cover.NONE;
    private View keep;
    /** The check is on the window's observer now. */
    private boolean listening;
    private final ViewTreeObserver.OnPreDrawListener check = () -> {
        if (cover.covers()) sweep();
        return true;
    };

    /**
     * @param content the area the cover lies over (the cover is one of its children).
     * @param bar the screen's action bar, or null; ignored when it sits inside [content].
     * @param barKeep a child of the bar that carries nothing of Secured and stays (the list page's Telegram | Secured
     *                switcher); null for none.
     */
    SecuredCoverMask(ViewGroup content, ActionBar bar, View barKeep) {
        this.content = content;
        this.bar = bar;
        this.barKeep = barKeep;
        // Never removed: it holds only this mask, which lives as long as [content].
        content.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                if (cover.covers()) sweep();   // set VISIBLE while detached: hidden before the first frame
                follow(true, v.getViewTreeObserver());
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                follow(false, v.getViewTreeObserver());   // still the window's observer at this moment
            }
        });
    }

    /** Hides what [next] hides ({@link SecuredLockState#hides}), all but [keep]; NONE releases. Idempotent. */
    void apply(SecuredLockState.Cover next, View keep) {
        if (next == null || !next.covers()) {
            release();
            return;
        }
        cover = next;
        this.keep = keep;
        final List<View> targets = targets();
        final Iterator<Map.Entry<View, Held>> it = held.entrySet().iterator();
        while (it.hasNext()) {
            final Map.Entry<View, Held> e = it.next();
            if (!targets.contains(e.getKey())) {
                putBack(e.getKey(), e.getValue());
                it.remove();
            }
        }
        for (View v : targets) hide(v);
        follow(content.isAttachedToWindow(), content.getViewTreeObserver());
    }

    /** Everything this made INVISIBLE gets what its screen last wanted; the pre-draw check stops. */
    void release() {
        cover = SecuredLockState.Cover.NONE;
        keep = null;
        follow(content.isAttachedToWindow(), content.getViewTreeObserver());
        final ArrayList<Map.Entry<View, Held>> entries = new ArrayList<>(held.entrySet());
        held.clear();
        for (Map.Entry<View, Held> e : entries) putBack(e.getKey(), e.getValue());
    }

    /**
     * Puts the check on or off [observer] as {@link SecuredLockState#maskListens} says. [observer] is the window's
     * whenever the check is on or goes on: it is only added while attached and removed at the latest on detach.
     */
    private void follow(boolean attached, ViewTreeObserver observer) {
        final boolean want = SecuredLockState.maskListens(cover.covers(), attached);
        if (want == listening) return;
        if (want) {
            observer.addOnPreDrawListener(check);
        } else {
            removeFrom(observer);
        }
        listening = want;
    }

    private void sweep() {
        for (View v : targets()) hide(v);
    }

    private List<View> targets() {
        final ArrayList<View> out = new ArrayList<>();
        if (SecuredLockState.hides(cover, SecuredLockState.Part.CONTENT)) {
            for (int i = 0; i < content.getChildCount(); i++) {
                final View child = content.getChildAt(i);
                if (child != keep) out.add(child);
            }
        }
        if (bar == null || isInside(bar, content)) return out;
        final View back = bar.getBackButton();
        for (int i = 0; i < bar.getChildCount(); i++) {
            final View child = bar.getChildAt(i);
            if (child == back || child == barKeep) continue;
            final SecuredLockState.Part part = child instanceof ActionBarMenu ? SecuredLockState.Part.MENU : SecuredLockState.Part.HEADER;
            if (SecuredLockState.hides(cover, part)) out.add(child);
        }
        return out;
    }

    private void hide(View v) {
        final int now = v.getVisibility();
        Held h = held.get(v);
        if (h == null) {
            h = new Held();
            h.wanted = now;
            held.put(v, h);
        } else if (now != View.INVISIBLE || !h.ours) {
            // VISIBLE or GONE now is the screen's latest wish; so is INVISIBLE on a view this never touched.
            h.wanted = now;
        }
        if (now == View.VISIBLE) {
            h.ours = true;
            v.setVisibility(View.INVISIBLE);
        } else if (now == View.GONE) {
            h.ours = false;
        }
    }

    private void putBack(View v, Held h) {
        if (!h.ours) return;   // GONE or INVISIBLE by the screen itself: already what it wants
        v.setVisibility(isActionMode(v) ? (bar.isActionModeShowed() ? View.VISIBLE : View.INVISIBLE) : h.wanted);
    }

    private boolean isActionMode(View v) {
        return bar != null && v instanceof ActionBarMenu && v != bar.menu && v.getParent() == bar;
    }

    private void removeFrom(ViewTreeObserver o) {
        try {
            if (o != null && o.isAlive()) o.removeOnPreDrawListener(check);
        } catch (Throwable ignored) {
            // a dead observer: the window it belonged to is gone, and the listener with it
        }
    }

    private static boolean isInside(View v, ViewGroup root) {
        for (ViewParent p = v.getParent(); p != null; p = p.getParent()) {
            if (p == root) return true;
        }
        return false;
    }
}
