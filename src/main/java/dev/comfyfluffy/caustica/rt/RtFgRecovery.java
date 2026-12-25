package dev.comfyfluffy.caustica.rt;

/**
 * When frame generation goes on after an error. Whatever fails may work a moment later (DLSS-G is made anew whenever
 * the size of the traced picture changes, for example), so it is tried again a few times, further and further apart,
 * and once more as soon as the player changes one of the settings that decide it. Pure logic, so it is unit-tested.
 */
final class RtFgRecovery {
    private static final long[] WAIT_NANOS = {3_000_000_000L, 15_000_000_000L, 60_000_000_000L};
    /** An error this long after frame generation went on counts as the first one again. */
    private static final long FORGET_NANOS = 300_000_000_000L;

    private boolean stopped;
    private int errors;
    private long lastNanos;
    private Object setup;

    /** Frame generation failed with these settings. */
    void failed(long now, Object settings) {
        errors = !stopped && errors > 0 && now - lastNanos > FORGET_NANOS ? 1 : errors + 1;
        stopped = true;
        lastNanos = now;
        setup = settings;
    }

    boolean stopped() {
        return stopped;
    }

    /** Whether another try comes by itself. */
    boolean triesAgain() {
        return stopped && errors <= WAIT_NANOS.length;
    }

    /** Whether to try again now; from then on frame generation counts as running. */
    boolean goesOn(long now, Object settings) {
        if (!stopped) {
            return false;
        }
        boolean changed = !settings.equals(setup);
        if (!changed && (!triesAgain() || now - lastNanos < WAIT_NANOS[errors - 1])) {
            return false;
        }
        if (changed) {
            errors = 0;
        }
        stopped = false;
        lastNanos = now;
        return true;
    }
}
