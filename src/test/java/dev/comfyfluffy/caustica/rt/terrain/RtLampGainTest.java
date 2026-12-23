package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.material.RtEmissionGrid;
import dev.comfyfluffy.caustica.rt.material.RtMaterialDesc;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtLampGainTest {
    private static final float[] X = {0, 1, 1, 0}, Y = {0, 0, 1, 1}, Z = new float[4], UV = new float[4];

    @Test
    void weakLampsReachTheirLevelAndStrongOnesStay() {
        assertEquals(RtLightCollector.LAMP_POWER * 14 / 15, 0.05f * RtLightCollector.lampGain(0.05f, 14), 1.0e-6f);
        assertEquals(1.0f, RtLightCollector.lampGain(4.7f, 15), 0.0f);
        assertEquals(1.0f, RtLightCollector.lampGain(0.0f, 15), 0.0f);
        assertEquals(1.0f, RtLightCollector.lampGain(0.05f, 0), 0.0f);
        assertEquals(RtLightCollector.LAMP_MAX_GAIN, RtLightCollector.lampGain(1.0e-9f, 7), 0.0f);
    }

    /** The light the list holds is what the gain was measured from, times the gain, and the lane is left clean. */
    @Test
    void gainScalesTheListedLight() throws Exception {
        RtMaterialRegistry.Snapshot materials = uniformGlow();
        float emission = 7 / 15.0f;
        float power = RtLightCollector.quadPower(X, Y, Z, UV, UV, null, 0, emission, 0.2f, 0.2f, 0.2f, materials, new float[4]);
        assertEquals(0.2f * emission * RtMaterialRegistry.EMISSIVE_STRENGTH / 4, power, 1.0e-5f);

        for (float gain : new float[]{0.0f, 3.0f}) {
            FloatArrayList prim = prims(emission, gain);
            FloatArrayList out = collect(prim, materials);
            assertEquals(RtLightCollector.FLOATS_PER_LIGHT, out.size());
            assertEquals(power * Math.max(1, gain), power(out), 1.0e-5f);
            assertEquals(0.0f, prim.getFloat(11), 0.0f);
            assertEquals(0.0f, prim.getFloat(23), 0.0f);
            assertTrue(listed(prim), "in the light list");
        }
    }

    /** A torch: its flame in the texture's third and fourth row, a trace of glow further down the stick. */
    @Test
    void theLampIsWhereTheTextureGlows() throws Exception {
        float[] rows = new float[16];
        rows[2] = rows[3] = 1.0f;
        rows[9] = 0.02f;
        RtMaterialRegistry.Snapshot materials = glow(RtMaterialDesc.EmissionSource.HEURISTIC_MASK, grid(rows));
        FloatArrayList out = collect(prims(1.0f, 0.0f), materials);
        assertEquals(3.0f / 16, out.getFloat(1), 0.02f, "height of its middle");
        assertTrue(out.getFloat(3) < 4.0f / 16, "area " + out.getFloat(3));
        assertTrue(out.getFloat(3) >= 1.9f / 16, "area " + out.getFloat(3));
        assertEquals(RtLightCollector.quadPower(X, Y, Z, UV, UV, null, 0, 1.0f, 0.2f, 0.2f, 0.2f, materials, new float[4]), power(out),
                1.0e-5f);

        java.util.Arrays.fill(rows, 0.5f);
        rows[7] = 1.0f;
        out = collect(prims(1.0f, 0.0f), glow(RtMaterialDesc.EmissionSource.HEURISTIC_MASK, grid(rows)));
        assertEquals(1.0f, out.getFloat(3), 1.0e-5f, "an even glow keeps the whole face");
    }

    /** The glow around a redstone torch is there to be seen: no lamp, and no bounce ray brings its light either. */
    @Test
    void aGlowToLookAtIsNoLamp() throws Exception {
        FloatArrayList prim = prims(1.0f, RtLightCollector.GAIN_SEEN_ONLY);
        assertEquals(0, collect(prim, uniformGlow()).size());
        assertTrue(listed(prim));
        assertEquals(0.0f, prim.getFloat(11), 0.0f);
    }

    private static FloatArrayList prims(float emission, float gain) {
        FloatArrayList prim = new FloatArrayList();
        for (int t = 0; t < 2; t++) {
            prim.addAll(FloatArrayList.of(0, 0, 1, emission, 0.2f, 0.2f, 0.2f, 0, 0, 0, 0, gain));
        }
        return prim;
    }

    private static FloatArrayList collect(FloatArrayList prim, RtMaterialRegistry.Snapshot materials) {
        FloatArrayList verts = new FloatArrayList();
        for (int i = 0; i < 4; i++) {
            verts.add(X[i]);
            verts.add(Y[i]);
            verts.add(Z[i]);
        }
        FloatArrayList out = new FloatArrayList();
        RtLightCollector.collectBucket(out, verts, prim, new FloatArrayList(new float[12]),
                new TextureAtlasSprite[2], materials, 0.25f);
        return out;
    }

    private static float power(FloatArrayList out) {
        float luminance = 0.2126f * out.getFloat(16) + 0.7152f * out.getFloat(17) + 0.0722f * out.getFloat(18);
        return luminance * out.getFloat(3) / 4;
    }

    private static boolean listed(FloatArrayList prim) {
        return (Float.floatToRawIntBits(prim.getFloat(9)) & Float.floatToRawIntBits(prim.getFloat(21)) & 1) != 0;
    }

    /** A white glow that is even along each row of the texture. */
    private static RtEmissionGrid grid(float[] rows) throws Exception {
        float[] cells = new float[16 * 16 * 4];
        for (int i = 0; i < cells.length; i++) {
            cells[i] = rows[i / 64];
        }
        Constructor<RtEmissionGrid> make = RtEmissionGrid.class.getDeclaredConstructor(float[].class);
        make.setAccessible(true);
        return make.newInstance((Object) cells);
    }

    private static RtMaterialRegistry.Snapshot uniformGlow() throws Exception {
        return glow(RtMaterialDesc.EmissionSource.STATE_UNIFORM, null);
    }

    private static RtMaterialRegistry.Snapshot glow(RtMaterialDesc.EmissionSource source, RtEmissionGrid grid)
            throws Exception {
        RtMaterialDesc desc = new RtMaterialDesc(0, RtMaterialDesc.Source.NEUTRAL, 0, 1, 0, 1, 0,
                source, RtMaterialRegistry.EMISSIVE_STRENGTH, new RtMaterialDesc.EmissionSummary(1, 1, 1, 1, 1));
        Constructor<?> make = RtMaterialRegistry.Snapshot.class.getDeclaredConstructors()[0];
        make.setAccessible(true);
        return (RtMaterialRegistry.Snapshot) make.newInstance(1L, Map.of(), new int[0], 0, 0, List.of(desc),
                Collections.singletonList(grid), List.of());
    }
}
