package dev.comfyfluffy.caustica.compat;

import org.junit.jupiter.api.Test;

import static dev.comfyfluffy.caustica.compat.VoxyLodMesher.SIZE;
import static dev.comfyfluffy.caustica.compat.VoxyLodMesher.VOLUME;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the CPU surface extraction that lets Voxy's LOD data be ray traced without Voxy's OpenGL renderer.
 * The byte layout asserted here is the contract with {@code RtDistantHorizonsTerrain}'s quad decoder
 * ({@link DhQuadLayout}: u16 x/y/z per 16-byte vertex, colour at +8, material at +12, 64 bytes per quad).
 */
final class VoxyLodMesherTest {
    private static final int STONE = 1;
    private static final int WATER = 2;
    private static final int GLASS = 3;
    private static final int GRASS = 4;
    private static final int PLANT = 5; // classified as air: non-solid decoration
    private static final int SNOW = 6; // a layer: air that covers the block below

    private static VoxyLodMesher.Palette palette() {
        byte[] kind = {VoxyLodMesher.KIND_AIR, VoxyLodMesher.KIND_OPAQUE, VoxyLodMesher.KIND_TRANSLUCENT,
                VoxyLodMesher.KIND_TRANSLUCENT, VoxyLodMesher.KIND_OPAQUE, VoxyLodMesher.KIND_AIR,
                VoxyLodMesher.KIND_AIR, VoxyLodMesher.KIND_OPAQUE};
        byte[] material = {0, VoxyLodMesher.MATERIAL_STONE, VoxyLodMesher.MATERIAL_WATER,
                VoxyLodMesher.MATERIAL_UNKNOWN, VoxyLodMesher.MATERIAL_GRASS, 0, 0, VoxyLodMesher.MATERIAL_STONE};
        int[] rgb = {0, 0x808080, 0x3F76E4, 0xFFFFFF, 0x00FF00, 0, 0, 0x7F7F7F};
        int[] look = new int[kind.length * VoxyLodMesher.FACES];
        int[] tint = new int[look.length];
        for (int face = 0; face < VoxyLodMesher.FACES; face++) {
            look[GRASS * VoxyLodMesher.FACES + face] = 300 + face;
            tint[WATER * VoxyLodMesher.FACES + face] = 1;
        }
        tint[GRASS * VoxyLodMesher.FACES + VoxyLodMesher.UP] = 2;
        return new VoxyLodMesher.Palette(kind, material, rgb, look, tint,
                new int[]{0, 0, 0, 0, 0, 0, 77, 0}, new int[kind.length],
                new int[][]{null, {0x0A0B0C, 0x0D0E0F}, {0x112233, 0x445566}}, new boolean[]{false, true});
    }

    private static final long LIT_AIR = 0xF0L << 56;

    private static long[] section() {
        long[] data = new long[VOLUME];
        java.util.Arrays.fill(data, LIT_AIR);
        return data;
    }

    private static void set(long[] data, int x, int y, int z, int block, int biome) {
        data[VoxyLodMesher.sectionIndex(x, y, z)] = VoxyLodMesher.composeId(block, biome);
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    private static int[] vertex(byte[] quads, int quad, int v) {
        int p = quad * 64 + v * 16;
        return new int[]{u16(quads, p), u16(quads, p + 2), u16(quads, p + 4)};
    }

    /**
     * Outward normal reduced to signs: (p1 - p0) × (p2 - p0), which on these flat quads points the same way
     * as the diagonal cross product the proxy uses.
     */
    private static int[] normal(byte[] quads, int quad) {
        int[] a = vertex(quads, quad, 0);
        int[] b = vertex(quads, quad, 1);
        int[] c = vertex(quads, quad, 2);
        long ux = b[0] - a[0], uy = b[1] - a[1], uz = b[2] - a[2];
        long vx = c[0] - a[0], vy = c[1] - a[1], vz = c[2] - a[2];
        return new int[]{Long.signum(uy * vz - uz * vy), Long.signum(uz * vx - ux * vz),
                Long.signum(ux * vy - uy * vx)};
    }

    @Test
    void mappingIdLayoutMatchesVoxy() {
        // Mapper.composeMappingId: light << 56 | biome << 47 | block << 27.
        long id = (0xABL << 56) | (300L << 47) | (123456L << 27);
        assertEquals(123456, VoxyLodMesher.blockId(id));
        assertEquals(300, VoxyLodMesher.biomeId(id));
        // WorldSection.getIndex: (y & 31) << 10 | (z & 31) << 5 | (x & 31).
        assertEquals((7 << 10) | (5 << 5) | 3, VoxyLodMesher.sectionIndex(3, 7, 5));
    }

    @Test
    void emptyOrDecorationOnlyColumnsProduceNothing() {
        long[] data = section();
        set(data, 4, 4, 4, PLANT, 0);
        assertTrue(VoxyLodMesher.mesh(new long[][]{null}, VoxyLodMesher.Borders.none(1), 0, palette()).isEmpty());
        assertTrue(VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette()).isEmpty());
    }

