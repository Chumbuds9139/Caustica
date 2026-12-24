package dev.comfyfluffy.caustica.compat;

import java.util.Arrays;

/**
 * Turns a vertical stack of Voxy world sections into the 64-byte LOD quads the ray-tracing LOD proxy
 * already consumes for Distant Horizons ({@link DistantHorizonsCompat.LodMesh}, laid out as
 * {@link DhQuadLayout} describes).
 *
 * <p>Voxy stores every level of detail as 32×32×32 sections of packed ids; one voxel of level {@code L}
 * covers {@code 2^L} blocks. Its own renderer draws those sections with OpenGL, which is unavailable on
 * the Vulkan backend Caustica needs, so the surface is extracted here on the CPU instead: visible faces
 * are found per axis and merged greedily into rectangles of identical appearance.
 *
 * <p>This class is deliberately free of Minecraft and Voxy types. Everything it needs to know about a
 * block arrives through {@link Palette}, which makes the whole algorithm unit-testable.
 */
public final class VoxyLodMesher {
    /** Voxels along one section edge. */
    public static final int SIZE = 32;
    private static final int AREA = SIZE * SIZE;
    /** Longs in one section, indexed {@code (y << 10) | (z << 5) | x} as Voxy's WorldSection does. */
    public static final int VOLUME = SIZE * SIZE * SIZE;

    public static final byte KIND_AIR = 0;
    public static final byte KIND_OPAQUE = 1;
    public static final byte KIND_TRANSLUCENT = 2;

    /** Faces in the order of Minecraft's {@code Direction}. */
    public static final int DOWN = 0, UP = 1, NORTH = 2, SOUTH = 3, WEST = 4, EAST = 5;
    public static final int FACES = 6;

    /** Bytes per emitted quad: four 16-byte vertices. */
    public static final int QUAD_BYTES = 64;

    private VoxyLodMesher() {
    }

    /**
     * Immutable per-world appearance tables, indexed by Voxy block id. The last entry stands in for blocks
     * registered after the snapshot was taken, so that they are never rendered as holes, and for the rock that
     * fills sealed caves.
     *
     * @param rgb    colour of a face that has neither a look nor a tint
     * @param look   {@link LodLooks} id of a block's face, at {@code block * 6 + face}; 0 = plain colour
     * @param tint   index into {@code tints} of a block's face, at {@code block * 6 + face}; 0 = none
     * @param cover  look of a thin layer (snow, carpet), itself {@link #KIND_AIR}, that hides the top of the
     *               block below; 0 = no such layer
     * @param coverTint its index into {@code tints}
     * @param tints  sRGB colour by Voxy biome id; the last one also serves biomes beyond the table
     * @param rain   whether it rains (and does not snow) in a biome; beyond the table it does not
     */
    public record Palette(byte[] kind, byte[] material, int[] rgb, int[] look, int[] tint,
                          int[] cover, int[] coverTint, int[][] tints, boolean[] rain) {
        /** Table index of a Voxy block id. */
        int slot(int block) {
            return Math.min(block, kind.length - 1);
        }

        int colour(int tintIndex, int biome, int plain) {
            if (tintIndex == 0) return plain;
            int[] colours = tints[tintIndex];
            return colours[Math.min(biome, colours.length - 1)] & 0xFFFFFF;
        }
    }

    /** Quads of the two passes, each a multiple of {@link #QUAD_BYTES} long. */
    public record Result(byte[] opaque, byte[] transparent) {
        public boolean isEmpty() {
            return opaque.length == 0 && transparent.length == 0;
        }
    }

    /**
     * The voxel planes just outside the four vertical sides of the column, one entry per stacked section
     * (null = nothing stored there, treated as air). {@code west}/{@code east} planes are indexed
     * {@code y * 32 + z}, {@code north}/{@code south} planes {@code y * 32 + x}; west is the x-1
     * neighbour's x=31 plane, east the x+1 neighbour's x=0 plane, north z-1 / z=31, south z+1 / z=0.
     */
    public record Borders(long[][] west, long[][] east, long[][] north, long[][] south) {
        public static Borders none(int sections) {
            return new Borders(new long[sections][], new long[sections][], new long[sections][],
                    new long[sections][]);
        }
    }

