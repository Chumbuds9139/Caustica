package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionTable.SectionGeom;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A retired section that still carries the slot and instance index it once had must not be able to
 * release them after they were handed to its replacement.
 */
class RtSectionTableOwnershipTest {
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};

    private static SectionGeom geom(long key) {
        return new SectionGeom(key, null, null, null, new int[4], 0, 0, 0, null);
    }

    private static void publish(RtSectionTable table, Long2ObjectOpenHashMap<SectionGeom> resident,
                                LongOpenHashSet published, SectionGeom geom) {
        geom.slot = table.allocateSlot();
        geom.instanceIndex = table.instanceList.size();
        table.slots.set(geom.slot, geom);
        table.instanceList.add(new RtAccel.Instance(IDENTITY, 0L, geom.slot));
        resident.put(geom.key, geom);
        published.add(geom.key);
    }

    @Test
    void staleGeometryCannotReleaseItsSuccessorsSlot() {
        RtSectionTable table = new RtSectionTable();
        Long2ObjectOpenHashMap<SectionGeom> resident = new Long2ObjectOpenHashMap<>();
        LongOpenHashSet published = new LongOpenHashSet();
        SectionGeom first = geom(1L);
        SectionGeom other = geom(2L);
        publish(table, resident, published, first);
        publish(table, resident, published, other);

        // In-place replacement that (as the old code did) leaves the retired geometry's numbers intact.
        SectionGeom successor = geom(1L);
        successor.slot = first.slot;
        successor.instanceIndex = first.instanceIndex;
        table.slots.set(successor.slot, successor);
        resident.put(1L, successor);

        assertEquals(-1, table.removePublished(resident, published, first));

        assertEquals(2, table.instanceList.size());
        assertSame(successor, resident.get(1L));
        assertSame(successor, table.slots.get(successor.slot));
        assertTrue(table.freeSlots.isEmpty());
        assertTrue(published.contains(1L));
        assertEquals(-1, first.slot);
        assertEquals(-1, first.instanceIndex);

        // The rightful owner still releases normally.
        assertEquals(0, table.removePublished(resident, published, successor));
        assertEquals(1, table.instanceList.size());
        assertEquals(0, other.instanceIndex);
        assertEquals(1, table.freeSlots.size());
    }

    /**
     * The lamps of a section are kept by its slot. Unloading a chunk and digging a section empty both take
     * the section out of {@code resident} first; its lamps used to stay behind and go on lighting the place.
     */
    @Test
    void aSectionThatAlreadyLeftResidencyStillReportsTheSlotItGivesBack() {
        RtSectionTable table = new RtSectionTable();
        Long2ObjectOpenHashMap<SectionGeom> resident = new Long2ObjectOpenHashMap<>();
        LongOpenHashSet published = new LongOpenHashSet();
        SectionGeom first = geom(1L);
        SectionGeom second = geom(2L);
        publish(table, resident, published, first);
        publish(table, resident, published, second);

        resident.remove(2L);

        assertEquals(1, table.removePublished(resident, published, second));
        assertEquals(-1, table.removePublished(resident, published, second), "only once");
        assertEquals(1, table.instanceList.size());
        assertTrue(resident.containsKey(1L));
    }

    /** The hit shaders read these entries as five 64-bit words (Section in world_common.slang). */
    @Test
    void entriesAreLaidOutAsTheShadersReadThemAndClearedWithTheirSection() {
        RtSectionTable table = new RtSectionTable();
        Long2ObjectOpenHashMap<SectionGeom> resident = new Long2ObjectOpenHashMap<>();
        LongOpenHashSet published = new LongOpenHashSet();
        SectionGeom first = geom(1L);
        SectionGeom second = geom(2L);
        SectionGeom third = geom(3L);
        for (SectionGeom geom : new SectionGeom[]{first, second, third}) {
            publish(table, resident, published, geom);
            table.write(geom.slot, 0x1000L + geom.slot, 0x2000L + geom.slot, new int[]{0, 5, 7, -2}, 9);
        }
        assertArrayEquals(new long[]{0x1001L, 0x2001L, 5L << 32, 0xFFFFFFFE_00000007L, 9L}, table.entry(1));

        table.removePublished(resident, published, first);
        table.removePublished(resident, published, second);
        SectionGeom next = geom(4L);
        publish(table, resident, published, next); // takes the slot the second section gave back
        assertEquals(1, next.slot);
        table.write(next.slot, 0x3000L, 0x4000L, new int[4], 2);
        table.clearFreedSlots();
        assertArrayEquals(new long[5], table.entry(0), "nothing points at the memory of a section that left");
        assertArrayEquals(new long[]{0x3000L, 0x4000L, 0L, 0L, 2L}, table.entry(1));
        assertEquals(0x1002L, table.entry(2)[0]);
        assertFalse(table.hasPendingClears());

        table.removePublished(resident, published, third);
        assertNull(table.reset(), "no generation was ever made here");
        assertEquals(0, table.slotLimit());
        assertFalse(table.hasPendingClears());
        assertEquals(0, table.allocateSlot());
    }
}