    @Test
    void isolatedVoxelEmitsSixOutwardFacingUnitQuads() {
        long[] data = section();
        set(data, 10, 5, 20, STONE, 0);
        VoxyLodMesher.Result result = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        assertEquals(0, result.transparent().length);
        assertEquals(6 * 64, result.opaque().length);
        int[][] seen = new int[6][];
        for (int q = 0; q < 6; q++) {
            int[] n = normal(result.opaque(), q);
            assertEquals(1, Math.abs(n[0]) + Math.abs(n[1]) + Math.abs(n[2]), "axis-aligned normal");
            // Every vertex lies on the voxel's surface, and the face plane is on the side the normal points to.
            for (int v = 0; v < 4; v++) {
                int[] p = vertex(result.opaque(), q, v);
                assertTrue(p[0] >= 10 && p[0] <= 11 && p[1] >= 5 && p[1] <= 6 && p[2] >= 20 && p[2] <= 21);
                if (n[0] != 0) assertEquals(n[0] > 0 ? 11 : 10, p[0]);
                if (n[1] != 0) assertEquals(n[1] > 0 ? 6 : 5, p[1]);
                if (n[2] != 0) assertEquals(n[2] > 0 ? 21 : 20, p[2]);
            }
            int slot = n[0] != 0 ? (n[0] > 0 ? 0 : 1) : n[1] != 0 ? (n[1] > 0 ? 2 : 3) : (n[2] > 0 ? 4 : 5);
            assertEquals(null, seen[slot], "each direction exactly once");
            seen[slot] = n;
            int p = q * 64;
            assertEquals(0x80, result.opaque()[p + 8] & 0xFF);
            assertEquals(0x80, result.opaque()[p + 9] & 0xFF);
            assertEquals(0x80, result.opaque()[p + 10] & 0xFF);
            assertEquals(255, result.opaque()[p + 11] & 0xFF);
            assertEquals(VoxyLodMesher.MATERIAL_STONE, result.opaque()[p + 12]);
        }
    }

    @Test
    void solidSectionMergesEachSideIntoOneQuadAndHasNoFloor() {
        long[] data = section();
        for (int i = 0; i < VOLUME; i++) data[i] = VoxyLodMesher.composeId(STONE, 0);
        long[] airPlane = new long[SIZE * SIZE];
        java.util.Arrays.fill(airPlane, LIT_AIR);
        java.util.Arrays.fill(airPlane, 0, SIZE, VoxyLodMesher.composeId(STONE, 0)); // a world is there
        long[][] air = {airPlane};
        VoxyLodMesher.Result open = VoxyLodMesher.mesh(new long[][]{data},
                new VoxyLodMesher.Borders(air, air, air, air), 0, palette());
        // Top + four walls; the underside of the stack is never emitted.
        assertEquals(5 * 64, open.opaque().length);
        for (int q = 0; q < 5; q++) {
            assertTrue(normal(open.opaque(), q)[1] >= 0, "no downward face at the bottom of the stack");
        }

        // With solid neighbours on every side only the top remains.
        long[] solidPlane = new long[SIZE * SIZE];
        java.util.Arrays.fill(solidPlane, VoxyLodMesher.composeId(STONE, 0));
        long[][] plane = {solidPlane};
        VoxyLodMesher.Result enclosed = VoxyLodMesher.mesh(new long[][]{data},
                new VoxyLodMesher.Borders(plane, plane, plane, plane), 0, palette());
        assertEquals(64, enclosed.opaque().length);
        assertArrayEquals(new int[]{0, 1, 0}, normal(enclosed.opaque(), 0));
        int minX = 99, maxX = -1, minZ = 99, maxZ = -1;
        for (int v = 0; v < 4; v++) {
            int[] p = vertex(enclosed.opaque(), 0, v);
            assertEquals(32, p[1]);
            minX = Math.min(minX, p[0]);
            maxX = Math.max(maxX, p[0]);
            minZ = Math.min(minZ, p[2]);
            maxZ = Math.max(maxZ, p[2]);
        }
        assertEquals(0, minX);
        assertEquals(32, maxX);
        assertEquals(0, minZ);
        assertEquals(32, maxZ);
    }

