package dev.comfyfluffy.caustica.rt.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.minecraft.client.particle.FireflyParticle;
import net.minecraft.client.particle.FlameParticle;
import net.minecraft.client.particle.LavaParticle;
import net.minecraft.client.particle.SimpleAnimatedParticle;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.particle.TerrainParticle;
import org.junit.jupiter.api.Test;

class RtParticleGlowTest {
    private static final int FULL_BRIGHT = 0xF000F0;

    @Test
    void onlyClassesWithTheirOwnLightGlow() {
        assertTrue(RtParticleGlow.canGlow(FlameParticle.class));
        assertTrue(RtParticleGlow.canGlow(LavaParticle.class));
        assertTrue(RtParticleGlow.canGlow(FireflyParticle.class));
        assertTrue(RtParticleGlow.canGlow(SimpleAnimatedParticle.class), "firework sparks and end rods");
        assertFalse(RtParticleGlow.canGlow(TerrainParticle.class));
        assertFalse(RtParticleGlow.canGlow(SingleQuadParticle.class));
    }

    @Test
    void glowIsWhatTheParticleClaimsBeyondTheRealLight() {
        assertEquals(1.0f, RtParticleGlow.glow(FULL_BRIGHT, 0, true));
        assertEquals(1.0f, RtParticleGlow.glow(FULL_BRIGHT, 14, true), 1.0e-5f);
        assertEquals(0.5f, RtParticleGlow.glow(120, 0, true), 1.0e-5f);
        assertEquals(0.0f, RtParticleGlow.glow(7 << 4, 7, true), 1.0e-5f);
        assertEquals(0.0f, RtParticleGlow.glow(0, 9, true), "a firefly between two flashes");
    }

    @Test
    void sunlightAloneIsNotGlow() {
        assertEquals(0.0f, RtParticleGlow.glow(15 << 20, 0, true));
    }

    @Test
    void waterDripsStayDarkInsideALightBlock() {
        assertEquals(1.0f, RtParticleGlow.glow(FULL_BRIGHT, 15, true));
        assertEquals(0.0f, RtParticleGlow.glow(FULL_BRIGHT, 15, false));
    }
}
