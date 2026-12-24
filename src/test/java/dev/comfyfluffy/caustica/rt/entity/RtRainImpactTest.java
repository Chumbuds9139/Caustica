package dev.comfyfluffy.caustica.rt.entity;

import net.minecraft.client.particle.BreakingItemParticle;
import net.minecraft.client.particle.SplashParticle;
import net.minecraft.client.particle.TerrainParticle;
import net.minecraft.client.particle.WaterDropParticle;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtRainImpactTest {
    @Test
    void onlyDropsOfRainAreDrawnAsDrops() {
        assertTrue(RtEntities.namesRainImpact(WaterDropParticle.class.getSimpleName()));
        assertTrue(RtEntities.namesRainImpact(SplashParticle.class.getSimpleName()));
        assertFalse(RtEntities.namesRainImpact(TerrainParticle.class.getSimpleName()), "bits of a broken block");
        assertFalse(RtEntities.namesRainImpact(BreakingItemParticle.class.getSimpleName()));
        assertFalse(RtEntities.namesRainImpact("RainbowParticle"));
    }
}
