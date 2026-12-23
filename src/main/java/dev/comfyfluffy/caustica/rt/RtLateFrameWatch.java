package dev.comfyfluffy.caustica.rt;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;

/**
 * Looks at what the render thread is doing while a frame is late, for {@link RtSlowFrames}: its clocks only know the work they
 * were put around, and what makes a game stutter is mostly something nobody put a clock around, maybe in another mod.
 *
 * <p>Costs one short wake-up per frame. Nobody looks at a frame that is on time, and looking takes the render thread some
 * hundredths of a millisecond of a frame that is late anyway.
 */
final class RtLateFrameWatch {
    /** A method and how long the render thread was seen in it, with the methods it called. */
    static final class Place {
        long nanos;
        final Map<String, Place> inside = new LinkedHashMap<>();

        /** The render thread was in {@code stack} (the innermost method first) for {@code time}. */
        void add(StackTraceElement[] stack, long time) {
            int from = stack.length - 1;
            for (int i = 0; i < stack.length; i++) {
                if (stack[i].getClassName().equals(GAME) && stack[i].getMethodName().equals("run")) {
                    from = i - 1;
                }
            }
            nanos += time;
            Place place = this;
            boolean library = false;
            for (int i = from; i >= 0; i--) {
                boolean before = library;
                library = library(stack[i].getClassName());
                if (before && library) {
                    continue; // what a library does inside is its own affair
                }
                String owner = stack[i].getClassName();
                place = place.inside.computeIfAbsent(
                        owner.substring(owner.lastIndexOf('.') + 1) + "." + stack[i].getMethodName(), name -> new Place());
                place.nanos += time;
            }
        }

        void add(Place other) {
            nanos += other.nanos;
            other.inside.forEach((name, place) -> inside.computeIfAbsent(name, n -> new Place()).add(place));
        }

        /** The innermost method that took at least half of the time. */
        String hotSpot() {
            String name = null;
            Place place = this;
            while (true) {
                Map.Entry<String, Place> most = place.longestFirst().stream().findFirst().orElse(null);
                if (most == null || most.getValue().nanos * 2 < nanos) {
                    return name;
                }
                name = most.getKey();
                place = most.getValue();
            }
        }

        private List<Map.Entry<String, Place>> longestFirst() {
            List<Map.Entry<String, Place>> sorted = new ArrayList<>(inside.entrySet());
            sorted.sort(Comparator.comparingLong((Map.Entry<String, Place> e) -> e.getValue().nanos).reversed());
            return sorted;
        }

        /** The tree as text, in at most {@code lines} lines: whatever hardly took time is left out. */
        String text(int lines) {
            long least = Math.max(1_000_000L, nanos / 100);
            while (true) {
                StringBuilder sb = new StringBuilder();
                lines(sb, 1, least);
                if (sb.chars().filter(c -> c == '\n').count() <= lines) {
                    return sb.toString();
                }
                least += least / 2;
            }
        }

        private void lines(StringBuilder sb, int depth, long least) {
            for (Map.Entry<String, Place> entry : longestFirst()) {
                Place place = entry.getValue();
                if (place.nanos < least) {
                    return;
                }
                sb.append("  ".repeat(depth)).append(String.format(Locale.ROOT, "%5.0f  ", place.nanos / 1.0e6)).append(entry.getKey());
                // A method that does nothing but call another one needs no line for that.
                while (true) {
                    List<Map.Entry<String, Place>> next = place.longestFirst();
                    if (next.isEmpty() || place.nanos - next.getFirst().getValue().nanos >= least) {
                        break;
                    }
                    sb.append(" > ").append(next.getFirst().getKey());
                    place = next.getFirst().getValue();
                }
                sb.append('\n');
                place.lines(sb, depth + 1, least);
            }
        }

        private static boolean library(String owner) {
            for (String prefix : LIBRARIES) {
                if (owner.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final String GAME = "net.minecraft.client.Minecraft";
    private static final String[] LIBRARIES = {"java.", "javax.", "jdk.", "sun.", "com.sun.", "org.lwjgl.", "it.unimi.", "org.joml.",
            "com.google.", "io.netty.", "org.slf4j.", "org.apache."};
    private static final long OFTEN_NANOS = 4_000_000L;
    private static final long LONGEST_SLEEP_NANOS = 50_000_000L;
    /** A frame that takes this many looks is a long one, and fewer are enough for it. */
    private static final int MANY_LOOKS = 25;

    /** A frame that is late from {@code lateAt} on, and what was seen of it since. */
    private static final class Frame {
        final long lateAt;
        private Place seen;
        private boolean over;

        Frame(long lateAt) {
            this.lateAt = lateAt;
        }

        synchronized boolean saw(StackTraceElement[] stack, long time) {
            if (!over) {
                if (seen == null) {
                    seen = new Place();
                }
                seen.add(stack, time);
            }
            return !over;
        }

        synchronized Place ends() {
            over = true;
            return seen;
        }
    }

    private volatile Frame running;
    private Thread watcher;

    /**
     * The calling thread starts another frame, which is late from {@code lateAt} on, on the clock of {@link System#nanoTime()};
     * 0 when nobody asks. Returns what was seen of the frame before, or null.
     */
    Place next(long lateAt) {
        Frame before = running;
        running = lateAt == 0L ? null : new Frame(lateAt);
        if (before == null && lateAt != 0L) {
            if (watcher == null) {
                Thread watched = Thread.currentThread();
                watcher = new Thread(() -> watch(watched), "Caustica stutter watch");
                watcher.setDaemon(true);
                watcher.start();
            }
            LockSupport.unpark(watcher);
        }
        return before == null ? null : before.ends();
    }

    private void watch(Thread watched) {
        while (watched.isAlive()) {
            Frame frame = running;
            if (frame == null) {
                LockSupport.park(this);
                continue;
            }
            long early = frame.lateAt - System.nanoTime();
            if (early > 0L) {
                LockSupport.parkNanos(this, Math.min(early, LONGEST_SLEEP_NANOS)); // the next frame may be late sooner
                continue;
            }
            long since = frame.lateAt;
            for (int looks = 0; running == frame; looks++) {
                StackTraceElement[] stack = watched.getStackTrace();
                long now = System.nanoTime();
                if (!frame.saw(stack, now - since)) {
                    break;
                }
                since = now;
                LockSupport.parkNanos(this, looks < MANY_LOOKS ? OFTEN_NANOS : 4 * OFTEN_NANOS);
            }
        }
    }
}
