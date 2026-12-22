package dev.comfyfluffy.caustica.rt;

import java.util.concurrent.CompletableFuture;
import java.util.stream.IntStream;

/**
 * The noise behind the volumetric clouds, computed once on the CPU and read by the shaders as textures.
 *
 * <p>{@code shaders/world/clouds.slang} asks for the cloud density up to a few hundred times along one ray
 * that meets a cloud. Working the noise out on the spot took dozens of hashes and a search for the nearest
 * cell point every time, and that was nearly all the clouds cost. None of it depends on the frame, so it is
 * kept in three tables:
 *
 * <ul>
 *   <li><b>Two lattice tables</b> hold the random value of every cell of the 2D fields (weather, formation
 *       thickness and base, crown height, warp), four fields to a texel. The shader places its sample so that
 *       the texture unit's straight blend between four cells becomes the smoothstep blend of value noise.</li>
 *   <li><b>The shape volume</b> holds one period of the 3D noise: the Perlin-Worley shape in the first
 *       channel, the distance the erosion carves with in the second.</li>
 * </ul>
 *
 * <p>All of it repeats seamlessly: every lattice wraps at the edge of its table.
 */
final class RtCloudNoise {
    /** Side of a lattice table in cells: {@code CLOUD_PERIOD_CELLS} in clouds.slang. */
    static final int LATTICE_SIZE = 1024;
    /** Blocks after which the shape volume repeats: {@code CLOUD_VOLUME_*_BLOCKS} in clouds.slang. */
    static final int VOLUME_XZ_BLOCKS = 384;
    static final int VOLUME_Y_BLOCKS = 48;
    /**
     * Texels of the shape volume. At 1.5 blocks wide and 1 block tall the finest lobes (6 x 4 blocks) span
     * four of them, and 256 is the largest side every Vulkan device offers for a 3D texture.
     */
    static final int VOLUME_XZ = 256;
    static final int VOLUME_Y = 48;

    /**
     * Cell offsets of the four fields in each lattice table, so that fields read from the same place are
     * unrelated. cloudColumn and cloudVolumeDensity in clouds.slang say which channel is which field.
     */
    private static final int[][] LATTICE_A = {{0, 0}, {41, 17}, {53, 97}, {11, 11}};
    private static final int[][] LATTICE_B = {{29, 29}, {17, 41}, {7, 31}, {29, 13}};

    // The 3D shape, in blocks per cell. All cells are flatter than they are wide, or as tall as wide at most:
    // that makes the billows round and oblate instead of vertical columns.
    /** Value noise, two octaves: the large rounded silhouette of a mass. */
    static final int BROAD_XZ = 24;
    static final int BROAD_Y = 12;
    /** Distance to the nearest cell point, inverted, two octaves: cauliflower billows and the creases between. */
    static final int LOBE_XZ = 12;
    static final int LOBE_Y = 8;
    /** The same distance, one octave: what the erosion thins the shell of a cloud with. */
    static final int DETAIL_XZ = 12;
    static final int DETAIL_Y = 12;
    /** Share of the lobes in the shape: 0 = only the broad silhouette, 1 = only the lobes. */
    static final double LOBE_MIX = 0.50;
    // Weight of the second octave relative to the first.
    static final double BROAD_SECOND_OCTAVE = 0.45;
    static final double LOBE_SECOND_OCTAVE = 0.38;

    /** Neighbouring cells in the order the nearest point is most likely found. */
    private static final int[] NEAREST_FIRST = {0, -1, 1};

    /** The background computation {@link #prepare} started, until {@link #take} collects it. */
    private static CompletableFuture<Tables> pending;

    /** The lattice tables as RGBA8 rows and the shape volume as RG8, x fastest, then y, then z. */
    record Tables(byte[] latticeA, byte[] latticeB, byte[] volume) {
    }

    private RtCloudNoise() {
    }

    /** Starts computing the tables in the background, which takes about a second of processor time. */
    static synchronized void prepare() {
        if (pending == null) {
            pending = CompletableFuture.supplyAsync(
                    () -> new Tables(lattice(LATTICE_A), lattice(LATTICE_B), volume()));
        }
    }