    @Test
    void stackedSectionsShareOneVolumeAndScaleWithLevel() {
        long[] bottom = section();
        long[] top = section();
        for (int i = 0; i < VOLUME; i++) {
            bottom[i] = VoxyLodMesher.composeId(STONE, 0);
            top[i] = VoxyLodMesher.composeId(STONE, 0);
        }
        long[] solidPlane = new long[SIZE * SIZE];
        java.util.Arrays.fill(solidPlane, VoxyLodMesher.composeId(STONE, 0));
        long[][] plane = {solidPlane, solidPlane};
        VoxyLodMesher.Result result = VoxyLodMesher.mesh(new long[][]{bottom, top},
                new VoxyLodMesher.Borders(plane, plane, plane, plane), 3, palette());
        // No face between the two stacked sections: only the top of the upper one.
        assertEquals(64, result.opaque().length);
        for (int v = 0; v < 4; v++) {
            int[] p = vertex(result.opaque(), 0, v);
            assertEquals(64 << 3, p[1], "two sections of 32 voxels, 8 blocks per voxel");
            assertTrue(p[0] == 0 || p[0] == 32 << 3);
            assertTrue(p[2] == 0 || p[2] == 32 << 3);
        }
    }

    @Test
    void waterSurfaceGoesToTheTransparentPassAndTheBedStaysVisible() {
        long[] data = section();
        for (int x = 0; x < SIZE; x++) {
            for (int z = 0; z < SIZE; z++) {
                set(data, x, 0, z, STONE, 0);
                set(data, x, 1, z, WATER, 1);
            }
        }
        long[] solid = new long[SIZE * SIZE];
        java.util.Arrays.fill(solid, VoxyLodMesher.composeId(STONE, 0));
        long[][] plane = {solid};
        VoxyLodMesher.Result result = VoxyLodMesher.mesh(new long[][]{data},
                new VoxyLodMesher.Borders(plane, plane, plane, plane), 0, palette());
        // Water: a single merged top face; nothing against the stone walls or the bed.
        assertEquals(64, result.transparent().length);
        assertArrayEquals(new int[]{0, 1, 0}, normal(result.transparent(), 0));
        assertEquals(VoxyLodMesher.MATERIAL_WATER, result.transparent()[12]);
        // Biome 1's water tint replaces the block colour.
        assertEquals(0x0D, result.transparent()[8] & 0xFF);
        assertEquals(0x0E, result.transparent()[9] & 0xFF);
        assertEquals(0x0F, result.transparent()[10] & 0xFF);
        assertEquals(1 + 228 / 256.0f, DhQuadLayout.blockY(result.transparent(), 0), "a ninth of a block lower");
        // It is looked through, so the bed is there.
        assertEquals(64, result.opaque().length);
        assertArrayEquals(new int[]{0, 1, 0}, normal(result.opaque(), 0));
        assertEquals(1, vertex(result.opaque(), 0, 0)[1]);
    }

