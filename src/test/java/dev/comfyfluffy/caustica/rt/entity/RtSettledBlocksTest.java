package dev.comfyfluffy.caustica.rt.entity;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtSettledBlocksTest {
    private final RtSettledBlocks<String> blocks = new RtSettledBlocks<>();

    private List<String> drawn(long now, boolean missing) {
        List<String> drawn = new ArrayList<>();
        blocks.draw(now, pos -> missing, (pos, block) -> drawn.add(pos + block));
        return drawn;
    }

    @Test
    void drawnUntilTheTerrainHasThem() {
        blocks.settled(7L, "sand", 100L);
        assertEquals(List.of("7sand"), drawn(200L, true));
        assertEquals(List.of("7sand"), drawn(300L, true));
        assertEquals(List.of(), drawn(400L, false));
        assertEquals(List.of(), drawn(500L, true), "a later change of the section is none of its business");
        assertTrue(blocks.isEmpty());
    }

    @Test
    void neverForLong() {
        blocks.settled(7L, "sand", 0L);
        assertEquals(1, drawn(RtSettledBlocks.LONGEST_NANOS, true).size());
        assertEquals(0, drawn(RtSettledBlocks.LONGEST_NANOS + 1L, true).size());
    }

    @Test
    void aPistonsBlockArrivesOnce() {
        List<Long> arrived = new ArrayList<>();
        blocks.moving(1L);
        blocks.moving(2L);
        blocks.arrived(arrived::add);
        blocks.moving(2L);
        blocks.arrived(arrived::add);
        assertEquals(List.of(1L), arrived);
        blocks.arrived(arrived::add);
        blocks.arrived(arrived::add);
        assertEquals(List.of(1L, 2L), arrived);
    }

    @Test
    void anotherWorldStartsEmpty() {
        blocks.in("overworld");
        blocks.settled(7L, "sand", 0L);
        blocks.moving(1L);
        blocks.in("overworld");
        assertEquals(1, drawn(1L, true).size());
        blocks.in("nether");
        assertTrue(blocks.isEmpty());
    }
}