    /**
     * The tables, waiting for them if necessary. They are megabytes that only the upload needs, so they are
     * not kept.
     */
    static synchronized Tables take() {
        prepare();
        Tables tables = pending.join();
        pending = null;
        return tables;
    }

    private static byte[] lattice(int[][] offsets) {
        byte[] table = new byte[LATTICE_SIZE * LATTICE_SIZE * 4];
        IntStream.range(0, LATTICE_SIZE).parallel().forEach(y -> {
            int at = y * LATTICE_SIZE * 4;
            for (int x = 0; x < LATTICE_SIZE; x++) {
                for (int[] offset : offsets) {
                    int cellX = x + offset[0] & LATTICE_SIZE - 1;
                    int cellY = y + offset[1] & LATTICE_SIZE - 1;
                    table[at++] = (byte) (hash(cellX, cellY, 0) >>> 16);
                }
            }
        });
        return table;
    }

    private static byte[] volume() {
        ValueLattice broad = new ValueLattice(BROAD_XZ, BROAD_Y, 0);
        ValueLattice broadFine = new ValueLattice(BROAD_XZ / 2, BROAD_Y / 2, 1);
        PointLattice lobe = new PointLattice(LOBE_XZ, LOBE_Y, 2);
        PointLattice lobeFine = new PointLattice(LOBE_XZ / 2, LOBE_Y / 2, 3);
        PointLattice detail = new PointLattice(DETAIL_XZ, DETAIL_Y, 4);
        byte[] volume = new byte[VOLUME_XZ * VOLUME_Y * VOLUME_XZ * 2];
        double texelXz = (double) VOLUME_XZ_BLOCKS / VOLUME_XZ;
        double texelY = (double) VOLUME_Y_BLOCKS / VOLUME_Y;
        IntStream.range(0, VOLUME_XZ).parallel().forEach(k -> {
            int at = k * VOLUME_Y * VOLUME_XZ * 2;
            double z = (k + 0.5) * texelXz;
            for (int j = 0; j < VOLUME_Y; j++) {
                double y = (j + 0.5) * texelY;
                for (int i = 0; i < VOLUME_XZ; i++) {
                    double x = (i + 0.5) * texelXz;
                    double silhouette = (broad.at(x, y, z) + broadFine.at(x, y, z) * BROAD_SECOND_OCTAVE)
                            / (1.0 + BROAD_SECOND_OCTAVE);
                    double billows = 1.0 - (lobe.nearest(x, y, z) + lobeFine.nearest(x, y, z) * LOBE_SECOND_OCTAVE)
                            / (1.0 + LOBE_SECOND_OCTAVE);
                    volume[at++] = unorm(silhouette + (billows - silhouette) * LOBE_MIX);
                    volume[at++] = unorm(detail.nearest(x, y, z));
                }
            }
        });
        return volume;
    }

    /** A value in [0, 1] as a texture byte. */
    private static byte unorm(double value) {
        return (byte) Math.round(value * 255.0);
    }

    /** An integer mix of a cell's coordinates; with z = 0 the same as cloudHash in clouds.slang. */
    private static int hash(int x, int y, int z) {
        int h = x * 374761393 + y * 668265263 + z * 1442695041;
        h = (h ^ h >>> 13) * 1274126177;
        return h ^ h >>> 16;
    }

    /** The cells of one lattice of the shape volume, which wraps where the volume repeats. */
    private abstract static class Lattice {
        final int cellXz;
        final int cellY;
        private final int cellsXz;
        private final int cellsY;

        Lattice(int cellXz, int cellY) {
            this.cellXz = cellXz;
            this.cellY = cellY;
            this.cellsXz = VOLUME_XZ_BLOCKS / cellXz;
            this.cellsY = VOLUME_Y_BLOCKS / cellY;
        }

        final int index(int x, int y, int z) {
            return (wrap(z, cellsXz) * cellsY + wrap(y, cellsY)) * cellsXz + wrap(x, cellsXz);
        }

        /** Every place looked up lies in the volume, so a cell next to it is outside by one at most. */
        private static int wrap(int cell, int cells) {
            return cell < 0 ? cell + cells : cell >= cells ? cell - cells : cell;
        }

