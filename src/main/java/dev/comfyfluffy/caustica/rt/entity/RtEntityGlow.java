package dev.comfyfluffy.caustica.rt.entity;

import net.minecraft.client.renderer.entity.BlazeRenderer;
import net.minecraft.client.renderer.entity.DisplayRenderer;
import net.minecraft.client.renderer.entity.DragonFireballRenderer;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.ExperienceOrbRenderer;
import net.minecraft.client.renderer.entity.MagmaCubeRenderer;
import net.minecraft.client.renderer.entity.ThrownItemRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;

/**
 * How strongly the parts of the entity being captured shine by themselves.
 *
 * <p>As with particles ({@link RtParticleGlow}), vanilla has no emission: a blaze, an allay or a glow squid
 * reports a brighter block light than there is around it. What a submission claims beyond the light that is
 * really there becomes its own emission. An ordinary mob claims exactly the light it stands in and gets none;
 * a burning one claims full light too, but its flames already shine and its body should be lit by them.
 */
final class RtEntityGlow {
    /** Fire and experience shine clearly, soft-glowing bodies stay readable without lighting up a room. */
    static final float FIERY = 0.6f;
    static final float SOFT = 0.3f;
    private static final float TEXT = 0.4f;

    private static final int OFF = -1;

    private static final ClassValue<Boolean> OVERRIDES_LIGHT = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                for (Class<?> c = type; c != null && c != EntityRenderer.class; c = c.getSuperclass()) {
                    for (var method : c.getDeclaredMethods()) {
                        if (method.getName().equals("getBlockLightLevel")) {
                            return true;
                        }
                    }
                }
            } catch (LinkageError e) {
                return false; // a mod renderer that cannot be inspected keeps the plain lit look
            }
            return false;
        }
    };

    private int ambientBlock = OFF;
    private boolean text;
    private float scale;

    void clear() {
        ambientBlock = OFF;
        text = false;
    }

    /** Block entities take their light from the world; only glow ink asks for more. */
    void blockEntity() {
        clear();
        text = true;
    }

    void entity(Entity entity, EntityRenderer<?, ?> renderer, int lightCoords, Level level, float partial) {
        clear();
        if (renderer instanceof DisplayRenderer) {
            return; // a brightness override mostly repairs a display that sits inside a block, not a lamp
        }
        text = true;
        scale = scale(renderer.getClass());
        ambientBlock = overridesLight(renderer.getClass())
                ? level.getBrightness(LightLayer.BLOCK, BlockPos.containing(entity.getLightProbePosition(partial)))
                : LightCoordsUtil.block(lightCoords);
    }

    /** Emission of a submission drawn with these lightmap coordinates. */
    float of(int lightCoords) {
        return ambientBlock == OFF ? 0.0f : glow(lightCoords, ambientBlock, scale);
    }

    /** Emission of text: glow ink is drawn at full light, plain ink at the light of its place. */
    float ofText(int lightCoords) {
        return text && lightCoords == LightCoordsUtil.FULL_BRIGHT ? TEXT : 0.0f;
    }

    static float glow(int lightCoords, int ambientBlock, float scale) {
        return RtParticleGlow.glow(lightCoords, ambientBlock, false) * scale;
    }

    static boolean overridesLight(Class<?> renderer) {
        return OVERRIDES_LIGHT.get(renderer);
    }

    static float scale(Class<?> renderer) {
        return BlazeRenderer.class.isAssignableFrom(renderer) || MagmaCubeRenderer.class.isAssignableFrom(renderer)
                || ExperienceOrbRenderer.class.isAssignableFrom(renderer)
                || ThrownItemRenderer.class.isAssignableFrom(renderer)
                || DragonFireballRenderer.class.isAssignableFrom(renderer) ? FIERY : SOFT;
    }
}