    @Test
    void coarseWaterEndsAtTheSea() {
        long[] data = section();
        set(data, 4, 7, 4, WATER, 0);
        // Cells of 8 blocks: this one is y 56 to 63. The topmost block of the sea is 62, and 40 is none of its.
        byte[] sea = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 3, palette(), false, 62, 0)
                .transparent();
        byte[] other = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 3, palette(), false, 40, 0)
                .transparent();
        assertEquals(6 * 64, sea.length);
        assertEquals(62 + 228 / 256.0f, highest(sea));
        assertEquals(63 + 228 / 256.0f, highest(other));
        assertEquals(56.0f, lowest(sea));
        for (int q = 0; q < 6; q++) {
            float top = 0.0f;
            for (int v = 0; v < 4; v++) top = Math.max(top, DhQuadLayout.blockY(sea, q * 64 + v * 16));
            assertTrue(top == 56.0f || top == 62 + 228 / 256.0f, "the sides end where the surface is");
        }
    }

    @Test
    void theDeepWallWhereTheDataEndsIsPlainRock() {
        long[] data = section();
        for (int i = 0; i < VOLUME; i++) data[i] = VoxyLodMesher.composeId((i & 1) == 0 ? STONE : GRASS, 0);
        byte[] quads = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette()).opaque();
        int rock = 0;
        for (int q = 0; q < quads.length; q += 64) {
            if ((quads[q + 8] & 0xFF) != 0x7F) continue;
            rock++;
            for (int v = 0; v < 4; v++) {
                int y = DhQuadLayout.wholeY(quads, q + v * 16);
                assertTrue(y == 0 || y == SIZE - 1 - VoxyLodMesher.CAVE_DEPTH, "one quad per side, up to near the top");
            }
        }
        assertEquals(4, rock);
    }

    @Test
    void theSeaHasNoWallWhereTheDataEnds() {
        long[] data = section();
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < 16; x++) {
                set(data, x, 0, z, STONE, 0);
                set(data, x, 1, z, WATER, 0);
            }
        }
        VoxyLodMesher.Result end = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        assertEquals(64, end.transparent().length, "the surface alone");
        for (int z = 0; z < SIZE; z++) set(data, 16, 0, z, STONE, 0);
        VoxyLodMesher.Result air = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        assertEquals(2 * 64, air.transparent().length, "beside air there is a wall");
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < 17; x++) set(data, x, 0, z, 0, 0);
        }
        VoxyLodMesher.Result floating = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        assertEquals(6 * 64, floating.transparent().length, "above the void it has all its sides");
    }

    private static float highest(byte[] quads) {
        float y = Float.NEGATIVE_INFINITY;
        for (int p = 0; p < quads.length; p += 16) y = Math.max(y, DhQuadLayout.blockY(quads, p));
        return y;
    }

    private static float lowest(byte[] quads) {
        float y = Float.POSITIVE_INFINITY;
        for (int p = 0; p < quads.length; p += 16) y = Math.min(y, DhQuadLayout.blockY(quads, p));
        return y;
    }

    @Test
    void facesKnowTheirLookTheirTintAndTheRain() {
        long[] data = section();
        set(data, 1, 3, 1, GRASS, 1);
        set(data, 9, 3, 1, GRASS, 0);
        set(data, 20, 3, 1, GRASS, 1);
        set(data, 20, 5, 1, STONE, 1); // a roof
        byte[] quads = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette()).opaque();
        int tops = 0;
        for (int q = 0; q < quads.length; q += 64) {
            int[] n = normal(quads, q / 64);
            int look = DhQuadLayout.look(quads, q);
            if (look == 0) continue; // stone
            int face = n[1] < 0 ? VoxyLodMesher.DOWN : n[1] > 0 ? VoxyLodMesher.UP : n[2] < 0 ? VoxyLodMesher.NORTH
                    : n[2] > 0 ? VoxyLodMesher.SOUTH : n[0] < 0 ? VoxyLodMesher.WEST : VoxyLodMesher.EAST;
            assertEquals(300 + face, look);
            boolean wet = (DhQuadLayout.flags(quads, q) & DhQuadLayout.FLAG_WET) != 0;
            int rgb = (quads[q + 8] & 0xFF) << 16 | (quads[q + 9] & 0xFF) << 8 | quads[q + 10] & 0xFF;
            if (face != VoxyLodMesher.UP) {
                assertEquals(0xFFFFFF, rgb, "only the top has a tint");
                assertTrue(!wet);
                continue;
            }
            tops++;
            int x = Math.min(vertex(quads, q / 64, 0)[0], vertex(quads, q / 64, 2)[0]);
            assertEquals(x == 9 ? 0x112233 : 0x445566, rgb);
            assertEquals(x == 1, wet, "rain needs a rainy biome and no roof");
        }
        assertEquals(3, tops);
    }

    @Test
    void aLayerPaintsTheBlockBelow() {
        long[] data = section();
        set(data, 1, 3, 1, STONE, 1);
        set(data, 1, 4, 1, SNOW, 1);
        set(data, 5, 3, 5, WATER, 1);
        set(data, 5, 4, 5, PLANT, 1);
        VoxyLodMesher.Result result = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        assertEquals(6 * 64, result.opaque().length, "the layer itself has no faces");
        for (int q = 0; q < 6; q++) {
            assertEquals(normal(result.opaque(), q)[1] > 0 ? 77 : 0, DhQuadLayout.look(result.opaque(), q * 64));
        }
    }

    private static long[] solidBelow(int surface) {
        long[] data = section();
        for (int y = 0; y < surface; y++) {
            for (int z = 0; z < SIZE; z++) {
                for (int x = 0; x < SIZE; x++) set(data, x, y, z, STONE, 0);
            }
        }
        return data;
    }

    private static VoxyLodMesher.Borders solidBorders(int surface) {
        long[] plane = new long[SIZE * SIZE];
        for (int y = 0; y < surface; y++) {
            for (int w = 0; w < SIZE; w++) plane[y * SIZE + w] = VoxyLodMesher.composeId(STONE, 0);
        }
        long[][] p = {plane};
        return new VoxyLodMesher.Borders(p, p, p, p);
    }

    @Test
    void sealedCavesCostNoGeometry() {
        long[] data = solidBelow(24);
        // A closed cavern well below the surface.
        for (int y = 4; y < 10; y++) {
            for (int z = 8; z < 20; z++) {
                for (int x = 8; x < 20; x++) set(data, x, y, z, 0, 0);
            }
        }
        VoxyLodMesher.Result open = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(24), 0, palette(), false);
        VoxyLodMesher.Result sealed = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(24), 0, palette(), true);
        assertTrue(open.opaque().length > 64, "without sealing the cavern walls are meshed");
        assertEquals(64, sealed.opaque().length, "with sealing only the flat surface remains");
        assertArrayEquals(new int[]{0, 1, 0}, normal(sealed.opaque(), 0));
        assertEquals(24, vertex(sealed.opaque(), 0, 0)[1]);
    }

    @Test
    void cavesOpenToTheSkyAreKeptWhileSealedOnesBesideThemAreFilled() {
        long[] data = solidBelow(24);
        // A 2x2 shaft from the surface down to y=2: open to the sky, so it is real visible geometry.
        for (int y = 2; y < 24; y++) {
            for (int z = 10; z < 12; z++) {
                for (int x = 10; x < 12; x++) set(data, x, y, z, 0, 0);
            }
        }
        // A closed pocket elsewhere, not connected to anything.
        for (int y = 6; y < 9; y++) {
            for (int z = 20; z < 24; z++) {
                for (int x = 20; x < 24; x++) set(data, x, y, z, 0, 0);
            }
        }
        VoxyLodMesher.Result sealed = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(24), 0, palette(), true);
        int lowest = Integer.MAX_VALUE;
        for (int q = 0; q < sealed.opaque().length / 64; q++) {
            for (int v = 0; v < 4; v++) {
                int[] p = vertex(sealed.opaque(), q, v);
                lowest = Math.min(lowest, p[1]);
                boolean inPocket = p[0] >= 20 && p[0] <= 24 && p[2] >= 20 && p[2] <= 24 && p[1] < 24;
                assertTrue(!inPocket, "the sealed pocket must not produce any face");
            }
        }
        assertEquals(2, lowest, "the open shaft keeps its walls and floor");
    }

    @Test
    void airUnderAnOverhangStaysOpen() {
        long[] data = solidBelow(4);
        // A slab floating over half of the cell, 10 voxels above the ground.
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < 16; x++) set(data, x, 14, z, STONE, 0);
        }
        VoxyLodMesher.Result open = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(4), 0, palette(), false);
        VoxyLodMesher.Result sealed = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(4), 0, palette(), true);
        assertArrayEquals(open.opaque(), sealed.opaque(),
                "air connected sideways to the open sky is not a cave: the slab must not grow a pillar");
    }

    @Test
    void floodedCavesCostNoGeometryButTheBedAndItsLedgesStay() {
        long[] data = solidBelow(24);
        for (int z = 8; z < 20; z++) {
            for (int x = 8; x < 20; x++) {
                for (int y = 20; y < 24; y++) set(data, x, y, z, WATER, 0); // a pond
            }
        }
        VoxyLodMesher.Result pond = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(24), 0, palette(), true);
        // From its bed a flooded tunnel runs 12 voxels into the rock, and there is water nothing leads to.
        for (int x = 20; x < 32; x++) set(data, x, 20, 10, WATER, 0);
        for (int x = 2; x < 9; x++) set(data, x, 5, 5, WATER, 0);
        VoxyLodMesher.Result caves = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(24), 0, palette(), true);
        assertEquals(pond.transparent().length, caves.transparent().length);
        float deepest = 0.0f;
        for (int p = 0; p < caves.opaque().length; p += 16) {
            if (DhQuadLayout.wholeY(caves.opaque(), p) < 23) deepest = Math.max(deepest, DhQuadLayout.wholeX(caves.opaque(), p));
        }
        assertEquals(24.0f, deepest, "one sees a few blocks into the tunnel");
        assertEquals(20.0f, lowest(caves.opaque()), "and nothing of the other water");
    }

    @Test
    void windowsDoNotSealARoom() {
        long[] data = solidBelow(4);
        // A hollow stone box with one glass block in its wall.
        for (int y = 4; y < 10; y++) {
            for (int z = 8; z < 16; z++) {
                for (int x = 8; x < 16; x++) {
                    boolean shell = y == 9 || x == 8 || x == 15 || z == 8 || z == 15;
                    if (shell) set(data, x, y, z, STONE, 0);
                }
            }
        }
        set(data, 8, 6, 11, GLASS, 0);
        VoxyLodMesher.Result open = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(4), 0, palette(), false);
        VoxyLodMesher.Result sealed = VoxyLodMesher.mesh(new long[][]{data}, solidBorders(4), 0, palette(), true);
        assertArrayEquals(open.opaque(), sealed.opaque(), "the interior is reachable through the window");
        assertArrayEquals(open.transparent(), sealed.transparent());
    }

    @Test
    void differentTranslucentMediaKeepTheirInterfaceButLikeMediaDoNot() {
        long[] data = section();
        set(data, 5, 5, 5, WATER, 0);
        set(data, 6, 5, 5, WATER, 0);
        set(data, 7, 5, 5, GLASS, 0);
        VoxyLodMesher.Result result = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        // Water pair merges to a 2×1×1 box with 5 quads and the glass has 6: the boundary between the two is the
        // face of the glass alone, as in the terrain nearby. The water|water contact has none.
        assertEquals(11 * 64, result.transparent().length);
        assertEquals(0, result.opaque().length);
    }

    @Test
    void biomeTintAndUnknownBlocksAreResolved() {
        long[] data = section();
        set(data, 1, 3, 1, GRASS, 1);
        set(data, 20, 3, 20, 4000, 0); // registered after the palette snapshot
        VoxyLodMesher.Result result = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette());
        assertEquals(12 * 64, result.opaque().length);
        boolean sawGrass = false;
        boolean sawFallback = false;
        for (int q = 0; q < 12; q++) {
            int p = q * 64;
            int rgb = ((result.opaque()[p + 8] & 0xFF) << 16) | ((result.opaque()[p + 9] & 0xFF) << 8)
                    | (result.opaque()[p + 10] & 0xFF);
            if (result.opaque()[p + 12] == VoxyLodMesher.MATERIAL_GRASS) {
                sawGrass |= rgb == 0x445566;
            } else {
                assertEquals(0x7F7F7F, rgb);
                sawFallback = true;
            }
        }
        assertTrue(sawGrass && sawFallback);
    }

    @Test
    void coordinatesMustFitTheSixteenBitVertexFormat() {
        // 4 sections × 32 voxels × 2^10 blocks would overflow u16.
        long[][] sections = new long[4][];
        assertThrows(IllegalArgumentException.class,
                () -> VoxyLodMesher.mesh(sections, VoxyLodMesher.Borders.none(4), 10, palette()));
    }

    @Test
    void emittersCarryFullBlockLightInTheSharedLayout() {
        byte[] kind = {VoxyLodMesher.KIND_AIR, VoxyLodMesher.KIND_OPAQUE, VoxyLodMesher.KIND_OPAQUE};
        byte[] material = {0, VoxyLodMesher.MATERIAL_LAVA, VoxyLodMesher.MATERIAL_STONE};
        VoxyLodMesher.Palette palette = new VoxyLodMesher.Palette(kind, material, new int[]{0, 0xCF5A0A, 0x808080},
                new int[18], new int[18], new int[3], new int[3], new int[][]{null}, new boolean[0]);
        long[] data = section();
        set(data, 3, 3, 3, 1, 0);
        set(data, 20, 3, 20, 2, 0);
        byte[] quads = VoxyLodMesher.mesh(new long[][]{data}, VoxyLodMesher.Borders.none(1), 0, palette).opaque();
        assertEquals(12 * 64, quads.length);
        for (int q = 0; q < 12; q++) {
            for (int v = 0; v < 4; v++) {
                int p = q * 64 + v * 16;
                boolean lava = quads[q * 64 + 12] == VoxyLodMesher.MATERIAL_LAVA;
                assertEquals(lava ? 15 : 0, DhQuadLayout.blockLight(quads, p));
                assertEquals(0, quads[p + 7] | quads[p + 13] | quads[p + 14] | quads[p + 15],
                        "no flags and no sub-block offset");
            }
        }
    }
}
