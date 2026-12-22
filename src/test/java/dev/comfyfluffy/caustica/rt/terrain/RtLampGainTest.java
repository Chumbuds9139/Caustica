package dev.comfyfluffy.caustica.rt.terrain;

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
        float power = RtLightCollector.quadPower(X, Y, Z, UV, UV, null, 0, emission, 0.2f, 0.2f, 0.2f, materials);
        assertEquals(0.2f * emission * RtMaterialRegistry.EMISSIVE_STRENGTH / 4, power, 1.0e-5f);

        for (float gain : new float[]{0.0f, 3.0f}) {
            FloatArrayList verts = new FloatArrayList();
            for (int i = 0; i < 4; i++) {
                verts.add(X[i]);
                verts.add(Y[i]);
                verts.add(Z[i]);
            }
            FloatArrayList prim = new FloatArrayList();
            for (int t = 0; t < 2; t++) {
                prim.addAll(FloatArrayList.of(0, 0, 1, emission, 0.2f, 0.2f, 0.2f, 0, 0, 0, 0, gain));
            }
            FloatArrayList out = new FloatArrayList();
            RtLightCollector.collectBucket(out, verts, prim, new FloatArrayList(new float[12]),
                    new TextureAtlasSprite[2], materials, 0.25f);
            assertEquals(RtLightCollector.FLOATS_PER_LIGHT, out.size());
            float luminance = 0.2126f * out.getFloat(16) + 0.7152f * out.getFloat(17) + 0.0722f * out.getFloat(18);
            assertEquals(power * Math.max(1, gain), luminance * out.getFloat(3) / 4, 1.0e-5f);
            assertEquals(0.0f, prim.getFloat(11), 0.0f);
            assertEquals(0.0f, prim.getFloat(23), 0.0f);
            assertTrue((Float.floatToRawIntBits(prim.getFloat(9)) & 1) != 0, "in the light list");
        }
    }

    private static RtMaterialRegistry.Snapshot uniformGlow() throws Exception {
        RtMaterialDesc desc = new RtMaterialDesc(0, RtMaterialDesc.Source.NEUTRAL, 0, 1, 0, 1, 0,
                RtMaterialDesc.EmissionSource.STATE_UNIFORM, RtMaterialRegistry.EMISSIVE_STRENGTH,
                new RtMaterialDesc.EmissionSummary(1, 1, 1, 1, 1));
        Constructor<?> make = RtMaterialRegistry.Snapshot.class.getDeclaredConstructors()[0];
        make.setAccessible(true);
        return (RtMaterialRegistry.Snapshot) make.newInstance(1L, Map.of(), new int[0], 0, 0, List.of(desc),
                Collections.singletonList(null), List.of());
    }
}
