package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtLightGridTest {
    private static final int[] NONE = {};

    @Test
    void materializesTheFullFiveCubedNeighborhoodWithoutUnlitResidencyInput() {
        List<RtLightGrid.SectionLights> sections = List.of(
                new RtLightGrid.SectionLights(7, 2, 0, 0, 0, 3.0));

        RtLightGrid.Data data = RtLightGrid.build(sections, NONE, 0, 0, 0, () -> false);

        assertEquals(125, data.populatedCells());
        assertEquals(-32, data.originX());
        assertEquals(5, data.dimX());
        assertEquals(125, data.cellCounts().length);
        assertEquals(125, Arrays.stream(data.cellCounts()).sum());
        assertEquals(125, data.spanFirstLights().length);
        for (int firstLight : data.spanFirstLights()) assertEquals(7, firstLight);
        for (int count : data.spanLightCounts()) assertEquals(2, count);
        for (float accept : data.spanAccept()) assertEquals(1f, accept, 0f);
        assertEquals(125L * 16L, data.spanBytes());
    }

    @Test
    void retainsEveryCandidateBeyondTheOldLimit() {
        RtLightGrid.Data data = RtLightGrid.build(
                List.of(new RtLightGrid.SectionLights(7, 1, 0, 0, 0, 96.0)), NONE, 0, 0, 0, () -> false);

        assertEquals(1, data.cellCounts()[0]);
        assertEquals(125, data.spanFirstLights().length);
        assertEquals(7, data.spanFirstLights()[0]);
        assertEquals(125, data.representedSections());
    }

    @Test
    void aliasColumnsReconstructExactSectionAndGlobalProbabilities() {
        RtLightGrid.Data data = RtLightGrid.build(List.of(
                new RtLightGrid.SectionLights(4, 1, 0, 0, 0, 1.0),
                new RtLightGrid.SectionLights(8, 1, 1, 0, 0, 3.0)), NONE, 0, 0, 0, () -> false);
        int x = -data.originX() / 16;
        int y = -data.originY() / 16;
        int z = -data.originZ() / 16;
        int cell = (z * data.dimY() + y) * data.dimX() + x;
        int first = data.cellOffsets()[cell];
        int count = data.cellCounts()[cell];

        assertEquals(2, count);
        assertEquals(0.25f, data.cellInvWeightSums()[cell], 1.0e-6f);
        assertEquals(0.25, aliasProbability(data, first, count, 4), 1.0e-6);
        assertEquals(0.75, aliasProbability(data, first, count, 8), 1.0e-6);
    }

    @Test
    void skipsGridWhenThereAreNoLights() {
        assertNull(RtLightGrid.build(List.of(new RtLightGrid.SectionLights(0, 1, 0, 0, 0, 0.0)),
                NONE, 0, 0, 0, () -> false));
    }

    /** Lamps at section x = 0 and x = 10, so the grid runs from x = -2 to 12 and from -2 to 2 across. */
    @Test
    void marksTheCellsWithinTwoSectionsOfAChange() {
        List<RtLightGrid.SectionLights> sections = List.of(
                new RtLightGrid.SectionLights(0, 1, 0, 0, 0, 1.0),
                new RtLightGrid.SectionLights(1, 1, 10, 0, 0, 1.0));

        RtLightGrid.Data same = RtLightGrid.build(sections, NONE, 0, 0, 0, () -> false);
        assertEquals(0, same.changed().cardinality());
        assertEquals(same.cellCounts()[0], same.packedCount(0));

        RtLightGrid.Data one = RtLightGrid.build(sections, new int[]{10, 0, 0}, 160, 0, 0, () -> false);
        assertEquals(125, one.changed().cardinality());
        for (int x = -2; x <= 12; x++) {
            int cell = cell(one, x, 0, 0);
            assertEquals(x >= 8, one.changed().get(cell), "x = " + x);
            assertEquals(x >= 8, one.packedCount(cell) < 0);
            assertEquals(one.cellCounts()[cell], one.packedCount(cell) & 0x7fffffff);
        }

        // Sections that left: one just outside the grid still touches it, one far away does not.
        RtLightGrid.Data gone = RtLightGrid.build(sections, new int[]{-3, 1, 0, 500, 0, 0}, 0, 0, 0, () -> false);
        assertTrue(gone.changed().get(cell(gone, -1, 0, 0)));
        assertFalse(gone.changed().get(cell(gone, 0, 0, 0)));
        assertFalse(gone.changed().get(cell(gone, -1, -2, 0)));
        assertEquals(2 * 4 * 5, gone.changed().cardinality());
    }

    private static int cell(RtLightGrid.Data data, int x, int y, int z) {
        return ((z + 2) * data.dimY() + (y + 2)) * data.dimX() + (x + 2);
    }

    private static double aliasProbability(RtLightGrid.Data data, int first, int count,
                                           int targetFirstLight) {
        double probability = 0.0;
        for (int column = 0; column < count; column++) {
            int span = first + column;
            if (data.spanFirstLights()[span] == targetFirstLight) {
                probability += data.spanAccept()[span] / count;
            }
            if (data.spanAliasFirstLights()[span] == targetFirstLight) {
                probability += (1.0 - data.spanAccept()[span]) / count;
            }
        }
        return probability;
    }
}
