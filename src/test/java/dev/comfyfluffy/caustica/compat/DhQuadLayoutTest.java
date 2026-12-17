package dev.comfyfluffy.caustica.compat;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

import static dev.comfyfluffy.caustica.compat.DhVertexWriter.EAST;
import static dev.comfyfluffy.caustica.compat.DhVertexWriter.NORTH;
import static dev.comfyfluffy.caustica.compat.DhVertexWriter.SOUTH;
import static dev.comfyfluffy.caustica.compat.DhVertexWriter.UP;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Distant Horizons LOD vertices, written as DH writes them ({@link DhVertexWriter}), converted into the one
 * layout the ray-traced proxy decodes.
 */
final class DhQuadLayoutTest {
    private static final int STONE = 2;
    private static final int LAVA = 6;
    private static final int WATER = 12;
    private static final int DIRT = 5;
    private static final int ALL_CORNERS_DROP_2 = 0x2222;

    private static byte[] normalize(DhVertexWriter writer, int vertexBytes) {
        return DhQuadLayout.normalize(List.of(writer.buffer()), vertexBytes);
    }

    private static int vertex(int quad, int v) {
        return quad * DhQuadLayout.QUAD_BYTES + v * DhQuadLayout.VERTEX_BYTES;
    }

    @Test
    void dh16VerticesKeepEverythingButDhOnlyBytes() {
        DhVertexWriter writer = new DhVertexWriter(1, false, false)
                .boxQuad(NORTH, 3, 60, 7, 2, 5, 0xFF6B4A2F, DIRT, 12, 4, 0x1234, 0, false);
        byte[] source = writer.bytes();
        byte[] out = normalize(writer, 16);
        assertEquals(64, out.length);
        for (int v = 0; v < 4; v++) {
            int p = v * 16;
            assertArrayEquals(Arrays.copyOfRange(source, p, p + 7), Arrays.copyOfRange(out, p, p + 7),
                    "position and light are DH's own bytes");
            assertArrayEquals(Arrays.copyOfRange(source, p + 8, p + 13), Arrays.copyOfRange(out, p + 8, p + 13),
                    "colour and material are DH's own bytes");
            assertEquals(0, out[p + 7], "DH's seam micro-offset is not a flag");
            assertEquals(0, out[p + 13] | out[p + 14] | out[p + 15], "face index and texture tile are cleared");
        }
        // NORTH face of a 2-wide, 5-tall box at (3, 60, 7): x spans 3..5, y spans 60..65, z stays 7.
        float minX = 99;
        float maxY = 0;
        for (int v = 0; v < 4; v++) {
            minX = Math.min(minX, DhQuadLayout.blockX(out, vertex(0, v)));
            maxY = Math.max(maxY, DhQuadLayout.blockY(out, vertex(0, v)));
            assertEquals(7.0f, DhQuadLayout.blockZ(out, vertex(0, v)));
        }
        assertEquals(3.0f, minX);
        assertEquals(65.0f, maxY);
        assertEquals(4, DhQuadLayout.blockLight(out, 0));
        assertEquals(12, DhQuadLayout.skyLight(out, 0));
    }

    @Test
    void loweredFluidTopKeepsItsSubBlockHeight() {
        // DH 3.4 writes a dropped corner as vertexY - 1 plus (16 - drop) * 16 / 256 of a block.
        DhVertexWriter writer = new DhVertexWriter(1, true, true)
                .boxQuad(UP, 6, 62, 6, 1, 1, 0xB03F76E4, WATER, 15, 0, 0, ALL_CORNERS_DROP_2, false);
        byte[] out = normalize(writer, 24);
        assertEquals(64, out.length);
        for (int v = 0; v < 4; v++) {
            assertEquals(61, DhQuadLayout.wholeY(out, vertex(0, v)));
            assertEquals(62.0f - 2.0f / 16.0f, DhQuadLayout.blockY(out, vertex(0, v)));
        }
    }

