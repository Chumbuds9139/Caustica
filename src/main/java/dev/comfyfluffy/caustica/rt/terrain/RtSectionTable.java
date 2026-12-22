package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionBuilder.PreparedSection;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Mutable GPU section-table state owned by the render thread. M0 centralizes the table buffer, slot
 * registry, and published static-instance list here while {@link RtTerrain} retains publication order.
 */
final class RtSectionTable {
    private static final int SECTION_ENTRY_BYTES = 40;
    RtBuffer buffer;
    int capacity;
    int nextSlot;
    final LongArrayList freeSlots = new LongArrayList();
    /**
     * Freed slots whose entries still hold the addresses of the section that left. Those buffers are
     * destroyed once no frame uses them, so an entry left as it was would be a pointer to unmapped memory
     * for any hit that ever names the slot again. They are zeroed in the next write generation.
     */
    private final LongArrayList pendingClears = new LongArrayList();
    final ArrayList<SectionGeom> slots = new ArrayList<>();
    final ArrayList<RtAccel.Instance> instanceList = new ArrayList<>();
    private final ConcurrentLinkedQueue<Generation> recycledGenerations = new ConcurrentLinkedQueue<>();
    List<RtAccel.Instance> instances;
    private long dirtyStart = Long.MAX_VALUE;
    private long dirtyEnd;

    long address() {
        return buffer.deviceAddress;
    }

    /** Slots the hit shaders may index: every slot ever handed out lies below this and was written. */
    int slotLimit() {
        return Math.min(nextSlot, capacity);
    }

    int liveSlotCapacity(List<PreparedSection> prepared,
                         Long2ObjectOpenHashMap<SectionGeom> resident) {
        int needed = nextSlot;
        int free = freeSlots.size();
        for (PreparedSection ps : prepared) {
            SectionGeom prev = resident.get(ps.key());
            if (prev != null && prev.slot >= 0) {
                needed = Math.max(needed, prev.slot + 1);
            } else if (free > 0) {
                free--;
            } else {
                needed++;
            }
        }
        return needed;
    }

    /** Acquire a writable copy-on-write generation and return the previous graphics-owned generation. */
    Generation beginWriteGeneration(RtContext ctx, int minCapacity) {
        int newCapacity = CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
        newCapacity = Math.max(newCapacity, capacity);
        while (newCapacity < minCapacity) {
            newCapacity <<= 1;
        }
        Generation writable = acquireGeneration(ctx, newCapacity);
        RtBuffer newTable = writable.buffer;
        newCapacity = writable.capacity;
        Generation oldGeneration = buffer == null ? null : new Generation(buffer, capacity);
        int oldCapacity = capacity;
        buffer = newTable;
        capacity = newCapacity;
        if (oldGeneration != null && oldCapacity > 0) {
            MemoryUtil.memCopy(oldGeneration.buffer.mapped, newTable.mapped,
                    (long) oldCapacity * SECTION_ENTRY_BYTES);
            markDirty(0L, (long) oldCapacity * SECTION_ENTRY_BYTES);
        }
        return oldGeneration;
    }

    void ensureEmpty(RtContext ctx) {
        if (buffer == null) {
            int initialCapacity = CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
            Generation generation = acquireGeneration(ctx, initialCapacity);
            buffer = generation.buffer;
            capacity = generation.capacity;
        }
        if (instances == null) {
            instances = instanceList;
        }
    }

    Generation detachGeneration() {
        if (buffer == null) {
            return null;
        }
        Generation generation = new Generation(buffer, capacity);
        buffer = null;
        capacity = 0;
        return generation;
    }

    /** Called after this generation's graphics timeline value completes. */
    void recycleGeneration(Generation generation) {
        recycledGenerations.add(generation);
    }