    /** Voxy mapping-id layout: block id in bits 27..46, biome id in bits 47..55. */
    public static int blockId(long id) {
        return (int) ((id >>> 27) & 0xFFFFFL);
    }

    public static int biomeId(long id) {
        return (int) ((id >>> 47) & 0x1FFL);
    }

    public static long composeId(int blockId, int biomeId) {
        return ((long) (biomeId & 0x1FF) << 47) | ((long) (blockId & 0xFFFFF) << 27);
    }

    public static int sectionIndex(int x, int y, int z) {
        return (y << 10) | (z << 5) | x;
    }

    /**
     * Air in a column that holds something else too. Voxy stores daylit air where it has not seen the world yet, so a
     * column of nothing but air is most likely one without data, and stays 0.
     */
    private static final int KNOWN_AIR = 1 << 29;

    /** One voxel as the mesher keeps it: palette slot in bits 0..19, biome in bits 20..28. 0 = air or no data. */
    static int cell(long id, Palette palette) {
        int block = blockId(id);
        return block == 0 ? 0 : palette.slot(block) | biomeId(id) << 20;
    }

    /** Tell air from missing data in a finished volume or border. */
    private static void markKnownAir(int[] cells, int area) {
        for (int column = 0; column < area; column++) {
            boolean known = false;
            for (int i = column; i < cells.length && !known; i += area) known = cells[i] != 0;
            if (!known) continue;
            for (int i = column; i < cells.length; i += area) {
                if (cells[i] == 0) cells[i] = KNOWN_AIR;
            }
        }
    }

    private static int block(int cell) {
        return cell & 0xFFFFF;
    }

    /** Whether the face of {@code self} towards {@code other} can be seen. */
    static boolean faceVisible(int self, int other, Palette palette) {
        int selfKind = palette.kind[block(self)];
        if (selfKind == KIND_AIR) return false;
        int otherKind = palette.kind[block(other)];
        if (otherKind == KIND_AIR) return true;
        // Water is looked through, so its bed and banks are part of the picture.
        if (selfKind == KIND_OPAQUE) return otherKind != KIND_OPAQUE;
        if (otherKind == KIND_OPAQUE) return false;
        // Ice or glass that touches water has a face there; that one is the boundary between the two, as in the
        // terrain nearby (RtFluidMesher). Like against like has none.
        int material = palette.material[block(self)];
        return material != MATERIAL_WATER && material != palette.material[block(other)];
    }

    /**
     * The same towards a side.
     *
     * @param dataEnds the ground goes down to the bottom of the world here, and beside it there is no data
     */
    private static boolean sideVisible(int self, int other, boolean dataEnds, Palette palette) {
        // The sea goes on where the data ends: a wall there would be a mirror in the middle of it. (The terrain nearby
        // has none at the edge of the loaded chunks.)
        return faceVisible(self, other, palette)
                && !(dataEnds && palette.material[block(self)] == MATERIAL_WATER);
    }

    // What a face looks like, which is also what faces must have in common to be merged: colour (0..23), material
    // (24..27), kind (28..29), the two flags, look (32..55). Never 0.
    private static final long KEY_WET = 1L << 30;
    private static final long KEY_LOW_TOP = 1L << 31;

