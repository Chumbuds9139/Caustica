package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * FAINT_SHARE in world.rgen: what glass and water mirror is worked out by lot, and the light cache stands in for it. It was
 * slower than working it all out, so only a row of the performance test does it.
 */
class RtFaintMirrorTest {
    @Test
    void theLightIsExactOnAverageAndNeverNegative() {
        Random random = new Random(5);
        double seenThrough = 2.0;
        for (double roulette : new double[] {0.1, 0.31, 1.0}) for (double cached : new double[] {0.2, 0.5, 1.5, 6.0}) {
            for (double exact : new double[] {0.0, 0.1, 1.0, 3.0}) {
                double share = cached / seenThrough;
                double chance = Math.min(Math.min(share, roulette), 1.0);
                double standIn = Math.min(1.0, 1.0 / Math.max(share * (1.0 / chance - 1.0), 1.0e-6));
                double sum = 0.0;
                int count = 1_000_000;
                for (int i = 0; i < count; i++) {
                    double pixel = seenThrough + cached * standIn;
                    if (random.nextDouble() < chance) {
                        pixel = seenThrough + cached * standIn * (1.0 - 1.0 / chance) + exact / chance;
                    }
                    assertTrue(pixel >= -1.0e-9);
                    sum += pixel;
                }
                assertEquals(seenThrough + exact, sum / count, 0.05, cached + " in the cache for " + exact);
            }
        }
    }

    @Test
    void theShaderDoesTheSame() throws IOException {
        String raygen = Files.readString(Path.of("shaders/world/world.rgen.slang")).replaceAll("\\s+", " ");
        assertTrue(raygen.contains("min(1.0, 1.0 / max(share * (1.0 / chance - 1.0), 1.0e-6))"));
        assertTrue(raygen.contains("if (rndf(seed) >= chance) {"));
        assertTrue(raygen.contains("&& worldFeature(worldPush, FEATURE_PROBE_FAINT_MIRROR);"));
        assertTrue(Files.readString(Path.of("shaders/world/guides.slang"))
                .contains("bool together = worldFeature(worldPush, FEATURE_PROBE_PANES_ONCE);"));
        assertTrue(raygen.contains(
                "light.add(cachedLight * standIn * (1.0 - 1.0 / chance), path.lobe); throughput /= chance;"));
    }
}
