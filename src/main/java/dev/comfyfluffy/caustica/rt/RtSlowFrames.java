package dev.comfyfluffy.caustica.rt;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import net.minecraft.client.Minecraft;

/**
 * Remembers when the game stuttered and what the render thread did meanwhile, for the F8 report. By the time anybody looks for
 * the cause of a stutter it is long over, and the F8 test itself wants the player to stand still, which shows nothing of it.
 *
 * <p>Always on, for the price of a few dozen clock readings per frame. A frame is slow when it takes a quarter and at least
 * {@value #SLOW_BY_MILLIS} ms longer than most of the {@value #WINDOW} frames before it. Slow frames close to each other are one
 * moment, and its line says what they spent more time on than an ordinary frame does.
 *
 * <p>Render thread only.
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
        TERRAIN("terrain"),
        ENTITIES("mobs, items, block entities and particles"),
        TRACING("recording the RT frame"),
        /** Minecraft's own preparation of the picture, the HUD, and everything without a clock of its own. */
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
    private static final int MOST_KEPT = 300;
    static final int LISTED = 10;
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
        long gcMillis;
        int sections;
        double moved;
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
    private long gcMillis;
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
                playing ? RtFrameStats.gcPauseMillis() : 0L);
    }

    /** The loop is done with packets, ticks and sounds and goes on to the picture. */
    public void pictureStarts() {
        long known = 0L;
        for (long part : spent) {
            known += part;
        }
        spent[Part.GAME.ordinal()] += Math.max(0L, System.nanoTime() - frameStart - known);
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

    void frame(long now, long wallMillis, boolean playing, double atX, double atZ, long gcTotalMillis) {
        long nanos = now - frameStart;
        // A frame counts when the player was in the game at both ends of it.
        if (!playing) {
            forget(); // a menu can change the settings
        } else if (counted) {
            long known = 0L;
            for (long part : spent) {
                known += part;
            }
            spent[Part.OTHER.ordinal()] += Math.max(0L, nanos - known);
            judge(now, wallMillis, nanos, Math.hypot(atX - x, atZ - z), gcTotalMillis - gcMillis);
        }
        counted = playing;
        frameStart = now;
        x = atX;
        z = atZ;
        gcMillis = gcTotalMillis;
        Arrays.fill(spent, 0L);
        waited = 0L;
        sections = 0;
    }

    private void judge(long now, long wallMillis, long nanos, double moved, long gc) {
        long usual = usual();
        boolean slow = count >= ENOUGH && nanos > usual + Math.max(usual / 4, SLOW_BY_MILLIS * 1_000_000L);
        took[next] = nanos;
        next = (next + 1) % WINDOW;
        count = Math.min(count + 1, WINDOW);
        if (!slow) {
            for (int i = 0; i < PARTS; i++) {
                usually[i] += (spent[i] - usually[i]) / Math.min(count, 32);
            }
            return;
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
        moment.gcMillis += gc;
        moment.sections += sections;
        moment.moved += moved;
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
            if (moment.gcMillis > 0L) {
                sb.append(", garbage collection ").append(moment.gcMillis).append(" ms");
            }
            sb.append('\n');
        }
        return sb.toString();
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