    @Test
    void slopedFluidCornersDropIndividually() {
        // Corner drops: north-west 1, north-east 3, south-west 5, south-east 7.
        int drops = 1 | 3 << 4 | 5 << 8 | 7 << 12;
        DhVertexWriter writer = new DhVertexWriter(1, true, true)
                .boxQuad(UP, 0, 70, 0, 1, 1, 0xB03F76E4, WATER, 15, 0, 0, drops, false);
        byte[] out = normalize(writer, 24);
        for (int v = 0; v < 4; v++) {
            int p = vertex(0, v);
            boolean maxX = DhQuadLayout.wholeX(out, p) > 0;
            boolean maxZ = DhQuadLayout.wholeZ(out, p) > 0;
            float expected = 70.0f - DhVertexWriter.cornerDrop(drops, maxX, maxZ) / 16.0f;
            assertEquals(expected, DhQuadLayout.blockY(out, p), 1.0e-6f);
        }
    }

    @Test
    void modelCornerOutsideItsCellDecodesAsNegative() {
        // A plant-style random offset pushes a model corner a quarter block west of its cell at x = 0.
        int[] corners = {0, 0, 0, 0, 256, 0, 128, 256, 0, 128, 0, 0};
        DhVertexWriter writer = new DhVertexWriter(1, true, false)
                .modelQuad(0, 64, 5, corners, -64, 0, 128, SOUTH, 0xFF808080, STONE, 15, 0, 7, false, (short) 0);
        byte[] out = normalize(writer, 24);
        int p = vertex(0, 0);
        assertEquals(DhQuadLayout.FLAG_SIGNED, DhQuadLayout.flags(out, p));
        assertEquals(-1, DhQuadLayout.wholeX(out, p));
        assertEquals(-0.25f, DhQuadLayout.blockX(out, p));
        assertEquals(5.5f, DhQuadLayout.blockZ(out, p));
        assertEquals(65.0f, DhQuadLayout.blockY(out, vertex(0, 1)));
        assertEquals(0.25f, DhQuadLayout.blockX(out, vertex(0, 2)));
        assertFalse(DhQuadLayout.isFlatDecal(out, 0));
    }

    @Test
    void flatModelAndCutOutFacesCarryTheirFlags() {
        int[] dust = {0, 4, 0, 0, 4, 256, 256, 4, 256, 256, 4, 0};
        DhVertexWriter writer = new DhVertexWriter(3, true, false)
                .modelQuad(4, 64, 4, dust, 0, 0, 0, UP, 0xFF902020, STONE, 15, 0, 9, true, (short) 0x7F80)
                .boxQuad(EAST, 9, 64, 2, 1, 1, 0xFF44AA22, DIRT, 15, 0, 3, 0, true)
                .boxQuad(UP, 0, 64, 0, 4, 4, 0xFF808080, STONE, 15, 0, 0, 0, false);
        byte[] out = normalize(writer, 24);
        assertTrue(DhQuadLayout.isFlatDecal(out, 0), "a flat model hugging a face is a decal");
        assertEquals(DhQuadLayout.FLAG_SIGNED, DhQuadLayout.flags(out, vertex(1, 0)),
                "a cut-out box face uses model UVs, hence signed positions, but is no decal");
        assertFalse(DhQuadLayout.isFlatDecal(out, DhQuadLayout.QUAD_BYTES));
        assertEquals(0, DhQuadLayout.flags(out, vertex(2, 0)));
    }

    @Test
    void blockLightIsTheHighNibble() {
        DhVertexWriter writer = new DhVertexWriter(2, true, false)
                .boxQuad(UP, 2, 12, 2, 2, 2, 0xFFCF5A0A, LAVA, 0, 15, 0, 0, false)
                .boxQuad(UP, 0, 70, 0, 4, 4, 0xFF808080, STONE, 15, 0, 0, 0, false);
        byte[] out = normalize(writer, 24);
        assertEquals(15, DhQuadLayout.blockLight(out, vertex(0, 0)), "underground lava: block light 15");
        assertEquals(0, DhQuadLayout.skyLight(out, vertex(0, 0)));
        assertEquals(0, DhQuadLayout.blockLight(out, vertex(1, 0)), "sunlit stone: no block light");
        assertEquals(15, DhQuadLayout.skyLight(out, vertex(1, 0)));
    }

