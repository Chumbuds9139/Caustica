package dev.comfyfluffy.caustica.rt;

import java.util.Arrays;

/**
 * When to show the pictures that belong to one rendered frame. A generated picture and the rendered one it leads up to
 * are finished at the same moment. Shown back to back on a fast screen they stay up for, say, 7 and 26 ms, which looks
 * hardly smoother than the rendered frames alone. So the first picture goes out at once and the others follow at
 * equal distances, spread over the time the next frame is expected to take.
 *
 * <p>That time is the median of the last few frames': one slow frame does not move it, and a change of pace is followed
 * after a few. Not thread-safe.
 */
final class RtFramePacing {
    static final int WINDOW = 7;
    /** Frame times needed before they are trusted. */
    static final int ENOUGH = 3;
    /** A gap this long is a pause (a menu, loading), not a frame time. */
    static final long PAUSE_NANOS = 1_000_000_000L;
    /** No picture is held back for longer than this. */
    static final long LONGEST_HOLD_NANOS = 100_000_000L;

    private final long[] times = new long[WINDOW];
    private int count;
    private int next;
    private long lastReady;
    private boolean started;

    /** A rendered frame's pictures became ready at {@code now}. */
    void frameReady(long now) {
        long time = now - lastReady;
        lastReady = now;
        if (!started || time >= PAUSE_NANOS || time <= 0L) {
            started = true;
            count = 0;
            next = 0;
            return;
        }
        times[next] = time;
        next = (next + 1) % WINDOW;
        count = Math.min(count + 1, WINDOW);
    }

    /** How long after the first picture number {@code picture} (0 = the first) of {@code pictures} is due. */
    long hold(int picture, int pictures) {
        if (picture <= 0 || count < ENOUGH) {
            return 0L;
        }
        return Math.min(expectedFrameTime() * picture / pictures, LONGEST_HOLD_NANOS);
    }

    /** The median of the last frame times, 0 before there are enough of them. */
    long expectedFrameTime() {
        if (count < ENOUGH) {
            return 0L;
        }
        long[] sorted = Arrays.copyOf(times, count);
        Arrays.sort(sorted);
        return sorted[count / 2];
    }

    void reset() {
        started = false;
        count = 0;
        next = 0;
    }
}
