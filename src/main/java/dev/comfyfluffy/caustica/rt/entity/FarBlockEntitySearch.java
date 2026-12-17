package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds the block entities that are drawn from further away than the square of chunks {@link RtEntities}
 * scans every frame: a beacon draws its beam out to the render distance and an end gateway out to 256
 * blocks, while the square reaches 8 chunks by default.
 *
 * <p>The loaded chunks out to the render distance are searched {@value #COLUMNS_PER_FRAME} columns per frame,
 * so a search never costs one frame much, and the last complete search is used until the next one finishes.
 * A new search starts every {@value #SEARCH_FRAMES} frames, once the player is {@value #MOVE_CHUNKS} chunks
 * from where the last one started, and when the world or the render distance changes. Free of game classes so
 * it can be unit tested; the caller reads the chunks.
 */
final class FarBlockEntitySearch<T> {
    /** Vanilla's default {@code BlockEntityRenderer.getViewDistance()}, in blocks. */
    static final int DEFAULT_VIEW_BLOCKS = 64;
    static final int SEARCH_FRAMES = 30;
    static final int COLUMNS_PER_FRAME = 8;
    static final int MOVE_CHUNKS = 2;
    /**
     * Chunks searched past the render distance, so the last complete search still covers the render distance
     * while the player walks the {@value #MOVE_CHUNKS} chunks that start the next one and the frames it takes.
     */
    static final int MARGIN_CHUNKS = MOVE_CHUNKS + 1;

    /** Reads one chunk for the search. */
    interface Source<T> {
        /** Called before the first chunk of each search. */
        default void searchStarted() {
        }

        /** Adds the block entities of chunk (cx, cz) that may reach past the square; nothing if it isn't loaded. */
        void collect(int cx, int cz, List<T> out);
    }

    private final ArrayList<T> found = new ArrayList<>();
    private final ArrayList<T> next = new ArrayList<>();
    private Object world;
    private long foundFrame;
    private int foundX;
    private int foundZ;
    private int foundRadius = -1;
    private int searchX;
    private int searchZ;
    private int searchRadius;
    private int searchColumn = -1; // -1 while no search is running

    /**
     * Whether a renderer is drawn further away than vanilla's default. Ones that aren't are left to the square,
     * so lowering its size still drops them.
     */
    static boolean reachesPastSquare(boolean renderedOffScreen, int viewBlocks) {
        return renderedOffScreen || viewBlocks > DEFAULT_VIEW_BLOCKS;
    }

    /** Whether chunk (cx, cz) is in the square of the given radius around chunk (centreX, centreZ). */
    static boolean insideSquare(int cx, int cz, int centreX, int centreZ, int radius) {
        return Math.abs(cx - centreX) <= radius && Math.abs(cz - centreZ) <= radius;
    }

    /** Runs this frame's share of the search and returns the last complete result (empty before the first). */
    List<T> advance(Object world, long frame, int playerCx, int playerCz, int renderChunks, Source<T> source) {
        if (world != this.world) {
            clear();
            this.world = world;
        }
        int radius = Math.max(0, renderChunks) + MARGIN_CHUNKS;
        if (searchColumn < 0) {
            if (radius == foundRadius && frame >= foundFrame && frame - foundFrame < SEARCH_FRAMES
                    && insideSquare(playerCx, playerCz, foundX, foundZ, MOVE_CHUNKS - 1)) {
                return found;
            }
            searchX = playerCx;
            searchZ = playerCz;
            searchRadius = radius;
            searchColumn = 0;
            next.clear();
            source.searchStarted();
        }
        int side = 2 * searchRadius + 1;
        int end = Math.min(side, searchColumn + COLUMNS_PER_FRAME);
        for (; searchColumn < end; searchColumn++) {
            int cx = searchX - searchRadius + searchColumn;
            for (int cz = searchZ - searchRadius; cz <= searchZ + searchRadius; cz++) {
                source.collect(cx, cz, next);
            }
        }
        if (searchColumn == side) {
            found.clear();
            found.addAll(next);
            next.clear();
            foundX = searchX;
            foundZ = searchZ;
            foundRadius = searchRadius;
            foundFrame = frame;
            searchColumn = -1;
        }
        return found;
    }

    /** Drops everything found, so no block entity of an old world is kept alive. */
    void clear() {
        found.clear();
        next.clear();
        world = null;
        foundRadius = -1;
        searchColumn = -1;
    }
}