    @Test
    void incompleteTailQuadIsDropped() {
        byte[] quad24 = new DhVertexWriter(1, true, false)
                .boxQuad(UP, 0, 70, 0, 1, 1, 0xFF808080, STONE, 15, 0, 0, 0, false).bytes();
        DhVertexWriter offset = new DhVertexWriter(2, true, false).rawBytes(quad24)
                .rawBytes(Arrays.copyOf(quad24, 50));
        assertEquals(96 + 50, offset.buffer().remaining());
        assertEquals(64, normalize(offset, 24).length);

        byte[] quad16 = new DhVertexWriter(1, false, false)
                .boxQuad(UP, 0, 70, 0, 1, 1, 0xFF808080, STONE, 15, 0, 0, 0, false).bytes();
        DhVertexWriter plain = new DhVertexWriter(2, false, false).rawBytes(quad16).rawBytes(new byte[10]);
        assertEquals(64, normalize(plain, 16).length);
    }

    @Test
    void comparesAnUploadWithoutCopyingIt() {
        // More quads than one conversion chunk, split over two buffers.
        DhVertexWriter first = new DhVertexWriter(700, true, false);
        DhVertexWriter second = new DhVertexWriter(5, true, false);
        for (int i = 0; i < 700; i++) {
            first.boxQuad(UP, i % 60, 64 + i / 60, i % 7, 1, 1, 0xFF000000 | i * 977, STONE, 15, i % 16, 0, 0, false);
        }
        for (int i = 0; i < 5; i++) second.boxQuad(NORTH, i, 70, 3, 1, 2, 0xFF223344, DIRT, 9, 0, 0, 0, true);
        ByteBuffer firstBuffer = first.buffer();
        List<ByteBuffer> upload = List.of(firstBuffer, second.buffer());
        byte[] retained = DhQuadLayout.normalize(upload, 24);
        assertEquals(705 * 64, retained.length);
        assertTrue(DhQuadLayout.normalizedEquals(upload, 24, retained));
        assertEquals(0, firstBuffer.position(), "neither copy nor comparison may consume DH's buffers");
        assertEquals(700 * 96, firstBuffer.remaining());

        byte[] changed = retained.clone();
        changed[600 * 64 + 9] ^= 1;
        assertFalse(DhQuadLayout.normalizedEquals(upload, 24, changed));
        assertFalse(DhQuadLayout.normalizedEquals(upload, 24, Arrays.copyOf(retained, retained.length - 64)));

        DhVertexWriter plain = new DhVertexWriter(3, false, false);
        for (int i = 0; i < 3; i++) plain.boxQuad(UP, i, 64, i, 1, 1, 0xFF808080, STONE, 15, 0, i, 0, false);
        byte[] plainRetained = DhQuadLayout.normalize(List.of(plain.buffer()), 16);
        assertTrue(DhQuadLayout.normalizedEquals(List.of(plain.buffer()), 16, plainRetained),
                "the texture tile differs per quad in DH's bytes but is not part of the comparison");
    }

    enum FakeFormat {
        PLAIN(16), OFFSET(24), FUTURE(32);

        public final int bytesPerVertex;

        FakeFormat(int bytesPerVertex) {
            this.bytesPerVertex = bytesPerVertex;
        }
    }

    @Test
    void readsTheVertexSizeFromDhsFormatEnum() {
        assertEquals(16, DhQuadLayout.sourceVertexBytes(FakeFormat.PLAIN));
        assertEquals(24, DhQuadLayout.sourceVertexBytes(FakeFormat.OFFSET));
        assertEquals(32, DhQuadLayout.sourceVertexBytes(FakeFormat.FUTURE));
        assertTrue(DhQuadLayout.supportedSourceVertexBytes(16));
        assertTrue(DhQuadLayout.supportedSourceVertexBytes(24));
        assertFalse(DhQuadLayout.supportedSourceVertexBytes(32), "an unknown layout is skipped, not guessed");
        assertEquals(-1, DhQuadLayout.sourceVertexBytes(null));
        assertEquals(-1, DhQuadLayout.sourceVertexBytes("not a format"));
    }

