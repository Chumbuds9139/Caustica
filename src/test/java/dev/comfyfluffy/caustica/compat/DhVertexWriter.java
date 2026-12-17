package dev.comfyfluffy.caustica.compat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Writes LOD vertices the way Distant Horizons' {@code LodQuadBuilder} does, transcribed from its
 * {@code putVertex}, {@code putQuad} and {@code putModelQuad} (DH 3.3.4 and 3.4.x; 3.3 is the 16-byte half).
 * Tests build their input with this rather than with the decoder's own constants, so the decoder is checked
 * against DH's writer and not against itself. DH's config-dependent grass-side recolouring is left out: it
 * changes colours, not the layout.
 */
public final class DhVertexWriter {
    public static final int DOWN = 0;
    public static final int UP = 1;
    public static final int NORTH = 2;
    public static final int SOUTH = 3;
    public static final int WEST = 4;
    public static final int EAST = 5;

    /** LodQuadBuilder.DIRECTION_VERTEX_IBO_QUAD, indexed by EDhDirection.faceIndex. */
    private static final int[][][] DIRECTION_VERTEX_IBO_QUAD = {
            {{1, 0}, {1, 1}, {0, 1}, {0, 0}},
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
            {{0, 0}, {0, 1}, {1, 1}, {1, 0}},
            {{1, 0}, {1, 1}, {0, 1}, {0, 0}},
            {{0, 0}, {1, 0}, {1, 1}, {0, 1}},
            {{0, 1}, {1, 1}, {1, 0}, {0, 0}}
    };

    private final ByteBuffer bb;
    private final boolean offsetFormat;
    private final boolean doTransparency;

    /**
     * @param offsetFormat   DH 3.4's POS_META_COLOR_MATERIAL_NORMAL_TEXTURE_OFFSET (24 bytes per vertex)
     *                       instead of the 16-byte format
     * @param doTransparency DH writes the colour's alpha only for its transparent pass, 255 otherwise
     */
    public DhVertexWriter(int quadCapacity, boolean offsetFormat, boolean doTransparency) {
        this.offsetFormat = offsetFormat;
        this.doTransparency = doTransparency;
        this.bb = ByteBuffer.allocate(quadCapacity * (offsetFormat ? 24 : 16) * 4).order(ByteOrder.nativeOrder());
    }

    /** {@code LodQuadBuilder.putQuad} for a box face, as DH builds it from a {@code BufferQuad}. */
    public DhVertexWriter boxQuad(int direction, int x, int y, int z, int widthEastWest,
                                  int widthNorthSouthOrHeight, int argb, int material, int skyLight,
                                  int blockLight, int textureTileId, int topDrops, boolean cutOut) {
        int[][] quadBase = DIRECTION_VERTEX_IBO_QUAD[direction];
        int axis = direction <= UP ? 1 : direction <= SOUTH ? 2 : 0;
        for (int i = 0; i < quadBase.length; i++) {
            int dx;
            int dy;
            int dz;
            int mx;
            int my;
            int mz;
            switch (axis) {
                case 0 -> {
                    dx = 0;
                    dy = quadBase[i][1] == 1 ? widthNorthSouthOrHeight : 0;
                    dz = quadBase[i][0] == 1 ? widthEastWest : 0;
                    mx = 0;
                    my = quadBase[i][1] == 1 ? 1 : -1;
                    mz = quadBase[i][0] == 1 ? 1 : -1;
                }
                case 1 -> {
                    dx = quadBase[i][0] == 1 ? widthEastWest : 0;
                    dy = 0;
                    dz = quadBase[i][1] == 1 ? widthNorthSouthOrHeight : 0;
                    mx = quadBase[i][0] == 1 ? 1 : -1;
                    my = 0;
                    mz = quadBase[i][1] == 1 ? 1 : -1;
                }
                default -> {
                    dx = quadBase[i][0] == 1 ? widthEastWest : 0;
                    dy = quadBase[i][1] == 1 ? widthNorthSouthOrHeight : 0;
                    dz = 0;
                    mx = quadBase[i][0] == 1 ? 1 : -1;
                    my = quadBase[i][1] == 1 ? 1 : -1;
                    mz = 0;
                }
            }
            int drop = 0;
            if (topDrops != 0 && (direction == UP || dy > 0)) {
                boolean isMaxX = direction == EAST || dx > 0;
                boolean isMaxZ = direction == SOUTH || dz > 0;
                drop = cornerDrop(topDrops, isMaxX, isMaxZ);
            }
            short vertexY = (short) (y + dy);
            byte subY = 0;
            if (drop != 0 && offsetFormat) {
                vertexY--;
                subY = (byte) ((16 - drop) * 16);
            }
            byte uvFlag = 0;
            byte u = 0;
            byte v = 0;
            if (cutOut) {
                uvFlag = 1;
                if (direction != NORTH && direction != EAST) {
                    u = (byte) (quadBase[i][0] == 1 ? 255 : 0);
                } else {
                    u = (byte) (quadBase[i][0] == 1 ? 0 : 255);
                }
                v = (byte) (dy > 0 ? 0 : 255);
            }
            putVertex((short) (x + dx), vertexY, (short) (z + dz), argb, (byte) direction, (byte) material,
                    (byte) skyLight, (byte) blockLight, (short) textureTileId, mx, my, mz,
                    (byte) 0, subY, (byte) 0, uvFlag, u, v, (short) 0);
        }
        return this;
    }

