package dev.comfyfluffy.caustica.rt;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class RtTintTest {
    @Test
    void followsTheSrgbCurve() {
        assertEquals(0.0f, RtTint.linear(0.0f), 0.0f);
        assertEquals(1.0f, RtTint.linear(1.0f), 0.0f);
        assertEquals(0.2140f, RtTint.linear(0.5f), 1.0e-4f);
        assertEquals(0.0031308f, RtTint.linear(0.04045f), 1.0e-6f);
    }

    /** A texture times a colour is what vanilla shows, to within a few steps of 255. */
    @Test
    void theProductIsVanillas() {
        float[] plainsGrass = {0x91 / 255f, 0xBD / 255f, 0x59 / 255f};
        for (int texel = 90; texel <= 190; texel += 20) {
            for (float tint : plainsGrass) {
                float drawn = texel / 255f * tint;
                float traced = RtTint.linear(texel / 255f) * RtTint.linear(tint);
                assertEquals(255 * drawn, 255 * stored(traced), 6.0f, "texel " + texel + " times " + tint);
            }
        }
    }

    @Test
    void strengthIsKept() {
        assertEquals(0.6f, RtTint.linear(0.6f, 0.6f), 0.0f);
        assertEquals(0.6f * 0.2140f, RtTint.linear(0.3f, 0.6f), 1.0e-4f);
        assertEquals(0.0f, RtTint.linear(0.0f, 0.0f), 0.0f);
    }

    private static float stored(float light) {
        return light <= 0.0031308f ? 12.92f * light : 1.055f * (float) Math.pow(light, 1 / 2.4) - 0.055f;
    }
}
