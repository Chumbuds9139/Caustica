package dev.comfyfluffy.caustica.rt;

import java.lang.management.ClassLoadingMXBean;
import java.lang.management.CompilationMXBean;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;

/**
 * Remembers when the game stuttered and what the render thread did meanwhile, for the F8 report. By the time anybody looks for
 * the cause of a stutter it is long over, and the F8 test itself wants the player to stand still, which shows nothing of it.
 *
 * <p>Always on, for the price of a few dozen clock readings per frame. A frame is slow when it takes a quarter and at least
 * {@value #SLOW_BY_MILLIS} ms longer than most of the {@value #WINDOW} frames before it. Slow frames close to each other are one
 * moment, and its line says what they spent more time on than an ordinary frame does. {@link RtLateFrameWatch} looks at the
 * methods the render thread is in once a frame is late.
 *
 * <p>Render thread only, but for {@link #memoryAllocated}.
 */
public final class RtSlowFrames {
    /** What the render thread's time goes to. Its waits are taken out of the work they happen in. */
    public enum Part {
        /** For the frames before this one. With Reflex most of it happens under {@link #REFLEX} instead. */
        GRAPHICS_CARD("waiting for the graphics card"),
        REFLEX("held back by Reflex"),
        SCREEN("waiting for the screen"),
        /** Packets, the client tick, sounds, and what other mods do there. */
        GAME("packets and ticks"),
        /** The light of new chunks and changed blocks, the camera, and what it points at. */
        LIGHT("light updates and camera"),
        /** Minecraft collecting what there is to draw, the HUD included. */
        PREPARING("preparing the picture"),
        TERRAIN("terrain"),
        ENTITIES("mobs, items, block entities and particles"),
        TRACING("recording the RT frame"),
        /** What Minecraft still draws itself: the HUD, menus, maps of other mods. */
        DRAWING("Minecraft's own drawing"),
        SUBMIT("handing work to the graphics card"),
        /** Presenting, the window's events, and everything without a clock of its own. */
        OTHER("everything else");

        final String text;

        Part(String text) {
            this.text = text;
        }
    }

    static final int WINDOW = 64;
    /** Without this many frames nobody knows yet what is usual. */
    static final int ENOUGH = 24;
    static final int SLOW_BY_MILLIS = 6;
    /** Slow frames less than this apart belong to one moment. */
    private static final long SAME_MOMENT_NANOS = 700_000_000L;
    static final int KEPT_MINUTES = 15;
    private static final int MOST_KEPT = 150;
    static final int LISTED = 10;
    private static final int WATCH_LINES = 45;
    /** The world fills up for a while after joining. */
    private static final long JOINING_NANOS = 10_000_000_000L;

    private static final int PARTS = Part.values().length;
    /** After the constants its arrays are made with. */
    public static final RtSlowFrames INSTANCE = new RtSlowFrames();

    private static final class Moment {
        long startMillis;
        long lastNanos;
        int frames;
        long longest;
        long lost;
        final long[] more = new long[PARTS];
        Machine during = Machine.NOTHING;
        int sections;
        double moved;
        final RtLateFrameWatch.Place seen = new RtLateFrameWatch.Place();
    }

    /**
     * What else the computer was busy with, all of it counted from the start of the game: pauses for garbage collection,
     * translating Java code that runs for the first time, loading its classes, and graphics memory taken from the driver.
     */
    record Machine(long gcMillis, long compileMillis, long classes, long memoryBlocks, long memoryBytes, long memoryNanos) {
        static final Machine NOTHING = new Machine(0L, 0L, 0L, 0L, 0L, 0L);

        static Machine now() {
            return new Machine(RtFrameStats.gcPauseMillis(), COMPILER == null ? 0L : COMPILER.getTotalCompilationTime(),
                    CLASSES.getTotalLoadedClassCount(), MEMORY_BLOCKS.get(), MEMORY_BYTES.get(), MEMORY_NANOS.get());
        }

        Machine plus(Machine from, Machine to) {
            return new Machine(gcMillis + to.gcMillis - from.gcMillis, compileMillis + to.compileMillis - from.compileMillis,
                    classes + to.classes - from.classes, memoryBlocks + to.memoryBlocks - from.memoryBlocks,
                    memoryBytes + to.memoryBytes - from.memoryBytes, memoryNanos + to.memoryNanos - from.memoryNanos);
        }
    }

    private static final CompilationMXBean COMPILER = compiler();
    private static final ClassLoadingMXBean CLASSES = ManagementFactory.getClassLoadingMXBean();
    private static final AtomicLong MEMORY_BLOCKS = new AtomicLong();
    private static final AtomicLong MEMORY_BYTES = new AtomicLong();
    private static final AtomicLong MEMORY_NANOS = new AtomicLong();

