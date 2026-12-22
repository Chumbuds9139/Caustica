package dev.comfyfluffy.caustica.rt.material;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtEmissionHeuristicTest {
    @Test
    void raisesBrightnessToContrastPowerAboveDarkFloor() {
        float[] rgba = repeated(4, 0.09f, 0.09f, 0.09f, 1.0f);
        set(rgba, 1, 0.20f, 0.20f, 0.20f, 1.0f);
        set(rgba, 2, 0.50f, 0.50f, 0.50f, 1.0f);
        set(rgba, 3, 0.50f, 0.50f, 0.50f, 0.5f);
        RtEmissionHeuristic.Result result = RtEmissionHeuristic.compile(rgba);
        assertEquals(0.0f, result.mask()[0], 1.0e-6f);
        assertEquals(0.20f * 0.20f * 0.20f, result.mask()[1], 1.0e-6f);
        assertEquals(0.125f, result.mask()[2], 1.0e-6f);
        assertEquals(0.0625f, result.mask()[3], 1.0e-6f);
        assertTrue(result.summary().emissive());
        assertEquals(0.75f, result.summary().coverage(), 1.0e-6f);
    }

    @Test
    void keepsUniformLuminousMaterialsEmissive() {
        RtEmissionHeuristic.Result result = RtEmissionHeuristic.compile(
                repeated(16, 0.35f, 0.30f, 0.22f, 1.0f));
        float luminance = 0.2126f * 0.35f + 0.7152f * 0.30f + 0.0722f * 0.22f;
        float brightness = 0.5f * (luminance + 0.35f);
        assertEquals(brightness * brightness * brightness, result.mask()[0], 1.0e-6f);
        assertEquals(1.0f, result.summary().coverage(), 1.0e-6f);
        assertEquals(brightness * brightness * brightness * luminance,
                result.summary().integratedLuminance(), 1.0e-6f);
    }

    /** Redstone ore glows at its redstone, whose luminance is that of the stone around it. */
    @Test
    void pureColoursGlow() {
        float[] rgba = repeated(2, 0.21f, 0.21f, 0.21f, 1.0f);
        set(rgba, 1, 0.98f, 0.0f, 0.0f, 1.0f);
        float[] mask = RtEmissionHeuristic.compile(rgba).mask();
        assertTrue(mask[1] > 0.2f, "red " + mask[1]);
        assertTrue(mask[0] < 0.01f, "stone " + mask[0]);
    }

    /** What an animated sprite gives is the mean of what its frames give, not what their mean picture would. */
    @Test
    void averagesTheGlowOfTheFrames() {
        RtEmissionHeuristic.Result lit = RtEmissionHeuristic.compile(repeated(2, 1.0f, 1.0f, 1.0f, 1.0f));
        RtEmissionHeuristic.Result dark = RtEmissionHeuristic.compile(repeated(2, 0.0f, 0.0f, 0.0f, 1.0f));
        RtEmissionHeuristic.Result mean = mean(lit, dark);
        assertEquals(0.5f, mean.mask()[0], 1.0e-6f);
        assertEquals(0.5f, mean.summary().integratedLuminance(), 1.0e-6f);
        assertEquals(0.5f, mean.summary().coverage(), 1.0e-6f);
        assertEquals(RtMaterialDesc.EmissionSummary.NONE, mean(dark, dark).summary());
        assertEquals(lit.summary(), mean(lit).summary());
    }

    private static RtEmissionHeuristic.Result mean(RtEmissionHeuristic.Result... frames) {
        RtEmissionHeuristic.Mean mean = new RtEmissionHeuristic.Mean(frames.length, frames[0].mask().length);
        for (RtEmissionHeuristic.Result frame : frames) mean.add(frame);
        return mean.result();
    }

    @Test
    void rejectsUniformlyDarkInputsAndRespectsAlpha() {
        RtEmissionHeuristic.Result dark = RtEmissionHeuristic.compile(
                repeated(4, 0.01f, 0.01f, 0.01f, 1.0f));
        assertEquals(RtMaterialDesc.EmissionSummary.NONE, dark.summary());

        float[] transparent = repeated(4, 0.5f, 0.4f, 0.3f, 0.0f);
        RtEmissionHeuristic.Result alpha = RtEmissionHeuristic.compile(transparent);
        assertEquals(RtMaterialDesc.EmissionSummary.NONE, alpha.summary());
    }

    /** A dark lamp glows where it is brightest; the dark parts of a lamp with a bright spot do not gain. */
    @Test
    void judgesDarkLampsAgainstTheirOwnBrightestTexel() {
        float[] rgba = repeated(2, 0.01f, 0.01f, 0.01f, 1.0f);
        set(rgba, 1, 0.1f, 0.1f, 0.1f, 1.0f);
        float[] mask = RtEmissionHeuristic.compile(rgba, RtEmissionHeuristic.reference(0.1f)).mask();
        assertEquals(0.0f, mask[0], 0.0f);
        assertEquals(0.125f, mask[1], 1.0e-5f);
        assertEquals(1.0f, RtEmissionHeuristic.reference(0.9f), 0.0f);
        assertEquals(1.0f, RtEmissionHeuristic.reference(0.5f), 0.0f);
        assertEquals(1.0f, RtEmissionHeuristic.reference(0.008f), 0.0f); // black
    }

    private static float[] repeated(int count, float r, float g, float b, float a) {
        float[] result = new float[count * 4];
        for (int i = 0; i < count; i++) set(result, i, r, g, b, a);
        return result;
    }

    private static void set(float[] values, int pixel, float r, float g, float b, float a) {
        int i = pixel * 4;
        values[i] = r;
        values[i + 1] = g;
        values[i + 2] = b;
        values[i + 3] = a;
    }
}