    /**
     * @param above the cell above this one
     * @param open  nothing lies above this cell up to the sky
     */
    private static long faceKey(int cell, int face, int above, boolean open, Palette palette) {
        int block = block(cell);
        int biome = cell >>> 20;
        int kind = palette.kind[block];
        int material = palette.material[block] & 0xF;
        int look = palette.look[block * FACES + face];
        int tint = palette.tint[block * FACES + face];
        if (face == UP && palette.cover[block(above)] != 0) {
            look = palette.cover[block(above)];
            tint = palette.coverTint[block(above)];
            biome = above >>> 20;
        }
        int rgb = palette.colour(tint, biome, look != 0 ? 0xFFFFFF : palette.rgb[block]);
        long key = (long) look << 32 | (long) kind << 28 | (long) material << 24 | rgb & 0xFFFFFF;
        if (face == UP && open && biome < palette.rain.length && palette.rain[biome]) {
            key |= KEY_WET;
        }
        if (material == MATERIAL_WATER && palette.kind[block(above)] == KIND_AIR) key |= KEY_LOW_TOP;
        return key;
    }

    /**
     * Mesh one column.
     *
     * @param sections bottom-to-top stack of section data (each {@link #VOLUME} longs, or null for air)
     * @param borders  neighbouring voxel planes used to cull the column's outer walls
     * @param level    Voxy level of detail; quad coordinates are emitted in blocks ({@code voxel << level})
     * @param palette  appearance tables
     */
    public static Result mesh(long[][] sections, Borders borders, int level, Palette palette) {
        return mesh(sections, borders, level, palette, false, NO_SEA, 0);
    }

    public static Result mesh(long[][] sections, Borders borders, int level, Palette palette, boolean sealCaves) {
        return mesh(sections, borders, level, palette, sealCaves, NO_SEA, 0);
    }

    /** For {@code sea}: this world has none. */
    public static final int NO_SEA = Integer.MIN_VALUE;

    /** How far below its own column's surface side air is still trusted to be open, in voxels. */
    static final int CAVE_DEPTH = 8;