    @Test
    void grassTopOverlayCollapsesIntoOneAveragedQuad() {
        // DH 3.4's GRASS_TOP_BLOCK: the dirt-coloured grass side, then its green overlay at the same corners,
        // both cut out so DH's atlas can shape the overlay.
        DhVertexWriter writer = new DhVertexWriter(4, true, false)
                .boxQuad(SOUTH, 5, 70, 9, 1, 1, 0xFF806040, DIRT, 15, 0, 11, 0, true)
                .boxQuad(UP, 0, 71, 0, 4, 4, 0xFF808080, STONE, 15, 0, 0, 0, false)
                .boxQuad(SOUTH, 5, 70, 9, 1, 1, 0xFF40A020, DIRT, 15, 0, 12, 0, true)
                .boxQuad(NORTH, 5, 70, 9, 1, 1, 0xFF40A020, DIRT, 15, 0, 12, 0, true);
        byte[] out = DhQuadLayout.cleanCoincidentCutouts(normalize(writer, 24), false);
        assertEquals(3 * 64, out.length, "one of the coincident pair is gone");
        for (int v = 0; v < 4; v++) {
            int p = vertex(0, v);
            assertEquals(0x60, out[p + 8] & 0xFF);
            assertEquals(0x80, out[p + 9] & 0xFF);
            assertEquals(0x30, out[p + 10] & 0xFF);
        }
        assertEquals(0x80, out[vertex(1, 0) + 8] & 0xFF, "other quads keep their order and colour");
        assertEquals(0x40, out[vertex(2, 0) + 8] & 0xFF,
                "the face pressed against it from the other side stays while two-sided sets are kept");

        byte[] opaque = DhQuadLayout.cleanCoincidentCutouts(normalize(writer, 24), true);
        assertEquals(64, opaque.length, "faces pressed together go when two-sided sets are dropped");
        assertEquals(0x80, opaque[vertex(0, 0) + 8] & 0xFF);

        byte[] plain = normalize(new DhVertexWriter(2, true, false)
                .boxQuad(UP, 0, 71, 0, 4, 4, 0xFF808080, STONE, 15, 0, 0, 0, false)
                .boxQuad(UP, 0, 71, 0, 4, 4, 0xFF909090, STONE, 15, 0, 0, 0, false), 24);
        assertSame(plain, DhQuadLayout.cleanCoincidentCutouts(plain, true),
                "only cut-out quads are merged, and an untouched mesh is not copied");
    }

    @Test
    void bothFacesOfAModelPlaneLeaveTheOpaquePass() {
        // Seagrass: a zero-thickness plane whose two faces share corners and wind opposite ways. The back
        // face lists the corners reversed and from another start, as a baked model may.
        int[] front = {0, 0, 64, 0, 256, 64, 256, 256, 64, 256, 0, 64};
        int[] back = {256, 256, 64, 0, 256, 64, 0, 0, 64, 256, 0, 64};
        // A shelf front: one face only.
        int[] shelf = {0, 0, 208, 0, 256, 208, 256, 256, 208, 256, 0, 208};
        byte[] quads = normalize(new DhVertexWriter(4, true, false)
                .modelQuad(3, 64, 3, front, 0, 0, 0, NORTH, 0xFF2E7D32, DIRT, 15, 0, 7, false, (short) 0)
                .boxQuad(UP, 0, 63, 0, 8, 8, 0xFF808080, STONE, 15, 0, 0, 0, false)
                .modelQuad(3, 64, 3, back, 0, 0, 0, SOUTH, 0xFF2E7D32, DIRT, 15, 0, 7, false, (short) 0)
                .modelQuad(6, 64, 6, shelf, 0, 0, 0, NORTH, 0xFF8B5A2B, STONE, 15, 0, 8, false, (short) 0), 24);
        byte[] opaque = DhQuadLayout.cleanCoincidentCutouts(quads, true);
        assertEquals(2 * 64, opaque.length, "both faces of the plane go");
        assertEquals(0, DhQuadLayout.flags(opaque, vertex(0, 0)), "the stone floor stays first");
        assertEquals(6, DhQuadLayout.wholeX(opaque, vertex(1, 0)), "the one-sided shelf front stays");
        assertSame(quads, DhQuadLayout.cleanCoincidentCutouts(quads, false),
                "without dropping, opposite faces neither merge nor force a copy");
    }
}
