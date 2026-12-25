package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** FAINT_SHARE in world.rgen: what glass and water mirror is worked out by lot, and the light cache stands in for it. */
class RtFaintMirrorTest {
    @Test
    void theLightIsExactOnAverageAndNeverNegative() {
        Random random = new Random(5);
        double seenThrough = 2.0;
        for (double cached : new double[] {0.2, 0.5, 1.5, 6.0}) {
            for (double exact : new double[] {0.0, 0.1, 1.0, 3.0}) {
                double share = Math.min(cached / seenThrough, 1.0);
                double sum = 0.0;
                int count = 1_000_000;
                for (int i = 0; i < count; i++) {
                    double pixel = seenThrough + cached;
                    if (random.nextDouble() < share) {
                        pixel = seenThrough + cached * (1.0 - 1.0 / share) + exact / share;
                    }
                    assertTrue(pixel >= 0.0);
                    sum += pixel;
                }
                assertEquals(seenThrough + exact, sum / count, 0.05, cached + " in the cache for " + exact);
            }
        }
    }

    @Test
    void theShaderDoesTheSame() throws IOException {
        String raygen = Files.readString(Path.of("shaders/world/world.rgen.slang")).replaceAll("\\s+", " ");
        assertTrue(raygen.contains("if (share < FAINT_SHARE || rndf(seed) >= share) {"));
        assertTrue(raygen.contains("light.add(cachedLight * (1.0 - 1.0 / share), path.lobe); throughput /= share;"));
    }
}
