package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.compat.DhQuadLayout;
import dev.comfyfluffy.caustica.compat.DhVertexWriter;
import dev.comfyfluffy.caustica.compat.DistantHorizonsCompat;
import dev.comfyfluffy.caustica.compat.LodLooks;
import dev.comfyfluffy.caustica.compat.VoxyLodMesher;
import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.comfyfluffy.caustica.compat.DhVertexWriter.NORTH;
import static dev.comfyfluffy.caustica.compat.DhVertexWriter.SOUTH;
import static dev.comfyfluffy.caustica.compat.DhVertexWriter.UP;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtDistantHorizonsTerrainTest {
    @Test
    void recognizesDistantHorizonsEmissiveMaterialIndices() {
        assertTrue(RtDistantHorizonsTerrain.isDhEmissiveMaterial(6), "lava must emit");
        assertTrue(RtDistantHorizonsTerrain.isDhEmissiveMaterial(15), "illuminated material must emit");
        assertFalse(RtDistantHorizonsTerrain.isDhEmissiveMaterial(12), "water is handled separately");
        assertFalse(RtDistantHorizonsTerrain.isDhEmissiveMaterial(0), "unknown remains ordinary terrain");
    }

    @Test
    void splitsBakedGlassCoverageAcrossEntryAndExitInterfaces() {
        for (float coverage : new float[]{0.06f, 0.24f, 0.50f, 0.72f}) {
            float interfaceAlpha = RtDistantHorizonsTerrain.dhGlassInterfaceAlpha(coverage);
            float recomposed = 1.0f - (1.0f - interfaceAlpha) * (1.0f - interfaceAlpha);
            assertEquals(coverage, recomposed, 1.0e-6f);
        }
        assertEquals(RtDistantHorizonsTerrain.dhGlassInterfaceAlpha(0.24f),
                RtDistantHorizonsTerrain.dhGlassInterfaceAlpha(1.0f), 1.0e-6f,
                "opaque alpha in DH's transparent VBO must use the clear-glass fallback");
    }

    private static final int STONE = 2;
    private static final int DIRT = 5;
    private static final int LAVA = 6;
    private static final int WATER = 12;
    /** Top face of a bottom slab, in DH's 1/256-block model corners. */
    private static final int[] SLAB_TOP = {0, 128, 0, 0, 128, 256, 256, 128, 256, 256, 128, 0};
    /** Redstone dust: one quad a quarter pixel above the floor, which DH marks as flat near a side. */
    private static final int[] REDSTONE_DUST = {0, 4, 0, 0, 4, 256, 256, 4, 256, 256, 4, 0};

    /** Capture as {@code DistantHorizonsCompat} does, then decode with the mesh 4 / 8 blocks off the proxy origin. */
    private static RtDistantHorizonsTerrain.DecodedPass decode(DhVertexWriter writer, int vertexBytes,
                                                               boolean transparentPass) {
        byte[] quads = DhQuadLayout.normalize(List.of(writer.buffer()), vertexBytes);
        var mesh = new DistantHorizonsCompat.LodMesh(1L, 1L, 100, -64, 200, 64, 1,
                transparentPass ? new byte[0] : quads, transparentPass ? quads : new byte[0]);
        return RtDistantHorizonsTerrain.decodePassForTest(mesh, quads, transparentPass, 96, 192);
    }

    private static float emission(RtDistantHorizonsTerrain.DecodedPass pass, int quad) {
        return pass.prims()[quad * 24 + 10];
    }

    @Test
    void dh16QuadsDecodeAtTheirIntegerPositions() {
        var pass = decode(new DhVertexWriter(1, false, false)
                .boxQuad(UP, 0, 70, 0, 4, 4, 0xFF808080, STONE, 15, 0, 0, 0, false), 16, false);
        assertEquals(1, pass.solid());
        float[] expected = {4, 6, 8, 4, 6, 12, 8, 6, 12, 8, 6, 8};
        for (int i = 0; i < expected.length; i++) assertEquals(expected[i], pass.positions()[i]);
        assertEquals(1.0f, pass.prims()[1], "an upward face");
    }

    @Test
    void offsetFormatPlacesBlockShapesAndFluidSurfacesBetweenBlocks() {
        var slab = decode(new DhVertexWriter(1, true, false)
                .modelQuad(10, 70, 12, SLAB_TOP, 0, 0, 0, UP, 0xFF808080, STONE, 15, 0, 5, false, (short) 0), 24,
                false);
        assertEquals(1, slab.solid());
        for (int v = 0; v < 4; v++) assertEquals(-64 + 70.5f, slab.positions()[v * 3 + 1]);
        assertEquals(14.0f, slab.positions()[0]);
        assertEquals(21.0f, slab.positions()[5]);

        var water = decode(new DhVertexWriter(1, true, true)
                .boxQuad(UP, 20, 62, 20, 1, 1, 0xB03F76E4, WATER, 15, 0, 0, 0x2222, false), 24, true);
        assertEquals(1, water.water());
        for (int v = 0; v < 4; v++) assertEquals(-64 + 62 - 2.0f / 16.0f, water.positions()[v * 3 + 1]);
    }

    @Test
    void flatDecalsStayOutButSolidModelsGoIn() {
        var pass = decode(new DhVertexWriter(2, true, false)
                .modelQuad(4, 64, 4, REDSTONE_DUST, 0, 0, 0, UP, 0xFF902020, STONE, 15, 0, 9, true, (short) 0x7F80)
                .modelQuad(10, 70, 12, SLAB_TOP, 0, 0, 0, UP, 0xFF808080, STONE, 15, 0, 5, false, (short) 0), 24,
                false);
        assertEquals(1, pass.solid(), "without DH's textures the dust would cover its floor as a solid sheet");
        assertEquals(-64 + 70.5f, pass.positions()[1]);
    }

    @Test
    void grassTopOverlayDecodesAsOneQuad() {
        var pass = decode(new DhVertexWriter(2, true, false)
                .boxQuad(SOUTH, 5, 70, 9, 1, 1, 0xFF806040, DIRT, 15, 0, 11, 0, true)
                .boxQuad(SOUTH, 5, 70, 9, 1, 1, 0xFF40A020, DIRT, 15, 0, 12, 0, true), 24, false);
        assertEquals(1, pass.solid(), "coincident opaque quads would flicker between each other in one BLAS");
    }

    @Test
    void zeroThicknessPlanesStayOutOfOpaqueLods() {
        int[] front = {0, 0, 64, 0, 256, 64, 256, 256, 64, 256, 0, 64};
        int[] back = {256, 256, 64, 0, 256, 64, 0, 0, 64, 256, 0, 64};
        DhVertexWriter writer = new DhVertexWriter(3, true, false)
                .modelQuad(3, 64, 3, front, 0, 0, 0, NORTH, 0xFF2E7D32, DIRT, 15, 0, 7, false, (short) 0)
                .modelQuad(3, 64, 3, back, 0, 0, 0, SOUTH, 0xFF2E7D32, DIRT, 15, 0, 7, false, (short) 0)
                .modelQuad(10, 70, 12, SLAB_TOP, 0, 0, 0, UP, 0xFF808080, STONE, 15, 0, 5, false, (short) 0);
        assertEquals(1, decode(writer, 24, false).solid(), "seagrass would stand in its cell as an opaque wall");
        assertEquals(3, decode(writer, 24, true).glass(), "a translucent plane keeps both faces");
    }

    @Test
    void emitterBrightnessFollowsTheStoredBlockLight() {
        var pass = decode(new DhVertexWriter(2, true, false)
                .boxQuad(UP, 2, 12, 2, 2, 2, 0xFFCF5A0A, LAVA, 0, 15, 0, 0, false)
                .boxQuad(UP, 6, 12, 6, 2, 2, 0xFFCF5A0A, LAVA, 15, 0, 0, 0, false), 24, false);
        assertEquals(2, pass.emissive());
        assertEquals(1.30f * (0.85f + 0.45f), emission(pass, 0), 1.0e-6f, "underground lava, block light 15");
        assertEquals(1.30f * 0.85f, emission(pass, 1), 1.0e-6f, "no block light beside the face");
    }

    /** A grass block with a tint on its top, and water beside it: what Voxy's blocks become. */
    @Test
    void facesWithALookGetTheRecordOfTheTerrainNearby() {
        byte[] kind = {VoxyLodMesher.KIND_AIR, VoxyLodMesher.KIND_OPAQUE, VoxyLodMesher.KIND_TRANSLUCENT};
        byte[] material = {0, VoxyLodMesher.MATERIAL_STONE, VoxyLodMesher.MATERIAL_WATER};
        int[] look = new int[18];
        int[] tint = new int[18];
        java.util.Arrays.fill(look, 6, 12, 1);
        java.util.Arrays.fill(look, 12, 18, 2);
        java.util.Arrays.fill(tint, 12, 18, 2);
        tint[6 + VoxyLodMesher.UP] = 1;
        var palette = new VoxyLodMesher.Palette(kind, material, new int[3], look, tint, new int[3], new int[3],
                new int[][]{null, {0x808080}, {0x3F76E4}}, new boolean[]{true});
        long[] data = new long[VoxyLodMesher.VOLUME];
        java.util.Arrays.fill(data, 0xF0L << 56); // air with daylight
        data[VoxyLodMesher.sectionIndex(4, 3, 4)] = VoxyLodMesher.composeId(1, 0);
        data[VoxyLodMesher.sectionIndex(5, 3, 4)] = VoxyLodMesher.composeId(2, 0);
        var result = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette);
        var looks = new LodLooks(java.util.Arrays.asList(null,
                new LodLooks.Look(40, 0.25f, 0.5f, 0.125f, 0.0625f, 2.0f, RtDistantHorizonsTerrain.LOOK_CUTOUT, false),
                new LodLooks.Look(41, 0, 0, 0, 0, 0, 0, true)));
        var mesh = new DistantHorizonsCompat.LodMesh(1L, 1L, 0, 60, 0, 32, 1, result.opaque(), result.transparent(),
                looks);
        var solid = RtDistantHorizonsTerrain.decodePassForTest(mesh, result.opaque(), false, 0, 0);
        assertEquals(6, solid.solid());
        int tops = 0;
        for (int triangle = 0; triangle < 12; triangle++) {
            int p = triangle * 12;
            boolean top = solid.prims()[p + 1] > 0.5f;
            assertEquals(2.0f, solid.prims()[p + 3], "light, and that it is not solid");
            assertEquals(top ? 0.2158605f : 1.0f, solid.prims()[p + 4], 1.0e-5f, "tints are in linear light");
            assertEquals(5.0f, solid.prims()[p + 7]);
            assertEquals(40, Float.floatToRawIntBits(solid.prims()[p + 8]));
            int flags = RtTerrainMesher.TERRAIN_PRIM_CUTOUT;
            if (top) flags |= RtTerrainMesher.TERRAIN_PRIM_RAIN_EXPOSED | RtTerrainMesher.TERRAIN_PRIM_RAIN_BIOME;
            assertEquals(flags, Float.floatToRawIntBits(solid.prims()[p + 9]));
            assertEquals(top ? 0.0f : RtSectionSnapshots.RAIN_SHELTER_FALLBACK, solid.prims()[p + 10]);
            float[] uvs = java.util.Arrays.copyOfRange(solid.uvs(), triangle * 6, triangle * 6 + 4);
            org.junit.jupiter.api.Assertions.assertArrayEquals(new float[]{0.25f, 0.5f, 0.125f, 0.0625f}, uvs);
            if (top) tops++;
        }
        assertEquals(2, tops);

        var water = RtDistantHorizonsTerrain.decodePassForTest(mesh, result.transparent(), true, 0, 0);
        assertEquals(5, water.water());
        assertEquals(0, water.glass());
        assertEquals(0x3F / 255.0f, water.prims()[4], 1.0e-6f, "water keeps the stored colour, as nearby");
        float highest = 0.0f;
        for (int v = 1; v < water.positions().length; v += 3) highest = Math.max(highest, water.positions()[v]);
        assertEquals(63 + 228 / 256.0f, highest);
    }
}