    private static CompilationMXBean compiler() {
        CompilationMXBean bean = ManagementFactory.getCompilationMXBean();
        return bean != null && bean.isCompilationTimeMonitoringSupported() ? bean : null;
    }

    /** Any thread: the driver was asked for {@code blocks} blocks of graphics memory, which took {@code nanos}. */
    static void memoryAllocated(int blocks, long bytes, long nanos) {
        MEMORY_BLOCKS.addAndGet(blocks);
        MEMORY_BYTES.addAndGet(bytes);
        MEMORY_NANOS.addAndGet(nanos);
    }

    private final long[] took = new long[WINDOW];
    private int count;
    private int next;
    private final long[] spent = new long[PARTS];
    private final double[] usually = new double[PARTS];
    private long waited;
    private int sections;
    private long frameStart;
    private boolean counted;
    private long phaseStart;
    private long knownBefore;
    private Machine machine = Machine.NOTHING;
    private final RtLateFrameWatch watch = new RtLateFrameWatch();
    private double x;
    private double z;
    private Object level;
    private long joined;
    private final ArrayDeque<Moment> moments = new ArrayDeque<>();

    RtSlowFrames() {
    }

    /** At the very start of every pass of the game loop. */
    public void loopStarts(Minecraft mc) {
        long now = System.nanoTime();
        if (mc.level != level) {
            level = mc.level;
            joined = now;
            forget();
        }
        boolean playing = mc.level != null && mc.player != null && now - joined > JOINING_NANOS && mc.gui.screen() == null
                && !mc.isPaused() && mc.isWindowActive() && RtComposite.enabled() && !RtPerfSweep.INSTANCE.running();
        frame(now, System.currentTimeMillis(), playing, playing ? mc.player.getX() : 0.0, playing ? mc.player.getZ() : 0.0,
                playing ? Machine.now() : Machine.NOTHING);
    }

    /** Whatever ran since this was called last, besides work with clocks of its own, was {@code part}. */
    public void was(Part part) {
        was(part, System.nanoTime());
    }

    void was(Part part, long now) {
        spent[part.ordinal()] += Math.max(0L, now - phaseStart - (known() - knownBefore));
        phaseStart = now;
        knownBefore = known();
    }

    private long known() {
        long known = 0L;
        for (long part : spent) {
            known += part;
        }
        return known;
    }

    /** The render thread did nothing but wait. */
    public void waited(Part part, long nanos) {
        if (nanos > 0L) {
            spent[part.ordinal()] += nanos;
            waited += nanos;
        }
    }

    /** All waiting of this frame so far: what a clock around some work has to leave out. */
    long waited() {
        return waited;
    }

    /** {@code nanos} of work, waits not included. */
    void worked(Part part, long nanos) {
        if (nanos > 0L) {
            spent[part.ordinal()] += nanos;
        }
    }

    /** A section's blocks were copied for a build. */
    public void sectionCopied() {
        sections++;
    }

    /** The settings changed or the world did: what was usual is not any more. */
    void forget() {
        count = next = 0;
        counted = false;
    }

    void frame(long now, long wallMillis, boolean playing, double atX, double atZ, Machine total) {
        long nanos = now - frameStart;
        Moment slow = null;
        // A frame counts when the player was in the game at both ends of it.
        if (!playing) {
            forget(); // a menu can change the settings
        } else if (counted) {
            spent[Part.OTHER.ordinal()] += Math.max(0L, nanos - known());
            slow = judge(now, wallMillis, nanos, Math.hypot(atX - x, atZ - z), total);
        }
        RtLateFrameWatch.Place seen = watch.next(playing && count >= ENOUGH ? now + tolerated(usual()) : 0L);
        if (slow != null && seen != null) {
            slow.seen.add(seen);
        }
        counted = playing;
        frameStart = phaseStart = now;
        knownBefore = 0L;
        x = atX;
        z = atZ;
        machine = total;
        Arrays.fill(spent, 0L);
        waited = 0L;
        sections = 0;
    }

    /** A frame that takes longer than this is slow. */
    private static long tolerated(long usual) {
        return usual + Math.max(usual / 4, SLOW_BY_MILLIS * 1_000_000L);
    }

