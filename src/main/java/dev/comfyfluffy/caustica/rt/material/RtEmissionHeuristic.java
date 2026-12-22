package dev.comfyfluffy.caustica.rt.material;

/** Pure CPU compiler for state-gated, albedo-derived emission masks. */
final class RtEmissionHeuristic {
    private static final float DARK_FLOOR = 0.1f;
    private static final float CONTRAST_POWER = 3.0f;
    /** A lamp whose brightest texel is below this is judged against its own brightest texel instead of white. */
    private static final float DARK_LAMP_PEAK = 0.5f;
    /** Below this a texture is black rather than dark: nothing in it is meant to glow. */
    private static final float BLACK_PEAK = 0.02f;

    private RtEmissionHeuristic() {
    }

    record Result(float[] mask, RtMaterialDesc.EmissionSummary summary) {
    }

    /**
     * The RGB input is linear and alpha is coverage. Eligibility is deliberately external: callers must
     * only invoke this for a sprite associated with an emitting state or an explicit material override.
     */
    static Result compile(float[] linearRgba) {
        return compile(linearRgba, 1.0f);
    }

    /**
     * {@link #brightness} that counts as full in a block whose brightest texel is {@code peak}. Crying obsidian and
     * purple candles gave no light at all when judged against white.
     * The peak is the whole block state's, so the dark stone around a furnace's fire does not start to glow.
     */
    static float reference(float peak) {
        return peak >= BLACK_PEAK && peak < DARK_LAMP_PEAK ? peak / DARK_LAMP_PEAK : 1.0f;
    }

    static float peak(float peak, float r, float g, float b, float alpha) {
        return alpha > 0.1f ? Math.max(peak, brightness(r, g, b)) : peak;
    }

    /**
     * How bright a texel looks as a light: halfway between its luminance, which takes the pure red of a redstone
     * torch for dark (0.21), and its strongest channel, which takes the brown of a torch's stick for bright. By
     * luminance alone redstone ore glowed at its stone as much as at its redstone, the cracks of magma hardly, and
     * the top of a charged respawn anchor not at all. The closest-hit has a copy for animated sprites.
     */
    static float brightness(float r, float g, float b) {
        return 0.5f * (luminance(r, g, b) + Math.max(r, Math.max(g, b)));
    }

    static Result compile(float[] linearRgba, float reference) {
        if (linearRgba.length == 0 || (linearRgba.length & 3) != 0) {
            throw new IllegalArgumentException("Emission input must contain interleaved RGBA texels");
        }
        int pixels = linearRgba.length / 4;
        float[] mask = new float[pixels];
        for (int pixel = 0; pixel < pixels; pixel++) {
            int i = pixel * 4;
            float value = clamp01(brightness(linearRgba[i], linearRgba[i + 1], linearRgba[i + 2]) / reference);
            if (value >= DARK_FLOOR) {
                float strength = (float) Math.pow(value, CONTRAST_POWER);
                mask[pixel] = clamp01(strength * linearRgba[i + 3]);
            }
        }
        return new Result(mask, summarize(linearRgba, mask));
    }

    /** What an animated sprite gives over time, from what each of its frames gives. */
    static final class Mean {
        private final float share;
        private final float[] mask;
        private float r, g, b, energy, coverage;

        Mean(int frames, int pixels) {
            share = 1.0f / frames;
            mask = new float[pixels];
        }

        void add(Result frame) {
            for (int pixel = 0; pixel < mask.length; pixel++) {
                mask[pixel] += frame.mask[pixel] * share;
            }
            r += frame.summary.averageR() * share;
            g += frame.summary.averageG() * share;
            b += frame.summary.averageB() * share;
            energy += frame.summary.integratedLuminance() * share;
            coverage += frame.summary.coverage() * share;
        }

        Result result() {
            return new Result(mask, energy > 0.0f ? new RtMaterialDesc.EmissionSummary(r, g, b, energy, coverage)
                    : RtMaterialDesc.EmissionSummary.NONE);
        }
    }

    static RtMaterialDesc.EmissionSummary summarize(float[] linearRgba, float[] mask) {
        int pixels = mask.length;
        if (linearRgba.length != pixels * 4) throw new IllegalArgumentException("Emission mask size mismatch");
        double r = 0.0, g = 0.0, b = 0.0, energy = 0.0;
        int covered = 0;
        for (int pixel = 0; pixel < pixels; pixel++) {
            int i = pixel * 4;
            float weight = clamp01(mask[pixel]);
            float er = linearRgba[i] * weight;
            float eg = linearRgba[i + 1] * weight;
            float eb = linearRgba[i + 2] * weight;
            r += er;
            g += eg;
            b += eb;
            energy += luminance(er, eg, eb);
            if (weight > 1.0f / 255.0f) covered++;
        }
        if (energy <= 0.0) return RtMaterialDesc.EmissionSummary.NONE;
        float inv = 1.0f / pixels;
        // integratedLuminance is the integral over the unit texture domain, not a resolution-dependent sum.
        return new RtMaterialDesc.EmissionSummary((float) r * inv, (float) g * inv, (float) b * inv,
                (float) energy * inv, covered * inv);
    }

    private static float luminance(float r, float g, float b) {
        return 0.2126f * r + 0.7152f * g + 0.0722f * b;
    }

    private static float clamp01(float value) {
        return Math.max(0.0f, Math.min(1.0f, value));
    }
}