    /**
     * Mesh one column.
     *
     * @param sealCaves fill air that cannot be reached from the open sky (see {@link #sealEnclosedAir});
     *                  only meaningful where the top of the stack is open sky, i.e. not under a ceiling
     * @param sea       the topmost block of the sea, in blocks above the bottom of the stack. A coarse cell only
     *                  says that there is water in it. Where the sea could end in it, it does, or the sea would
     *                  rise by a step at every ring.
     * @param bottom    where the world begins, in blocks above the bottom of the stack
     */
    public static Result mesh(long[][] sections, Borders borders, int level, Palette palette, boolean sealCaves,
                              int sea, int bottom) {
        int stack = sections.length;
        int height = stack * SIZE;
        if (stack == 0) return new Result(new byte[0], new byte[0]);
        long maxCoordinate = (long) Math.max(height, SIZE) << level;
        if (level < 0 || maxCoordinate > 0xFFFF) {
            throw new IllegalArgumentException("Voxy LOD column does not fit 16-bit quad coordinates: level "
                    + level + ", " + stack + " sections");
        }

        // Dense appearance volume, indexed (y * 32 + z) * 32 + x.
        int[] cells = new int[height * AREA];
        boolean any = false;
        for (int s = 0; s < stack; s++) {
            long[] data = sections[s];
            if (data == null) continue;
            if (data.length != VOLUME) {
                throw new IllegalArgumentException("Voxy section must hold " + VOLUME + " voxels");
            }
            int base = s * VOLUME;
            for (int i = 0; i < VOLUME; i++) {
                long id = data[i];
                if (id == 0L) continue;
                int cell = cell(id, palette);
                if (cell != 0) {
                    cells[base + i] = cell;
                    any |= palette.kind[block(cell)] != KIND_AIR;
                }
            }
        }
        if (!any) return new Result(new byte[0], new byte[0]);
        int rock = palette.kind.length - 1;
        if (sealCaves) {
            sealEnclosedAir(cells, height, borders, palette, rock);
            sealFloodedCaves(cells, AREA, height, palette, rock, Math.max(1, FLOODED_CAVE_REACH >> level));
        }
        int[] west = borderCells(borders.west(), height, palette, sealCaves);
        int[] east = borderCells(borders.east(), height, palette, sealCaves);
        int[] north = borderCells(borders.north(), height, palette, sealCaves);
        int[] south = borderCells(borders.south(), height, palette, sealCaves);
        markKnownAir(cells, AREA);
        boolean[] grounded = new boolean[AREA];
        int lowest = (bottom >> level) * AREA;
        int[] top = new int[AREA]; // height of the topmost cell of a column that is not air, -1 for none
        for (int column = 0; column < AREA; column++) {
            int y = height - 1;
            while (y >= 0 && palette.kind[block(cells[y * AREA + column])] == KIND_AIR) y--;
            top[column] = y;
            grounded[column] = palette.kind[block(cells[lowest + column])] == KIND_OPAQUE;
        }

        QuadSink opaque = new QuadSink();
        QuadSink transparent = new QuadSink();
        long[] mask = new long[Math.max(AREA, SIZE * height)];
        int scale = 1 << level;
        opaque.sea = transparent.sea = sea;
        opaque.scale = transparent.scale = scale;

        // ---- +Y / -Y: slices along y, mask over (z, x) -------------------------------------------------
        for (int y = 0; y < height; y++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                int ny = y + sign;
                boolean maskAny = false;
                for (int x = 0; x < SIZE; x++) {
                    for (int z = 0; z < SIZE; z++) {
                        int index = (y * SIZE + z) * SIZE + x;
                        int self = cells[index];
                        long key = 0L;
                        // Below the stack lies unloaded/out-of-world space: never emit a floor there.
                        // Above the stack is open air.
                        if (self != 0 && ny >= 0) {
                            int other = ny >= height ? 0 : cells[(ny * SIZE + z) * SIZE + x];
                            if (faceVisible(self, other, palette)) {
                                key = faceKey(self, sign > 0 ? UP : DOWN, y + 1 < height ? cells[index + AREA] : 0,
                                        y >= top[index & AREA - 1], palette);
                            }
                        }
                        // u = z, v = x  (z × x = +y)
                        mask[x * SIZE + z] = key;
                        maskAny |= key != 0L;
                    }
                }
                if (maskAny) {
                    emitMask(mask, SIZE, SIZE, 1, sign, y + (sign > 0 ? 1 : 0), scale, opaque, transparent);
                }
            }
        }

