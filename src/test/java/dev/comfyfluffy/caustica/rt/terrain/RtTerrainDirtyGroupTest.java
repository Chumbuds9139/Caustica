package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.terrain.RtSectionBuilder.PreparedSection;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionTable.SectionGeom;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain.DirtyGroup;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What becomes of the sections of one edit that are already built when the group they wait in ends. */
class RtTerrainDirtyGroupTest {
    private static final long BUILT = 1L;
    private static final long EMPTIED = 2L;

    private final Long2LongOpenHashMap lastResultToken = new Long2LongOpenHashMap();
    private final Long2ObjectOpenHashMap<SectionGeom> resident = new Long2ObjectOpenHashMap<>();
    private final LongOpenHashSet empty = new LongOpenHashSet();
    private final List<PreparedSection> prepared = new ArrayList<>();
    private final List<SectionGeom> removed = new ArrayList<>();
    private final List<PreparedSection> discarded = new ArrayList<>();

    private static PreparedSection built(long key) {
        return new PreparedSection(key, null, null, null, null, null, null, new int[4], 0, 0, 0, null);
    }

    private static SectionGeom shown(long key) {
        return new SectionGeom(key, null, null, null, new int[4], 0, 0, 0, null);
    }

    private static DirtyGroup group(PreparedSection built, long builtToken, long emptiedToken) {
        DirtyGroup group = new DirtyGroup(9L, 3, LongArrayList.of(BUILT, EMPTIED, 3L));
        assertFalse(group.hasFinishedMembers());
        group.prepared.add(built);
        group.preparedTokens.add(builtToken);
        group.emptyKeys.add(EMPTIED);
        group.emptyTokens.add(emptiedToken);
        assertTrue(group.hasFinishedMembers());
        return group;
    }

    private int publish(DirtyGroup group) {
        return group.publishFinished(lastResultToken, resident, empty, prepared, removed, discarded::add);
    }

    @Test
    void finishedMembersAreShownEvenIfTheGroupNeverCompletes() {
        SectionGeom before = shown(EMPTIED);
        resident.put(EMPTIED, before);
        empty.add(BUILT); // it had nothing before the edit, and breaking the group up put that note back
        lastResultToken.put(BUILT, 11L);
        lastResultToken.put(EMPTIED, 12L);
        PreparedSection built = built(BUILT);

        assertEquals(0, publish(group(built, 11L, 12L)));

        assertEquals(List.of(built), prepared);
        assertEquals(List.of(before), removed);
        assertFalse(resident.containsKey(EMPTIED));
        assertEquals(LongOpenHashSet.of(EMPTIED), empty);
        assertEquals(List.of(), discarded);
    }

    @Test
    void membersSomethingNewerHasDealtWithAreNot() {
        SectionGeom newer = shown(EMPTIED);
        resident.put(EMPTIED, newer);
        lastResultToken.put(EMPTIED, 20L); // rebuilt since; BUILT was evicted and has no token at all
        PreparedSection built = built(BUILT);

        assertEquals(2, publish(group(built, 11L, 12L)));

        assertEquals(List.of(), prepared);
        assertEquals(List.of(built), discarded);
        assertEquals(List.of(), removed);
        assertSame(newer, resident.get(EMPTIED));
        assertTrue(empty.isEmpty());
    }

    @Test
    void anEmptyResultTakesBackOlderGeometryOfTheSamePass() {
        PreparedSection older = built(BUILT);
        PreparedSection other = built(5L);
        prepared.add(older);
        prepared.add(other);

        RtTerrain.publishEmpty(BUILT, resident, empty, prepared, removed, discarded::add);

        assertEquals(List.of(other), prepared);
        assertEquals(List.of(older), discarded);
        assertTrue(empty.contains(BUILT));
    }
}
