package dev.comfyfluffy.caustica.rt;

import dev.comfyfluffy.caustica.rt.gen.WorldPushData.Float4;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtDimensionSkyTest {
    private static final int WASTES = 0x330808;
    private static final int CRIMSON = 0x330303;
    private static final int WARPED = 0x1a051a;
    private static final int SOUL_SAND = 0x1b4745;
    private static final int BASALT = 0x685f70;

    /** From plains, from the deserts at one end of vanilla's blues and from the frozen peaks at the other. */
    @Test
    void theBlueSkiesOfBiomesAreTheAtmospheres() {
        for (int blue : new int[] {0x78a7ff, 0x6eb1ff, 0x859dff}) {
            assertSame(RtDimensionSky.NONE, biomeSky(blue));
        }
    }

    @Test
    void theSkyOverAPaleGardenIsGrey() {
        Float4 sky = biomeSky(0xb9b9b9);
        assertEquals(0.9f, sky.w(), 1.0e-6f);
        assertEquals(1f, sky.x(), 0.001f, "as bright as the blue sky it replaces");
        assertEquals(sky.x(), sky.y(), 1.0e-6f);
        assertEquals(sky.x(), sky.z(), 1.0e-6f);
    }

    /** Between plains and a pale garden the sky turns grey step by step. */
    @Test
    void aSkyOfAnotherColourComesGradually() {
        float before = 0f;
        for (int i = 0; i <= 20; i++) {
            float t = i / 20f;
            float share = RtDimensionSky.biomeSky((0x78 + t * (0xb9 - 0x78)) / 255f, (0xa7 + t * (0xb9 - 0xa7)) / 255f,
                    (0xff + t * (0xb9 - 0xff)) / 255f).w();
            assertTrue(share >= before && share < before + 0.2f, "step " + i + ": " + before + " to " + share);
            before = share;
        }
        assertEquals(0.9f, before, 1.0e-6f);
    }

    @Test
    void aBlackSkyIsDark() {
        Float4 sky = biomeSky(0);
        assertEquals(0f, sky.x() + sky.y() + sky.z(), 0f);
        assertEquals(0.9f, sky.w(), 1.0e-6f);
        assertTrue(luminance(biomeSky(0x400000)) < 0.1f, "a dark red sky is dark");
    }

    @Test
    void theWastesGlowAsTheyAlwaysDid() {
        Float4 air = air(WASTES, 0f);
        assertEquals(0.286f, air.x(), 0.01f);
        assertEquals(0.0675f, air.y(), 0.004f);
        assertEquals(0.0245f, air.z(), 0.002f);
    }

    @Test
    void everyBiomeGlowsInItsOwnColour() {
        Float4 soul = air(SOUL_SAND, 0f);
        assertTrue(soul.y() > 4f * soul.x() && soul.z() > 4f * soul.x(), "teal: " + soul);
        Float4 warped = air(WARPED, 0f);
        assertTrue(warped.x() > 2f * warped.y() && warped.z() > 2f * warped.y(), "purple: " + warped);
        Float4 basalt = air(BASALT, 0f);
        assertTrue(basalt.z() < 1.4f * basalt.y() && basalt.x() > 0.8f * basalt.y(), "nearly grey: " + basalt);
        Float4 crimson = air(CRIMSON, 0f);
        assertTrue(crimson.x() > 4f * crimson.y() && crimson.x() > 4f * crimson.z(), "red: " + crimson);
    }

    /** Vanilla's fog in the basalt deltas is thirty times as bright as in a warped forest. */
    @Test
    void biomesAreBrighterAndDarkerThanTheWastesWithinBounds() {
        float wastes = luminance(air(WASTES, 0f));
        assertEquals(0.41f, luminance(air(WARPED, 0f)) / wastes, 0.03f);
        assertEquals(0.91f, luminance(air(CRIMSON, 0f)) / wastes, 0.03f);
        assertEquals(1.4f, luminance(air(SOUL_SAND, 0f)) / wastes, 0.1f);
        assertEquals(1.8f, luminance(air(BASALT, 0f)) / wastes, 0.1f);
    }

    @Test
    void aBiomeWithBlackFogIsDark() {
        Float4 air = air(0, 0.1f);
        assertEquals(0f, air.x() + air.y() + air.z(), 0f);
    }

    @Test
    void hazeFollowsTheFogSettings() {
        assertEquals(0f, air(WASTES, 0f).w(), 0f, "fog off");
        assertEquals(0.01f, RtDimensionSky.hazePerBlock(0.1f), 1.0e-6f, "the default density");
        assertTrue(RtDimensionSky.hazePerBlock(1f) < 0.05f, "still sees a cave at full density");
        assertTrue(RtDimensionSky.hazePerBlock(0.02f) < RtDimensionSky.hazePerBlock(0.1f));
    }

    @Test
    void theFlashIsWhereVanillaDrawsIt() {
        // Pitch and yaw as a player has them: yaw 0 looks south (+z), 90 west (-x), and a negative pitch looks up.
        assertDirection(0f, 0f, 1f, RtDimensionSky.endFlash(0f, 0f, 1f, 1f));
        assertDirection(-1f, 0f, 0f, RtDimensionSky.endFlash(0f, 90f, 1f, 1f));
        assertDirection(0f, 0.866f, 0.5f, RtDimensionSky.endFlash(-60f, 0f, 1f, 1f));
    }

    @Test
    void aFlashCanBeSeenWithoutItsLight() {
        Float4 hidden = RtDimensionSky.endFlash(-30f, 10f, 0.4f, 0f);
        assertEquals(0.4f, (float) Math.sqrt(hidden.x() * hidden.x() + hidden.y() * hidden.y() + hidden.z() * hidden.z()),
                1.0e-6f);
        assertEquals(0f, hidden.w(), 0f);
    }

    @Test
    void noFlashMostOfTheTime() {
        assertSame(RtDimensionSky.NONE, RtDimensionSky.endFlash(-30f, 10f, 0f, 0f));
        assertSame(RtDimensionSky.NONE, RtDimensionSky.endFlash(-30f, 10f, Float.NaN, Float.NaN));
    }

    private static Float4 biomeSky(int rgb) {
        return RtDimensionSky.biomeSky((rgb >> 16 & 255) / 255f, (rgb >> 8 & 255) / 255f, (rgb & 255) / 255f);
    }

    private static Float4 air(int fog, float density) {
        return RtDimensionSky.netherAir((fog >> 16 & 255) / 255f, (fog >> 8 & 255) / 255f, (fog & 255) / 255f, density);
    }

    private static float luminance(Float4 c) {
        return 0.2126f * c.x() + 0.7152f * c.y() + 0.0722f * c.z();
    }

    private static void assertDirection(float x, float y, float z, Float4 actual) {
        assertEquals(x, actual.x(), 1.0e-3f);
        assertEquals(y, actual.y(), 1.0e-3f);
        assertEquals(z, actual.z(), 1.0e-3f);
    }
}