    void destroyRecycledGenerations() {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            generation.buffer.destroy();
        }
    }

    private Generation acquireGeneration(RtContext ctx, int minCapacity) {
        Generation generation;
        while ((generation = recycledGenerations.poll()) != null) {
            if (generation.capacity >= minCapacity) {
                return generation;
            }
            ctx.gpuExecutor().retireUnpublished(generation.buffer::destroy);
        }
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        RtBuffer buffer = ctx.createBuffer((long) minCapacity * SECTION_ENTRY_BYTES, storage, true,
                "terrain section table " + minCapacity + " slots");
        return new Generation(buffer, minCapacity);
    }

    record Generation(RtBuffer buffer, int capacity) {
    }

    int allocateSlot() {
        int slot = !freeSlots.isEmpty()
                ? (int) freeSlots.removeLong(freeSlots.size() - 1)
                : nextSlot++;
        while (slots.size() <= slot) {
            slots.add(null);
        }
        return slot;
    }

    /**
     * Take a section out of the scene.
     *
     * @return the slot this gave back, or -1 if the section owned none. Whatever else is kept by slot (its
     *         lamps, for one) goes with it. Do not ask {@code resident} instead: a section that left the
     *         window or turned out empty is taken out of there before it gets here.
     */
    int removePublished(Long2ObjectOpenHashMap<SectionGeom> resident,
                        LongOpenHashSet published, SectionGeom geom) {
        SectionGeom current = resident.get(geom.key);
        if (current == geom) {
            resident.remove(geom.key);
        }
        if (current == geom || current == null) {
            published.remove(geom.key);
        }
        // Only the geometry that still owns a slot may release it or its instance. Anything else is a
        // retired section whose slot has since been handed on; acting on its stale numbers would remove
        // a live section's instance and put a slot that is in use back on the free list.
        if (geom.slot >= 0 && (geom.slot >= slots.size() || slots.get(geom.slot) != geom)) {
            geom.slot = -1;
            geom.instanceIndex = -1;
        }
        if (geom.instanceIndex >= instanceList.size()
                || (geom.instanceIndex >= 0 && instanceList.get(geom.instanceIndex).customIndex() != geom.slot)) {
            geom.instanceIndex = -1;
        }
        if (geom.instanceIndex >= 0) {
            int removeIndex = geom.instanceIndex;
            int lastIndex = instanceList.size() - 1;
            if (removeIndex != lastIndex) {
                RtAccel.Instance moved = instanceList.get(lastIndex);
                instanceList.set(removeIndex, moved);
                slots.get(moved.customIndex()).instanceIndex = removeIndex;
            }
            instanceList.remove(lastIndex);
            geom.instanceIndex = -1;
        }
        int released = geom.slot;
        if (released >= 0) {
            slots.set(released, null);
            freeSlots.add(released);
            pendingClears.add(released);
            geom.slot = -1;
        }
        return released;
    }

    /**
     * Check the invariant every hit depends on: instance {@code i} carries the slot of exactly one
     * resident section, that section knows it is instance {@code i}, and the instance points at that
     * section's own BLAS. Returns a description of the first violation, or null.
     */
    String integrityFault(Long2ObjectOpenHashMap<SectionGeom> resident) {
        int count = instanceList.size();
        if (count != resident.size()) {
            return count + " instances for " + resident.size() + " resident sections";
        }
        for (int i = 0; i < count; i++) {
            RtAccel.Instance instance = instanceList.get(i);
            int slot = instance.customIndex();
            SectionGeom geom = slot >= 0 && slot < slots.size() ? slots.get(slot) : null;
            if (geom == null) {
                return "instance " + i + " names empty slot " + slot;
            }
            if (geom.slot != slot || geom.instanceIndex != i) {
                return "instance " + i + " / slot " + slot + " belong to section " + geom.sx + "," + geom.sy
                        + "," + geom.sz + " which records instance " + geom.instanceIndex + " / slot " + geom.slot;
            }
            if (instance.blasDeviceAddress() != geom.blas.deviceAddress) {
                return "instance " + i + " does not reference the BLAS of section " + geom.sx + "," + geom.sy
                        + "," + geom.sz;
            }
            if (resident.get(geom.key) != geom) {
                return "instance " + i + " references section " + geom.sx + "," + geom.sy + "," + geom.sz
                        + " which is no longer resident";
            }
        }
        return null;
    }

    boolean hasPendingClears() {
        return !pendingClears.isEmpty();
    }

    /**
     * Zero the entries of freed slots in the writable generation. A zero triangle count makes the hit
     * shaders refuse every index into the slot, so a hit that names it is dropped and reported instead of
     * reading through the departed section's addresses.
     */
    void clearFreedSlots() {
        for (int i = 0; i < pendingClears.size(); i++) {
            int slot = (int) pendingClears.getLong(i);
            if (slot >= capacity || (slot < slots.size() && slots.get(slot) != null)) {
                continue; // handed on already; its new owner's write stands
            }
            long offset = (long) slot * SECTION_ENTRY_BYTES;
            MemoryUtil.memSet(buffer.mapped + offset, 0, SECTION_ENTRY_BYTES);
            markDirty(offset, SECTION_ENTRY_BYTES);
        }
        pendingClears.clear();
    }

    void write(SectionGeom geom) {
        long offset = (long) geom.slot * SECTION_ENTRY_BYTES;
        long base = buffer.mapped + offset;
        MemoryUtil.memPutLong(base, geom.material.deviceAddress);
        MemoryUtil.memPutLong(base + 8, geom.uvs.deviceAddress);
        MemoryUtil.memPutInt(base + 16, geom.triBase[0]);
        MemoryUtil.memPutInt(base + 20, geom.triBase[1]);
        MemoryUtil.memPutInt(base + 24, geom.triBase[2]);
        MemoryUtil.memPutInt(base + 28, geom.triBase[3]);
        MemoryUtil.memPutInt(base + 32, geom.primCount());
        MemoryUtil.memPutInt(base + 36, 0);
        markDirty(offset, SECTION_ENTRY_BYTES);
    }

    /** Publish every copy/patch made to the writable generation with one VMA flush. */
    void flushWrites() {
        if (dirtyStart == Long.MAX_VALUE) {
            return;
        }
        buffer.flush(dirtyStart, dirtyEnd - dirtyStart);
        dirtyStart = Long.MAX_VALUE;
        dirtyEnd = 0L;
    }

    private void markDirty(long offset, long length) {
        dirtyStart = Math.min(dirtyStart, offset);
        dirtyEnd = Math.max(dirtyEnd, offset + length);
    }

    RtAccel.Instance instanceFor(SectionGeom geom, int rbx, int rby, int rbz) {
        float[] xform = {1, 0, 0, geom.sx - rbx, 0, 1, 0, geom.sy - rby,
                0, 0, 1, geom.sz - rbz};
        return new RtAccel.Instance(xform, geom.blas.deviceAddress, geom.slot);
    }

    /** GPU residency for one section: shader attributes + compacted BLAS + world section origin. */
    static final class SectionGeom {
        final long key;
        final RtBuffer uvs;
        final RtBuffer material;
        final RtAccel blas;
        final int[] triBase;
        final int sx;
        final int sy;
        final int sz;
        /** Packed section-local RIS light records (possibly empty); flattened at publish. */
        final float[] lights;
        int slot = -1;
        int instanceIndex = -1;

        /** Bytes of one TerrainPrim record (12 float lanes), as world_common.slang lays it out. */
        static final int TERRAIN_PRIM_BYTES = 48;

        /** Records behind {@link #material}: the bound the hit shaders hold a triangle index to. */
        int primCount() {
            return (int) Math.min(Integer.MAX_VALUE, material.size / TERRAIN_PRIM_BYTES);
        }

        SectionGeom(long key, RtBuffer uvs, RtBuffer material,
                    RtAccel blas, int[] triBase, int sx, int sy, int sz, float[] lights) {
            this.key = key;
            this.uvs = uvs;
            this.material = material;
            this.blas = blas;
            this.triBase = triBase;
            this.sx = sx;
            this.sy = sy;
            this.sz = sz;
            this.lights = lights;
        }

        void destroy() {
            blas.destroy();
            material.destroy();
            uvs.destroy();
        }
    }
}
