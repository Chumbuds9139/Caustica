package dev.comfyfluffy.caustica.rt;

import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtSlowFramesTest {
    private static final long MS = 1_000_000L;

    private final RtSlowFrames frames = new RtSlowFrames();
    private long now = 5_000 * MS;
    private double x;
    private long gc;

    @Test
    void aStutterIsListedWithWhatTheFramesSpentMoreTimeOn() {
        play(60, 33, 3);
        // Crossing a chunk border: 32 sections and 28 ms more per frame, and the graphics card is waited for less.
        for (int i = 0; i < 25; i++) {
            for (int section = 0; section < 32; section++) {
                frames.sectionCopied();
            }
            x += 0.2;
            frame(55, 30, 14);
        }
        gc += 4;
        frame(60, 3, 45); // the garbage collector within the same second
        play(60, 33, 3);
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertEquals(2, report.lines().count(), report);
        String line = report.lines().skip(1).findFirst().orElseThrow();
        assertTrue(line.contains("26 slow frames, the longest 60 ms, 577 ms lost: terrain +675"), line);
        assertTrue(line.contains("walked 5.0 blocks, 800 sections copied, garbage collection 4 ms"), line);
        // Whatever took less time than usual is no cause.
        assertFalse(line.contains("-"), line);
    }

    /** A place that is slower for good is one moment, and after it the slower frames are what is usual. */
    @Test
    void whatLastsBecomesUsual() {
        play(64, 25, 1);
        play(200, 40, 1);
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertEquals(2, report.lines().count(), report);
        assertTrue(report.contains("32 slow frames") && report.contains("waiting for the graphics card +"), report);
        assertTrue(report.contains("a frame took 40.0 ms before the test"), report);
    }

    @Test
    void ordinaryUnevennessAndMenusAreNoStutters() {
        for (int i = 0; i < 200; i++) {
            frame(i % 3 == 0 ? 37 : 32, 2, 20);
        }
        now += 900 * MS;
        frames.frame(now, now / MS, false, x, 0.0, gc); // the inventory was open meanwhile
        now += 700 * MS;
        frames.frame(now, now / MS, true, x, 0.0, gc);
        play(40, 33, 2);
        assertTrue(frames.report(now / MS, ZoneOffset.UTC).endsWith("none\n"));
    }

    /** Settings changed in a menu can make every frame longer, which is no stutter. */
    @Test
    void whatWasUsualBeforeAMenuIsForgotten() {
        play(64, 25, 1);
        now += 3_000 * MS;
        frames.frame(now, now / MS, false, x, 0.0, gc);
        now += 40 * MS;
        frames.frame(now, now / MS, true, x, 0.0, gc);
        play(64, 40, 1);
        assertTrue(frames.report(now / MS, ZoneOffset.UTC).endsWith("(a frame took 40.0 ms before the test): none\n"));
        frame(90, 1, 80);
        assertTrue(frames.report(now / MS, ZoneOffset.UTC).contains("1 slow frame, the longest 90 ms, 50 ms lost"));
    }

    @Test
    void onlyTheWorstOfTheLastMinutesAreListedInTheOrderTheyHappened() {
        play(40, 20, 1);
        frame(500, 480, 0);
        now += 16 * 60_000 * MS; // long ago by now
        frames.frame(now, now / MS, false, x, 0.0, gc);
        for (int i = 0; i < 14; i++) {
            play(60, 20, 1);
            frame(40 + 10 * (i % 7), 0, 0);
        }
        play(60, 20, 1);
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertTrue(report.contains("14, the worst 10"), report);
        List<String> lines = report.lines().skip(1).toList();
        assertEquals(10, lines.size());
        assertFalse(report.contains("the longest 500 ms") || report.contains("the longest 40 ms"), report);
        assertEquals(lines.stream().sorted().toList(), lines, "one after the other");
    }

    /** The first thing the game does with it, before there is a world or a frame. */
    @Test
    void theOneOfTheGameIsReadyFromTheStart() {
        for (RtSlowFrames.Part part : RtSlowFrames.Part.values()) {
            RtSlowFrames.INSTANCE.waited(part, 1L);
            RtSlowFrames.INSTANCE.worked(part, 1L);
        }
        RtSlowFrames.INSTANCE.pictureStarts();
        assertTrue(RtSlowFrames.INSTANCE.report(0L, ZoneOffset.UTC).endsWith("none\n"));
    }

    /** Every clock on the render thread counts toward something, and the graphics card's own times toward nothing. */
    @Test
    void everyStageHasItsPlace() {
        for (String stage : RtFrameStats.frameStageNames()) {
            assertEquals(stage.startsWith("gpu."), RtFrameStats.partOf(stage) == null, stage);
        }
    }

    private void play(int count, long millis, long terrain) {
        for (int i = 0; i < count; i++) {
            frame(millis, terrain, millis - terrain - 5);
        }
    }

    private void frame(long millis, long terrain, long graphicsCard) {
        if (now == 5_000 * MS) {
            frames.frame(now, now / MS, true, x, 0.0, gc);
        }
        frames.worked(RtSlowFrames.Part.TERRAIN, terrain * MS);
        frames.waited(RtSlowFrames.Part.GRAPHICS_CARD, graphicsCard * MS);
        now += millis * MS;
        frames.frame(now, now / MS, true, x, 0.0, gc);
    }
}
