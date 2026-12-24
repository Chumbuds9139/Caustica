package dev.comfyfluffy.caustica.rt.overlay;

import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RtWorldBorderFeatureTest {
    private static float[] walls(double camX, double camZ) {
        WorldBorderRenderState border = new WorldBorderRenderState();
        border.minX = -100;
        border.maxX = 100;
        border.minZ = -100;
        border.maxZ = 100;
        return RtWorldBorderFeature.walls(border, new Vec3(camX, 70, camZ), 50, 10, 64, 20);
    }

    @Test
    void onlyTheSidesInReach() {
        assertEquals(0, walls(0, 0).length);
        assertEquals(18, walls(90, 0).length);
        assertEquals(36, walls(90, -90).length);
        assertEquals(18, walls(110, 0).length, "also from outside");
    }

    @Test
    void asFarAsItReachesAndNotPastTheCorner() {
        float[] east = walls(90, 70);
        assertEquals(36, east.length);
        float minZ = Float.MAX_VALUE, maxZ = -Float.MAX_VALUE;
        for (int v = 6; v < 12; v++) { // the second wall is the one at x = 100
            assertEquals(100 - 0.01 - 10, east[v * 3], 1e-4);
            minZ = Math.min(minZ, east[v * 3 + 2]);
            maxZ = Math.max(maxZ, east[v * 3 + 2]);
        }
        assertEquals(70 - 50 - 20, minZ, 1e-4);
        assertEquals(100 - 20, maxZ, 1e-4);
    }
}
