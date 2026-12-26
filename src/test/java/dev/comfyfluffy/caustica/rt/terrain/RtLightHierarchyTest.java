package dev.comfyfluffy.caustica.rt.terrain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class RtLightHierarchyTest {
    @Test
    void buildsStableSectionRangesAndPowerWeightedLocalAliases() {
        float[] strongAndWeak = concat(light(1f, 1f), light(1f, 3f));
        float[] other = light(2f, 1f);

        RtLightHierarchy.Data data = RtLightHierarchy.build(List.of(
                new RtLightHierarchy.SectionInput(5, 4, 2, 1, other),
                new RtLightHierarchy.SectionInput(2, 1, 0, 0, strongAndWeak)
        ), List.of(), 16, 0, 0, () -> false);

        assertEquals(3, data.lightCount());
        assertEquals(0, data.sectionFirstLights()[2]);
        assertEquals(2, data.sectionLightCounts()[2]);
        assertEquals(2, data.sectionFirstLights()[5]);
        assertEquals(1, data.sectionLightCounts()[5]);

        // Section slot 2 has light powers 1 and 3.
        assertEquals(0.25, aliasProbability(data.localAliases(), 0, 2, 0), 1.0e-6);
        assertEquals(0.75, aliasProbability(data.localAliases(), 0, 2, 1), 1.0e-6);
        // Position is compacted into rebased world coordinates by the worker.
        int stride = RtLightHierarchy.GPU_FLOATS_PER_LIGHT;
        assertEquals(0f, data.packedLights()[0], 0f);
        assertEquals(48f, data.packedLights()[2 * stride], 0f);
        // Grid-relative section coordinates live in the record's final lane.
        assertPackedCoord(data.packedLights()[stride - 1], 2, 2, 2);
        assertPackedCoord(data.packedLights()[2 * stride + stride - 1], 5, 4, 3);
        assertEquals(1f / 6f, data.invGlobalPowerSum(), 1.0e-6f);
        assertEquals(3L * stride * Float.BYTES, data.lightBytes());
        assertEquals(3L * 8L, data.globalAliases().bytes());
    }

    @Test
    void lightGridAliasSpansEmbedSortedFlatLightRanges() {
        RtLightHierarchy.Data data = RtLightHierarchy.build(List.of(
                new RtLightHierarchy.SectionInput(9, 0, 0, 0, light(1f, 1f)),
                new RtLightHierarchy.SectionInput(3, 1, 0, 0, light(1f, 1f))
        ), List.of(), 0, 0, 0, () -> false);

        RtLightGrid.Data grid = data.grid();
        int cellX = -grid.originX() / 16;
        int cellY = -grid.originY() / 16;
        int cellZ = -grid.originZ() / 16;
        int centerCell = (cellZ * grid.dimY() + cellY) * grid.dimX() + cellX;
        int firstSpan = grid.cellOffsets()[centerCell];
        assertEquals(2, grid.cellCounts()[centerCell]);
        assertEquals(0, grid.spanFirstLights()[firstSpan]);
        assertEquals(1, grid.spanFirstLights()[firstSpan + 1]);
        assertEquals(1, grid.spanLightCounts()[firstSpan]);
        assertEquals(1, grid.spanLightCounts()[firstSpan + 1]);
        assertEquals(0.5, spanAliasProbability(grid, firstSpan, 2, 0), 1.0e-6);
        assertEquals(0.5, spanAliasProbability(grid, firstSpan, 2, 1), 1.0e-6);
        assertEquals(grid.spanFirstLights().length * 16L, grid.spanBytes());
    }

    @Test
    void mortonOrderOverridesUnrelatedStableSlotOrder() {
        RtLightHierarchy.Data data = RtLightHierarchy.build(List.of(
                new RtLightHierarchy.SectionInput(0, 8, 0, 0, light(1f, 1f)),
                new RtLightHierarchy.SectionInput(9, 0, 0, 0, light(1f, 1f))), List.of(), 0, 0, 0, () -> false);

        assertEquals(0, data.sectionFirstLights()[9]);
        assertEquals(1, data.sectionFirstLights()[0]);
    }

    @Test
    void packedRadianceRoundTripsRepresentativeHdrValues() {
        int packed = RtLightHierarchy.packR11G11B10(0.125f, 5.0f, 31.5f);
        assertEquals(0.125f, RtLightHierarchy.unpackUnsignedFloat(packed & 0x7ff, 6), 0.002f);
        assertEquals(5.0f, RtLightHierarchy.unpackUnsignedFloat((packed >>> 11) & 0x7ff, 6), 0.04f);
        assertEquals(31.5f, RtLightHierarchy.unpackUnsignedFloat((packed >>> 22) & 0x3ff, 5), 0.5f);
    }

    @Test
    void retainedGenerationCanBeTranslatedAcrossARebase() {
        List<RtLightHierarchy.SectionInput> sections = List.of(
                new RtLightHierarchy.SectionInput(0, 3, 0, 0, light(1f, 1f)));
        RtLightHierarchy.Data oldGeneration = RtLightHierarchy.build(sections, List.of(), 16, 0, 0, () -> false);
        RtLightHierarchy.Data rebuiltGeneration = RtLightHierarchy.build(sections, List.of(), 32, 0, 0, () -> false);

        float oldToCurrent = oldGeneration.rebaseX() - rebuiltGeneration.rebaseX();
        assertEquals(rebuiltGeneration.packedLights()[0],
                oldGeneration.packedLights()[0] + oldToCurrent, 0f);
        assertEquals(rebuiltGeneration.grid().originX(),
                oldGeneration.grid().originX() + oldToCurrent, 0f);
    }

    @Test
    void listsTheSectionsWhoseLampsDiffer() {
        float[] kept = light(1f, 1f);
        List<RtLightHierarchy.SectionInput> before = List.of(
                new RtLightHierarchy.SectionInput(0, 1, 2, 3, kept),
                new RtLightHierarchy.SectionInput(1, 4, 0, 0, light(1f, 1f)),
                new RtLightHierarchy.SectionInput(2, -5, 0, 0, light(1f, 1f)),
                new RtLightHierarchy.SectionInput(3, 6, -4, -7, light(1f, 1f)));
        List<RtLightHierarchy.SectionInput> after = List.of(
                new RtLightHierarchy.SectionInput(0, 1, 2, 3, kept),
                new RtLightHierarchy.SectionInput(9, 4, 0, 0, light(1f, 1f)), // the same lamps in another slot
                new RtLightHierarchy.SectionInput(2, -5, 0, 0, light(1f, 2f)), // brighter
                new RtLightHierarchy.SectionInput(3, 8, 0, 0, light(1f, 1f))); // new, and section 6 is gone

        assertArrayEquals(new int[]{-5, 0, 0, 8, 0, 0, 6, -4, -7},
                RtLightHierarchy.changedSections(before, after));
        assertArrayEquals(new int[0], RtLightHierarchy.changedSections(after, after));
        assertEquals(3 * 4, RtLightHierarchy.changedSections(List.of(), after).length);

        // The build marks them in the grid, whatever origin the coordinates are counted from.
        RtLightGrid.Data grid = RtLightHierarchy.build(after, before, 64, 0, 0, () -> false).grid();
        int x = (4 * 16 - 64 - grid.originX()) / 16;
        int row = (-grid.originZ() / 16 * grid.dimY() + -grid.originY() / 16) * grid.dimX();
        assertTrue(grid.changed().get(row + x + 2), "two sections from the change at 8");
        assertFalse(grid.changed().get(row + x), "three sections or more from every change");
    }

    @Test
    void lampsKeepTheirPlaceInTheListWhileOtherSectionsComeAndGo() {
        RtLightHierarchy.SectionInput first = new RtLightHierarchy.SectionInput(0, 0, 0, 0, lamps(3));
        RtLightHierarchy.SectionInput leaves = new RtLightHierarchy.SectionInput(1, 1, 0, 0, lamps(4));
        RtLightHierarchy.SectionInput last = new RtLightHierarchy.SectionInput(2, 2, 0, 0, lamps(2));
        RtLightHierarchy.Data before = build(List.of(first, leaves, last), Map.of());
        assertEquals(9, before.lightCount());

        RtLightHierarchy.SectionInput fits = new RtLightHierarchy.SectionInput(1, -3, 0, 0, lamps(3));
        RtLightHierarchy.SectionInput tooLarge = new RtLightHierarchy.SectionInput(4, -4, 0, 0, lamps(5));
        RtLightHierarchy.Data after = build(List.of(fits, first, last, tooLarge), before.places());
        assertEquals(before.sectionFirstLights()[0], after.sectionFirstLights()[0]);
        assertEquals(before.sectionFirstLights()[2], after.sectionFirstLights()[2]);
        assertEquals(3, after.sectionFirstLights()[1], "into the gap");
        assertEquals(9, after.sectionFirstLights()[4], "at the end");
        assertEquals(14, after.lightCount(), "with one place left free");

        // Nothing is ever picked in the free place, each lamp by its power, and each knows its own section.
        assertEquals(0.0, aliasProbability(after.globalAliases(), 0, 14, 6), 1.0e-6);
        int stride = RtLightHierarchy.GPU_FLOATS_PER_LIGHT;
        for (int lamp = 0; lamp < 14; lamp++) {
            if (lamp != 6) {
                assertEquals(1.0 / 13.0, aliasProbability(after.globalAliases(), 0, 14, lamp), 1.0e-6);
            }
        }
        int west = (-4 * 16 - after.grid().originX()) / 16;
        assertPackedCoord(after.packedLights()[9 * stride + stride - 1], west, -after.grid().originY() / 16,
                -after.grid().originZ() / 16);
        assertPackedCoord(after.packedLights()[2 * stride + stride - 1], west + 4, -after.grid().originY() / 16,
                -after.grid().originZ() / 16);
    }

    @Test
    void aListFullOfGapsIsLinedUpAnew() {
        RtLightHierarchy.SectionInput large = new RtLightHierarchy.SectionInput(0, 0, 0, 0, lamps(1000));
        RtLightHierarchy.SectionInput small = new RtLightHierarchy.SectionInput(1, 1, 0, 0, lamps(10));
        RtLightHierarchy.Data before = build(List.of(large, small), Map.of());
        assertEquals(1000, before.sectionFirstLights()[1]);
        RtLightHierarchy.Data after = build(List.of(small), before.places());
        assertEquals(10, after.lightCount());
        assertEquals(0, after.sectionFirstLights()[1]);
    }

    private static RtLightHierarchy.Data build(List<RtLightHierarchy.SectionInput> sections,
                                               Map<RtLightHierarchy.Place, RtLightHierarchy.Range> before) {
        return RtLightHierarchy.build(sections, List.of(), before, 0, 0, 0, () -> false);
    }

    private static float[] lamps(int count) {
        float[] lamps = new float[0];
        for (int i = 0; i < count; i++) {
            lamps = concat(lamps, light(1f, 1f));
        }
        return lamps;
    }

    @Test
    void theHistoryWordNamesTheListItReplaces() {
        RtLightGridManager.PublishedState empty = state(5L, 0, null);
        RtLightGridManager.PublishedState first = state(127L, 3, empty);
        RtLightGridManager.PublishedState second = state(130L, 4, first);
        assertEquals(5, empty.historyWord());
        assertEquals(127, first.historyWord(), "an empty list has no history to pass on");
        assertEquals(2 | 127 << 8 | 0x8000, second.historyWord());
        assertEquals(3, state(131L, 4, null).historyWord(), "no grid, no marks to go by");
    }

    private static RtLightGridManager.PublishedState state(long generation, int lights,
                                                           RtLightGridManager.PublishedState replaces) {
        return new RtLightGridManager.PublishedState(null, null, lights, 0f,
                0, 0, 0, 0, 0, 0, 0, 0, 0, generation, List.of(), Map.of(), replaces);
    }

    @Test
    void supersededBuildStopsCooperatively() {
        List<RtLightHierarchy.SectionInput> sections = List.of(
                new RtLightHierarchy.SectionInput(0, 0, 0, 0, light(1f, 1f)));

        assertThrows(CancellationException.class,
                () -> RtLightHierarchy.build(sections, List.of(), 0, 0, 0, () -> true));
    }

    private static float[] light(float area, float radiance) {
        float[] record = new float[RtLightCollector.FLOATS_PER_LIGHT];
        record[3] = area;
        record[16] = radiance;
        record[17] = radiance;
        record[18] = radiance;
        return record;
    }

    private static float[] concat(float[] a, float[] b) {
        float[] result = new float[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    private static double aliasProbability(RtLightHierarchy.AliasData data, int first, int count,
                                           int targetLocalIndex) {
        double probability = 0.0;
        for (int column = 0; column < count; column++) {
            int index = first + column;
            if (column == targetLocalIndex) probability += data.accept()[index] / count;
            if (data.aliasIndices()[index] == targetLocalIndex) {
                probability += (1.0 - data.accept()[index]) / count;
            }
        }
        return probability;
    }

    private static double spanAliasProbability(RtLightGrid.Data data, int first, int count,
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

    private static void assertPackedCoord(float packedFloat, int x, int y, int z) {
        int packed = Float.floatToRawIntBits(packedFloat);
        assertEquals(x, packed & 0x3ff);
        assertEquals(y, (packed >>> 10) & 0x3ff);
        assertEquals(z, (packed >>> 20) & 0x3ff);
    }
}
