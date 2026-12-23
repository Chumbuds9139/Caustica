package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtPrecipitation;
import java.util.Arrays;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/**
 * Where rain reaches the ground in one chunk: per column how high it gets down and whether the biome has
 * rain at all. Shared by every section of the chunk.
 *
 * <p>Walking over a chunk border starts hundreds of sections at once, so the render thread only copies the
 * heights ({@link #capture}). What follows from them is worked out by the first worker that asks.
 *
 * <p>Asking the biome once per column is what makes the wet film and the impact rings follow the biome map
 * instead of the camera: a snow biome and the rainy biome next to it are meshed in the same frame and each
 * keeps its own answer.
 */
final class RtRainColumns {
    /**
     * Columns known beyond each side of the chunk. It matches the largest live wetness-transition setting,
     * so a sheltered surface can blend toward a rain-exposed column across a chunk border.
     */
    static final int TRANSITION_RADIUS = 12;
    /** Shelter distance of everything beyond the largest selectable radius. */
    static final float OUT_OF_REACH = TRANSITION_RADIUS + 1.0f;
    static final int MAP_SIZE = 16 + 2 * TRANSITION_RADIUS;
    private static final float DISTANCE_INFINITY = 1.0e4f;
    private static final float DISTANCE_DIAGONAL = 1.41421356f;

    private final ClientLevel level;
    private final int minBlockX;
    private final int minBlockZ;
    /** Just above the highest block that stops rain, per column ({@link #index}). */
    private final int[] motionBlockingTopY;
    private final int lowestTopY;
    private final int highestTopY;
    /** The chunk's own columns, z major; null until somebody asks. */
    private boolean[] liquidRain;

    RtRainColumns(ClientLevel level, int chunkX, int chunkZ, int[] motionBlockingTopY) {
        this.level = level;
        this.minBlockX = chunkX << 4;
        this.minBlockZ = chunkZ << 4;
        this.motionBlockingTopY = motionBlockingTopY;
        this.lowestTopY = Arrays.stream(motionBlockingTopY).min().orElseThrow();
        this.highestTopY = Arrays.stream(motionBlockingTopY).max().orElseThrow();
    }

    /** Copy the heights of a chunk and of the columns around it. Render thread. */
    static RtRainColumns capture(ClientLevel level, int chunkX, int chunkZ) {
        int[] tops = new int[MAP_SIZE * MAP_SIZE];
        for (int cz = -1; cz <= 1; cz++) {
            for (int cx = -1; cx <= 1; cx++) {
                copyTops(level, chunkX + cx, chunkZ + cz, cx << 4, cz << 4, tops);
            }
        }
        return new RtRainColumns(level, chunkX, chunkZ, tops);
    }

    /** One of the nine chunks, as far as the map reaches into it. {@code x0}, {@code z0}: where it begins. */
    private static void copyTops(ClientLevel level, int chunkX, int chunkZ, int x0, int z0, int[] tops) {
        LevelChunk chunk = level.hasChunk(chunkX, chunkZ) ? level.getChunk(chunkX, chunkZ) : null;
        int minX = Math.max(x0, -TRANSITION_RADIUS);
        int minZ = Math.max(z0, -TRANSITION_RADIUS);
        int maxX = Math.min(x0, TRANSITION_RADIUS) + 16;
        int maxZ = Math.min(z0, TRANSITION_RADIUS) + 16;
        for (int z = minZ; z < maxZ; z++) {
            for (int x = minX; x < maxX; x++) {
                tops[index(x, z)] = chunk == null ? level.getMinY()
                        : chunk.getHeight(Heightmap.Types.MOTION_BLOCKING, x - x0, z - z0) + 1;
            }
        }
    }

    /** Column {@code x}, {@code z} counted from the chunk's corner; negative or above 15 for its neighbours. */
    static int index(int x, int z) {
        return (z + TRANSITION_RADIUS) * MAP_SIZE + x + TRANSITION_RADIUS;
    }

