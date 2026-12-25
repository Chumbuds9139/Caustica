package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.EndFlashState;
import net.minecraft.core.Holder;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/**
 * What vanilla says about the sky of a place (WorldPush.dimensionSky).
 *
 * <p>The Nether's air glows in the colour of vanilla's fog there, which every biome has its own of: a dark red in the
 * wastes, teal in a soul sand valley, grey in the basalt deltas. Volumetric fog adds the haze vanilla hides distant
 * terrain behind. In the End, light flashes up in the sky every half minute, where vanilla says and as strongly.
 *
 * <p>Under the sun the atmosphere gives the sky its colour. Vanilla's biomes nearly all have a blue of their own that is
 * close to it, but the sky over a pale garden is grey, and biomes of other mods can have any colour.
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

    /** The sky over plains (sRGB), and how far, in blocks, the biomes around the camera count. */
    private static final float[] USUAL_SKY = {0x78 / 255f, 0xa7 / 255f, 1f};
    private static final int BIOME_BLEND = 20;
    /**
     * How far a sky's hue has to be from the usual blue before it counts, and from where on it counts fully. The blues
     * of vanilla's biomes are up to 0.05 away, the grey of a pale garden 0.53.
     */
    private static final float OTHER_HUE_FROM = 0.1f;
    private static final float OTHER_HUE_FULL = 0.4f;
    /** Some of the atmosphere always stays, above all the glow around a low sun. */
    private static final float OTHER_HUE_SHARE = 0.9f;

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
        if (sky == DimensionType.Skybox.OVERWORLD) {
            Vector3fc color = skyAround(level, mc.gameRenderer.mainCamera().position());
            return biomeSky(color.x(), color.y(), color.z());
        }
        EndFlashState flash = level.endFlashState();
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

    /**
     * The sky colour of the biomes around the camera, without the time of day and the weather that vanilla mixes into
     * EnvironmentAttributes.SKY_COLOR: the atmosphere does those itself, and at night the hue would be gone.
     */
    private static Vector3fc skyAround(ClientLevel level, Vec3 eye) {
        Vector3fc base = level.dimensionType().attributes()
                .applyModifier(EnvironmentAttributes.SKY_COLOR, EnvironmentAttributes.SKY_COLOR.defaultValue());
        Vector3f sum = new Vector3f();
        float weights = 0f;
        Holder<Biome> last = null;
        Vector3fc color = base;
        double x = eye.x / 4.0;
        double z = eye.z / 4.0;
        double radius = BIOME_BLEND / 4.0;
        for (int qx = (int) Math.ceil(x - radius); qx <= x + radius; qx++) {
            for (int qz = (int) Math.ceil(z - radius); qz <= z + radius; qz++) {
                double near = 1.0 - ((qx - x) * (qx - x) + (qz - z) * (qz - z)) / (radius * radius);
                if (near <= 0.0) {
                    continue;
                }
                Holder<Biome> biome = level.getNoiseBiome(qx, (int) Math.floor(eye.y / 4.0), qz);
                if (biome != last) {
                    last = biome;
                    color = biome.value().getAttributes().applyModifier(EnvironmentAttributes.SKY_COLOR, base);
                }
                float weight = (float) (near * near);
                sum.add(color.x() * weight, color.y() * weight, color.z() * weight);
                weights += weight;
            }
        }
        return sum.div(weights);
    }

    /** xyz = the hue of a sky colour (sRGB) as light of luminance 1, darker for a dark sky; w = how much it counts. */
    static Float4 biomeSky(float red, float green, float blue) {
        float brightest = Math.max(red, Math.max(green, blue));
        if (!(brightest > 0f)) {
            return new Float4(0f, 0f, 0f, OTHER_HUE_SHARE);
        }
        float away = Math.max(Math.abs(red / brightest - USUAL_SKY[0]),
                Math.max(Math.abs(green / brightest - USUAL_SKY[1]), Math.abs(blue / brightest - USUAL_SKY[2])));
        float share = OTHER_HUE_SHARE * smoothstep(OTHER_HUE_FROM, OTHER_HUE_FULL, away);
        if (share == 0f) {
            return NONE;
        }
        float r = RtComposite.srgbToLinear(red);
        float g = RtComposite.srgbToLinear(green);
        float b = RtComposite.srgbToLinear(blue);
        float scale = 1f / Math.max(luminance(r, g, b), luminance(RtComposite.srgbToLinear(USUAL_SKY[0]),
                RtComposite.srgbToLinear(USUAL_SKY[1]), RtComposite.srgbToLinear(USUAL_SKY[2])));
        return new Float4(r * scale, g * scale, b * scale, share);
    }

    private static float luminance(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static float smoothstep(float from, float to, float x) {
        float t = Math.clamp((x - from) / (to - from), 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    /** The air's light and thickness from the biome's fog colour (sRGB) and the fog density setting. */
    static Float4 netherAir(float red, float green, float blue, float fogDensity) {
        float r = RtComposite.srgbToLinear(red);
        float g = RtComposite.srgbToLinear(green) + RED_TO_GREEN * r;
        float b = RtComposite.srgbToLinear(blue) + RED_TO_BLUE * r;
        float light = luminance(r, g, b);
        float glow = light > WASTES_LUMINANCE
                ? GLOW * (float) Math.pow(WASTES_LUMINANCE / light, BRIGHT_FOG_HELD_BACK) : GLOW;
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
