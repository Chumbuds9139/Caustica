package dev.comfyfluffy.caustica.rt.entity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class FarBlockEntitySearchTest {
    /** A world of chunks holding named block entities, counting the chunks read. */
    private static final class World implements FarBlockEntitySearch.Source<String> {
        final Map<Long, String> blockEntities = new HashMap<>();
        int reads;
        int searches;

        void put(int cx, int cz, String name) {
            blockEntities.put(key(cx, cz), name);
        }

        void remove(int cx, int cz) {
            blockEntities.remove(key(cx, cz));
        }

        private static long key(int cx, int cz) {
            return ((long) cx << 32) ^ (cz & 0xffffffffL);
        }

        @Override
        public void searchStarted() {
            searches++;
        }

        @Override
        public void collect(int cx, int cz, List<String> out) {
            reads++;
            String name = blockEntities.get(key(cx, cz));
            if (name != null) {
                out.add(name);
            }
        }
    }

    private static final int RENDER_CHUNKS = 12;
    private static final int SIDE = 2 * (RENDER_CHUNKS + FarBlockEntitySearch.MARGIN_CHUNKS) + 1;
    private static final int FRAMES_PER_SEARCH =
            (SIDE + FarBlockEntitySearch.COLUMNS_PER_FRAME - 1) / FarBlockEntitySearch.COLUMNS_PER_FRAME;

    /** Advances until the running search completes; returns the frame it completed on. */
    private static long finishSearch(FarBlockEntitySearch<String> search, World world, long frame, int cx, int cz) {
        for (int i = 0; i < FRAMES_PER_SEARCH; i++) {
            search.advance(world, frame + i, cx, cz, RENDER_CHUNKS, world);
        }
        return frame + FRAMES_PER_SEARCH - 1;
    }

    @Test
    void onlyRenderersDrawnFurtherThanVanillasDefaultAreSearchedFor() {
        assertTrue(FarBlockEntitySearch.reachesPastSquare(true, 12 * 16), "beacon");
        assertTrue(FarBlockEntitySearch.reachesPastSquare(false, 256), "end gateway");
        assertFalse(FarBlockEntitySearch.reachesPastSquare(false, 64), "chest, sign, banner");
        assertTrue(FarBlockEntitySearch.reachesPastSquare(true, 2 * 16), "beacon at a small render distance");
    }

    @Test
    void squareIsInclusiveOnEverySide() {
        assertTrue(FarBlockEntitySearch.insideSquare(8, -8, 0, 0, 8));
        assertFalse(FarBlockEntitySearch.insideSquare(9, 0, 0, 0, 8));
        assertFalse(FarBlockEntitySearch.insideSquare(0, -9, 0, 0, 8));
        assertTrue(FarBlockEntitySearch.insideSquare(-3, 5, -1, 3, 2));
    }

    @Test
    void searchIsSpreadOverFramesAndCoversTheRenderDistanceWithMargin() {
        World world = new World();
        int edge = RENDER_CHUNKS + FarBlockEntitySearch.MARGIN_CHUNKS;
        world.put(edge, -edge, "corner beacon");
        world.put(edge + 1, 0, "beyond the margin");
        world.put(0, 0, "beacon under the player");
        FarBlockEntitySearch<String> search = new FarBlockEntitySearch<>();

        for (int i = 0; i < FRAMES_PER_SEARCH - 1; i++) {
            assertTrue(search.advance(world, i, 0, 0, RENDER_CHUNKS, world).isEmpty(), "nothing until the first search ends");
            assertTrue(world.reads <= (i + 1) * FarBlockEntitySearch.COLUMNS_PER_FRAME * SIDE);
        }
        List<String> found = search.advance(world, FRAMES_PER_SEARCH - 1, 0, 0, RENDER_CHUNKS, world);
        assertEquals(List.of("beacon under the player", "corner beacon"), found, "in column order");
        assertEquals(SIDE * SIDE, world.reads, "every chunk of the square read exactly once");
        assertEquals(1, world.searches);
    }

    @Test
    void lastResultIsKeptUntilTheNextSearchEnds() {
        World world = new World();
        world.put(5, 5, "beacon");
        FarBlockEntitySearch<String> search = new FarBlockEntitySearch<>();
        long frame = finishSearch(search, world, 0, 0, 0);
        int reads = world.reads;

        // Within the interval and one chunk away: no new search.
        for (long f = frame + 1; f < frame + FarBlockEntitySearch.SEARCH_FRAMES; f++) {
            assertEquals(List.of("beacon"), search.advance(world, f, 1, -1, RENDER_CHUNKS, world));
        }
        assertEquals(reads, world.reads);
        assertEquals(1, world.searches);

        // The interval runs out: a new search starts, and the old result stands until it ends.
        world.remove(5, 5);
        world.put(-4, 7, "new beacon");
        long start = frame + FarBlockEntitySearch.SEARCH_FRAMES;
        for (int i = 0; i < FRAMES_PER_SEARCH - 1; i++) {
            assertEquals(List.of("beacon"), search.advance(world, start + i, 0, 0, RENDER_CHUNKS, world));
        }
        assertEquals(List.of("new beacon"), search.advance(world, start + FRAMES_PER_SEARCH - 1, 0, 0, RENDER_CHUNKS, world));
        assertEquals(2, world.searches);
    }

    @Test
    void movingTwoChunksOrChangingTheRenderDistanceStartsANewSearch() {
        World world = new World();
        FarBlockEntitySearch<String> search = new FarBlockEntitySearch<>();
        long frame = finishSearch(search, world, 0, 0, 0);

        search.advance(world, frame + 1, FarBlockEntitySearch.MOVE_CHUNKS, 0, RENDER_CHUNKS, world);
        assertEquals(2, world.searches, "moved two chunks");
        frame = finishSearch(search, world, frame + 2, FarBlockEntitySearch.MOVE_CHUNKS, 0);

        search.advance(world, frame + 1, FarBlockEntitySearch.MOVE_CHUNKS, 0, RENDER_CHUNKS + 4, world);
        assertEquals(3, world.searches, "render distance changed");
    }

    @Test
    void aFrameCounterThatWentBackStartsANewSearch() {
        World world = new World();
        FarBlockEntitySearch<String> search = new FarBlockEntitySearch<>();
        long frame = finishSearch(search, world, 1000, 0, 0);

        search.advance(world, frame - 100, 0, 0, RENDER_CHUNKS, world);
        assertEquals(2, world.searches, "otherwise no timed search would run for 100 frames");
    }

    @Test
    void anotherWorldDropsTheOldResultAtOnce() {
        World overworld = new World();
        overworld.put(3, 3, "overworld beacon");
        World nether = new World();
        FarBlockEntitySearch<String> search = new FarBlockEntitySearch<>();
        long frame = finishSearch(search, overworld, 0, 0, 0);
        assertEquals(List.of("overworld beacon"), search.advance(overworld, frame + 1, 0, 0, RENDER_CHUNKS, overworld));

        assertTrue(search.advance(nether, frame + 2, 0, 0, RENDER_CHUNKS, nether).isEmpty());
        search.clear();
        assertTrue(search.advance(overworld, frame + 3, 0, 0, RENDER_CHUNKS, overworld).isEmpty(), "cleared");
    }
}
