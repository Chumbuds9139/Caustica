package dev.comfyfluffy.caustica.rt.pipeline;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;
import org.junit.jupiter.api.Test;

class RtSteadinessTest {
    private static final int FRAMES = 120, TILES = 200;

    private interface Light {
        double at(int frame, int tile);
    }

    private static double[] wander(Light light) {
        float[] values = new float[FRAMES * TILES];
        for (int f = 0; f < FRAMES; f++) {
            for (int t = 0; t < TILES; t++) {
                values[f * TILES + t] = (float) light.at(f, t);
            }
        }
        return RtSteadiness.wander(values, FRAMES, TILES);
    }

    @Test
    void lightThatStaysOrFollowsTheSunDoesNotWander() {
        assertArrayEquals(new double[] {0.0, 0.0}, wander((f, t) -> 0.1 * (1 + t)), 1.0e-6);
        assertArrayEquals(new double[] {0.0, 0.0}, wander((f, t) -> 2.0 + 0.004 * f), 1.0e-6);
    }

    @Test
    void whatFlickersFastCountsForLittleAndWhatDriftsForMuch() {
        double[] fast = wander((f, t) -> 1.0 + 0.1 * ((f & 1) * 2 - 1));
        assertEquals(0.0, fast[0], 1.0e-6);
        // Each eighth frame another value, spread by 5 percent: the means of eight frames keep it whole.
        Random random = new Random(7);
        double[][] steps = new double[FRAMES / 8 + 1][TILES];
        for (double[] row : steps) {
            for (int t = 0; t < TILES; t++) {
                row[t] = 1.0 + 0.05 * random.nextGaussian();
            }
        }
        double[] slow = wander((f, t) -> 3.0 * steps[f / 8][t]);
        assertEquals(0.05, slow[0], 0.005);
        assertTrue(slow[1] > slow[0]);
    }

    @Test
    void darkPicturesAndShortRowsSayNothing() {
        assertNull(wander((f, t) -> 0.0));
        assertNull(RtSteadiness.wander(new float[24], 24, 1));
        assertNull(RtSteadiness.wander(new float[0], 120, 0));
    }

    @Test
    void theShaderUsesTheSameTiles() throws Exception {
        assertTrue(Files.readString(Path.of("shaders/display/light_tiles.comp")).contains("const int TILE = " + RtSteadiness.TILE + ";"));
    }
}
