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
    private long blocks;
    private RtSlowFrames.Prepared prepared = RtSlowFrames.Prepared.NOTHING;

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
        blocks += 2;
        frame(60, 3, 45); // the garbage collector within the same second
        play(60, 33, 3);
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertEquals(2, report.lines().count(), report);
        String line = report.lines().skip(1).findFirst().orElseThrow();
        assertTrue(line.contains("26 slow frames, the longest 60 ms, 577 ms lost: terrain +675"), line);
        assertTrue(line.contains("walked 5.0 blocks, 800 sections copied, garbage collection 4 ms, "
                + "128 MB of graphics memory in 2 blocks taken"), line);
        // Whatever took less time than usual is no cause.
        assertFalse(line.contains("-"), line);
    }

    /** A place that is slower for good is one moment, and after it the slower frames are what is usual. */
    @Test
    void whatLastsBecomesUsual() {
        play(64, 25, 1);
        play(200, 40, 1);
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertEquals(1, report.lines().filter(line -> line.contains(" slow frames")).count(), report);
        assertTrue(report.contains("32 slow frames") && report.contains("waiting for the graphics card +"), report);
        assertTrue(report.contains("a frame took 40.0 ms before the test"), report);
    }

    @Test
    void ordinaryUnevennessAndMenusAreNoStutters() {
        for (int i = 0; i < 200; i++) {
            frame(i % 3 == 0 ? 37 : 32, 2, 20);
        }
        now += 900 * MS;
        frames.frame(now, now / MS, false, x, 0.0, machine()); // the inventory was open meanwhile
        now += 700 * MS;
        frames.frame(now, now / MS, true, x, 0.0, machine());
        play(40, 33, 2);
        assertTrue(frames.report(now / MS, ZoneOffset.UTC).endsWith("none\n"));
    }

    /** Settings changed in a menu can make every frame longer, which is no stutter. */
    @Test
    void whatWasUsualBeforeAMenuIsForgotten() {
        play(64, 25, 1);
        now += 3_000 * MS;
        frames.frame(now, now / MS, false, x, 0.0, machine());
        now += 40 * MS;
        frames.frame(now, now / MS, true, x, 0.0, machine());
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
        frames.frame(now, now / MS, false, x, 0.0, machine());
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
        RtSlowFrames.INSTANCE.was(RtSlowFrames.Part.GAME);
        assertTrue(RtSlowFrames.INSTANCE.report(0L, ZoneOffset.UTC).endsWith("none\n"));
    }

    /** Every clock on the render thread counts toward something, and the graphics card's own times toward nothing. */
    @Test
    void everyStageHasItsPlace() {
        for (String stage : RtFrameStats.frameStageNames()) {
            assertEquals(stage.startsWith("gpu."), RtFrameStats.partOf(stage) == null, stage);
        }
    }

    /** The frame is cut into stretches, and what has a clock of its own inside one does not count for the stretch as well. */
    @Test
    void whatEachStretchOfTheFrameTookIsKnownWithoutTheClocksInside() {
        play(40, 20, 1);
        long start = now;
        frames.was(RtSlowFrames.Part.GAME, start + 10 * MS);
        frames.worked(RtSlowFrames.Part.ENTITIES, 30 * MS);
        frames.waited(RtSlowFrames.Part.SCREEN, 5 * MS);
        frames.was(RtSlowFrames.Part.PREPARING, start + 65 * MS);
        frames.was(RtSlowFrames.Part.DRAWING, start + 80 * MS);
        now = start + 90 * MS;
        frames.frame(now, now / MS, true, x, 0.0, machine());
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertTrue(report.contains("mobs, items, block entities and particles +30, preparing the picture +20, "
                + "Minecraft's own drawing +15, packets and ticks +10, waiting for the screen +5"), report);
    }

    /** The test is mostly started from a menu, and what was usual before the menu is still worth knowing. */
    @Test
    void theUsualTimeSurvivesAMenu() {
        play(64, 25, 1);
        now += 3_000 * MS;
        frames.frame(now, now / MS, false, x, 0.0, machine());
        assertTrue(frames.report(now / MS, ZoneOffset.UTC).contains("a frame took 25.0 ms before the test"));
    }

    /** The graphics card's times come some frames late, and the frame that waits for them is not the one that caused them. */
    @Test
    void whatTheGraphicsCardTookLongerForIsNamed() {
        for (int i = 0; i < 40; i++) {
            cardFrame(20, 12.0, 3.0);
        }
        cardFrame(20, 80.0, 3.0); // the next frame has to wait for this one
        prepared = prepared.plus(RtSlowFrames.Prepared.NOTHING, work(0, 96, 310));
        cardFrame(90, 12.0, 3.2);
        for (int i = 0; i < 10; i++) {
            cardFrame(20, 12.0, 3.0);
        }
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertTrue(report.contains("; the graphics card longer in traceIndirect +68; walked"), report);
        assertTrue(report.contains("prepared on the graphics card meanwhile: terrain 96 jobs in 310 ms"), report);
    }

    /** Whether a place is dear for good or only at first shows in what comes after. */
    @Test
    void theLongestStretchIsShownHalfASecondAtATime() {
        for (int i = 0; i < 100; i++) {
            cardFrame(20, 10.0, 2.0);
        }
        for (int i = 0; i < 20; i++) {
            x += 0.25;
            frames.looks(i, 0.0f);
            cardFrame(50, 35.0, 5.0);
        }
        for (int i = 0; i < 100; i++) {
            frames.looks(19.0f, 0.0f);
            cardFrame(25, 14.0, 3.0);
        }
        List<String> lines = frames.report(now / MS, ZoneOffset.UTC).lines().toList();
        int first = lines.indexOf(lines.stream().filter(line -> line.contains("half a second at a time")).findFirst().orElseThrow());
        assertEquals("    seconds               -1.5  -1.0  -0.5   0.0   0.5   1.0", lines.get(first + 1).substring(0, 60));
        assertEquals("    frame ms              20.0  20.0  20.0  50.0  50.0  25.0", lines.get(first + 2).substring(0, 60));
        assertEquals("    tracePrimary           2.0   2.0   2.0   5.0   5.0   3.0", lines.get(first + 3).substring(0, 60));
        assertEquals("    traceIndirect         10.0  10.0  10.0  35.0  35.0  14.0", lines.get(first + 4).substring(0, 60));
        assertEquals("    blocks walked          0.0   0.0   0.0   2.5   2.5   0.0", lines.get(first + 7).substring(0, 60));
        assertEquals("    degrees turned         0.0   0.0   0.0   9.0  10.0   0.0", lines.get(first + 8).substring(0, 60));
        assertEquals(first + 9, lines.size());
    }

    /** What the card always needs is no cause, whatever else held the frame up. */
    @Test
    void aGraphicsCardThatDidAsAlwaysIsNotNamed() {
        for (int i = 0; i < 40; i++) {
            cardFrame(20, 12.0, 3.0);
        }
        cardFrame(120, 12.1, 3.0);
        for (int i = 0; i < 10; i++) {
            cardFrame(20, 12.0, 3.0);
        }
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertTrue(report.contains("1 slow frame") && !report.contains("the graphics card longer in"), report);
    }

    /** It makes a difference whether terrain or something else keeps asking the driver. */
    @Test
    void whatGraphicsMemoryWasTakenForIsNamed() {
        blocks = RtSlowFrames.Machine.now().memoryBlocks();
        play(40, 20, 1);
        RtSlowFrames.memoryTaken(64L << 20, "terrain upload 17 of 32");
        RtSlowFrames.memoryTaken(64L << 20, "trace color 960x540");
        RtSlowFrames.memoryTaken(64L << 20, "terrain upload (3, -4, 5)");
        RtSlowFrames.memoryTaken(64L << 20, null);
        blocks += 4;
        frame(60, 1, 45);
        String report = frames.report(now / MS, ZoneOffset.UTC);
        assertTrue(report.contains("256 MB of graphics memory in 4 blocks taken in 0 ms "
                + "(2 for terrain upload, 1 for something unnamed, 1 for trace color)"), report);
    }

    private final java.util.ArrayDeque<double[]> onTheWay = new java.util.ArrayDeque<>();

    /** A frame, with the times of the one four frames before it arriving from the graphics card. */
    private void cardFrame(long millis, double indirect, double primary) {
        onTheWay.add(new double[] {frames.frame(), indirect, primary});
        if (onTheWay.size() > 4) {
            double[] arrived = onTheWay.remove();
            frames.cardDid("traceIndirect", (long) (arrived[1] * MS));
            frames.cardDid("tracePrimary", (long) (arrived[2] * MS));
            frames.cardDone((int) arrived[0]);
        }
        frame(millis, 1, millis - 5);
    }

    private static RtSlowFrames.Prepared work(int kind, long jobs, long millis) {
        RtSlowFrames.Prepared work = RtSlowFrames.Prepared.now();
        work.jobs()[kind] = jobs;
        work.nanos()[kind] = millis * MS;
        return work;
    }

    private RtSlowFrames.Machine machine() {
        return new RtSlowFrames.Machine(gc, 0L, 0L, blocks, blocks << 26, 0L, prepared);
    }

    private void play(int count, long millis, long terrain) {
        for (int i = 0; i < count; i++) {
            frame(millis, terrain, millis - terrain - 5);
        }
    }

    private void frame(long millis, long terrain, long graphicsCard) {
        if (now == 5_000 * MS) {
            frames.frame(now, now / MS, true, x, 0.0, machine());
        }
        frames.worked(RtSlowFrames.Part.TERRAIN, terrain * MS);
        frames.waited(RtSlowFrames.Part.GRAPHICS_CARD, graphicsCard * MS);
        now += millis * MS;
        frames.frame(now, now / MS, true, x, 0.0, machine());
    }
}
