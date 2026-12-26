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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.stream.Collectors;
import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;

/**
 * Remembers when the game stuttered and what the render thread did meanwhile, for the F8 report. By the time anybody looks for
 * the cause of a stutter it is long over, and the F8 test itself wants the player to stand still, which shows nothing of it.
 *
 * <p>Always on, for the price of a few dozen clock readings per frame. A frame is slow when it takes a quarter and at least
 * {@value #SLOW_BY_MILLIS} ms longer than most of the {@value #WINDOW} frames before it. Slow frames close to each other are one
 * moment, and its line says what they spent more time on than an ordinary frame does. {@link RtLateFrameWatch} looks at the
 * methods the render thread is in once a frame is late.
 *
 * <p>Render thread only, but for {@link #memoryTaken}, {@link #memoryTook} and {@link #prepared}.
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
    /** So many slow frames are more than a hitch. */
    private static final int WORTH_A_COURSE = 15;
    private static final int WATCH_LINES = 45;
    /** The graphics card's times of a frame arrive some frames after it ({@link RtGpuTimer}); so many are kept in mind. */
    private static final int REMEMBERED = 16;
    /** How many frames a frame that kept the graphics card busy for long can hold up after itself. */
    private static final int HOLDS_UP = 2;
    /** The world fills up for a while after joining. */
    private static final long JOINING_NANOS = 10_000_000_000L;

    private static final int PARTS = Part.values().length;
    /** After the constants its arrays are made with. */
    public static final RtSlowFrames INSTANCE = new RtSlowFrames();

    private static final class Moment {
        long startMillis;
        long startNanos;
        long lastNanos;
        int frames;
        long longest;
        long lost;
        final long[] more = new long[PARTS];
        Machine during = Machine.NOTHING;
        int sections;
        double moved;
        final RtLateFrameWatch.Place seen = new RtLateFrameWatch.Place();
        /** What the graphics card spent more time on than usual, by {@link RtGpuTimer}'s stages. */
        final Map<String, Double> cardMore = new TreeMap<>();
        /** What the blocks of graphics memory taken meanwhile were for. */
        final Map<String, Integer> memoryFor = new TreeMap<>();

        /** The graphics card held it up, not the game. */
        boolean byTheCard() {
            return more[Part.GRAPHICS_CARD.ordinal()] + more[Part.REFLEX.ordinal()] + more[Part.SCREEN.ordinal()] >= lost / 4;
        }
    }

    /**
     * What else the computer was busy with, all of it counted from the start of the game: pauses for garbage collection,
     * translating Java code that runs for the first time, loading its classes, graphics memory taken from the driver, and
     * what the graphics card prepared beside its frames.
     */
    record Machine(long gcMillis, long compileMillis, long classes, long memoryBlocks, long memoryBytes, long memoryNanos,
                   Prepared prepared) {
        static final Machine NOTHING = new Machine(0L, 0L, 0L, 0L, 0L, 0L, Prepared.NOTHING);

        static Machine now() {
            return new Machine(RtFrameStats.gcPauseMillis(), COMPILER == null ? 0L : COMPILER.getTotalCompilationTime(),
                    CLASSES.getTotalLoadedClassCount(), MEMORY_BLOCKS.get(), MEMORY_BYTES.get(), MEMORY_NANOS.get(),
                    Prepared.now());
        }

        Machine plus(Machine from, Machine to) {
            return new Machine(gcMillis + to.gcMillis - from.gcMillis, compileMillis + to.compileMillis - from.compileMillis,
                    classes + to.classes - from.classes, memoryBlocks + to.memoryBlocks - from.memoryBlocks,
                    memoryBytes + to.memoryBytes - from.memoryBytes, memoryNanos + to.memoryNanos - from.memoryNanos,
                    prepared.plus(from.prepared, to.prepared));
        }
    }

    /** What the graphics card prepared beside its frames ({@link RtGpuExecutor}): jobs and time for every kind of work. */
    record Prepared(long[] jobs, long[] nanos) {
        private static final RtGpuExecutor.Work[] WORK = RtGpuExecutor.Work.values();
        private static final AtomicLongArray JOBS = new AtomicLongArray(WORK.length);
        private static final AtomicLongArray NANOS = new AtomicLongArray(WORK.length);
        static final Prepared NOTHING = new Prepared(new long[WORK.length], new long[WORK.length]);

        static Prepared now() {
            Prepared now = new Prepared(new long[WORK.length], new long[WORK.length]);
            for (int i = 0; i < WORK.length; i++) {
                now.jobs[i] = JOBS.get(i);
                now.nanos[i] = NANOS.get(i);
            }
            return now;
        }

        Prepared plus(Prepared from, Prepared to) {
            Prepared sum = new Prepared(jobs.clone(), nanos.clone());
            for (int i = 0; i < WORK.length; i++) {
                sum.jobs[i] += to.jobs[i] - from.jobs[i];
                sum.nanos[i] += to.nanos[i] - from.nanos[i];
            }
            return sum;
        }

        double millis() {
            return Arrays.stream(nanos).sum() / 1.0e6;
        }

        /** "terrain 96 jobs in 310 ms, lamp tables 2 jobs in 1 ms"; empty without any. */
        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < WORK.length; i++) {
                if (jobs[i] > 0L) {
                    sb.append(sb.isEmpty() ? "" : ", ").append(String.format(Locale.ROOT, "%s %d job%s in %.0f ms", WORK[i].text,
                            jobs[i], jobs[i] == 1L ? "" : "s", nanos[i] / 1.0e6));
                }
            }
            return sb.toString();
        }
    }

    private static final CompilationMXBean COMPILER = compiler();
    private static final ClassLoadingMXBean CLASSES = ManagementFactory.getClassLoadingMXBean();
    private static final AtomicLong MEMORY_BLOCKS = new AtomicLong();
    private static final AtomicLong MEMORY_BYTES = new AtomicLong();
    private static final AtomicLong MEMORY_NANOS = new AtomicLong();
    /** What the last blocks were for, by their number. */
    private static final String[] MEMORY_FOR = new String[256];

    private static CompilationMXBean compiler() {
        CompilationMXBean bean = ManagementFactory.getCompilationMXBean();
        return bean != null && bean.isCompilationTimeMonitoringSupported() ? bean : null;
    }

    /** Any thread: the driver gave a block of graphics memory, and {@code label} is the first thing that goes into it. */
    static void memoryTaken(long bytes, String label) {
        synchronized (MEMORY_FOR) {
            MEMORY_FOR[(int) (MEMORY_BLOCKS.getAndIncrement() % MEMORY_FOR.length)] = kindOf(label);
        }
        MEMORY_BYTES.addAndGet(bytes);
    }

    /** Any thread: finding room in graphics memory took long, mostly because the driver had to give more. */
    static void memoryTook(long nanos) {
        MEMORY_NANOS.addAndGet(nanos);
    }

    /** A label without what tells things of one kind apart, which begins with the first number in it. */
    private static String kindOf(String label) {
        String kind = label == null ? "" : label.replaceFirst("[-(]?\\d.*", "").strip();
        return kind.isEmpty() ? "something unnamed" : kind;
    }

    /** Any thread: the graphics card did {@code jobs} jobs of one kind beside its frames, in {@code nanos}. */
    static void prepared(RtGpuExecutor.Work work, int jobs, long nanos) {
        Prepared.JOBS.addAndGet(work.ordinal(), jobs);
        Prepared.NANOS.addAndGet(work.ordinal(), nanos);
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
    private float yaw;
    private float pitch;
    private double turned;
    private Object level;
    private long joined;
    private final ArrayDeque<Moment> moments = new ArrayDeque<>();
    /** What a frame took before the last menu. */
    private long usualBefore;
    /** The number of the frame under way, and of the last ones whether they counted and which moment they belong to. */
    private int frame;
    private final boolean[] countedThen = new boolean[REMEMBERED];
    private final Moment[] momentThen = new Moment[REMEMBERED];
    private final RtSlowCourse course = new RtSlowCourse();
    private final RtSlowCourse.Step[] stepThen = new RtSlowCourse.Step[REMEMBERED];
    /** The graphics card's times of one frame, as they arrive, and of the ordinary frames before it. */
    private final Map<String, Double> cardSpent = new HashMap<>();
    private final Map<String, Double> cardUsually = new HashMap<>();
    private int cardFrames;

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
        if (playing) {
            looks(mc.player.getYRot(), mc.player.getXRot());
        }
        frame(now, System.currentTimeMillis(), playing, playing ? mc.player.getX() : 0.0, playing ? mc.player.getZ() : 0.0,
                playing ? Machine.now() : Machine.NOTHING);
    }

    /** Where the player looks at the end of the frame under way, in degrees. */
    void looks(float yaw, float pitch) {
        turned = Math.hypot(Mth.wrapDegrees(yaw - this.yaw), pitch - this.pitch);
        this.yaw = yaw;
        this.pitch = pitch;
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
        if (count >= ENOUGH) {
            usualBefore = usual();
        }
        count = next = 0;
        cardFrames = 0;
        counted = false;
    }

    /** The number of the frame under way, for {@link #cardDone}. */
    int frame() {
        return frame;
    }

    /** The graphics card spent {@code nanos} of the frame whose times are arriving on {@code stage}. */
    void cardDid(String stage, long nanos) {
        cardSpent.merge(stage, nanos / 1.0e6, Double::sum);
    }

    /** All its times of frame {@code number} have arrived. */
    void cardDone(int number) {
        RtSlowCourse.Step step = frame - number > 0 && frame - number < REMEMBERED ? stepThen[number % REMEMBERED] : null;
        if (step != null) {
            step.card(stage -> cardSpent.getOrDefault(stage, 0.0));
        }
        Moment moment = null;
        boolean ordinary = frame - number > HOLDS_UP && frame - number < REMEMBERED;
        for (int i = number; ordinary && i <= number + HOLDS_UP; i++) {
            Moment then = momentThen[i % REMEMBERED];
            moment = moment == null ? then : moment;
            ordinary = countedThen[i % REMEMBERED];
        }
        if (ordinary && (moment == null || cardFrames >= ENOUGH)) {
            cardFrames = moment == null ? Math.min(cardFrames + 1, 32) : cardFrames;
            Set<String> stages = new HashSet<>(cardUsually.keySet());
            stages.addAll(cardSpent.keySet());
            for (String stage : stages) {
                double usually = cardFrames > 1 ? cardUsually.getOrDefault(stage, 0.0) : 0.0;
                double more = cardSpent.getOrDefault(stage, 0.0) - usually;
                if (moment == null) {
                    cardUsually.put(stage, usually + more / cardFrames);
                } else {
                    moment.cardMore.merge(stage, more, Double::sum);
                }
            }
        }
        cardSpent.clear();
    }

    void frame(long now, long wallMillis, boolean playing, double atX, double atZ, Machine total) {
        long nanos = now - frameStart;
        Moment slow = null;
        RtSlowCourse.Step step = null;
        // A frame counts when the player was in the game at both ends of it.
        if (!playing) {
            forget(); // a menu can change the settings
            course.pause();
        } else if (counted) {
            step = course.frame(now, nanos, Math.hypot(atX - x, atZ - z), turned,
                    total.prepared().millis() - machine.prepared().millis());
            spent[Part.OTHER.ordinal()] += Math.max(0L, nanos - known());
            slow = judge(now, wallMillis, nanos, Math.hypot(atX - x, atZ - z), total);
        }
        countedThen[frame % REMEMBERED] = playing && counted;
        momentThen[frame % REMEMBERED] = slow;
        stepThen[frame % REMEMBERED] = step;
        frame = (frame + 1) & Integer.MAX_VALUE;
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
            moment.startNanos = now - nanos;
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
        synchronized (MEMORY_FOR) {
            for (long block = Math.max(machine.memoryBlocks, total.memoryBlocks - MEMORY_FOR.length); block < total.memoryBlocks; block++) {
                String kind = MEMORY_FOR[(int) (block % MEMORY_FOR.length)];
                moment.memoryFor.merge(kind == null ? kindOf(null) : kind, 1, Integer::sum);
            }
        }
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
                "slow moments of the last %d minutes (a frame took %.1f ms before the test): ", KEPT_MINUTES,
                (count >= ENOUGH ? usual() : usualBefore) / 1.0e6));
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
            sb.append(causes(moment)).append(onTheCard(moment));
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
                sb.append(String.format(Locale.ROOT, ", %d MB of graphics memory in %d blocks taken in %.0f ms (",
                        during.memoryBytes >> 20, during.memoryBlocks, during.memoryNanos / 1.0e6));
                sb.append(moment.memoryFor.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                        .limit(3).map(kind -> kind.getValue() + " for " + kind.getKey()).collect(Collectors.joining(", "))).append(')');
            }
            String prepared = during.prepared().toString();
            if (!prepared.isEmpty()) {
                sb.append(", prepared on the graphics card meanwhile: ").append(prepared);
            }
            String hotSpot = moment.seen.hotSpot();
            if (hotSpot != null) {
                sb.append("; mostly in ").append(hotSpot);
            }
            sb.append('\n');
        }
        recent.stream().filter(moment -> moment.frames >= WORTH_A_COURSE && moment.byTheCard())
                .max(Comparator.comparingLong(moment -> moment.lost)).ifPresent(moment -> {
                    String around = course.around(moment.startNanos);
                    if (!around.isEmpty()) {
                        sb.append("  how the longest one that the graphics card is to blame for went, half a second at a time, ")
                                .append(clock.format(Instant.ofEpochMilli(moment.startMillis))).append(":\n").append(around);
                    }
                });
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

    /** What the graphics card took longer for, the most expensive first, if that is what the frames were late for. */
    private static String onTheCard(Moment moment) {
        if (!moment.byTheCard()) {
            return ""; // it had to wait for the game
        }
        double trifle = Math.max(1.0, moment.lost / 1.0e6 / 20.0);
        StringBuilder sb = new StringBuilder();
        moment.cardMore.entrySet().stream().filter(stage -> stage.getValue() >= trifle)
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .forEach(stage -> sb.append(sb.isEmpty() ? "; the graphics card longer in " : ", ").append(stage.getKey())
                        .append(String.format(Locale.ROOT, " +%.0f", stage.getValue())));
        return sb.toString();
    }
}
