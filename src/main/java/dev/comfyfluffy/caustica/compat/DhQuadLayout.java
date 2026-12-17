package dev.comfyfluffy.caustica.compat;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * The vertex layout of captured LOD quads, and the conversion from Distant Horizons' upload formats.
 *
 * <p>Every {@link DistantHorizonsCompat.LodMesh} array holds quads of four 16-byte vertices in one layout,
 * whichever source produced them (DH 3.3's 16-byte vertices, DH 3.4's 24-byte "offset" vertices, or
 * {@link VoxyLodMesher}):
 *
 * <pre>
 *  0  x, y, z   16-bit little-endian block position relative to the mesh origin; signed when FLAG_SIGNED
 *  6  light     sky light | block light &lt;&lt; 4 (DH's meta low byte)
 *  7  flags     FLAG_SIGNED, FLAG_FLAT
 *  8  r, g, b, a  sRGB colour and coverage
 * 12  material  EDhApiBlockMaterial index
 * 13  subX, subY, subZ  unsigned 1/256-block offsets added to x, y, z
 * </pre>
 *
 * <p>Bytes 0..6 and 8..12 are exactly DH's own. DH puts its seam micro-offset in byte 7 and the face index and
 * texture tile in bytes 13..15; the ray-traced proxy uses none of them, so normalising into this layout keeps
 * every captured mesh at 64 bytes per quad and lets one decoder read all sources. The position rules follow
 * DH 3.4's terrain vertex shader: position = short + sub / 256, and the shorts are signed when the vertex's
 * flags bit 0 is set (block-model and cut-out quads).
 */
public final class DhQuadLayout {
    public static final int VERTEX_BYTES = 16;
    public static final int QUAD_BYTES = VERTEX_BYTES * 4;
    /** Positions are signed shorts. DH sets this for block-model quads and for cut-out box faces. */
    public static final int FLAG_SIGNED = 1;
    /** A one-plane block model less than a sixteenth of a block from a face (redstone dust, ladders, vines). */
    public static final int FLAG_FLAT = 2;

    /** DH 3.3, and DH 3.4's plain format: position, meta, colour, material, face index, texture tile. */
    static final int DH_VERTEX_BYTES = 16;
    /** DH 3.4's offset format: the plain vertex followed by sub-block offset, flags, model UV and normal. */
    static final int DH_OFFSET_VERTEX_BYTES = 24;
    private static final int DH_SUB_OFFSET = 16;
    private static final int DH_FLAGS = 19;
    /** Scratch size for chunked conversion: a whole number of quads in either DH format. */
    private static final int CHUNK_QUADS = 512;

    private static final ThreadLocal<byte[]> SCRATCH =
            ThreadLocal.withInitial(() -> new byte[CHUNK_QUADS * DH_OFFSET_VERTEX_BYTES * 4]);
    private static final ThreadLocal<byte[]> CONVERTED =
            ThreadLocal.withInitial(() -> new byte[CHUNK_QUADS * QUAD_BYTES]);

    private static volatile Class<?> formatClass;
    private static volatile Field formatBytesPerVertex;

    private DhQuadLayout() {
    }

    /** Whether {@link #normalize} understands DH vertices of this size. */
    public static boolean supportedSourceVertexBytes(int vertexBytes) {
        return vertexBytes == DH_VERTEX_BYTES || vertexBytes == DH_OFFSET_VERTEX_BYTES;
    }

    /**
     * Bytes per vertex of a DH 3.4 {@code EDhApiTerrainVertexFormat} value, read from its public
     * {@code bytesPerVertex} field, or -1 when the value is missing or has no such field.
     */
    public static int sourceVertexBytes(Object vertexFormat) {
        if (vertexFormat == null) return -1;
        try {
            Class<?> type = vertexFormat.getClass();
            Field field = formatBytesPerVertex;
            if (field == null || formatClass != type) {
                field = type.getField("bytesPerVertex");
                formatBytesPerVertex = field;
                formatClass = type;
            }
            return field.getInt(vertexFormat);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return -1;
        }
    }

    /** Normalised size of the complete quads in {@code buffers}; an incomplete tail quad is dropped. */
    public static long normalizedByteCount(List<ByteBuffer> buffers, int sourceVertexBytes) {
        int sourceQuadBytes = sourceVertexBytes * 4;
        long quads = 0L;
        for (ByteBuffer source : buffers) {
            if (source != null) quads += source.remaining() / sourceQuadBytes;
        }
        return quads * QUAD_BYTES;
    }

    /** Copy every complete quad of {@code buffers} into one normalised array. */
    public static byte[] normalize(List<ByteBuffer> buffers, int sourceVertexBytes) {
        requireSupported(sourceVertexBytes);
        long total = normalizedByteCount(buffers, sourceVertexBytes);
        if (total == 0L) return new byte[0];
        if (total > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("Distant Horizons LOD buffer set is too large: " + total);
        }
        byte[] out = new byte[(int) total];
        int sourceQuadBytes = sourceVertexBytes * 4;
        int offset = 0;
        for (ByteBuffer buffer : buffers) {
            if (buffer == null) continue;
            ByteBuffer source = buffer.duplicate();
            int quads = source.remaining() / sourceQuadBytes;
            if (sourceVertexBytes == DH_VERTEX_BYTES) {
                // Same stride: one bulk copy, then clear the two fields this layout redefines.
                source.get(out, offset, quads * QUAD_BYTES);
                clearDhOnlyBytes(out, offset, quads * 4);
                offset += quads * QUAD_BYTES;
                continue;
            }
            byte[] scratch = SCRATCH.get();
            while (quads > 0) {
                int chunk = Math.min(quads, CHUNK_QUADS);
                source.get(scratch, 0, chunk * sourceQuadBytes);
                convertOffsetVertices(scratch, out, offset, chunk * 4);
                offset += chunk * QUAD_BYTES;
                quads -= chunk;
            }
        }
        return out;
    }

    /** Whether normalising {@code buffers} would produce exactly {@code expected}, without allocating it. */
    public static boolean normalizedEquals(List<ByteBuffer> buffers, int sourceVertexBytes, byte[] expected) {
        requireSupported(sourceVertexBytes);
        if (normalizedByteCount(buffers, sourceVertexBytes) != expected.length) return false;
        int sourceQuadBytes = sourceVertexBytes * 4;
        byte[] scratch = SCRATCH.get();
        byte[] converted = CONVERTED.get();
        int offset = 0;
        for (ByteBuffer buffer : buffers) {
            if (buffer == null) continue;
            ByteBuffer source = buffer.duplicate();
            int quads = source.remaining() / sourceQuadBytes;
            while (quads > 0) {
                int chunk = Math.min(quads, CHUNK_QUADS);
                int bytes = chunk * QUAD_BYTES;
                source.get(scratch, 0, chunk * sourceQuadBytes);
                if (sourceVertexBytes == DH_VERTEX_BYTES) {
                    clearDhOnlyBytes(scratch, 0, chunk * 4);
                    if (!Arrays.equals(scratch, 0, bytes, expected, offset, offset + bytes)) return false;
                } else {
                    convertOffsetVertices(scratch, converted, 0, chunk * 4);
                    if (!Arrays.equals(converted, 0, bytes, expected, offset, offset + bytes)) return false;
                }
                offset += bytes;
                quads -= chunk;
            }
        }
        return true;
    }

    private static void requireSupported(int sourceVertexBytes) {
        if (!supportedSourceVertexBytes(sourceVertexBytes)) {
            throw new IllegalArgumentException("Unsupported Distant Horizons vertex size: " + sourceVertexBytes);
        }
    }

    /** DH 16-byte vertices already match this layout apart from byte 7 and bytes 13..15. */
    private static void clearDhOnlyBytes(byte[] bytes, int offset, int vertices) {
        for (int v = 0, p = offset; v < vertices; v++, p += VERTEX_BYTES) {
            bytes[p + 7] = 0;
            bytes[p + 13] = 0;
            bytes[p + 14] = 0;
            bytes[p + 15] = 0;
        }
    }

    private static void convertOffsetVertices(byte[] source, byte[] out, int outOffset, int vertices) {
        for (int v = 0; v < vertices; v++) {
            int s = v * DH_OFFSET_VERTEX_BYTES;
            int p = outOffset + v * VERTEX_BYTES;
            System.arraycopy(source, s, out, p, 7);
            out[p + 7] = (byte) (source[s + DH_FLAGS] & (FLAG_SIGNED | FLAG_FLAT));
            System.arraycopy(source, s + 8, out, p + 8, 5);
            out[p + 13] = source[s + DH_SUB_OFFSET];
            out[p + 14] = source[s + DH_SUB_OFFSET + 1];
            out[p + 15] = source[s + DH_SUB_OFFSET + 2];
        }
    }

    public static int flags(byte[] bytes, int vertex) {
        return bytes[vertex + 7] & 0xFF;
    }

    /** Integer part of the vertex's X, honouring the signed-position flag. */
    public static int wholeX(byte[] bytes, int vertex) {
        return whole(bytes, vertex, 0);
    }

    public static int wholeY(byte[] bytes, int vertex) {
        return whole(bytes, vertex, 2);
    }

    public static int wholeZ(byte[] bytes, int vertex) {
        return whole(bytes, vertex, 4);
    }

    /** X in blocks relative to the mesh origin, including the sub-block offset. */
    public static float blockX(byte[] bytes, int vertex) {
        return wholeX(bytes, vertex) + (bytes[vertex + 13] & 0xFF) * (1.0f / 256.0f);
    }

    public static float blockY(byte[] bytes, int vertex) {
        return wholeY(bytes, vertex) + (bytes[vertex + 14] & 0xFF) * (1.0f / 256.0f);
    }

    public static float blockZ(byte[] bytes, int vertex) {
        return wholeZ(bytes, vertex) + (bytes[vertex + 15] & 0xFF) * (1.0f / 256.0f);
    }

    /** Block light (0..15) of the vertex: the high nibble of DH's light byte. */
    public static int blockLight(byte[] bytes, int vertex) {
        return (bytes[vertex + 6] >>> 4) & 0xF;
    }

    public static int skyLight(byte[] bytes, int vertex) {
        return bytes[vertex + 6] & 0xF;
    }

    /** DH flags every vertex of a quad alike; the first vertex speaks for the quad. */
    public static boolean isFlatDecal(byte[] bytes, int quad) {
        return (bytes[quad + 7] & FLAG_FLAT) != 0;
    }

    private static int whole(byte[] bytes, int vertex, int axis) {
        int value = (bytes[vertex + axis] & 0xFF) | ((bytes[vertex + axis + 1] & 0xFF) << 8);
        return (bytes[vertex + 7] & FLAG_SIGNED) != 0 ? (short) value : value;
    }

    /**
     * Merge cut-out quads that cover exactly the same corners. DH 3.4's default "grass top block" mode draws
     * the top block of every grass side twice, the dirt-coloured side and a green overlay at identical
     * positions, and lets its texture atlas cut the overlay out. The ray-traced proxy has no atlas: two
     * opaque coincident quads in one BLAS make the closest hit flicker between them, so keep one and give it
     * the average colour of the set. Quads facing opposite ways have reversed corner order and stay apart.
     *
     * @return {@code quads} itself when nothing was merged
     */
    public static byte[] collapseCoincidentCutouts(byte[] quads) {
        int count = quads.length / QUAD_BYTES;
        int flagged = 0;
        for (int quad = 0; quad < count; quad++) {
            if ((quads[quad * QUAD_BYTES + 7] & FLAG_SIGNED) != 0) flagged++;
        }
        if (flagged < 2) return quads;

        int capacity = Integer.highestOneBit(flagged) << 2;
        int[] slots = new int[capacity];
        long[] hashes = new long[capacity];
        Arrays.fill(slots, -1);
        int[] survivor = null;
        int merged = 0;
        for (int quad = 0; quad < count; quad++) {
            int q = quad * QUAD_BYTES;
            if ((quads[q + 7] & FLAG_SIGNED) == 0) continue;
            long hash = geometryHash(quads, q);
            int slot = (int) (hash ^ (hash >>> 32)) & (capacity - 1);
            int match = -1;
            while (slots[slot] != -1) {
                if (hashes[slot] == hash && sameGeometry(quads, slots[slot] * QUAD_BYTES, q)) {
                    match = slots[slot];
                    break;
                }
                slot = (slot + 1) & (capacity - 1);
            }
            if (match < 0) {
                slots[slot] = quad;
                hashes[slot] = hash;
                continue;
            }
            if (survivor == null) {
                survivor = new int[count];
                Arrays.fill(survivor, -1);
            }
            survivor[quad] = match;
            merged++;
        }
        if (survivor == null) return quads;

        // Sum colour per surviving quad over itself and everything merged into it.
        int[] sums = new int[count * 5];
        for (int quad = 0; quad < count; quad++) {
            int target = survivor[quad];
            if (target < 0) continue;
            int t = target * 5;
            if (sums[t + 4] == 0) addColour(sums, t, quads, target * QUAD_BYTES);
            addColour(sums, t, quads, quad * QUAD_BYTES);
        }
        byte[] out = new byte[(count - merged) * QUAD_BYTES];
        int offset = 0;
        for (int quad = 0; quad < count; quad++) {
            if (survivor[quad] >= 0) continue;
            System.arraycopy(quads, quad * QUAD_BYTES, out, offset, QUAD_BYTES);
            int s = quad * 5;
            int n = sums[s + 4];
            if (n > 0) {
                for (int v = 0; v < 4; v++) {
                    int p = offset + v * VERTEX_BYTES;
                    for (int channel = 0; channel < 4; channel++) {
                        out[p + 8 + channel] = (byte) ((sums[s + channel] + n / 2) / n);
                    }
                }
            }
            offset += QUAD_BYTES;
        }
        return out;
    }

    private static void addColour(int[] sums, int s, byte[] quads, int q) {
        for (int channel = 0; channel < 4; channel++) sums[s + channel] += quads[q + 8 + channel] & 0xFF;
        sums[s + 4]++;
    }

    /** Position bytes of one vertex: x, y, z and the three sub-block offsets. */
    private static boolean sameGeometry(byte[] bytes, int a, int b) {
        for (int v = 0; v < 4; v++) {
            int pa = a + v * VERTEX_BYTES;
            int pb = b + v * VERTEX_BYTES;
            if (!Arrays.equals(bytes, pa, pa + 6, bytes, pb, pb + 6)
                    || !Arrays.equals(bytes, pa + 13, pa + 16, bytes, pb + 13, pb + 16)
                    || ((bytes[pa + 7] ^ bytes[pb + 7]) & FLAG_SIGNED) != 0) {
                return false;
            }
        }
        return true;
    }

    private static long geometryHash(byte[] bytes, int q) {
        long hash = 0xCBF29CE484222325L;
        for (int v = 0; v < 4; v++) {
            int p = q + v * VERTEX_BYTES;
            for (int i = 0; i < 6; i++) hash = (hash ^ (bytes[p + i] & 0xFF)) * 0x100000001B3L;
            for (int i = 13; i < 16; i++) hash = (hash ^ (bytes[p + i] & 0xFF)) * 0x100000001B3L;
        }
        return hash;
    }
}
