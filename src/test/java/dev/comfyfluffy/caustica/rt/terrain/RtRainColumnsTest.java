package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtRainColumnsTest {
    private static final int RADIUS = RtRainColumns.TRANSITION_RADIUS;

    private static RtRainColumns columns(int[] tops) {
        return new RtRainColumns(null, 0, 0, tops);
    }

    private static int[] flat(int top) {
        int[] tops = new int[RtRainColumns.MAP_SIZE * RtRainColumns.MAP_SIZE];
        Arrays.fill(tops, top);
        return tops;
    }

    private static float[] distances(RtRainColumns columns, int blockY) {
        float[] out = new float[3 * 256];
        Arrays.fill(out, -1.0f);
        columns.shelterDistances(blockY, out, 256);
        for (int i = 0; i < 256; i++) {
            assertEquals(-1.0f, out[i]);
            assertEquals(-1.0f, out[512 + i]);
        }
        return Arrays.copyOfRange(out, 256, 512);
    }

    /** Steps along the grid and its diagonals to the nearest open column, found the slow way. */
    private static float nearestOpen(RtRainColumns columns, int x, int z, int blockY) {
        double best = Double.MAX_VALUE;
        for (int oz = -RADIUS; oz < 16 + RADIUS; oz++) {
            for (int ox = -RADIUS; ox < 16 + RADIUS; ox++) {
                if (columns.isOpen(ox, oz, blockY)) {
                    int dx = Math.abs(ox - x);
                    int dz = Math.abs(oz - z);
                    best = Math.min(best, Math.max(dx, dz) - Math.min(dx, dz) + Math.min(dx, dz) * Math.sqrt(2.0));
                }
            }
        }
        return best <= RADIUS ? (float) best : RtRainColumns.OUT_OF_REACH;
    }

    @Test
    void aBlockIsOpenWhenNothingIsAboveIt() {
        RtRainColumns columns = columns(flat(64));
        assertTrue(columns.isOpen(3, 3, 63)); // the topmost block itself
        assertTrue(columns.isOpen(3, 3, 70));
        assertFalse(columns.isOpen(3, 3, 62));
    }

    @Test
    void underAFlatRoofEverythingIsOutOfReachAndAboveItNothingIs() {
        RtRainColumns columns = columns(flat(64));
        for (float d : distances(columns, 63)) {
            assertEquals(0.0f, d);
        }
        for (float d : distances(columns, 62)) {
            assertEquals(RtRainColumns.OUT_OF_REACH, d);
        }
    }

    @Test
    void theNeighbourChunksCount() {
        int[] tops = flat(80);
        tops[RtRainColumns.index(-2, 5)] = 60;
        float[] out = distances(columns(tops), 62);
        assertEquals(2.0f, out[5 * 16]);
        assertEquals(12.0f, out[5 * 16 + 10]);
        assertEquals(RtRainColumns.OUT_OF_REACH, out[5 * 16 + 11]);
    }

    @Test
    void theDistanceIsTheOneToTheNearestOpenColumnAtEveryHeight() {
        Random random = new Random(5);
        for (int round = 0; round < 12; round++) {
            int[] tops = flat(70);
            for (int hole = 0; hole < 1 + round * 4; hole++) {
                tops[random.nextInt(tops.length)] = 60 + random.nextInt(14);
            }
            RtRainColumns columns = columns(tops);
            for (int blockY = 57; blockY < 75; blockY++) {
                float[] out = distances(columns, blockY);
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        assertEquals(nearestOpen(columns, x, z, blockY), out[z * 16 + x], 1.0e-3f,
                                "round " + round + " y " + blockY + " column " + x + " " + z);
                    }
                }
            }
        }
    }
}
