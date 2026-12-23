package dev.comfyfluffy.caustica.rt.terrain;

import dev.comfyfluffy.caustica.rt.RtFrameStats;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.DebugLevelSource;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.biome.Biome;

/**
 * Persistent, render-thread-only cache of per-section palette snapshots for RT tessellation, replacing
 * vanilla's per-pass {@link net.minecraft.client.renderer.chunk.RenderRegionCache}.
 *
 * <p>The vanilla cache dedupes {@code SectionCopy}s only within one dispatch pass, so during a streaming
 * fill a section's palette was re-copied ({@code SimpleBitStorage.copy}, the top CPU hotspot while
 * flying) by up to 27 neighbouring dispatches across passes — and every {@code SectionCopy} also cloned
 * the owning chunk's <em>entire</em> block-entity map, which the RT mesher never reads (block entities
 * render through {@code RtEntities}). Entries here are palette-only and live until the section is
 * edited (dirty hook), its column unloads or leaves the window, or LRU eviction — so a section is
 * copied once per load/edit instead of once per neighbouring dispatch.
 *
 * <p>A cached {@link PalettedContainer} copy is immutable after creation; concurrent reads from worker
 * threads (including one copy shared by several in-flight regions) are safe, matching how vanilla's
 * {@code SectionCopy} containers were already shared within a pass. Cache mutation stays on the render
 * thread.
 */
final class RtSectionSnapshots {
    // Bounds worst-case cache memory to ~16 MB (palette copies run ~2-4 KB). Dispatch is column-coherent
    // nearest-first, so the live working set (in-flight neighbourhoods) is far smaller than this.
    private static final int MAX_ENTRIES = 4096;
    /**
     * Shelter distance for geometry that has no snapshot (Distant Horizons LODs, non-Region meshers).
     * One block past the largest selectable transition radius, so the shader's smoothstep resolves it
     * to exactly zero and such terrain never picks up a wet film it cannot justify.
     */
    static final float RAIN_SHELTER_FALLBACK = RtRainColumns.OUT_OF_REACH;
    private static final int MAX_RAIN_COLUMNS = 256;
    /** Cache/region marker for a section with no copyable states (all air, unloaded, or out of range). */
    private static final Object AIR = new Object();

    private final Long2ObjectLinkedOpenHashMap<Object> cache = new Long2ObjectLinkedOpenHashMap<>();
    // One per center chunk, shared by every vertical section build. This avoids repeating the
    // neighbour-height and biome queries for each of a chunk's up to 24 sections.
    private final Long2ObjectLinkedOpenHashMap<RtRainColumns> rainColumns = new Long2ObjectLinkedOpenHashMap<>();

    /** Snapshot the 3×3×3 neighbourhood of a section, reusing cached palette copies (render thread). */
    Region createRegion(ClientLevel level, int scx, int scy, int scz) {
        Object[] sections = new Object[27];
        for (int z = -1; z <= 1; z++) {
            for (int y = -1; y <= 1; y++) {
                for (int x = -1; x <= 1; x++) {
                    sections[(x + 1) + (y + 1) * 3 + (z + 1) * 9] = section(level, scx + x, scy + y, scz + z);
                }
            }
        }
        return new Region(level, scx - 1, scy - 1, scz - 1, scx, scz, sections,
                rainColumns(level, scx, scz));
    }

    /** Drop what an edit in this section made stale. Render thread. */
    void invalidate(int scx, int scy, int scz) {
        cache.remove(RtTerrain.sectionKey(scx, scy, scz));
        invalidateRain(scx, scz);
    }

    /** Drop a whole column: its chunk was replaced, unloaded or left the window. Render thread. */
    void invalidateColumn(int scx, int scz, int loY, int hiY) {
        for (int scy = loY; scy <= hiY; scy++) {
            cache.remove(RtTerrain.sectionKey(scx, scy, scz));
        }
        invalidateRain(scx, scz);
    }

