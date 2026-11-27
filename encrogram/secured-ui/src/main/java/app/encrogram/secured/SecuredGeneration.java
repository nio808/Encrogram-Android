package app.encrogram.secured;

/**
 * A late answer must never win: every new request, link change or reset takes {@link #next()}, and an answer is used
 * only while its number is still {@link #isCurrent}. Main thread only. Pure Java.
 */
final class SecuredGeneration {

    private int current;

    /** Starts a new generation; every older answer is stale from now on. */
    int next() {
        return ++current;
    }

    boolean isCurrent(int generation) {
        return generation == current;
    }
}