    /**
     * {@code LodQuadBuilder.putModelQuad}: {@code corners256} holds four corners' x, y, z in 1/256 block
     * units, as {@code DhBlockModelQuad.cornerPositions} does.
     */
    public DhVertexWriter modelQuad(int x, int y, int z, int[] corners256, int offsetX256, int offsetY256,
                                    int offsetZ256, int direction, int argb, int material, int skyLight,
                                    int blockLight, int textureTileId, boolean flatNearSide, short packedNormal) {
        byte flags = 1;
        if (flatNearSide) flags = (byte) (flags | 2);
        for (int i = 0; i < 4; i++) {
            int x256 = corners256[i * 3] + offsetX256;
            int y256 = corners256[i * 3 + 1] + offsetY256;
            int z256 = corners256[i * 3 + 2] + offsetZ256;
            putVertex((short) (x + Math.floorDiv(x256, 256)), (short) (y + Math.floorDiv(y256, 256)),
                    (short) (z + Math.floorDiv(z256, 256)), argb, (byte) direction, (byte) material,
                    (byte) skyLight, (byte) blockLight, (short) textureTileId, 0, 0, 0,
                    (byte) Math.floorMod(x256, 256), (byte) Math.floorMod(y256, 256),
                    (byte) Math.floorMod(z256, 256), flags, (byte) (i * 60), (byte) (255 - i * 60), packedNormal);
        }
        return this;
    }

    /** Raw bytes, as {@code ByteBuffer.put} would leave them for a DH upload. */
    public DhVertexWriter rawBytes(byte[] bytes) {
        bb.put(bytes);
        return this;
    }

    /** The written vertices, positioned and limited as DH hands them to the upload. */
    public ByteBuffer buffer() {
        ByteBuffer out = bb.duplicate().order(bb.order());
        out.flip();
        return out;
    }

    public byte[] bytes() {
        ByteBuffer out = buffer();
        byte[] bytes = new byte[out.remaining()];
        out.get(bytes);
        return bytes;
    }

    /** FluidSurfaceUtil.getCornerDrop. */
    public static int cornerDrop(int cornerDrops, boolean isMaxX, boolean isMaxZ) {
        int shift = isMaxZ ? (isMaxX ? 12 : 8) : (isMaxX ? 4 : 0);
        return cornerDrops >> shift & 15;
    }

    private void putVertex(short x, short y, short z, int color, byte normalIndex, byte irisBlockMaterialId,
                           byte skylight, byte blocklight, short textureTileId, int mx, int my, int mz,
                           byte subX, byte subY, byte subZ, byte flags, byte u, byte v, short normal) {
        bb.putShort(x);
        bb.putShort(y);
        bb.putShort(z);
        short meta = 0;
        skylight = (byte) (skylight % 16);
        blocklight = (byte) (blocklight % 16);
        meta = (short) (meta | (short) (skylight | blocklight << 4));
        byte microOffset = 0;
        if (mx != 0) microOffset |= (byte) (mx > 0 ? 1 : 3);
        if (my != 0) microOffset |= (byte) (my > 0 ? 4 : 12);
        if (mz != 0) microOffset |= (byte) (mz > 0 ? 16 : 48);
        meta = (short) (meta | (short) (microOffset << 8));
        bb.putShort(meta);
        bb.put((byte) (color >> 16 & 0xFF));
        bb.put((byte) (color >> 8 & 0xFF));
        bb.put((byte) (color & 0xFF));
        bb.put(doTransparency ? (byte) (color >>> 24 & 0xFF) : (byte) -1);
        bb.put(irisBlockMaterialId);
        bb.put(normalIndex);
        bb.putShort(textureTileId);
        if (offsetFormat) {
            bb.put(subX);
            bb.put(subY);
            bb.put(subZ);
            bb.put(flags);
            bb.put(u);
            bb.put(v);
            bb.putShort(normal);
        }
    }
}
