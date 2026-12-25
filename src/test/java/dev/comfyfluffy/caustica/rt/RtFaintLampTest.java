package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;

/** FAINT_LAMP_SHARE in world.rgen: shadow rays toward lamps that hardly add to a pixel are drawn by lot. */
class RtFaintLampTest {
    @Test
    void theLightStaysTheSameOnAverageAndNoRayBringsTooMuch() {
        double share = 0.25;
        double gathered = 2.0;
        Random random = new Random(3);
        for (double arriving : new double[] {0.001, 0.02, 0.3, 0.6, 5.0}) {
            double chance = Math.clamp(arriving / (share * gathered), 0.0, 1.0);
            double sum = 0.0;
            int rays = 0;
            int count = 2_000_000;
            for (int i = 0; i < count; i++) {
                if (random.nextDouble() < chance) {
                    double light = arriving / chance;
                    assertTrue(light <= Math.max(arriving, share * gathered) * 1.000001);
                    sum += light;
                    rays++;
                }
            }
            assertEquals(1.0, sum / count / arriving, 0.05, "light " + arriving);
            assertEquals(chance, (double) rays / count, 0.01);
        }
    }

    @Test
    void theCacheAndTheSurfaceInViewKeepEveryRay() throws IOException {
        String raygen = Files.readString(Path.of("shaders/world/world.rgen.slang")).replaceAll("\\s+", " ");
        assertTrue(raygen.contains("if (path.scatteredRough && !shadeWithRestir && !path.updatesSharc "
                + "&& !worldFeature(worldPush, FEATURE_PROBE_EVERY_LAMP)) {"));
        assertTrue(raygen.contains("shot.light = rndf(seed) < chance ? shot.light / chance : float3(0.0, 0.0, 0.0);"));
    }
}