    /** The moment this frame belongs to if it was slow, or null. */
    private Moment judge(long now, long wallMillis, long nanos, double moved, Machine total) {
        long usual = usual();
        boolean slow = count >= ENOUGH && nanos > tolerated(usual);
        took[next] = nanos;
        next = (next + 1) % WINDOW;
        count = Math.min(count + 1, WINDOW);
        if (!slow) {
            for (int i = 0; i < PARTS; i++) {
                usually[i] += (spent[i] - usually[i]) / Math.min(count, 32);
            }
            return null;
        }
        Moment moment = moments.peekLast();
        if (moment == null || now - moment.lastNanos > SAME_MOMENT_NANOS) {
            moment = new Moment();
            moment.startMillis = wallMillis - nanos / 1_000_000L;
            moments.addLast(moment);
            if (moments.size() > MOST_KEPT) {
                moments.removeFirst();
            }
        }
        moment.lastNanos = now;
        moment.frames++;
        moment.longest = Math.max(moment.longest, nanos);
        moment.lost += nanos - usual;
        for (int i = 0; i < PARTS; i++) {
            moment.more[i] += Math.round(spent[i] - usually[i]);
        }
        moment.during = moment.during.plus(machine, total);
        moment.sections += sections;
        moment.moved += moved;
        return moment;
    }

    /** The middle one of the last frame times. */
    private long usual() {
        if (count == 0) {
            return 0L;
        }
        long[] sorted = Arrays.copyOf(took, count);
        Arrays.sort(sorted);
        return sorted[count / 2];
    }

    /** The moments that cost the most time lately, one line each and in the order they happened. */
    String report(long wallMillis, ZoneId zone) {
        List<Moment> recent = new ArrayList<>();
        for (Moment moment : moments) {
            if (wallMillis - moment.startMillis <= KEPT_MINUTES * 60_000L) {
                recent.add(moment);
            }
        }
        StringBuilder sb = new StringBuilder(String.format(Locale.ROOT,
                "slow moments of the last %d minutes (a frame took %.1f ms before the test): ", KEPT_MINUTES, usual() / 1.0e6));
        if (recent.isEmpty()) {
            return sb.append("none\n").toString();
        }
        sb.append(recent.size());
        if (recent.size() > LISTED) {
            sb.append(", the worst ").append(LISTED);
            recent.sort(Comparator.comparingLong((Moment m) -> m.lost).reversed());
            recent = new ArrayList<>(recent.subList(0, LISTED));
            recent.sort(Comparator.comparingLong(m -> m.startMillis));
        }
        sb.append('\n');
        DateTimeFormatter clock = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(zone);
        for (Moment moment : recent) {
            sb.append("  ").append(clock.format(Instant.ofEpochMilli(moment.startMillis)));
            sb.append(String.format(Locale.ROOT, "  %d slow frame%s, the longest %.0f ms, %.0f ms lost: ", moment.frames,
                    moment.frames == 1 ? "" : "s", moment.longest / 1.0e6, moment.lost / 1.0e6));
            sb.append(causes(moment));
            sb.append(String.format(Locale.ROOT, "; walked %.1f blocks", moment.moved));
            if (moment.sections > 0) {
                sb.append(", ").append(moment.sections).append(" sections copied");
            }
            Machine during = moment.during;
            if (during.gcMillis > 0L) {
                sb.append(", garbage collection ").append(during.gcMillis).append(" ms");
            }
            if (during.compileMillis >= 10L || during.classes >= 10L) {
                sb.append(String.format(Locale.ROOT, ", %d classes loaded and %d ms of compiling", during.classes,
                        during.compileMillis));
            }
            if (during.memoryBlocks > 0L) {
                sb.append(String.format(Locale.ROOT, ", %d MB of graphics memory in %d blocks taken in %.0f ms",
                        during.memoryBytes >> 20, during.memoryBlocks, during.memoryNanos / 1.0e6));
            }
            String hotSpot = moment.seen.hotSpot();
            if (hotSpot != null) {
                sb.append("; mostly in ").append(hotSpot);
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** What the render thread was doing in all the slow frames of late, from when they were late on. */
    String places(long wallMillis) {
        RtLateFrameWatch.Place all = new RtLateFrameWatch.Place();
        for (Moment moment : moments) {
            if (wallMillis - moment.startMillis <= KEPT_MINUTES * 60_000L) {
                all.add(moment.seen);
            }
        }
        return all.nanos == 0L ? "" : String.format(Locale.ROOT,
                "where the render thread was while those frames were late (%.0f ms):\n", all.nanos / 1.0e6) + all.text(WATCH_LINES);
    }

    /** What took longer than usual, the most expensive first; trifles are left out. */
    private static String causes(Moment moment) {
        List<Part> parts = new ArrayList<>(List.of(Part.values()));
        parts.sort(Comparator.comparingLong((Part part) -> moment.more[part.ordinal()]).reversed());
        long trifle = Math.max(1_000_000L, moment.lost / 20);
        StringBuilder sb = new StringBuilder();
        for (Part part : parts) {
            long more = moment.more[part.ordinal()];
            if (more >= trifle) {
                sb.append(sb.isEmpty() ? "" : ", ").append(part.text)
                        .append(String.format(Locale.ROOT, " +%.0f", more / 1.0e6));
            }
        }
        return sb.isEmpty() ? "nothing in particular" : sb.toString();
    }
}
