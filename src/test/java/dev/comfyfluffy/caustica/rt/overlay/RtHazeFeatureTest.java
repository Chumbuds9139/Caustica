package dev.comfyfluffy.caustica.rt.overlay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.world.level.material.FogType;
import org.junit.jupiter.api.Test;

class RtHazeFeatureTest {
    @Test
    void openAirAndWaterKeepTheirOwnFog() {
        assertFalse(RtHazeFeature.blocksSight(FogType.ATMOSPHERIC, false));
        assertFalse(RtHazeFeature.blocksSight(FogType.NONE, false));
        assertFalse(RtHazeFeature.blocksSight(FogType.WATER, false));
        assertTrue(RtHazeFeature.blocksSight(FogType.WATER, true));
        assertTrue(RtHazeFeature.blocksSight(FogType.LAVA, false));
        assertTrue(RtHazeFeature.blocksSight(FogType.POWDER_SNOW, false));
    }

    @Test
    void darknessPulsesAndNothingCostsNothing() {
        assertEquals(0f, RtHazeFeature.dim(0f, 0f));
        assertEquals(0.75f, RtHazeFeature.dim(0.45f, 0f), 1e-5f); // the peak of a warden's darkness
        assertEquals(1f, RtHazeFeature.dim(0.9f, 0f), 1e-5f);
        assertEquals(0.37f, RtHazeFeature.dim(0f, 1f), 1e-5f);
        assertEquals(0.37f, RtHazeFeature.dim(0f, 3f), 1e-5f);
    }
}
