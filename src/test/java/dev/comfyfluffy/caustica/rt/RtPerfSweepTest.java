package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RtPerfSweepTest {
    @Test
    void medianIgnoresOutliersAndUnusedTail() {
        double[] values = {30.0, 31.0, 900.0, 29.0, 0.0, 0.0};
        assertEquals(30.5, RtPerfSweep.median(values, 4), 1e-9, "only the first count values are samples");
        assertEquals(31.0, RtPerfSweep.median(values, 3), 1e-9, "odd count takes the middle value");
        assertEquals(0.0, RtPerfSweep.median(values, 0), 1e-9);
    }

    @Test
    void reportWithoutResultsIsStillReadable() {
        String report = RtPerfSweep.INSTANCE.report();
        assertEquals(true, report.startsWith("Caustica performance test"));
    }

    @Test
    void variantsAreComparedWithTheBaselinesAroundThemSoLinearDriftCancels() {
        // The GPU slows down by 2 ms per step; the two features really cost 5 ms and 1 ms.
        List<RtPerfSweep.Result> results = List.of(
                result("your settings (baseline)", true, 40.0),
                result("fog off", false, 42.0 - 5.0),
                result("your settings (baseline)", true, 44.0),
                result("clouds off", false, 46.0 - 1.0),
                result("your settings (baseline)", true, 48.0));
        String report = RtPerfSweep.report(results, false);
        assertTrue(report.contains("fog off") && lineOf(report, "fog off").contains("-5.00"), report);
        assertTrue(lineOf(report, "clouds off").contains("-1.00"), report);
        assertTrue(lineOf(report, "clouds off").contains("noisy"),
                "a 1 ms difference between baselines 4 ms apart is within the noise: " + report);
        assertTrue(report.contains("drift 8.00 ms"), report);
    }

    @Test
    void theRestOfTheFrameIsListedLongestFirstWithWhatNoTimerCovers() {
        String stages = RtPerfSweep.stageMeans(
                Map.of("gpu.bloom", 1.0, "gpu.dlssRr", 6.5, RtPerfSweep.REST, 10.0), 2);
        assertEquals("dlssRr 3.25, bloom 0.50, not timed on its own 1.25", stages);
        assertTrue(RtPerfSweep.report(List.of(), false, null, stages, null).contains(stages));
        // Generated pictures come after the frame: they take nothing from its rest.
        assertEquals("dlssRr 3.25, frameGeneration 0.60, not timed on its own 1.75", RtPerfSweep.stageMeans(
                Map.of("gpu.frameGeneration", 1.2, "gpu.dlssRr", 6.5, RtPerfSweep.REST, 10.0), 2));
        assertEquals(null, RtPerfSweep.stageMeans(Map.of(), 0), "no frame measured");
    }

    @Test
    void whatTheGraphicsCardDidBesideARowIsNoted() {
        String report = RtPerfSweep.report(List.of(new RtPerfSweep.Result("your settings (baseline)", true, 24.0, 4.0, 33.0,
                35.0, 120, 0, "terrain 96 jobs in 310 ms", null)), false);
        assertTrue(lineOf(report, "baseline").endsWith("(meanwhile: terrain 96 jobs in 310 ms)"), report);
    }

    @Test
    void eachRowSaysHowMuchTheLightWandered() {
        String report = RtPerfSweep.report(List.of(result("your settings (baseline)", true, 40.0).withWander(new double[] {0.0123, 0.0456}),
                result("fog off", false, 37.0), result("your settings (baseline)", true, 40.0)), false);
        assertTrue(lineOf(report, "baseline").contains("1.23/4.56"), report);
        assertTrue(lineOf(report, "fog off").trim().endsWith("-"), "not measured: " + report);
    }

    private static RtPerfSweep.Result result(String name, boolean baseline, double indirectMs) {
        return new RtPerfSweep.Result(name, baseline, indirectMs, 1.0, indirectMs + 5.0, 50.0, 120);
    }

    private static String lineOf(String report, String name) {
        return report.lines().filter(l -> l.contains(name)).findFirst().orElse("");
    }
}
