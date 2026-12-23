package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RtFramePacingTest {
    private static final long MS = 1_000_000L;

    /** Feeds frames that take the given milliseconds, the first one only marking the start. */
    private static RtFramePacing after(long... millis) {
        RtFramePacing pacing = new RtFramePacing();
        long now = 5L * MS;
        pacing.frameReady(now);
        for (long ms : millis) {
            now += ms * MS;
            pacing.frameReady(now);
        }
        return pacing;
    }

    @Test
    void theRenderedPictureComesHalfAFrameAfterItsGeneratedOne() {
        RtFramePacing pacing = after(32, 32, 32, 32);
        assertEquals(0L, pacing.hold(0, 2));
        assertEquals(16L * MS, pacing.hold(1, 2));
    }

    @Test
    void severalGeneratedPicturesShareTheFrameEvenly() {
        RtFramePacing pacing = after(40, 40, 40);
        assertEquals(10L * MS, pacing.hold(1, 4));
        assertEquals(20L * MS, pacing.hold(2, 4));
        assertEquals(30L * MS, pacing.hold(3, 4));
    }

    @Test
    void nothingIsHeldBackBeforeThePaceIsKnown() {
        assertEquals(0L, new RtFramePacing().hold(1, 2));
        assertEquals(0L, after(30, 30).hold(1, 2));
        assertEquals(15L * MS, after(30, 30, 30).hold(1, 2));
    }

    @Test
    void oneSlowFrameDoesNotMoveThePaceAndALastingChangeDoes() {
        assertEquals(15L * MS, after(30, 30, 30, 30, 90).hold(1, 2));
        assertEquals(10L * MS, after(30, 30, 30, 20, 20, 20, 20).hold(1, 2));
    }

    @Test
    void aPauseStartsOver() {
        assertEquals(0L, after(30, 30, 30, 30, 3_000).hold(1, 2));
        assertEquals(15L * MS, after(200, 200, 200, 3_000, 30, 30, 30).hold(1, 2));
        RtFramePacing pacing = after(30, 30, 30);
        pacing.reset();
        assertEquals(0L, pacing.hold(1, 2));
    }

    @Test
    void aSlideshowHoldsNoPictureForLong() {
        assertEquals(RtFramePacing.LONGEST_HOLD_NANOS, after(600, 600, 600).hold(1, 2));
    }
}
