package dev.comfyfluffy.caustica.rt;

/**
 * The colours vanilla multiplies a texture with: of grass and leaves by biome, of redstone by power, of dyed
 * wool and leather. Vanilla multiplies the numbers as they are stored, in sRGB. The shaders multiply light, so
 * the colour has to be converted like the texture it goes with. Taken as it is, a colour comes out pale and too
 * bright: grass had 1.5 times the green it should have and 3.5 times the blue, and powered redstone was orange.
 */
public final class RtTint {
    private RtTint() {
    }

    /** One channel, 0 to 1, in linear light. */
    public static float linear(float channel) {
        return channel >= 1.0f ? 1.0f : channel <= 0.04045f ? channel / 12.92f
                : (float) Math.pow((channel + 0.055f) / 1.055f, 2.4f);
    }

    /**
     * One channel of a colour that also says how bright something is, by its strongest channel: a particle's,
     * or that of a part that glows. The strength is taken as it is, and grey stays the same grey.
     */
    public static float linear(float channel, float strength) {
        return strength > 0.0f ? strength * linear(channel / strength) : 0.0f;
    }
}
