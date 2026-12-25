package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.EndFlashState;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Vector3fc;

/**
 * The sky of the two dimensions without sun and moon (WorldPush.dimensionSky).
 *
 * <p>The Nether's air glows in the colour of vanilla's fog there, which every biome has its own of: a dark red in the
 * wastes, teal in a soul sand valley, grey in the basalt deltas. Volumetric fog adds the haze vanilla hides distant
 * terrain behind. In the End, light flashes up in the sky every half minute, where vanilla says and as strongly.
 */
final class RtDimensionSky {
    /** For the dimensions with a sky of their own in the shaders, and with nothing to say about it. */
    static final Float4 NONE = new Float4(0f, 0f, 0f, 0f);

    // Vanilla's fog colours are what the eye sees at the end of the view, not light that has to brighten a cave. The
    // wastes keep the glow they have always had here: this much more red than their fog, and some of it as orange, the
    // colour of the lava below.
    private static final float GLOW = 8.6f;
    private static final float RED_TO_GREEN = 0.162f;
    private static final float RED_TO_BLUE = 0.012f;
    /**
     * Luminance of the wastes' fog after that. A biome with darker fog is as much darker here; the bright fog of the
     * basalt deltas and the soul sand valley is held back, or it would drown the light of the lava.
     */
    private static final float WASTES_LUMINANCE = 0.0128f;
    private static final double BRIGHT_FOG_HELD_BACK = 0.75;

    /** The part of the view one block of haze hides at the default fog density of {@link #USUAL_DENSITY}. */
    private static final float USUAL_HAZE = 0.01f;
    private static final float USUAL_DENSITY = 0.1f;

    private RtDimensionSky() {
    }

    static Float4 of(ClientLevel level, float partialTick) {
        if (level == null) {
            return NONE;
        }
        Minecraft mc = Minecraft.getInstance();
        DimensionType.Skybox sky = level.dimensionType().skybox();
        if (sky == DimensionType.Skybox.NONE) {
            Vector3fc fog = mc.gameRenderer.mainCamera().attributeProbe()
                    .getValue(EnvironmentAttributes.FOG_COLOR, partialTick);
            return netherAir(fog.x(), fog.y(), fog.z(), CausticaConfig.Rt.Composite.FOG_ENABLED.value()
                    ? CausticaConfig.Rt.Composite.FOG_DENSITY.value() : 0f);
        }
        EndFlashState flash = sky == DimensionType.Skybox.END ? level.endFlashState() : null;
        if (flash == null) {
            return NONE;
        }
        // Like vanilla: who hides sky flashes still sees where they are, without their light on everything, and in
        // the fog of the dragon fight that is a third as strong.
        float strength = flash.getIntensity(partialTick);
        float light = mc.options.hideLightningFlash().get() ? 0f
                : mc.gui.hud.getBossOverlay().shouldCreateWorldFog() ? strength / 3f : strength;
        return endFlash(flash.getXAngle(), flash.getYAngle(), strength, light);
    }

    /** The air's light and thickness from the biome's fog colour (sRGB) and the fog density setting. */
    static Float4 netherAir(float red, float green, float blue, float fogDensity) {
        float r = RtComposite.srgbToLinear(red);
        float g = RtComposite.srgbToLinear(green) + RED_TO_GREEN * r;
        float b = RtComposite.srgbToLinear(blue) + RED_TO_BLUE * r;
        float luminance = 0.2126f * r + 0.7152f * g + 0.0722f * b;
        float glow = luminance > WASTES_LUMINANCE
                ? GLOW * (float) Math.pow(WASTES_LUMINANCE / luminance, BRIGHT_FOG_HELD_BACK) : GLOW;
        return new Float4(r * glow, g * glow, b * glow, hazePerBlock(fogDensity));
    }

    /** The slider spans a hundredfold; the haze goes with its root, so that full density is not a wall. */
    static float hazePerBlock(float fogDensity) {
        return fogDensity > 0f ? USUAL_HAZE * (float) Math.sqrt(fogDensity / USUAL_DENSITY) : 0f;
    }

    /** Vanilla turns its flash like a view: {@code xAngle} is the pitch (up is negative), {@code yAngle} the yaw. */
    static Float4 endFlash(float xAngle, float yAngle, float strength, float light) {
        if (!(strength > 0f)) {
            return NONE;
        }
        double pitch = Math.toRadians(xAngle);
        double yaw = Math.toRadians(yAngle);
        return new Float4((float) (-Math.sin(yaw) * Math.cos(pitch)) * strength, (float) -Math.sin(pitch) * strength,
                (float) (Math.cos(yaw) * Math.cos(pitch)) * strength, light);
    }
}