        /** Random bits for every cell; {@code salt} keeps lattices of the same size unrelated. */
        final int[] hashes(int salt) {
            int[] hashes = new int[cellsXz * cellsY * cellsXz];
            for (int z = 0; z < cellsXz; z++) {
                for (int y = 0; y < cellsY; y++) {
                    for (int x = 0; x < cellsXz; x++) {
                        hashes[index(x, y, z)] = hash(x + salt * 131, y + salt * 71, z + salt * 293);
                    }
                }
            }
            return hashes;
        }
    }

    /** Value noise: a random number in every cell corner, blended with a smoothstep. */
    private static final class ValueLattice extends Lattice {
        private final float[] values;

        ValueLattice(int cellXz, int cellY, int salt) {
            super(cellXz, cellY);
            int[] hashes = hashes(salt);
            values = new float[hashes.length];
            for (int i = 0; i < hashes.length; i++) {
                values[i] = (hashes[i] & 0xffffff) / 16777216f;
            }
        }

        /** The noise at a place in blocks, in [0, 1). */
        double at(double x, double y, double z) {
            double px = x / cellXz;
            double py = y / cellY;
            double pz = z / cellXz;
            int ix = (int) Math.floor(px);
            int iy = (int) Math.floor(py);
            int iz = (int) Math.floor(pz);
            double ux = smooth(px - ix);
            double uy = smooth(py - iy);
            double uz = smooth(pz - iz);
            double near = lerp(lerp(value(ix, iy, iz), value(ix + 1, iy, iz), ux),
                    lerp(value(ix, iy + 1, iz), value(ix + 1, iy + 1, iz), ux), uy);
            double far = lerp(lerp(value(ix, iy, iz + 1), value(ix + 1, iy, iz + 1), ux),
                    lerp(value(ix, iy + 1, iz + 1), value(ix + 1, iy + 1, iz + 1), ux), uy);
            return lerp(near, far, uz);
        }

        private float value(int x, int y, int z) {
            return values[index(x, y, z)];
        }

        private static double smooth(double t) {
            return t * t * (3.0 - 2.0 * t);
        }

        private static double lerp(double a, double b, double t) {
            return a + (b - a) * t;
        }
    }

    /** Worley noise: one random point in every cell. */
    private static final class PointLattice extends Lattice {
        private final float[] points;

        PointLattice(int cellXz, int cellY, int salt) {
            super(cellXz, cellY);
            int[] hashes = hashes(salt);
            points = new float[hashes.length * 3];
            for (int i = 0; i < hashes.length; i++) {
                points[i * 3] = (hashes[i] & 255) / 255f;
                points[i * 3 + 1] = (hashes[i] >>> 8 & 255) / 255f;
                points[i * 3 + 2] = (hashes[i] >>> 16 & 255) / 255f;
            }
        }

        /**
         * Distance from a place in blocks to the nearest point, in cells and at most 1. A point can sit
         * anywhere in its cell, so the nearest may be in any of the 27 cells around the place; those that are
         * themselves farther than the nearest point so far are skipped.
         */
        double nearest(double x, double y, double z) {
            double px = x / cellXz;
            double py = y / cellY;
            double pz = z / cellXz;
            int ix = (int) Math.floor(px);
            int iy = (int) Math.floor(py);
            int iz = (int) Math.floor(pz);
            double best = 1.0;
            for (int oz : NEAREST_FIRST) {
                double gapZ = gap(pz - iz, oz);
                for (int oy : NEAREST_FIRST) {
                    double gapYz = gapZ + gap(py - iy, oy);
                    for (int ox : NEAREST_FIRST) {
                        if (gapYz + gap(px - ix, ox) >= best) {
                            continue;
                        }
                        int at = index(ix + ox, iy + oy, iz + oz) * 3;
                        double dx = ix + ox + points[at] - px;
                        double dy = iy + oy + points[at + 1] - py;
                        double dz = iz + oz + points[at + 2] - pz;
                        best = Math.min(best, dx * dx + dy * dy + dz * dz);
                    }
                }
            }
            return Math.sqrt(best);
        }

        /** Squared distance along one axis from {@code inCell} in [0, 1) to the cell {@code offset} cells on. */
        private static double gap(double inCell, int offset) {
            double gap = offset == 0 ? 0.0 : offset < 0 ? inCell : 1.0 - inCell;
            return gap * gap;
        }
    }
}
