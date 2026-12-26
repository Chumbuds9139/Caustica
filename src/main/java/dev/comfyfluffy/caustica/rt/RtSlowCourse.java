package dev.comfyfluffy.caustica.rt;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

/**
 * How the last minutes went, half a second at a time, for {@link RtSlowFrames}. A list of stutters says that frames got
 * longer, but not whether the place is dearer for good or only while the player comes to it, and whether that went away by
 * itself or by looking elsewhere. Render thread only.
 */
final class RtSlowCourse {
    static final long STEP_NANOS = 500_000_000L;
    private static final long BEFORE_NANOS = 3 * STEP_NANOS;
    private static final long AFTER_NANOS = 15 * STEP_NANOS;
    /** What of the graphics card's work is worth a row: rays of two kinds, and a pass that always has the same to do. */
    private static final List<String> STAGES = List.of("tracePrimary", "traceIndirect", "dlssRr");

    static final class Step {
        private final long start;
        private int frames;
        private long nanos;
        private double walked;
        private double turned;
        private double prepared;
        private int cardFrames;
        private final double[] card = new double[STAGES.size()];

        private Step(long start) {
            this.start = start;
        }

        /** The graphics card's times of one of its frames. */
        void card(ToDoubleFunction<String> millis) {
            cardFrames++;
            for (int i = 0; i < card.length; i++) {
                card[i] += millis.applyAsDouble(STAGES.get(i));
            }
        }
    }

    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private Step step;

    /** The step a frame that ends now belongs to. */
    Step frame(long now, long nanos, double walked, double turned, double preparedMillis) {
        long start = now - nanos;
        if (step == null || start - step.start >= STEP_NANOS) {
            step = new Step(start);
            steps.addLast(step);
            while (start - steps.peekFirst().start > RtSlowFrames.KEPT_MINUTES * 60_000_000_000L) {
                steps.removeFirst();
            }
        }
        step.frames++;
        step.nanos += nanos;
        step.walked += walked;
        step.turned += turned;
        step.prepared += preparedMillis;
        return step;
    }

    /** A menu was open, or the like. */
    void pause() {
        step = null;
    }

    /** What went on around {@code from}, one row for each thing and one column for each step; empty if nobody knows any more. */
    String around(long from) {
        List<Step> shown = new ArrayList<>();
        for (Step step : steps) {
            if (step.start >= from - BEFORE_NANOS && step.start <= from + AFTER_NANOS) {
                shown.add(step);
            }
        }
        if (shown.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        row(sb, "seconds", shown, step -> (step.start - from) / 1.0e9);
        row(sb, "frame ms", shown, step -> step.nanos / 1.0e6 / step.frames);
        for (int i = 0; i < STAGES.size(); i++) {
            int stage = i;
            row(sb, STAGES.get(i), shown, step -> step.cardFrames == 0 ? Double.NaN : step.card[stage] / step.cardFrames);
        }
        row(sb, "prepared beside, ms", shown, step -> step.prepared);
        row(sb, "blocks walked", shown, step -> step.walked);
        row(sb, "degrees turned", shown, step -> step.turned);
        return sb.toString();
    }

    private static void row(StringBuilder sb, String name, List<Step> steps, ToDoubleFunction<Step> value) {
        sb.append(String.format(Locale.ROOT, "    %-20s", name));
        for (Step step : steps) {
            double number = value.applyAsDouble(step);
            sb.append(Double.isNaN(number) ? "     -" : String.format(Locale.ROOT, Math.abs(number) >= 100.0 ? "%6.0f" : "%6.1f", number));
        }
        sb.append('\n');
    }
}