    private void invalidateRain(int chunkX, int chunkZ) {
        // The maps reach 12 blocks beyond their chunk, so a changed column can affect shelter
        // distances in its own chunk and the eight neighbouring center chunks.
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                rainColumns.remove(RtTerrain.sectionKey(chunkX + dx, 0, chunkZ + dz));
            }
        }
    }

    void clear() {
        cache.clear();
        rainColumns.clear();
    }

    private RtRainColumns rainColumns(ClientLevel level, int scx, int scz) {
        long key = RtTerrain.sectionKey(scx, 0, scz);
        RtRainColumns cached = rainColumns.getAndMoveToLast(key);
        if (cached != null) {
            return cached;
        }
        RtRainColumns columns = RtRainColumns.capture(level, scx, scz);
        rainColumns.putAndMoveToLast(key, columns);
        while (rainColumns.size() > MAX_RAIN_COLUMNS) {
            rainColumns.removeFirst();
        }
        return columns;
    }

    /** Whether there is no block at all in this section, so that nothing would come of building it. */
    static boolean isOnlyAir(LevelChunk chunk, int scy) {
        LevelChunkSection[] sections = chunk.getSections();
        int index = chunk.getSectionIndexFromSectionY(scy);
        return index < 0 || index >= sections.length || sections[index].hasOnlyAir();
    }

    private Object section(ClientLevel level, int scx, int scy, int scz) {
        long key = RtTerrain.sectionKey(scx, scy, scz);
        Object cached = cache.getAndMoveToLast(key);
        if (cached != null) {
            return cached;
        }
        Object copy = copySection(level, scx, scy, scz);
        cache.putAndMoveToLast(key, copy);
        if (cache.size() > MAX_ENTRIES) {
            cache.removeFirst();
        }
        return copy;
    }

    private static Object copySection(ClientLevel level, int scx, int scy, int scz) {
        LevelChunk chunk = level.getChunk(scx, scz);
        if (chunk instanceof EmptyLevelChunk || isOnlyAir(chunk, scy)) {
            return AIR;
        }
        RtFrameStats.FRAME.count("sectionCopies", 1);
        return chunk.getSection(chunk.getSectionIndexFromSectionY(scy)).getStates().copy();
    }

    /**
     * The immutable 3×3×3 view a tessellation job reads. Mirrors vanilla's
     * {@code RenderSectionRegion} except that {@link #getBlockEntity} always returns null: the RT
     * mesher never queries block entities (they render through {@code RtEntities}), which is what lets
     * the snapshot skip {@code SectionCopy}'s per-copy clone of the whole chunk's block-entity map.
     */
    static final class Region implements BlockAndTintGetter {
        private final ClientLevel level;
        private final int minSectionX;
        private final int minSectionY;
        private final int minSectionZ;
        private final Object[] sections; // PalettedContainer<BlockState> or AIR, x-then-y-then-z minor
        private final CardinalLighting cardinalLighting;
        private final LevelLightEngine lightEngine;
        private final boolean debug;
        private final int centerMinBlockX;
        private final int centerMinBlockY;
        private final int centerMinBlockZ;
        private final RtRainColumns rainColumns;
        // Per-column precipitation type, sampled from the biome map. A prim can only take rain's surface
        // response where THIS column is rained on — not wherever the camera happens to be standing.
        private boolean[] liquidRainColumn;
        // One baked shelter-distance value per block in the target section. The shader applies the live
        // transition-distance slider to these values, so dragging the setting needs no mesh rebuild.
        // Filled layer by layer, on the worker that meshes the section, when a block in the layer asks.
        private float[] rainShelterDistances;
        private int bakedShelterLayers;

        Region(ClientLevel level, int minSectionX, int minSectionY, int minSectionZ,
               int centerSectionX, int centerSectionZ, Object[] sections, RtRainColumns rainColumns) {
            this.level = level;
            this.minSectionX = minSectionX;
            this.minSectionY = minSectionY;
            this.minSectionZ = minSectionZ;
            this.sections = sections;
            this.rainColumns = rainColumns;
            this.cardinalLighting = level.cardinalLighting();
            this.lightEngine = level.getLightEngine();
            this.debug = level.isDebug();
            this.centerMinBlockX = centerSectionX << 4;
            this.centerMinBlockY = (minSectionY + 1) << 4;
            this.centerMinBlockZ = centerSectionZ << 4;
        }

        /** True for the topmost motion-blocking block in this column, which vanilla rain reaches. */
        boolean isRainExposed(BlockPos pos) {
            if (debug) {
                return false;
            }
            int x = pos.getX() - centerMinBlockX;
            int z = pos.getZ() - centerMinBlockZ;
            if (x < 0 || x >= 16 || z < 0 || z >= 16) {
                return false;
            }
            return rainColumns.isOpen(x, z, pos.getY());
        }

        /**
         * True when this column's biome receives liquid rain rather than snow or nothing.
         *
         * <p>Kept separate from {@link #isRainExposed} on purpose. "Is the sky open here" fades with the
         * shelter distance, which is what makes a surface dry out gradually as it goes under a roof. "Is
         * this a rainy biome" does not fade: a snow biome starts where it starts, and blending it would
         * put rings a few blocks inside the snow, which is exactly the bug this exists to fix.
         */
        boolean isLiquidRainColumn(BlockPos pos) {
            if (debug) {
                return false;
            }
            int x = pos.getX() - centerMinBlockX;
            int z = pos.getZ() - centerMinBlockZ;
            if (x < 0 || x >= 16 || z < 0 || z >= 16) {
                return false;
            }
            if (liquidRainColumn == null) {
                liquidRainColumn = rainColumns.liquidRain();
            }
            return liquidRainColumn[z * 16 + x];
        }

        /**
         * Horizontal distance to the nearest column where rain reaches this surface height. This is
         * independent of the slider: the shader turns distance into a smooth wet-to-dry transition
         * using the live radius configured by the user. A value beyond the largest radius means dry.
         */
        float rainShelterDistance(BlockPos pos) {
            if (debug) {
                return RtRainColumns.OUT_OF_REACH;
            }
            int x = pos.getX() - centerMinBlockX;
            int y = pos.getY() - centerMinBlockY;
            int z = pos.getZ() - centerMinBlockZ;
            if (x < 0 || x >= 16 || y < 0 || y >= 16 || z < 0 || z >= 16) {
                return RtRainColumns.OUT_OF_REACH;
            }
            if ((bakedShelterLayers & 1 << y) == 0) {
                bakeRainShelterDistances(y);
            }
            return rainShelterDistances[y * 16 * 16 + z * 16 + x];
        }

        private void bakeRainShelterDistances(int layer) {
            if (rainShelterDistances == null) {
                rainShelterDistances = new float[16 * 16 * 16];
            }
            rainColumns.shelterDistances(centerMinBlockY + layer, rainShelterDistances, layer * 16 * 16);
            bakedShelterLayers |= 1 << layer;
        }

        @Override
        @SuppressWarnings("unchecked")
        public BlockState getBlockState(BlockPos pos) {
            int x = pos.getX();
            int y = pos.getY();
            int z = pos.getZ();
            if (debug) {
                BlockState state = null;
                if (y == 60) {
                    state = Blocks.BARRIER.defaultBlockState();
                }
                if (y == 70) {
                    state = DebugLevelSource.getBlockStateFor(x, z);
                }
                return state == null ? Blocks.AIR.defaultBlockState() : state;
            }
            int index = (SectionPos.blockToSectionCoord(x) - minSectionX)
                    + (SectionPos.blockToSectionCoord(y) - minSectionY) * 3
                    + (SectionPos.blockToSectionCoord(z) - minSectionZ) * 9;
            Object section = sections[index];
            if (section == AIR) {
                return Blocks.AIR.defaultBlockState();
            }
            return ((PalettedContainer<BlockState>) section).get(x & 15, y & 15, z & 15);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public CardinalLighting cardinalLighting() {
            return cardinalLighting;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return lightEngine;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null; // never queried by the RT mesher — see class javadoc
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            return level.getBlockTint(pos, resolver);
        }

        @Override
        public boolean hasBiomes() {
            return level.hasBiomes();
        }

        @Override
        public Holder<Biome> getBiomeFabric(BlockPos pos) {
            return level.getBiomeFabric(pos);
        }

        @Override
        public int getMinY() {
            return level.getMinY();
        }

        @Override
        public int getHeight() {
            return level.getHeight();
        }
    }
}
