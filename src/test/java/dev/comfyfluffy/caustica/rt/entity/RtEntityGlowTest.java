package dev.comfyfluffy.caustica.rt.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.client.renderer.entity.AllayRenderer;
import net.minecraft.client.renderer.entity.BlazeRenderer;
import net.minecraft.client.renderer.entity.GlowSquidRenderer;
import net.minecraft.client.renderer.entity.PigRenderer;
import net.minecraft.client.renderer.entity.ZombieRenderer;
import net.minecraft.util.LightCoordsUtil;
import org.junit.jupiter.api.Test;

class RtEntityGlowTest {
    @Test
    void onlyRenderersThatChangeTheirBlockLightCanGlow() {
        assertTrue(RtEntityGlow.overridesLight(BlazeRenderer.class));
        assertTrue(RtEntityGlow.overridesLight(AllayRenderer.class));
        assertTrue(RtEntityGlow.overridesLight(GlowSquidRenderer.class));
        assertFalse(RtEntityGlow.overridesLight(PigRenderer.class));
        assertFalse(RtEntityGlow.overridesLight(ZombieRenderer.class));
    }

    @Test
    void mobsLitByTheirSurroundingsDoNotGlow() {
        for (int block = 0; block <= 15; block++) {
            assertEquals(0.0f, RtEntityGlow.glow(LightCoordsUtil.pack(block, 15), block, 1.0f));
        }
    }

    @Test
    void fullBrightGlowsAtItsScaleWhateverTheSurroundings() {
        for (int block = 0; block < 15; block++) {
            assertEquals(RtEntityGlow.FIERY,
                    RtEntityGlow.glow(LightCoordsUtil.pack(15, 0), block, RtEntityGlow.scale(BlazeRenderer.class)), 1e-5f);
        }
        assertEquals(RtEntityGlow.SOFT, RtEntityGlow.scale(AllayRenderer.class));
    }

    @Test
    void nothingGlowsBeforeAnEntityIsKnown() {
        RtEntityGlow glow = new RtEntityGlow();
        assertEquals(0.0f, glow.of(LightCoordsUtil.FULL_BRIGHT));
        assertEquals(0.0f, glow.ofText(LightCoordsUtil.FULL_BRIGHT));
        glow.blockEntity();
        assertEquals(0.0f, glow.of(LightCoordsUtil.FULL_BRIGHT));
        assertTrue(glow.ofText(LightCoordsUtil.FULL_BRIGHT) > 0.0f);
        assertEquals(0.0f, glow.ofText(LightCoordsUtil.pack(14, 15)));
    }
}