    /** Whether rain reaches a block at this height: it is the topmost motion-blocking one, or above it. */
    boolean isOpen(int x, int z, int blockY) {
        return blockY >= motionBlockingTopY[index(x, z)] - 1;
    }

    /**
     * Which of the chunk's columns get liquid rain, z major. Any thread: Minecraft's own chunk builders ask
     * for biomes on theirs too.
     */
    synchronized boolean[] liquidRain() {
        if (liquidRain == null) {
            boolean[] liquid = new boolean[16 * 16];
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    // The biome at THIS column decides whether its precipitation is liquid. Keeping the
                    // answer per column is the whole point: a taiga and the rainy forest beside it are
                    // sampled here in the same pass, each at its own surface height, so neither can borrow
                    // the other's weather — and no camera position participates in the decision at all.
                    int top = motionBlockingTopY[index(x, z)];
                    liquid[z * 16 + x] = RtPrecipitation.isLiquidRain(level, minBlockX + x, minBlockZ + z, top);
                }
            }
            liquidRain = liquid;
        }
        return liquidRain;
    }

    /**
     * For each of the chunk's columns, z major: the horizontal distance from a block at this height to the
     * nearest column where rain gets down to it.
     */
    void shelterDistances(int blockY, float[] out, int offset) {
        if (blockY >= highestTopY - 1) {
            Arrays.fill(out, offset, offset + 16 * 16, 0.0f); // no roof is that high
            return;
        }
        if (blockY < lowestTopY - 1) {
            Arrays.fill(out, offset, offset + 16 * 16, OUT_OF_REACH); // under all the ground around
            return;
        }
        float[] distance = new float[MAP_SIZE * MAP_SIZE];
        for (int i = 0; i < distance.length; i++) {
            // Heightmap values point just above the highest motion-blocking block, so this is the test of
            // isOpen. The field measures distance to the nearest OPEN column; the biome gate is a separate,
            // hard bit on the prim (see liquidRain), so shelter fades smoothly while a biome border does
            // not — which is what stops rings leaking a few blocks into the snow.
            distance[i] = blockY >= motionBlockingTopY[i] - 1 ? 0.0f : DISTANCE_INFINITY;
        }
        spread(distance);
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                float d = distance[index(x, z)];
                out[offset + z * 16 + x] = d <= TRANSITION_RADIUS ? d : OUT_OF_REACH;
            }
        }
    }

    /** Two-pass 8-neighbour chamfer transform: approximates Euclidean distance without a per-block scan. */
    private static void spread(float[] distance) {
        for (int z = 0; z < MAP_SIZE; z++) {
            for (int x = 0; x < MAP_SIZE; x++) {
                int i = z * MAP_SIZE + x;
                float d = distance[i];
                if (x > 0) {
                    d = Math.min(d, distance[i - 1] + 1.0f);
                }
                if (z > 0) {
                    d = Math.min(d, distance[i - MAP_SIZE] + 1.0f);
                    if (x > 0) {
                        d = Math.min(d, distance[i - MAP_SIZE - 1] + DISTANCE_DIAGONAL);
                    }
                    if (x + 1 < MAP_SIZE) {
                        d = Math.min(d, distance[i - MAP_SIZE + 1] + DISTANCE_DIAGONAL);
                    }
                }
                distance[i] = d;
            }
        }
        for (int z = MAP_SIZE - 1; z >= 0; z--) {
            for (int x = MAP_SIZE - 1; x >= 0; x--) {
                int i = z * MAP_SIZE + x;
                float d = distance[i];
                if (x + 1 < MAP_SIZE) {
                    d = Math.min(d, distance[i + 1] + 1.0f);
                }
                if (z + 1 < MAP_SIZE) {
                    d = Math.min(d, distance[i + MAP_SIZE] + 1.0f);
                    if (x + 1 < MAP_SIZE) {
                        d = Math.min(d, distance[i + MAP_SIZE + 1] + DISTANCE_DIAGONAL);
                    }
                    if (x > 0) {
                        d = Math.min(d, distance[i + MAP_SIZE - 1] + DISTANCE_DIAGONAL);
                    }
                }
                distance[i] = d;
            }
        }
    }
}
