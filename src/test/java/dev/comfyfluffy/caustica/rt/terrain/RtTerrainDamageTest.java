package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtTerrainDamageTest {
    private static final int[] FACE = {0, 1, 2, 0, 2, 3};

    /** The flags of both halves of a face with these corner heights, which has the normal of its first half. */
    private static int[] flags(float... heights) {
        float[] corners = {0, heights[0], 0, 0, heights[1], 1, 1, heights[2], 1, 1, heights[3], 0};
        float[] records = new float[24];
        for (int r = 0; r < records.length; r += 12) {
            System.arraycopy(normal(corners), 0, records, r, 3);
            records[r + 9] = Float.intBitsToFloat(RtTerrainMesher.TERRAIN_PRIM_RAIN_EXPOSED);
        }
        RtTerrainDamage.markBent(corners, FACE, records);
        return new int[]{Float.floatToRawIntBits(records[9]), Float.floatToRawIntBits(records[21])};
    }

    private static float[] normal(float[] p) {
        float x1 = p[3] - p[0], y1 = p[4] - p[1], z1 = p[5] - p[2], x2 = p[6] - p[0], y2 = p[7] - p[1], z2 = p[8] - p[2];
        float x = y1 * z2 - z1 * y2, y = z1 * x2 - x1 * z2, z = x1 * y2 - y1 * x2;
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        return new float[]{x / length, y / length, z / length};
    }

    @Test
    void onlyBentSurfacesAreMarked() {
        int plain = RtTerrainMesher.TERRAIN_PRIM_RAIN_EXPOSED, bent = plain | RtTerrainMesher.TERRAIN_PRIM_BENT;
        assertArrayEquals(new int[]{plain, plain}, flags(1, 1, 1, 1));
        assertArrayEquals(new int[]{plain, plain}, flags(0.9f, 0.1f, 0.1f, 0.9f), "a slope is flat");
        assertArrayEquals(new int[]{plain, bent}, flags(0.7f, 0.1f, 0.7f, 0.1f), "a saddle is not");
        assertArrayEquals(new int[]{plain, bent}, flags(0.9f, 0.9f, 0.9f, 0.1f));
    }

    @Test
    void aTriangleWithoutAreaIsNoReasonToWorry() {
        float[] records = new float[12];
        records[1] = 1;
        RtTerrainDamage.markBent(new float[]{1, 1, 1, 1, 1, 1, 2, 1, 2}, new int[]{0, 1, 2}, records);
        assertEquals(RtTerrainMesher.TERRAIN_PRIM_BENT, Float.floatToRawIntBits(records[9]));
    }

    private static RtTerrainDamage.Seen seen(int triangle) {
        return new RtTerrainDamage.Seen(triangle, new float[]{0, 1, 0, 0, 1, 1, 0.25f, 1, 1, 0, 0, 0});
    }

    @Test
    void theLogSaysWhatWasWrong() {
        float[] corners = {0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0};
        assertEquals("corner 1 was (1.0, 1.0, 0.25) instead of (1.0, 1.0, 1.0); "
                + "corner 2 was (1.0, 0.0, 0.0) instead of (1.0, 1.0, 0.0)", seen(1).against(corners, FACE));
        assertEquals("the section has changed since", seen(2).against(corners, FACE));
        assertEquals("its corners were right, so its normal was not", new RtTerrainDamage.Seen(0,
                new float[]{0, 1, 0, 1, 0, 1, 1, 0, 1, 1, 1, 0}).against(corners, FACE));
    }

    @Test
    void aDamagedSectionIsBuiltAgainWithoutACompactCopy() {
        RtTerrainDamage damage = new RtTerrainDamage();
        assertEquals("", damage.report());
        assertTrue(damage.mayCompact(5));
        assertTrue(damage.found(5, seen(0), "a compact copy", 2.0));
        assertFalse(damage.mayCompact(5));
        assertTrue(damage.mayCompact(6));
        assertNotNull(damage.take(5));
        assertNull(damage.take(5), "one build only");
        damage.compare(seen(1), new float[]{0, 1, 0, 0, 1, 1, 1, 1, 1, 1, 1, 0}, FACE);
        assertTrue(damage.report().contains("1 sections"));
        assertTrue(damage.report().contains("a compact copy, 2.0 s old: corner 1 was"));
        damage.clear();
        assertTrue(damage.mayCompact(5));
    }

    @Test
    void repairsThatDoNotHelpComeToAnEnd() {
        RtTerrainDamage damage = new RtTerrainDamage();
        assertTrue(damage.found(5, seen(0), "", 0));
        assertTrue(damage.found(5, seen(0), "", 0));
        assertTrue(damage.found(5, seen(0), "", 0));
        assertFalse(damage.found(5, seen(0), "", 0), "this section again and again");

        damage = new RtTerrainDamage();
        for (int key = 0; key < 20; key++) {
            assertTrue(damage.found(key, seen(0), "", 0));
        }
        int again = 0;
        for (int key = 0; key < 20; key++) {
            again += damage.found(key, seen(0), "", 0) ? 1 : 0;
        }
        assertEquals(7, again, "sections all over the place");
        assertFalse(damage.found(20, seen(0), "", 0));
    }

    @Test
    void theShadersKnowTheSameNumbers() throws IOException {
        String common = Files.readString(Path.of("shaders/world/world_common.slang"));
        assertTrue(common.contains("TERRAIN_PRIM_BENT = " + RtTerrainMesher.TERRAIN_PRIM_BENT + "u;"));
        assertTrue(common.contains("HIT_FAULT_TERRAIN_DAMAGED = 8u;"));
        assertTrue(Files.readString(Path.of("src/main/java/dev/comfyfluffy/caustica/rt/RtComposite.java"))
                .contains("HIT_FAULT_TERRAIN_DAMAGED = 8;"));
        String surface = Files.readString(Path.of("shaders/world/surface.slang"));
        assertTrue(surface.contains("(pr.flags & TERRAIN_PRIM_BENT) == 0u"));
    }
}