        // ---- +X / -X: slices along x, mask over (y, z) -------------------------------------------------
        for (int x = 0; x < SIZE; x++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                int nx = x + sign;
                int[] plane = nx < 0 ? west : nx >= SIZE ? east : null;
                boolean maskAny = false;
                for (int z = 0; z < SIZE; z++) {
                    for (int y = 0; y < height; y++) {
                        int index = (y * SIZE + z) * SIZE + x;
                        int self = cells[index];
                        long key = 0L;
                        if (self != 0) {
                            int other;
                            if (plane != null) {
                                other = plane[y * SIZE + z];
                            } else if (nx < 0 || nx >= SIZE) {
                                other = 0;
                            } else {
                                other = cells[(y * SIZE + z) * SIZE + nx];
                            }
                            int column = index & AREA - 1;
                            boolean dataEnds = other == 0 && grounded[column];
                            if (sideVisible(self, other, dataEnds, palette)) {
                                // Deep down, the wall where the data ends is nothing but rock: one large quad.
                                int shown = dataEnds && y < top[column] - CAVE_DEPTH ? rock : self;
                                key = faceKey(shown, sign > 0 ? EAST : WEST, y + 1 < height ? cells[index + AREA] : 0,
                                        false, palette);
                            }
                        }
                        // u = y, v = z  (y × z = +x)
                        mask[z * height + y] = key;
                        maskAny |= key != 0L;
                    }
                }
                if (maskAny) {
                    emitMask(mask, height, SIZE, 0, sign, x + (sign > 0 ? 1 : 0), scale, opaque, transparent);
                }
            }
        }

        // ---- +Z / -Z: slices along z, mask over (x, y) -------------------------------------------------
        for (int z = 0; z < SIZE; z++) {
            for (int sign = -1; sign <= 1; sign += 2) {
                int nz = z + sign;
                int[] plane = nz < 0 ? north : nz >= SIZE ? south : null;
                boolean maskAny = false;
                for (int y = 0; y < height; y++) {
                    for (int x = 0; x < SIZE; x++) {
                        int index = (y * SIZE + z) * SIZE + x;
                        int self = cells[index];
                        long key = 0L;
                        if (self != 0) {
                            int other;
                            if (plane != null) {
                                other = plane[y * SIZE + x];
                            } else if (nz < 0 || nz >= SIZE) {
                                other = 0;
                            } else {
                                other = cells[(y * SIZE + nz) * SIZE + x];
                            }
                            int column = index & AREA - 1;
                            boolean dataEnds = other == 0 && grounded[column];
                            if (sideVisible(self, other, dataEnds, palette)) {
                                // Deep down, the wall where the data ends is nothing but rock: one large quad.
                                int shown = dataEnds && y < top[column] - CAVE_DEPTH ? rock : self;
                                key = faceKey(shown, sign > 0 ? SOUTH : NORTH, y + 1 < height ? cells[index + AREA] : 0,
                                        false, palette);
                            }
                        }
                        // u = x, v = y  (x × y = +z)
                        mask[y * SIZE + x] = key;
                        maskAny |= key != 0L;
                    }
                }
                if (maskAny) {
                    emitMask(mask, SIZE, height, 2, sign, z + (sign > 0 ? 1 : 0), scale, opaque, transparent);
                }
            }
        }
        return new Result(opaque.toArray(), transparent.toArray());
    }

    /**
     * Turn air that cannot be reached from the open sky into solid rock.
     *
     * <p>A distant-terrain proxy only ever needs the outside of the world. Without this, every cave
     * system inside the selected radius is meshed in full: in ordinary terrain that is several times
     * the area of the visible surface, all of it BVH memory, build time and traversal cost for geometry
     * no ray from the outside can usefully see.
     *
     * <p>Reachability is a flood fill through air and translucent matter (so windows do not seal a
     * room, and water does not seal what is above it), seeded from the top of the stack and from side
     * air that is near its own column's surface (within {@link #CAVE_DEPTH} voxels). Anything genuinely
     * open to the sky inside the cell, such as a ravine or a shaft, is reached and kept; pockets with no
     * opening, and tunnels that only continue into a neighbouring cell deep underground, are not.
     * Everything not reached is filled; the result stays watertight because a filled voxel that borders
     * reachable air simply shows a rock face there.
     *
     * <p>Air under an overhang or a floating island stays connected sideways to open air and is kept,
     * as long as the open side lies within the same cell.
     */
    static void sealEnclosedAir(int[] cells, int height, Borders borders, Palette palette, int fill) {
        int[] top = new int[AREA];
        int lowestSurface = Integer.MAX_VALUE;
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                int y = height - 1;
                while (y >= 0 && palette.kind[block(cells[(y * SIZE + z) * SIZE + x])] == KIND_AIR) y--;
                top[z * SIZE + x] = y; // -1: nothing in this column
                lowestSurface = Math.min(lowestSurface, y);
            }
        }
        int floor = Math.max(0, lowestSurface - CAVE_DEPTH);

        boolean[] reached = new boolean[cells.length];
        int[] queue = new int[cells.length];
        int head = 0;
        int tail = 0;
        // Open sky: the whole top layer of the stack.
        for (int i = (height - 1) * AREA; i < height * AREA; i++) {
            if (passable(cells[i], palette)) {
                reached[i] = true;
                queue[tail++] = i;
            }
        }
        // Side air continues into the neighbouring cell. Only air near the surface of its own column is
        // trusted to be open; a deep tunnel crossing the border is sealed here and shows a rock face
        // towards the neighbour instead.
        for (int w = 0; w < SIZE; w++) {
            tail = seedBorderColumn(cells, reached, queue, tail, height, floor, top, 0, w, borders.west(), w, palette);
            tail = seedBorderColumn(cells, reached, queue, tail, height, floor, top, SIZE - 1, w, borders.east(), w, palette);
            tail = seedBorderColumn(cells, reached, queue, tail, height, floor, top, w, 0, borders.north(), w, palette);
            tail = seedBorderColumn(cells, reached, queue, tail, height, floor, top, w, SIZE - 1, borders.south(), w, palette);
        }
        while (head < tail) {
            int index = queue[head++];
            int x = index & 31;
            int z = (index >> 5) & 31;
            int y = index >> 10;
            if (x > 0) tail = visit(cells, reached, queue, tail, index - 1, palette);
            if (x < SIZE - 1) tail = visit(cells, reached, queue, tail, index + 1, palette);
            if (z > 0) tail = visit(cells, reached, queue, tail, index - SIZE, palette);
            if (z < SIZE - 1) tail = visit(cells, reached, queue, tail, index + SIZE, palette);
            if (y < height - 1) tail = visit(cells, reached, queue, tail, index + AREA, palette);
            if (y > floor) tail = visit(cells, reached, queue, tail, index - AREA, palette);
        }
        for (int i = 0; i < cells.length; i++) {
            if (!reached[i] && palette.kind[block(cells[i])] == KIND_AIR) cells[i] = fill;
        }
    }

    private static boolean passable(int cell, Palette palette) {
        return palette.kind[block(cell)] != KIND_OPAQUE;
    }

    private static int visit(int[] cells, boolean[] reached, int[] queue, int tail, int index, Palette palette) {
        if (!reached[index] && passable(cells[index], palette)) {
            reached[index] = true;
            queue[tail++] = index;
        }
        return tail;
    }

    /** Seed the passable voxels of one side column whose outside neighbour is passable too. */
    private static int seedBorderColumn(int[] cells, boolean[] reached, int[] queue, int tail, int height,
                                        int floor, int[] top, int x, int z, long[][] plane, int planeW,
                                        Palette palette) {
        int from = Math.max(floor, top[z * SIZE + x] - CAVE_DEPTH);
        for (int y = Math.max(0, from); y < height; y++) {
            int index = (y * SIZE + z) * SIZE + x;
            if (reached[index] || !passable(cells[index], palette)) continue;
            if (!passable(borderCell(plane, y, planeW, palette), palette)) continue;
            reached[index] = true;
            queue[tail++] = index;
        }
        return tail;
    }

    /** How far into a flooded cave one can see from the open water, in blocks. */
    private static final int FLOODED_CAVE_REACH = 4;

    /**
     * Turn water in caves into rock, for the same reason: it is seen through, so all of its walls would be meshed. Water
     * is open when nothing but water is between it and air or ice above, or when open water is near.
     *
     * @param area  cells per layer; 6 neighbours for a volume, 4 for a border plane
     * @param reach in voxels
     */
    private static void sealFloodedCaves(int[] cells, int area, int height, Palette palette, int fill, int reach) {
        boolean volume = area == AREA;
        byte[] steps = null; // of water: how far open water may be from here on, plus 1
        for (int column = 0; column < area; column++) {
            boolean open = true;
            for (int i = (height - 1) * area + column; i >= 0; i -= area) {
                int block = block(cells[i]);
                if (palette.material[block] != MATERIAL_WATER) {
                    open = palette.kind[block] != KIND_OPAQUE;
                    continue;
                }
                if (steps == null) steps = new byte[cells.length];
                if (open) steps[i] = (byte) (reach + 1);
            }
        }
        if (steps == null) return;
        for (int left = reach; left > 0; left--) {
            for (int i = 0; i < cells.length; i++) {
                if (steps[i] != 0 || palette.material[block(cells[i])] != MATERIAL_WATER) continue;
                int x = i % SIZE;
                int z = i / SIZE % SIZE;
                if (x > 0 && steps[i - 1] > left || x < SIZE - 1 && steps[i + 1] > left
                        || i >= area && steps[i - area] > left || i < cells.length - area && steps[i + area] > left
                        || volume && (z > 0 && steps[i - SIZE] > left || z < SIZE - 1 && steps[i + SIZE] > left)) {
                    steps[i] = (byte) left;
                }
            }
        }
        for (int i = 0; i < cells.length; i++) {
            if (steps[i] == 0 && palette.material[block(cells[i])] == MATERIAL_WATER) cells[i] = fill;
        }
    }

    /** The voxels of a border, {@code y * 32 + w}. */
    private static int[] borderCells(long[][] plane, int height, Palette palette, boolean sealCaves) {
        int[] cells = new int[height * SIZE];
        for (int y = 0; y < height; y++) {
            for (int w = 0; w < SIZE; w++) cells[y * SIZE + w] = borderCell(plane, y, w, palette);
        }
        markKnownAir(cells, SIZE);
        if (sealCaves) sealFloodedCaves(cells, SIZE, height, palette, palette.kind.length - 1, 1);
        return cells;
    }

    /** The voxel at stacked height {@code y}, in-plane coordinate {@code w}, of a border. */
    private static int borderCell(long[][] plane, int y, int w, Palette palette) {
        int section = y >> 5;
        if (plane == null || section >= plane.length) return 0;
        long[] data = plane[section];
        if (data == null) return 0;
        long id = data[(y & 31) * SIZE + w];
        return id == 0L ? 0 : cell(id, palette);
    }

    /**
     * Greedily merge a {@code uSize × vSize} mask (indexed {@code v * uSize + u}) into rectangles and emit
     * them on the plane {@code axis = plane}. The in-plane axes are chosen so that u × v is the positive
     * normal axis: X → (y, z), Y → (z, x), Z → (x, y). The mask is consumed.
     */
    private static void emitMask(long[] mask, int uSize, int vSize, int axis, int sign, int plane, int scale,
                                 QuadSink opaque, QuadSink transparent) {
        for (int v = 0; v < vSize; v++) {
            int row = v * uSize;
            for (int u = 0; u < uSize; ) {
                long key = mask[row + u];
                if (key == 0L) {
                    u++;
                    continue;
                }
                int width = 1;
                while (u + width < uSize && mask[row + u + width] == key) width++;
                int heightRun = 1;
                grow:
                while (v + heightRun < vSize) {
                    int next = (v + heightRun) * uSize + u;
                    for (int i = 0; i < width; i++) {
                        if (mask[next + i] != key) break grow;
                    }
                    heightRun++;
                }
                for (int dv = 0; dv < heightRun; dv++) {
                    int clear = (v + dv) * uSize + u;
                    Arrays.fill(mask, clear, clear + width, 0L);
                }
                QuadSink sink = (key >>> 28 & 3L) == KIND_TRANSLUCENT ? transparent : opaque;
                sink.add(axis, sign, plane * scale, u * scale, (u + width) * scale, v * scale,
                        (v + heightRun) * scale, key);
                u += width;
            }
        }
    }

    /** Growable little-endian quad buffer. */
    private static final class QuadSink {
        private byte[] bytes = new byte[QUAD_BYTES * 64];
        private int size;
        private int sea;
        private int scale;

        void add(int axis, int sign, int plane, int u0, int u1, int v0, int v1, long key) {
            if (size + QUAD_BYTES > bytes.length) {
                bytes = Arrays.copyOf(bytes, Math.max(bytes.length * 2, size + QUAD_BYTES));
            }
            // Counter-clockwise seen from outside, so (p1 - p0) × (p2 - p0) is the outward normal.
            if (sign > 0) {
                vertex(0, axis, plane, u0, v0, key);
                vertex(1, axis, plane, u1, v0, key);
                vertex(2, axis, plane, u1, v1, key);
                vertex(3, axis, plane, u0, v1, key);
            } else {
                vertex(0, axis, plane, u0, v0, key);
                vertex(1, axis, plane, u0, v1, key);
                vertex(2, axis, plane, u1, v1, key);
                vertex(3, axis, plane, u1, v0, key);
            }
            int flags = (key & KEY_WET) != 0L ? DhQuadLayout.FLAG_WET : 0;
            DhQuadLayout.setLook(bytes, size, (int) (key >>> 32) & 0xFFFFFF, flags);
            if ((key & KEY_LOW_TOP) != 0L && (axis != 1 || sign > 0)) {
                lowerTop(axis == 0 ? u1 : axis == 1 ? plane : v1);
            }
            size += QUAD_BYTES;
        }

        /** The surface of water is a ninth of a block lower than the block it is in. */
        private void lowerTop(int y) {
            int block = sea >= y - scale && sea < y ? sea : y - 1;
            for (int p = size; p < size + QUAD_BYTES; p += 16) {
                if ((bytes[p + 2] & 0xFF | (bytes[p + 3] & 0xFF) << 8) != y) continue;
                putU16(p + 2, block);
                bytes[p + 14] = (byte) 228;
            }
        }

        private void vertex(int index, int axis, int plane, int u, int v, long key) {
            int x;
            int y;
            int z;
            switch (axis) {
                case 0 -> { x = plane; y = u; z = v; }
                case 1 -> { y = plane; z = u; x = v; }
                default -> { z = plane; x = u; y = v; }
            }
            int p = size + index * 16;
            putU16(p, x);
            putU16(p + 2, y);
            putU16(p + 4, z);
            int material = (int) (key >>> 24) & 0xF;
            // DhQuadLayout: block light in the high nibble of byte 6, no flags, no sub-block offset.
            bytes[p + 6] = (byte) (materialLight(material) << 4);
            bytes[p + 7] = 0;
            bytes[p + 8] = (byte) (key >>> 16);
            bytes[p + 9] = (byte) (key >>> 8);
            bytes[p + 10] = (byte) key;
            bytes[p + 11] = materialAlpha(key);
            bytes[p + 12] = (byte) material;
            bytes[p + 13] = 0;
            bytes[p + 14] = 0;
            bytes[p + 15] = 0;
        }

        private void putU16(int offset, int value) {
            bytes[offset] = (byte) value;
            bytes[offset + 1] = (byte) (value >>> 8);
        }

        byte[] toArray() {
            return size == 0 ? new byte[0] : Arrays.copyOf(bytes, size);
        }
    }

    /** DH-style mini-material ids understood by the LOD proxy; only the ones this mesher emits. */
    public static final byte MATERIAL_UNKNOWN = 0;
    public static final byte MATERIAL_LEAVES = 1;
    public static final byte MATERIAL_STONE = 2;
    public static final byte MATERIAL_WOOD = 3;
    public static final byte MATERIAL_METAL = 4;
    public static final byte MATERIAL_DIRT = 5;
    public static final byte MATERIAL_LAVA = 6;
    public static final byte MATERIAL_SNOW = 8;
    public static final byte MATERIAL_SAND = 9;
    public static final byte MATERIAL_WATER = 12;
    public static final byte MATERIAL_GRASS = 13;
    public static final byte MATERIAL_ILLUMINATED = 15;

    private static byte materialAlpha(long key) {
        // Opaque matter is fully covered; translucent glass-like matter carries a moderate coverage that
        // the proxy converts into a thin-glass interface. Water ignores alpha entirely.
        return (key >>> 28 & 3L) == KIND_TRANSLUCENT ? (byte) 110 : (byte) 255;
    }

    private static int materialLight(int material) {
        return material == MATERIAL_LAVA || material == MATERIAL_ILLUMINATED ? 15 : 0;
    }
}
