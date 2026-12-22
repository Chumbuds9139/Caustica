package dev.comfyfluffy.caustica.rt.entity;

import net.minecraft.client.particle.AttackSweepParticle;
import net.minecraft.client.particle.DripParticle;
import net.minecraft.client.particle.GustParticle;
import net.minecraft.client.particle.HugeExplosionParticle;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LightLayer;

/**
 * How strongly a particle shines by itself.
 *
 * <p>Vanilla has no emission for particles: a flame, a firework spark or a firefly reports a brighter
 * lightmap coordinate than its surroundings have. Ray tracing lights particles with real light and does not
 * use the lightmap, so without this they are as dark as smoke at night. Only classes that override
 * {@code Particle.getLightCoords} can do that; for those, the block light they claim beyond what is really
 * there counts as their own light.
 */
final class RtParticleGlow {
    /** Block light 15 in the packed lightmap coordinate's low byte (16 smooth steps per level). */
    private static final float FULL_BLOCK_LIGHT = 240.0f;
    /**
     * Sweeps, gusts and explosion clouds are full-bright too, but they are pale smoke rather than fire: at full
     * emission a sword swing would be as bright as a torch.
     */
    private static final float PALE_EFFECT_GLOW = 0.2f;

    private static final ClassValue<Boolean> OVERRIDES_LIGHT = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null && c != Particle.class; c = c.getSuperclass()) {
                try {
                    c.getDeclaredMethod("getLightCoords", float.class);
                    return true;
                } catch (NoSuchMethodException e) {
                    // look further up
                } catch (LinkageError e) {
                    return false; // a mod class that cannot be inspected keeps the plain lit look
                }
            }
            return false;
        }
    };

    private RtParticleGlow() {
    }

    static boolean canGlow(Class<?> particleClass) {
        return OVERRIDES_LIGHT.get(particleClass);
    }

    /** The real block light (0..15) where a particle is, or -1 when the particle never glows. */
    static int ambientBlockLight(Particle particle, ClientLevel level, double x, double y, double z) {
        if (!canGlow(particle.getClass())) {
            return -1;
        }
        return level.getBrightness(LightLayer.BLOCK, BlockPos.containing(x, y, z));
    }

    /** Upper limit of the glow of one kind of particle. */
    static float scale(Particle particle) {
        return particle instanceof AttackSweepParticle || particle instanceof GustParticle
                || particle instanceof HugeExplosionParticle ? PALE_EFFECT_GLOW : 1.0f;
    }

    /** Whether a particle in a block that is itself at light 15 glows: there its claim shows nothing. */
    static boolean glowsInFullLight(Particle particle) {
        return !(particle instanceof DripParticle); // water drips share the class with lava drips
    }

    /**
     * @param packedLight  the lightmap coordinate the particle asked vanilla for
     * @param ambientBlock block light at the particle, 0..15
     * @return 0 (no light of its own) to 1 (full-bright)
     */
    static float glow(int packedLight, int ambientBlock, boolean glowsInFullLight) {
        float claimed = Math.min((packedLight & 0xFF) / FULL_BLOCK_LIGHT, 1.0f);
        float ambient = Math.clamp(ambientBlock / 15.0f, 0.0f, 1.0f);
        if (ambient >= 1.0f) {
            return glowsInFullLight ? claimed : 0.0f;
        }
        return Math.max(0.0f, (claimed - ambient) / (1.0f - ambient));
    }
}
