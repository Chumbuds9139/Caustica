

package dev.comfyfluffy.caustica.rt.terrain;

import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.GraphicsUse;
import dev.comfyfluffy.caustica.rt.RtSharc;
import dev.comfyfluffy.caustica.rt.RtSlowFrames;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.FabricTextureAtlas;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.data.AtlasIds;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.material.FluidState;
import org.joml.Vector3fc;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

import static dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.WORKER_TESS;
import static dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.buildCpuSection;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.CpuSection;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.PackedSection;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrainMesher.WorkerTessState;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionBuilder.PreparedSection;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionTable.Generation;
import dev.comfyfluffy.caustica.rt.terrain.RtSectionTable.SectionGeom;
/**
 * Per-section terrain residency synced to vanilla's loaded chunks. A singleton manager
 * keeps a map of resident 16³ sections. The 20 TPS tick maintains the desired window around the player
 * (slid incrementally on section-boundary crossings) and drains dirty events; the actual streaming —
 * snapshot dispatch, completion drain, and publish — runs once per render frame from
 * {@link RtComposite} with count-bounded completion and dispatch passes rather than a per-tick burst.
 * Residency follows vanilla because a section is only "desired" when its
 * chunk is loaded ({@code hasChunk}), so chunk load/unload drives build/free without any mixin.
 *
 * <p>Geometry comes from the Fabric Renderer API model path (correct shapes, neighbour cull, biome
 * tint, alpha cutout, and model quad transforms). Vertices are section-local (f32-exact); each TLAS
 * instance carries a
 * translation {@code sectionOrigin − rebaseOrigin} (rebase = player block at the last rebuild, so
 * transforms stay small at any world coordinate) and an {@code instanceCustomIndex} into a BDA
 * section table ({@code {primAddr, uvAddr, triBase[4]}} per section) the hit shaders read. The index
 * buffer itself is retained only for the BLAS build (per-triangle corner UVs mean shading never needs
 * an index-buffer read — lever B), so its address isn't duplicated into this table.
 *
 * <p>Tessellation reads only an immutable snapshot ({@link RtSectionSnapshots.Region}, palette-only
 * copies captured on the render thread and cached persistently across passes — see
 * {@link RtSectionSnapshots}). CPU meshing runs on
 * {@link RtWorkerPool}; snapshotting and publication stay on the render thread, while workers own GPU
 * buffer allocation/fill, OMM/BLAS preparation, and enqueue onto the single-owner GPU executor. Frees
 * are retired against graphics timeline completion (no {@code waitIdle} on the hot path).
 */
public final class RtTerrain {
    // The render thread snapshots and publishes; workers mesh, allocate/fill, prepare BLAS/OMM objects,
    // and enqueue builds. The streaming pass is bounded so render-thread bookkeeping stays flat.
    private static int asyncDispatchPerPass() {
        return CausticaConfig.Rt.Terrain.ASYNC_DISPATCH_PER_PASS.value();
    }

    private static int completionResultsPerPass() {
        return CausticaConfig.Rt.Terrain.COMPLETION_RESULTS_PER_PASS.value();
    }

    // Backpressure cap: stop dispatching once this many sections are in flight. Bounds queue depth and
    // snapshot memory (each in-flight region pins 27 cached section snapshots) when flying through the world.
    private static int maxInflight() {
        return CausticaConfig.Rt.Terrain.MAX_INFLIGHT_SECTIONS.value();
    }

    private static final int SECTION_ENTRY_BYTES = 40; // {u64 primAddr, u64 uvAddr, u32 triBase[4], u32 primCount, u32 pad}
    private static final long NO_TESS_TOKEN = Long.MIN_VALUE;
    private static final int NO_MISSING_INDEX = -1;
    private static final long NO_DIRTY_GROUP = 0L;
    // If no render frame has driven a streaming pass for this long, the 20 TPS tick takes over (loading
    // screens / hidden window — states where render-driven streaming has stopped).
    private static final long STREAM_FALLBACK_AFTER_NANOS = 200_000_000L;
    // Light edits and streaming completions can arrive every frame. Collapse them behind the currently
    // building generation and cap full hierarchy snapshots/uploads without adding noticeable edit latency.
    private static final long LIGHT_HIERARCHY_UPDATE_INTERVAL_NANOS = 50_000_000L;

    private static int sectionTableInitialCapacity() {
        return CausticaConfig.Rt.Terrain.SECTION_TABLE_INITIAL_CAPACITY.value();
    }

    private static int rebaseDistanceBlocks() {
        return CausticaConfig.Rt.Terrain.REBASE_DISTANCE_BLOCKS.value();
    }

    private static final RtTerrain INSTANCE = new RtTerrain();

    private final Long2ObjectOpenHashMap<SectionGeom> resident = new Long2ObjectOpenHashMap<>();
    // Persistent palette snapshots for tessellation regions (render-thread only); invalidated on dirty
    // sections, column unload/window-leave, and full clears.
    private final RtSectionSnapshots snapshots = new RtSectionSnapshots();
    private LongOpenHashSet published = new LongOpenHashSet();
    private final LongOpenHashSet empty = new LongOpenHashSet(); // loaded, in-window sections with no geometry
    private final Object dirtyLock = new Object();
    private final ArrayList<DirtyEvent> dirtyEvents = new ArrayList<>(); // edits, guarded by dirtyLock
    private final ArrayList<DirtyEvent> dirtyEventDrain = new ArrayList<>();
    private final LongOpenHashSet replacedColumns = new LongOpenHashSet(); // guarded by dirtyLock
    private final LongArrayList replacedColumnDrain = new LongArrayList();
    // Persistent desired window and queued work. The expensive section window is rebuilt only when the
    // player crosses a section/radius/Y-band boundary; steady ticks poll chunk columns for load changes.
    private final LongOpenHashSet desired = new LongOpenHashSet();
    private final LongOpenHashSet desiredColumns = new LongOpenHashSet();
    private final LongOpenHashSet loadedColumns = new LongOpenHashSet();
    private final LongArrayList missing = new LongArrayList();
    private final Long2IntOpenHashMap missingIndex = new Long2IntOpenHashMap();
    private final Long2LongOpenHashMap queuedDirtyGroup = new Long2LongOpenHashMap();
    private final LongArrayList reextract = new LongArrayList();
    private final LongOpenHashSet queuedReextract = new LongOpenHashSet();
    // Publish accumulators: window sync (tick) and completion drain (streaming pass) may run on different
    // frames, so evicted geometry waits here until the next publish pass retires it.
    private final List<SectionGeom> removed = new ArrayList<>();
    private final List<PreparedSection> prepared = new ArrayList<>();
    // Worker/build bookkeeping. `inFlight` knows the builds under way and which results are still wanted; a
    // result that is not is destroyed. The active-task barrier spans worker + GPU lifetime.
    private final RtBuildLedger<SectionTask> inFlight = new RtBuildLedger<>(task -> {
        if (task.dirtyGroup != NO_DIRTY_GROUP) {
            cancelDirtyGroup(task.dirtyGroup);
        }
    });
    private final RtTerrainDamage damage = new RtTerrainDamage();
    private final Long2ObjectOpenHashMap<DirtyGroup> dirtyGroups = new Long2ObjectOpenHashMap<>();
    /** Groups that broke up with finished members in hand; the next streaming pass publishes those. */
    private final ArrayList<DirtyGroup> brokenGroups = new ArrayList<>();
    /**
     * Token of the newest build result accepted for each section. A dirty group holds its members'
     * results until the last one arrives, and nothing stops a member from being re-dirtied, rebuilt and
     * published (or evicted) in the meantime; the group's copy is then history and must not be applied.
     */
    private final Long2LongOpenHashMap lastResultToken = newLastResultTokenMap();
    private long integrityLogNanos;
    private final ConcurrentLinkedQueue<SectionResult> completedBuilds = new ConcurrentLinkedQueue<>();
    private final Object activeTaskLock = new Object();
    private int activeTasks;
    /** Invalidates all worker/GPU work from a detached world residency without joining it. */
    private volatile long terrainEpoch = 1L;
    private long buildToken;
    private long dirtyGroupSeq;
    private final RtSectionTable table = new RtSectionTable();
    private boolean ready;
    // Full-residency invalidation requested off the render thread. Wired to Fabric's
    // InvalidateRenderStateCallback = vanilla LevelExtractor.allChanged() (dimension change via setLevel,
    // render-distance change, F3+A). Consumed in tick(), where the RT context is available.
    private volatile boolean fullClearRequested;
    private volatile boolean dirtyPending;
    /** Changed blocks are among what is pending, not only replaced chunks. */
    private volatile boolean changesPending;
    /** Ray tracing is on: what changes in the world is of interest. */
    private volatile boolean following;
    private boolean noWorldClearApplied;
    // Rebase origin (player block at the last TLAS rebuild) for the instance transforms + ray camOffset.
    public int blockX;
    public int blockY;
    public int blockZ;
    /** Coalesced asynchronous, atomically published light hierarchy and section-sized proposal grid. */
    private final RtLightGridManager lightGrid = new RtLightGridManager();
    /** Sorted light-only snapshot, updated with section publication instead of rescanning all geometry. */
    private final TreeMap<Integer, RtLightHierarchy.SectionInput> lightSections = new TreeMap<>();
    private boolean lightHierarchyDirty;
    private long lastLightHierarchyRequestNanos;
    private boolean windowValid;
    private int windowPcx;
    private int windowPcz;
    private int windowRadius;
    private int windowLoY;
    private int windowHiY;
    // When the last streaming pass ran on a render frame — the tick fallback watches this (see
    // STREAM_FALLBACK_AFTER_NANOS).
    private long lastFrameStreamNanos;
    // Per-section vanilla RT readiness bitmask serialized each frame for the DH/Voxy hand-off in
    // world.rahit: a coarse LOD hit is suppressed only once its exact vanilla section is published
    // (or known empty), so there is never a hole *or* double geometry at the transition ring.
    private int[] distantReadyMaskWords = new int[0];
    private boolean distantReadyMaskDirty = true;

    private RtTerrain() {
        missingIndex.defaultReturnValue(NO_MISSING_INDEX);
        queuedDirtyGroup.defaultReturnValue(NO_DIRTY_GROUP);
    }

    /**
     * The manager if it has a valid (possibly zero-instance) section table to trace against, else null.
     * Null only while genuinely uninitialized (no world, or mid-teardown) — a transient empty-residency
     * window (world join, dimension change, a full evict) still returns non-null so the RT frame keeps
     * tracing (sky/entities only) instead of a caller falling back to vanilla.
     */
    public static RtTerrain currentOrNull() {
        return INSTANCE.ready ? INSTANCE : null;
    }

    public static boolean isSectionReady(BlockPos blockPos) {
        int scx = SectionPos.blockToSectionCoord(blockPos.getX());
        int scy = SectionPos.blockToSectionCoord(blockPos.getY());
        int scz = SectionPos.blockToSectionCoord(blockPos.getZ());
        long key = sectionKey(scx, scy, scz);
        return INSTANCE.ready && ((INSTANCE.resident.containsKey(key) && INSTANCE.published.contains(key)) || INSTANCE.empty.contains(key));
    }

    /** How many sections the picture shows, or 0 while a good part of the world is still on its way. */
    public static int settledSections() {
        int waiting = INSTANCE.missing.size() + INSTANCE.inFlight.size();
        return INSTANCE.ready && waiting * 10 <= INSTANCE.resident.size() ? INSTANCE.resident.size() : 0;
    }

    /**
     * Whether what is shown at {@code blockPos} is older than the newest change there: its section is still to be
     * built, being built, or waiting to be shown together with others.
     */
    public static boolean isBehind(BlockPos blockPos) {
        long key = sectionKey(SectionPos.blockToSectionCoord(blockPos.getX()),
                SectionPos.blockToSectionCoord(blockPos.getY()), SectionPos.blockToSectionCoord(blockPos.getZ()));
        return INSTANCE.ready && INSTANCE.desired.contains(key) && (INSTANCE.dirtyPending
                || INSTANCE.isQueuedAnywhere(key) || INSTANCE.inFlight.isUnderWay(key)
                || heldBack(INSTANCE.dirtyGroups.values(), key) || heldBack(INSTANCE.brokenGroups, key));
    }

    private static boolean heldBack(Iterable<DirtyGroup> groups, long key) {
        for (DirtyGroup group : groups) {
            if (group.keys.contains(key)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The static section instances to put in this frame's TLAS (BLAS address + sectionOrigin−rebase
     * transform). {@code instanceCustomIndex} is the list position, which {@link RtAccel#prepareTlas}
     * assigns and which the hit shaders use to index the section table. The list is stable between
     * residency rebuilds, so the per-frame TLAS rebuild just re-references the same BLAS each frame.
     */
    public List<RtAccel.Instance> staticInstances() {
        return table.instances;
    }

    /** Section table device address: {@code {u64 primAddr, u64 uvAddr, u32 triBase[4]}} per section, indexed by gl_InstanceCustomIndexEXT. */
    public long tableAddress() {
        return table.address();
    }

    /** Number of section-table entries the hit shaders may index (WorldPush.hitTableLimits.x). */
    public int tableLimit() {
        return table.buffer == null ? 0 : table.slotLimit();
    }

    /** RIS-sampled global light buffer device address, or 0 while no lights are published. */
    public long lightBufferAddress() {
        return lightGrid.published().lightAddress();
    }

    /** Power-weighted light alias table device address, or 0 for the shader's uniform fallback. */
    public long lightAliasBufferAddress() {
        return lightGrid.published().globalAliasAddress();
    }

    public long lightLocalAliasBufferAddress() {
        return lightGrid.published().localAliasAddress();
    }

    public float lightInvGlobalPowerSum() {
        return lightGrid.published().invGlobalPowerSum();
    }

    public long lightGridCellBufferAddress() {
        return lightGrid.published().cellAddress();
    }

    public long lightGridSpanBufferAddress() {
        return lightGrid.published().spanAddress();
    }

    public int lightGridOriginX() {
        RtLightGridManager.PublishedState hierarchy = lightGrid.published();
        return hierarchy.originX() + hierarchy.rebaseX() - blockX;
    }

    public int lightGridOriginY() {
        RtLightGridManager.PublishedState hierarchy = lightGrid.published();
        return hierarchy.originY() + hierarchy.rebaseY() - blockY;
    }

    public int lightGridOriginZ() {
        RtLightGridManager.PublishedState hierarchy = lightGrid.published();
        return hierarchy.originZ() + hierarchy.rebaseZ() - blockZ;
    }

    public int lightRebaseOffsetX() {
        return lightGrid.published().rebaseX() - blockX;
    }

    public int lightRebaseOffsetY() {
        return lightGrid.published().rebaseY() - blockY;
    }

    public int lightRebaseOffsetZ() {
        return lightGrid.published().rebaseZ() - blockZ;
    }

    public int lightGridDimX() {
        return lightGrid.published().dimX();
    }

    public int lightGridDimY() {
        return lightGrid.published().dimY();
    }

    public int lightGridDimZ() {
        return lightGrid.published().dimZ();
    }

    /** Number of compact light records in the published light buffer. */
    public int lightCount() {
        return lightGrid.published().lightCount();
    }

    /**
     * Which light list is published and which one it replaced (WorldPushConstants.lightGeneration). ReSTIR
     * keeps the first beside each reservoir. After a change it goes on using the reservoirs of the replaced
     * list away from the lamps that changed, and drops the rest, so that a lamp that went does not linger.
     */
    public int lightGeneration() {
        return lightGrid.published().historyWord();
    }

    /** Per-tick residency update: window sync + dirty drain (plus the streaming fallback, see {@link #frame}). */
    public static void update(RtContext ctx) {
        INSTANCE.following = true;
        INSTANCE.tick(ctx);
    }

    /**
     * Per-render-frame streaming pass, driven by {@link RtComposite#composite}: publish completed builds
     * and dispatch immutable snapshots to workers, bounded by configured per-pass counts.
     */
    public static void frame(RtContext ctx) {
        if (RtMaterialRegistry.INSTANCE.isReady()) INSTANCE.frameStream(ctx);
    }

    public static void shutdown(RtContext ctx) {
        INSTANCE.following = false;
        RtDistantHorizonsTerrain.INSTANCE.shutdown(ctx);
        INSTANCE.clear(ctx, true);
    }

    /**
     * Serialize the exact per-section vanilla readiness mask into a per-frame BDA ring slice.
     *
     * @return written byte count, or zero when no valid terrain window exists
     */
    public static int writeDistantReadyMask(ByteBuffer dst) {
        return INSTANCE.writeReadyMask(dst);
    }

    /**
     * Mark every section overlapping a dirty block area — <em>plus the bordering neighbour sections</em>
     * — for re-extraction. Fed by the LevelExtractor hook (vanilla's block-change signal). Thread-safe;
     * drained on the next {@link #tick}.
     *
     * <p>The block area is expanded by one block on every side before mapping to sections, matching
     * vanilla's own dirty expansion. A change touching a section edge therefore also re-extracts the
     * adjacent section: that neighbour's cull faces toward the change (a broken block uncovers a face)
     * and, for fluids, its shared-edge surface heights (the top-face corner heights are averaged from
     * the blocks straddling the section boundary) both depend on the edited block. Without re-extracting
     * it the neighbour keeps stale geometry — opaque holes and a disconnected water surface at the seam.
     * Interior edits stay within one section (±1 doesn't cross a 16-block boundary).
     */
    public static void markBlocksDirty(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        LongArrayList keys = new LongArrayList();
        for (int scx = (minX - 1) >> 4; scx <= (maxX + 1) >> 4; scx++) {
            for (int scy = (minY - 1) >> 4; scy <= (maxY + 1) >> 4; scy++) {
                for (int scz = (minZ - 1) >> 4; scz <= (maxZ + 1) >> 4; scz++) {
                    keys.add(sectionKey(scx, scy, scz));
                }
            }
        }
        if (!keys.isEmpty()) {
            INSTANCE.buildAgain(keys);
        }
    }

    private void buildAgain(LongArrayList keys) {
        if (!following) {
            return; // there is no terrain to change, and nobody would ever empty the list
        }
        synchronized (dirtyLock) {
            long groupId = ++dirtyGroupSeq;
            if (groupId == NO_DIRTY_GROUP) {
                groupId = ++dirtyGroupSeq;
            }
            dirtyEvents.add(new DirtyEvent(groupId, keys));
            dirtyPending = true;
            changesPending = true;
        }
    }

    /** For the F8 test: {@code count} of the sections there are built again, other ones each time. Render thread. */
    public static void buildSomeAgain(int count) {
        List<SectionGeom> slots = INSTANCE.table.slots;
        LongArrayList keys = new LongArrayList(count);
        for (int tried = 0; tried < slots.size() && keys.size() < count; tried++) {
            nextBuiltAgain = (nextBuiltAgain + 1) % slots.size();
            SectionGeom g = slots.get(nextBuiltAgain);
            if (g != null) {
                keys.add(g.key);
            }
        }
        if (!keys.isEmpty()) {
            INSTANCE.buildAgain(keys);
        }
    }

    private static int nextBuiltAgain;

    /**
     * A ray met a triangle whose corners in the acceleration structure do not fit its normal ({@link RtTerrainDamage}).
     * Render thread.
     *
     * @param slot     the section's place in the table
     * @param records  low half of the address of the section's triangle records
     * @param triangle its number in the section
     * @param corners  its three corners, each with a component of the normal behind it
     */
    public static void damaged(int slot, int records, int triangle, float[] corners) {
        RtTerrain terrain = INSTANCE;
        SectionGeom g = slot < terrain.table.slots.size() ? terrain.table.slots.get(slot) : null;
        if (g == null || g.damaged || (int) g.material.deviceAddress != records) {
            return; // known, or built again in the meantime
        }
        g.damaged = true;
        if (terrain.damage.found(g.key, new RtTerrainDamage.Seen(triangle, corners), g.blas.made(),
                (System.nanoTime() - g.builtNanos) * 1.0e-9)) {
            terrain.buildAgain(LongArrayList.of(g.key));
        }
    }

    /** What the F8 report says about {@link #damaged} sections; empty without any. */
    public static String damageReport() {
        return INSTANCE.damage.report();
    }

    /**
     * A chunk's blocks or biomes were replaced as a whole. Mostly that is a chunk arriving, and then
     * nothing around it has been built yet. But a server may also send a loaded chunk again, which is how
     * world-editing plugins apply large changes, and {@code /fillbiome} changes the colours of one: no
     * block event follows and no chunk unloads, so without this the scene would keep what was there.
     */
    public static void markChunkReplaced(int chunkX, int chunkZ) {
        RtTerrain terrain = INSTANCE;
        if (!terrain.following) {
            return;
        }
        synchronized (terrain.dirtyLock) {
            terrain.replacedColumns.add(columnKey(chunkX, chunkZ));
            terrain.dirtyPending = true;
        }
    }

    /**
     * Request a full residency clear, applied on the next {@link #tick} (render thread, where the RT
     * context is available). Wired to Fabric's {@code InvalidateRenderStateCallback} — vanilla's
     * {@link net.minecraft.client.renderer.extract.LevelExtractor#allChanged()}, which fires on a
     * dimension change (via {@code setLevel}), a render-distance change, and F3+A. Thread-safe.
     */
    public static void requestFullClear() {
        RtTerrainOmm.clearCache();
        // A full terrain/rebase clears the world-space cache too: SHaRC cells are keyed on the
        // tracer's rebased coordinates, so a new rebase origin would otherwise read stale entries.
        RtSharc.INSTANCE.requestClear();
        INSTANCE.fullClearRequested = true;
    }

    private void tick(RtContext ctx) {

        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            if (!noWorldClearApplied) {
                clear(ctx, false);
                noWorldClearApplied = true;
            }
            return;
        }
        noWorldClearApplied = false;
        if (!RtMaterialRegistry.INSTANCE.isReady()) {
            return; // resource reload gap: keep old work dormant until the new epoch requests a full clear
        }

        // Full clear on an explicit invalidation — vanilla's LevelExtractor.allChanged() via the Fabric
        // InvalidateRenderStateCallback. That fires on a dimension switch (setLevel → allChanged),
        // render-distance change, and F3+A. Without it, End→Overworld keeps the old dimension's geometry:
        // residency is keyed by raw section coords (no world identity), so the same coords stay resident
        // and are never rebuilt for the new world.
        if (fullClearRequested) {
            fullClearRequested = false;
            clear(ctx, false);
        }

        int pbx = mc.player.getBlockX();
        int pby = mc.player.getBlockY();
        int pbz = mc.player.getBlockZ();
        int pcx = pbx >> 4, pcz = pbz >> 4, psy = pby >> 4;
        int r = horizontalChunks(mc);
        ClientChunkCache chunkSource = level.getChunkSource();
        int minSecY = level.getMinY() >> 4;
        int maxSecY = (level.getMinY() + level.getHeight() - 1) >> 4;
        int loY = minSecY;
        int hiY = maxSecY;

        // Evicted geometry lands in `removed` and is consumed by the next streaming pass's build kick.
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.windowSync")) {
            syncDesiredWindow(chunkSource, pcx, psy, pcz, r, loY, hiY, removed);
        }

        // Re-extract edited sections. Drain under a short lock so concurrent block updates are not lost.
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.dirtyDrain")) {
            drainDirty();
            for (LongIterator it = replacedColumnDrain.iterator(); it.hasNext(); ) {
                long column = it.nextLong();
                handleReplacedColumn(chunkSource, columnX(column), columnZ(column), loY, hiY);
            }
            for (DirtyEvent event : dirtyEventDrain) {
                handleDirtyEvent(event);
            }
        }
        // Dispatch/drain/build normally runs per render frame (RtComposite → frame()). If no frame has
        // streamed recently — loading screen, no world rendering — drive it from here with the bigger
        // bounded fallback pass so the world still fills.
        if (System.nanoTime() - lastFrameStreamNanos > STREAM_FALLBACK_AFTER_NANOS) {
            stream(ctx);
        }
        distantReadyMaskDirty = true;
    }

    /** The per-render-frame entry point: run one count-bounded streaming pass. */
    private void frameStream(RtContext ctx) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        lastFrameStreamNanos = System.nanoTime();
        takeChanges();
        stream(ctx);
    }

    /**
     * One streaming pass: drain completed worker/executor builds, publish ready sections, and dispatch
     * new section snapshots to the worker pool. Per-pass result and dispatch caps bound render-thread
     * work. Skips silently when there is nothing to do (no stats row).
     */
    private void stream(RtContext ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || mc.player == null) {
            return;
        }
        if (reextract.isEmpty() && missing.isEmpty()
                && completedBuilds.isEmpty()
                && !lightGrid.hasCompletions()
                && !lightHierarchyDirty
                && brokenGroups.isEmpty()
                && removed.isEmpty() && prepared.isEmpty()) {
            return;
        }
        int pbx = mc.player.getBlockX();
        int pby = mc.player.getBlockY();
        int pbz = mc.player.getBlockZ();
        int pcx = pbx >> 4, pcz = pbz >> 4, psy = pby >> 4;

        ClientChunkCache chunkSource = level.getChunkSource();

        // Drain completed GPU builds first — publication is visible fill progress, so it gets priority.
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.drainCompletion")) {
            drainCompletedBuilds(ctx, prepared, removed, completionResultsPerPass());
        }

        if (!removed.isEmpty() || !prepared.isEmpty()) {
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.publish")) {
                applyBuildChanges(ctx, prepared, removed, shouldRebase(pbx, pby, pbz), pbx, pby, pbz);
                removed.clear();
                prepared.clear();
            }
        }

        // Publish only a fully uploaded hierarchy. Newer section changes supersede stale worker/upload
        // results, while the previous complete generation remains active until this atomic swap.
        if (lightGrid.hasCompletions()) {
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.lightGridPublish")) {
                lightGrid.publishReady(ctx);
            }
        }

        // Snapshot and dispatch a bounded number of new worker-owned section builds.
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("terrain.snapshotDispatch")) {
            DispatchContext dispatch = null;
            int dispatchSlots = Math.min(asyncDispatchPerPass(), Math.max(0, maxInflight() - inFlight.size()));
            if (dispatchSlots > 0 && !reextract.isEmpty()) {
                if (dispatch == null) {
                    dispatch = dispatchContext(ctx, level);
                }
                dispatchSlots -= dispatchReextract(dispatch, chunkSource, dispatchSlots, pcx, psy, pcz);
            }
            if (dispatchSlots > 0 && !missing.isEmpty()) {
                if (dispatch == null) {
                    dispatch = dispatchContext(ctx, level);
                }
                dispatchMissingBuilds(dispatch, chunkSource, dispatchSlots, pcx, psy, pcz);
            }
        }

        flushLightHierarchyUpdate(ctx);

    }

    private void syncDesiredWindow(ClientChunkCache chunkSource, int pcx, int psy, int pcz,
                                   int radius, int loY, int hiY, List<SectionGeom> removed) {
        if (!windowValid || windowRadius != radius || windowLoY != loY || windowHiY != hiY
                || Math.abs(pcx - windowPcx) > radius || Math.abs(pcz - windowPcz) > radius) {
            // First window, a shape change, or a jump past any overlap (teleport) — build from scratch.
            rebuildDesiredWindow(chunkSource, pcx, pcz, radius, loY, hiY, removed);
        } else if (windowPcx != pcx || windowPcz != pcz) {
            slideDesiredWindow(chunkSource, pcx, pcz, radius, loY, hiY, removed);
        } else {
            pollLoadedColumns(chunkSource, loY, hiY, removed);
        }
    }

    private void rebuildDesiredWindow(ClientChunkCache chunkSource, int pcx, int pcz,
                                      int radius, int loY, int hiY, List<SectionGeom> removed) {
        snapshots.clear(); // teleport / shape change — no per-column eviction diff, drop everything
        desired.clear();
        desiredColumns.clear();
        loadedColumns.clear();
        missing.clear();
        missingIndex.clear();

        for (int scx = pcx - radius; scx <= pcx + radius; scx++) {
            for (int scz = pcz - radius; scz <= pcz + radius; scz++) {
                long column = columnKey(scx, scz);
                desiredColumns.add(column);
                if (!chunkSource.hasChunk(scx, scz)) {
                    continue;
                }
                loadedColumns.add(column);
                addDesiredColumnSections(chunkSource, scx, scz, loY, hiY);
            }
        }

        pruneUndesired(removed);
        removeKeysNotIn(queuedReextract, desired);
        windowValid = true;
        windowPcx = pcx;
        windowPcz = pcz;
        windowRadius = radius;
        windowLoY = loY;
        windowHiY = hiY;
    }

    /**
     * Slide the desired window after a section-boundary crossing: touch only the columns entering and
     * leaving the (2r+1)² rect instead of rebuilding it (the rebuild — ~100k hash inserts + a full
     * resident prune + a queue sort at r=32 — was a 10–30 ms hitch every 16 blocks of flight).
     */
    private void slideDesiredWindow(ClientChunkCache chunkSource, int pcx, int pcz,
                                    int radius, int loY, int hiY, List<SectionGeom> removed) {
        int newMinX = pcx - radius, newMaxX = pcx + radius;
        int newMinZ = pcz - radius, newMaxZ = pcz + radius;
        for (int scx = windowPcx - radius; scx <= windowPcx + radius; scx++) {
            boolean xOutside = scx < newMinX || scx > newMaxX;
            for (int scz = windowPcz - radius; scz <= windowPcz + radius; scz++) {
                if (!xOutside && scz >= newMinZ && scz <= newMaxZ) {
                    continue; // still in the window
                }
                long column = columnKey(scx, scz);
                desiredColumns.remove(column);
                // Only loaded columns ever had desired sections / queued work (see addDesiredColumnSections
                // call sites) — nothing to remove for a never-loaded column.
                if (loadedColumns.remove(column)) {
                    removeDesiredColumnSections(scx, scz, loY, hiY, removed);
                }
            }
        }
        int oldMinX = windowPcx - radius, oldMaxX = windowPcx + radius;
        int oldMinZ = windowPcz - radius, oldMaxZ = windowPcz + radius;
        for (int scx = newMinX; scx <= newMaxX; scx++) {
            boolean xOutside = scx < oldMinX || scx > oldMaxX;
            for (int scz = newMinZ; scz <= newMaxZ; scz++) {
                if (!xOutside && scz >= oldMinZ && scz <= oldMaxZ) {
                    continue;
                }
                long column = columnKey(scx, scz);
                desiredColumns.add(column);
                if (chunkSource.hasChunk(scx, scz)) {
                    loadedColumns.add(column);
                    addDesiredColumnSections(chunkSource, scx, scz, loY, hiY);
                }
            }
        }
        windowPcx = pcx;
        windowPcz = pcz;
    }

    private void pollLoadedColumns(ClientChunkCache chunkSource, int loY, int hiY, List<SectionGeom> removed) {
        for (LongIterator it = desiredColumns.iterator(); it.hasNext(); ) {
            long column = it.nextLong();
            int scx = columnX(column);
            int scz = columnZ(column);
            boolean loaded = chunkSource.hasChunk(scx, scz);
            boolean wasLoaded = loadedColumns.contains(column);
            if (loaded == wasLoaded) {
                continue;
            }
            if (loaded) {
                loadedColumns.add(column);
                addDesiredColumnSections(chunkSource, scx, scz, loY, hiY);
            } else {
                loadedColumns.remove(column);
                removeDesiredColumnSections(scx, scz, loY, hiY, removed);
            }
        }
    }

    private void addDesiredColumnSections(ClientChunkCache chunkSource, int scx, int scz, int loY, int hiY) {
        LevelChunk chunk = chunkSource.getChunk(scx, scz, ChunkStatus.FULL, false);
        for (int scy = loY; scy <= hiY; scy++) {
            long key = sectionKey(scx, scy, scz);
            desired.add(key);
            if (chunk != null && !resident.containsKey(key) && RtSectionSnapshots.isOnlyAir(chunk, scy)) {
                // About half of a column is sky. There is nothing to build in it, whatever the neighbours are.
                clearQueuedWork(key, true);
                inFlight.left(key); // a build of what was there before may not go on show any more
                empty.add(key);
            } else {
                enqueueMissingIfNeeded(key);
            }
        }
    }

    private void removeDesiredColumnSections(int scx, int scz, int loY, int hiY, List<SectionGeom> removed) {
        // Unloaded or out of the window — the chunk may reload with different data, so the cached
        // snapshots can't be trusted past this point.
        snapshots.invalidateColumn(scx, scz, loY, hiY);
        for (int scy = loY; scy <= hiY; scy++) {
            long key = sectionKey(scx, scy, scz);
            desired.remove(key);
            clearQueuedWork(key, true);
            inFlight.left(key);
            empty.remove(key);
            lastResultToken.remove(key); // voids any result a pending dirty group still holds for it
            SectionGeom g = resident.remove(key);
            if (g != null) {
                removed.add(g);
            }
        }
    }

    private void pruneUndesired(List<SectionGeom> removed) {
        for (ObjectIterator<Long2ObjectMap.Entry<SectionGeom>> it = resident.long2ObjectEntrySet().fastIterator(); it.hasNext(); ) {
            Long2ObjectMap.Entry<SectionGeom> e = it.next();
            if (!desired.contains(e.getLongKey())) {
                removed.add(e.getValue());
                it.remove();
            }
        }
        removeKeysNotIn(empty, desired);
        for (LongIterator it = lastResultToken.keySet().iterator(); it.hasNext(); ) {
            if (!desired.contains(it.nextLong())) {
                it.remove();
            }
        }
        inFlight.retainOnly(desired);
        removeQueuedGroupsNotIn(desired);
    }

    private void handleDirtyEvent(DirtyEvent event) {
        int groupMembers = 0;
        for (LongIterator it = event.keys().iterator(); it.hasNext(); ) {
            if (canGroupDirtySection(it.nextLong())) {
                groupMembers++;
            }
        }

        long groupId = NO_DIRTY_GROUP;
        if (groupMembers > 1) {
            groupId = event.groupId();
            dirtyGroups.put(groupId, new DirtyGroup(groupId, groupMembers, event.keys()));
        }

        for (LongIterator it = event.keys().iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            long memberGroup = groupId != NO_DIRTY_GROUP
                    && dirtyGroups.containsKey(groupId)
                    && canGroupDirtySection(key) ? groupId : NO_DIRTY_GROUP;
            if (!handleDirtySection(key, memberGroup) && memberGroup != NO_DIRTY_GROUP) {
                cancelDirtyGroup(memberGroup);
            }
        }
    }

    private boolean canGroupDirtySection(long key) {
        return desired.contains(key) && (resident.containsKey(key) || empty.contains(key));
    }

    private boolean handleDirtySection(long key, long dirtyGroup) {
        // block data changed — the cached palette snapshot is stale
        snapshots.invalidate(sectionX(key), sectionY(key), sectionZ(key));
        // A build under way does not have this edit yet. First of all, because giving one up can break up
        // its group, and that notes the group's sections as empty again: after the removal below, the note
        // would keep this edit from being queued.
        inFlight.edited(key);
        boolean wasEmpty = empty.remove(key);
        if (wasEmpty && dirtyGroup != NO_DIRTY_GROUP) {
            DirtyGroup group = dirtyGroups.get(dirtyGroup);
            if (group != null) {
                group.restoreEmptyKeys.add(key);
            }
        }
        if (!desired.contains(key)) {
            clearQueuedWork(key, true);
            return false;
        }
        // Keep the old geometry resident + traced; re-dispatch and swap when the new mesh is ready
        // (no eviction gap -> no flicker). Non-resident dirty keys re-enter the normal missing queue.
        SectionGeom g = resident.get(key);
        if (g != null) {
            if (queuedReextract.add(key)) {
                reextract.add(key);
            }
            setQueuedGroup(key, dirtyGroup);
            return true;
        } else {
            return enqueueMissing(key, dirtyGroup);
        }
    }

    private boolean enqueueMissingIfNeeded(long key) {
        if (resident.containsKey(key) || empty.contains(key) || inFlight.isCurrent(key)) {
            return false;
        }
        if (missingIndex.get(key) != NO_MISSING_INDEX) {
            return false;
        }
        setQueuedGroup(key, NO_DIRTY_GROUP);
        missingIndex.put(key, missing.size());
        missing.add(key);
        return true;
    }

    private boolean enqueueMissing(long key, long dirtyGroup) {
        if (resident.containsKey(key) || empty.contains(key) || inFlight.isCurrent(key)) {
            return false;
        }
        // `missing` is unsorted; dispatch ranks it directly by distance from the player.
        int index = missingIndex.get(key);
        if (index == NO_MISSING_INDEX) {
            missingIndex.put(key, missing.size());
            missing.add(key);
        }
        setQueuedGroup(key, dirtyGroup);
        return true;
    }

    private static Long2LongOpenHashMap newLastResultTokenMap() {
        Long2LongOpenHashMap map = new Long2LongOpenHashMap();
        map.defaultReturnValue(NO_TESS_TOKEN);
        return map;
    }

    private void clearQueuedWork(long key, boolean cancelGroup) {
        removeMissing(key);
        queuedReextract.remove(key);
        clearQueuedGroup(key, cancelGroup);
    }

    private void setQueuedGroup(long key, long groupId) {
        long oldGroup = groupId == NO_DIRTY_GROUP ? queuedDirtyGroup.remove(key) : queuedDirtyGroup.put(key, groupId);
        if (oldGroup != NO_DIRTY_GROUP && oldGroup != groupId) {
            cancelDirtyGroup(oldGroup);
        }
    }

    private void clearQueuedGroup(long key, boolean cancelGroup) {
        long groupId = queuedDirtyGroup.remove(key);
        if (cancelGroup && groupId != NO_DIRTY_GROUP) {
            cancelDirtyGroup(groupId);
        }
    }

    private boolean isQueuedAnywhere(long key) {
        return missingIndex.get(key) != NO_MISSING_INDEX
                || queuedReextract.contains(key);
    }

    /** Remove an unsorted missing entry in O(1) by moving the last entry into its slot. */
    private void removeMissing(long key) {
        int index = missingIndex.remove(key);
        if (index == NO_MISSING_INDEX) {
            return;
        }
        int lastIndex = missing.size() - 1;
        if (index != lastIndex) {
            long movedKey = missing.getLong(lastIndex);
            missing.set(index, movedKey);
            missingIndex.put(movedKey, index);
        }
        missing.removeLong(lastIndex);
    }

    private void removeQueuedGroupsNotIn(LongOpenHashSet keep) {
        LongArrayList cancelGroups = new LongArrayList();
        for (LongIterator it = queuedDirtyGroup.keySet().iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (!keep.contains(key)) {
                long groupId = queuedDirtyGroup.get(key);
                it.remove();
                if (groupId != NO_DIRTY_GROUP) {
                    cancelGroups.add(groupId);
                }
            }
        }
        for (LongIterator it = cancelGroups.iterator(); it.hasNext(); ) {
            cancelDirtyGroup(it.nextLong());
        }
    }

    /**
     * Whether a section may be built now: all eight of its horizontal neighbour chunks are loaded. We
     * extract using vanilla's model/fluid renderers, which read across chunk borders for cull faces and
     * (for fluids) the surrounding blocks that set a water surface's edge/corner heights. If a border
     * section is built while a neighbour chunk is still missing, those reads return air — the
     * neighbour-facing faces and the shared water surface come out wrong, and nothing re-dirties the
     * section once the chunk arrives (a bulk chunk load fires no per-block update). Deferring the build
     * until every neighbour is present makes the first build correct.
     *
     * <p>We deliberately gate on <em>all</em> neighbours, not just those inside the RT view window. A
     * section at the window edge can have an outward neighbour that is outside the current vanilla-loaded
     * area. Without this, the edge section would mesh against air, then show a seam once the player moves
     * and that neighbour becomes interior and is rendered.
     */
    private boolean neighborChunksReady(ClientChunkCache chunkSource, int scx, int scz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (!chunkSource.hasChunk(scx + dx, scz + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    private int horizontalChunks(Minecraft mc) {
        return Math.max(1, mc.options.getEffectiveRenderDistance());
    }

    private int writeReadyMask(ByteBuffer dst) {
        if (!windowValid) {
            return 0;
        }
        if (distantReadyMaskDirty) {
            rebuildReadyMask();
            distantReadyMaskDirty = false;
        }
        int sizeX = windowRadius * 2 + 1;
        int sizeY = windowHiY - windowLoY + 1;
        int sizeZ = sizeX;
        int bytes = 32 + distantReadyMaskWords.length * Integer.BYTES;
        if (dst.capacity() < bytes) {
            throw new IllegalArgumentException("Distant readiness mask requires " + bytes
                    + " bytes, ring slice has " + dst.capacity());
        }
        int minScx = windowPcx - windowRadius;
        int minScz = windowPcz - windowRadius;
        dst.putInt(0, minScx * 16 - blockX);
        dst.putInt(4, windowLoY * 16 - blockY);
        dst.putInt(8, minScz * 16 - blockZ);
        dst.putInt(12, sizeX);
        dst.putInt(16, sizeY);
        dst.putInt(20, sizeZ);
        dst.putInt(24, distantReadyMaskWords.length);
        dst.putInt(28, 0x43535452); // "CSTR": reject an invalid/stale pointer in shader diagnostics.
        for (int i = 0; i < distantReadyMaskWords.length; i++) {
            dst.putInt(32 + i * Integer.BYTES, distantReadyMaskWords[i]);
        }
        return bytes;
    }

    private void rebuildReadyMask() {
        if (!windowValid) {
            distantReadyMaskWords = new int[0];
            return;
        }
        int sizeX = windowRadius * 2 + 1;
        int sizeY = windowHiY - windowLoY + 1;
        int sizeZ = sizeX;
        int bitCount = Math.multiplyExact(Math.multiplyExact(sizeX, sizeY), sizeZ);
        int wordCount = (bitCount + 31) >>> 5;
        if (distantReadyMaskWords.length != wordCount) {
            distantReadyMaskWords = new int[wordCount];
        } else {
            Arrays.fill(distantReadyMaskWords, 0);
        }
        int minScx = windowPcx - windowRadius;
        int minScz = windowPcz - windowRadius;
        for (LongIterator it = desired.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (!empty.contains(key)
                    && !(resident.containsKey(key) && published.contains(key))) {
                continue;
            }
            int x = sectionX(key) - minScx;
            int y = sectionY(key) - windowLoY;
            int z = sectionZ(key) - minScz;
            if (x < 0 || x >= sizeX || y < 0 || y >= sizeY || z < 0 || z >= sizeZ) {
                continue;
            }
            int bit = readyMaskBitIndex(x, y, z, sizeX, sizeZ);
            distantReadyMaskWords[bit >>> 5] |= 1 << (bit & 31);
        }
    }

    static int readyMaskBitIndex(int x, int y, int z, int sizeX, int sizeZ) {
        return (y * sizeZ + z) * sizeX + x;
    }

    /** Rebuild what was built from a chunk that has been replaced: its own sections and those that border it. */
    private void handleReplacedColumn(ClientChunkCache chunkSource, int scx, int scz, int loY, int hiY) {
        // Also for sections nobody has built yet: a neighbour's build may have copied the old blocks.
        snapshots.invalidateColumn(scx, scz, loY, hiY);
        for (int x = scx - 1; x <= scx + 1; x++) {
            for (int z = scz - 1; z <= scz + 1; z++) {
                if (!loadedColumns.contains(columnKey(x, z))) {
                    continue;
                }
                LevelChunk chunk = chunkSource.getChunk(x, z, ChunkStatus.FULL, false);
                for (int scy = loY; scy <= hiY; scy++) {
                    long key = sectionKey(x, scy, z);
                    if (empty.contains(key) && chunk != null && RtSectionSnapshots.isOnlyAir(chunk, scy)) {
                        continue; // was and is without a block
                    }
                    if (resident.containsKey(key) || empty.contains(key) || inFlight.isCurrent(key)) {
                        handleDirtySection(key, NO_DIRTY_GROUP);
                    }
                }
            }
        }
    }

    /**
     * What the player does takes place in the same tick that has already looked for changes, so waiting for the next
     * one made every block appear and vanish 50 ms later than it could. Chunks that were replaced wait for the tick,
     * which first finds out what is loaded.
     */
    private void takeChanges() {
        if (!changesPending || fullClearRequested || !windowValid) {
            return;
        }
        dirtyEventDrain.clear();
        synchronized (dirtyLock) {
            dirtyEventDrain.addAll(dirtyEvents);
            dirtyEvents.clear();
            changesPending = false;
            dirtyPending = !replacedColumns.isEmpty();
        }
        for (DirtyEvent event : dirtyEventDrain) {
            handleDirtyEvent(event);
        }
        dirtyEventDrain.clear();
    }

    private void drainDirty() {
        dirtyEventDrain.clear();
        replacedColumnDrain.clear();
        if (!dirtyPending) {
            return;
        }
        synchronized (dirtyLock) {
            dirtyEventDrain.addAll(dirtyEvents);
            replacedColumnDrain.addAll(replacedColumns);
            dirtyEvents.clear();
            replacedColumns.clear();
            dirtyPending = changesPending = false;
        }
    }

    private static void removeKeysNotIn(LongSet keys, LongOpenHashSet keep) {
        for (LongIterator it = keys.iterator(); it.hasNext(); ) {
            if (!keep.contains(it.nextLong())) {
                it.remove();
            }
        }
    }

    /**
     * Snapshot each missing section on the render thread and submit its build to the worker pool. The
     * per-task meshing objects (renderer / captures / MutableBlockPos) are allocated inside the task so
     * nothing mutable is shared across threads; the captured {@code region}, model sets and block
     * colors are read-only. Capped by the configured dispatch count.
     */
    private static DispatchContext dispatchContext(RtContext ctx, ClientLevel level) {
        Minecraft mc = Minecraft.getInstance();
        return new DispatchContext(ctx, level,
                mc.getModelManager().getBlockStateModelSet(), mc.getModelManager().getFluidStateModelSet(),
                mc.getBlockColors(), ((FabricTextureAtlas) mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS))
                        .spriteFinder());
    }

    /**
     * Dispatch the best missing sections. {@code missing} is an indexed unsorted queue; every call scans
     * its contiguous key array while collecting the top candidates by
     * (column-distance², |Δy|) into a bounded
     * max-heap — nearest-first order continuously tracks the player with no sort anywhere (the old
     * sorted-queue approach re-sorted the whole list on every window rebuild, a multi-ms spike at high
     * render distance). Ranking by <b>column</b> first makes the dispatch order column-coherent: all
     * sections of a column share the same 3×3 chunk neighbourhood, and the pass-scoped
     * {@link RenderRegionCache} dedupes {@code SectionCopy}s, so after a column's first snapshot the rest
     * are nearly free.
     */
    private void dispatchMissingBuilds(DispatchContext dispatch, ClientChunkCache chunkSource, int remaining,
                                       int pcx, int psy, int pcz) {
        if (missing.isEmpty() || remaining <= 0) {
            return;
        }
        // Over-collect 2x the remaining slots so candidates skipped for unready neighbour chunks (they cluster at
        // the window edge) don't leave dispatch slots idle.
        int k = Math.min(missing.size(), Math.max(8, remaining * 2));

        long[] heapRank = new long[k];
        long[] heapKey = new long[k];
        int heapSize = 0;
        for (int read = 0, n = missing.size(); read < n; read++) {
            long key = missing.getLong(read);
            // rank = columnDist²(16+) | |Δy|(0..15): column-major nearest-first.
            long rank = distanceRank(key, pcx, psy, pcz);
            if (heapSize < k) {
                heapRank[heapSize] = rank;
                heapKey[heapSize] = key;
                siftUp(heapRank, heapKey, heapSize++);
            } else if (rank < heapRank[0]) {
                heapRank[0] = rank;
                heapKey[0] = key;
                siftDown(heapRank, heapKey, heapSize, 0);
            }
        }
        // Heapsort the candidates ascending (best first), then dispatch up to the per-pass cap.
        for (int end = heapSize - 1; end > 0; end--) {
            long r = heapRank[0]; heapRank[0] = heapRank[end]; heapRank[end] = r;
            long q = heapKey[0]; heapKey[0] = heapKey[end]; heapKey[end] = q;
            siftDown(heapRank, heapKey, end, 0);
        }
        for (int i = 0; i < heapSize && remaining > 0; i++) {
            long key = heapKey[i];
            // Queued here means the newest state of the section still has to be built, whatever an older
            // build has put on show in the meantime.
            if (!desired.contains(key) || inFlight.isCurrent(key)) {
                removeMissing(key);
                clearQueuedGroup(key, true);
                continue;
            }
            int sx = sectionX(key);
            int sz = sectionZ(key);
            if (!neighborChunksReady(chunkSource, sx, sz)) {
                continue; // stays queued; dispatched once the neighbours load
            }
            removeMissing(key);
            remaining--;
            dispatchSectionBuild(dispatch, key, sx, sectionY(key), sz);
        }
    }

    /** Max-heap sift-up on parallel (rank, key) arrays — worst candidate at the root. */
    private static void siftUp(long[] rank, long[] key, int i) {
        while (i > 0) {
            int parent = (i - 1) >> 1;
            if (rank[parent] >= rank[i]) {
                return;
            }
            long r = rank[parent]; rank[parent] = rank[i]; rank[i] = r;
            long q = key[parent]; key[parent] = key[i]; key[i] = q;
            i = parent;
        }
    }

    private static void siftDown(long[] rank, long[] key, int size, int i) {
        while (true) {
            int left = 2 * i + 1;
            int right = left + 1;
            int big = i;
            if (left < size && rank[left] > rank[big]) {
                big = left;
            }
            if (right < size && rank[right] > rank[big]) {
                big = right;
            }
            if (big == i) {
                return;
            }
            long r = rank[big]; rank[big] = rank[i]; rank[i] = r;
            long q = key[big]; key[big] = key[i]; key[i] = q;
            i = big;
        }
    }

    /**
     * Re-extraction of edited (dirty) sections that are still resident: dispatch a fresh
     * rebuild while leaving the old geometry resident and traced, so it's swapped — never evicted
     * with a gap — when the new mesh is published and the replaced geometry is retired. This
     * is what prevents the visible flicker on block updates that plain eviction would cause.
     */
    private int dispatchReextract(DispatchContext dispatch, ClientChunkCache chunkSource, int remaining,
                                  int pcx, int psy, int pcz) {
        if (reextract.isEmpty()) {
            return 0;
        }
        int k = Math.min(reextract.size(), Math.max(8, remaining * 2));
        long[] heapRank = new long[k];
        long[] heapKey = new long[k];
        int heapSize = 0;
        for (int i = 0; i < reextract.size(); ) {
            long key = reextract.getLong(i);
            if (!queuedReextract.contains(key)) {
                if (!isQueuedAnywhere(key)) {
                    clearQueuedGroup(key, true);
                }
                removeUnsorted(reextract, i);
                continue;
            }
            // Skip ones the window pass freed this tick (out of view) — they're being retired, not rebuilt.
            // Not being resident is no reason: an older build may have found the section empty since.
            if (!desired.contains(key) || inFlight.isCurrent(key)) {
                queuedReextract.remove(key);
                clearQueuedGroup(key, true);
                removeUnsorted(reextract, i);
                continue;
            }
            if (!neighborChunksReady(chunkSource, sectionX(key), sectionZ(key))) {
                i++;
                continue;
            }
            long rank = distanceRank(key, pcx, psy, pcz);
            if (heapSize < k) {
                heapRank[heapSize] = rank;
                heapKey[heapSize] = key;
                siftUp(heapRank, heapKey, heapSize++);
            } else if (rank < heapRank[0]) {
                heapRank[0] = rank;
                heapKey[0] = key;
                siftDown(heapRank, heapKey, heapSize, 0);
            }
            i++;
        }
        for (int end = heapSize - 1; end > 0; end--) {
            long r = heapRank[0]; heapRank[0] = heapRank[end]; heapRank[end] = r;
            long q = heapKey[0]; heapKey[0] = heapKey[end]; heapKey[end] = q;
            siftDown(heapRank, heapKey, end, 0);
        }
        int dispatched = 0;
        for (int i = 0; i < heapSize && remaining > 0; i++) {
            long key = heapKey[i];
            queuedReextract.remove(key);
            removeUnsorted(reextract, reextract.indexOf(key));
            dispatchSectionBuild(dispatch, key, sectionX(key), sectionY(key), sectionZ(key));
            remaining--;
            dispatched++;
        }
        return dispatched;
    }

    private static long distanceRank(long key, int pcx, int psy, int pcz) {
        int dx = sectionX(key) - pcx;
        int dz = sectionZ(key) - pcz;
        long colDist2 = (long) dx * dx + (long) dz * dz;
        long dy = Math.min(0xFFFF, Math.abs(sectionY(key) - psy));
        return (colDist2 << 16) | dy;
    }

    private static void removeUnsorted(LongArrayList queue, int index) {
        int last = queue.size() - 1;
        if (index != last) {
            queue.set(index, queue.getLong(last));
        }
        queue.removeLong(last);
    }

    /** Snapshot one section and dispatch its complete worker → GPU build lifecycle. */
    private void dispatchSectionBuild(DispatchContext dispatch, long key, int sx, int sy, int sz) {
        RtFrameStats.FRAME.count("sectionsSnapshotted", 1);
        RtSlowFrames.INSTANCE.sectionCopied();
        RtSectionSnapshots.Region region = snapshots.createRegion(dispatch.level(), sx, sy, sz);
        long token = ++buildToken;
        long dirtyGroup = queuedDirtyGroup.remove(key);
        if (dirtyGroup != NO_DIRTY_GROUP && !dirtyGroups.containsKey(dirtyGroup)) {
            dirtyGroup = NO_DIRTY_GROUP;
        }
        RtMaterialRegistry.Snapshot materialSnapshot = RtMaterialRegistry.INSTANCE.requireSnapshot();
        SectionTask task = new SectionTask(key, token, sx << 4, sy << 4, sz << 4, dirtyGroup,
                terrainEpoch, materialSnapshot.epoch());
        boolean compact = CausticaConfig.Rt.Terrain.BLAS_COMPACTION.value() && damage.mayCompact(key);
        RtTerrainDamage.Seen damaged = damage.take(key);
        beginActiveTask();
        try {
            RtWorkerPool.INSTANCE.submit(() -> {
                try {
                    if (!isTaskCurrent(task)) {
                        completeTask(task, null, null, null);
                        return;
                    }
                    WorkerTessState ws = WORKER_TESS.get(); // thread-confined; reset per task, arrays amortized
                    ws.reset(dispatch.blockColors(), dispatch.blockSpriteFinder());
                    CpuSection cpu = buildCpuSection(region, dispatch.modelSet(), ws.blockEmitter, ws.blockRandom,
                            ws.capture,
                            dispatch.fluidModelSet(), ws.fluidCapture, ws.mesh, ws.pos, materialSnapshot, sx, sy, sz);
                    if (!isTaskCurrent(task)) {
                        completeTask(task, null, null, null);
                        return;
                    }
                    PackedSection packed = cpu.packed();
                    if (packed == null) {
                        completeTask(task, null, null, null);
                    } else {
                        if (damaged != null) {
                            damage.compare(damaged, packed.positions(), packed.indices());
                        }
                        PreparedSection prepared = RtSectionBuilder.prepare(dispatch.ctx(), packed,
                                cpu.opacityMicromap(), compact, task.key, task.sox, task.soy, task.soz);
                        if (!isTaskCurrent(task)) {
                            destroyPreparedSection(prepared);
                            completeTask(task, null, null, null);
                            return;
                        }
                        try {
                            submitTerrainBuild(dispatch.ctx(), task, prepared);
                        } catch (Throwable t) {
                            RtSectionBuilder.destroy(prepared);
                            throw t;
                        }
                    }
                } catch (Throwable t) {
                    completeTask(task, null, null, t);
                    throw t;
                }
            });
        } catch (Throwable t) {
            finishActiveTask();
            throw t;
        }
        inFlight.started(key, task);
    }

    /** Build a terrain BLAS and optionally compact-copy it before publication. */
    private void submitTerrainBuild(RtContext ctx, SectionTask task, PreparedSection prepared) {
        ctx.gpuExecutor().submit(RtGpuExecutor.Work.TERRAIN,
                () -> !isTaskCurrent(task),
                cmd -> {
                    RtSectionBuilder.recordUpload(cmd, prepared);
                    RtAccel.recordBlasBuilds(ctx, cmd, List.of(prepared.blas()));
                },
                () -> {
                    RtAccel.freeBlasScratch(List.of(prepared.blas()));
                    prepared.releaseUpload();
                },
                (build, failure) -> {
                    if (failure != null) {
                        completeTask(task, prepared, build, failure);
                        return;
                    }
                    if (!isTaskCurrent(task)) {
                        completeTask(task, prepared, build, null);
                        return;
                    }
                    if (prepared.blas().requestsCompaction()) {
                        submitTerrainCompaction(ctx, task, prepared, build);
                    } else {
                        prepared.releaseBuildInputs();
                        completeTask(task, prepared, build, null);
                    }
                });
    }

    private void submitTerrainCompaction(RtContext ctx, SectionTask task, PreparedSection prepared,
                                         RtGpuExecutor.Build build) {
        RtAccel.PreparedTerrainCompaction compaction;
        try {
            compaction = RtAccel.prepareTerrainCompaction(ctx, prepared.blas());
        } catch (Throwable t) {
            completeTask(task, prepared, build, t);
            return;
        }
        try {
            ctx.gpuExecutor().submit(RtGpuExecutor.Work.TERRAIN,
                    () -> !isTaskCurrent(task),
                    cmd -> RtAccel.recordTerrainCompaction(ctx, cmd, compaction),
                    () -> {
                        RtAccel.finishTerrainCompaction(compaction);
                        prepared.releaseBuildInputs();
                    },
                    (copyBuild, failure) -> {
                        if (failure != null) {
                            Throwable terminal = failure;
                            try {
                                RtAccel.destroyTerrainCompaction(compaction);
                            } catch (Throwable destroyFailure) {
                                terminal.addSuppressed(destroyFailure);
                            }
                            completeTask(task, prepared, copyBuild, terminal);
                            return;
                        }
                        completeTask(task, prepared.withBlas(compaction.compacted()), copyBuild, null);
                    });
        } catch (Throwable t) {
            try {
                RtAccel.destroyTerrainCompaction(compaction);
            } catch (Throwable destroyFailure) {
                t.addSuppressed(destroyFailure);
            }
            completeTask(task, prepared, build, t);
        }
    }

    private void completeTask(SectionTask task, PreparedSection prepared, RtGpuExecutor.Build build, Throwable failure) {
        completeTask(new SectionResult(task, prepared, build, failure));
    }

    private void completeTask(SectionResult result) {
        try {
            if (isTaskCurrent(result.task())) {
                completedBuilds.add(result);
            } else if (result.prepared() != null) {
                destroyPreparedSection(result.prepared());
            }
        } finally {
            finishActiveTask();
        }
    }

    private boolean isTaskCurrent(SectionTask task) {
        return task.terrainEpoch == terrainEpoch;
    }

    private void beginActiveTask() {
        synchronized (activeTaskLock) {
            activeTasks++;
        }
    }

    private void finishActiveTask() {
        synchronized (activeTaskLock) {
            if (--activeTasks < 0) {
                throw new IllegalStateException("RT terrain active-task underflow");
            }
            if (activeTasks == 0) {
                activeTaskLock.notifyAll();
            }
        }
    }

    private void awaitActiveTasks() {
        synchronized (activeTaskLock) {
            while (activeTasks != 0) {
                try {
                    activeTaskLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while joining RT terrain tasks", e);
                }
            }
        }
    }

    /**
     * Publish terminal worker/executor results (up to the configured result count per pass). A result
     * {@link #inFlight} no longer wants is destroyed instead of entering the table.
     */
    private void drainCompletedBuilds(RtContext ctx, List<PreparedSection> prepared, List<SectionGeom> removed,
                                      int resultCap) {
        // Before anything new: a result that arrives below for the same section is newer than these.
        for (DirtyGroup group : brokenGroups) {
            publishFinishedMembers(group, prepared, removed);
        }
        brokenGroups.clear();
        int remaining = resultCap;
        while (remaining > 0) {
            SectionResult result = completedBuilds.poll();
            if (result == null) {
                break;
            }
            SectionTask task = result.task();
            long dirtyGroup = task.dirtyGroup;
            RtBuildLedger.Arrival arrival = inFlight.arrived(task.key, task);
            if (arrival == RtBuildLedger.Arrival.UNWANTED) {
                destroyCompletedResult(ctx, result);
                continue;
            }
            if (task.terrainEpoch != terrainEpoch || task.materialEpoch != RtMaterialRegistry.INSTANCE.epoch()) {
                if (dirtyGroup != NO_DIRTY_GROUP) {
                    cancelDirtyGroup(dirtyGroup);
                }
                if (arrival == RtBuildLedger.Arrival.NEWEST) {
                    enqueueMissingIfNeeded(task.key);
                }
                RtFrameStats.FRAME.count("terrainMaterialEpochRejects", 1);
                destroyCompletedResult(ctx, result);
                continue;
            }
            if (arrival == RtBuildLedger.Arrival.OVERTAKEN) {
                RtFrameStats.FRAME.count("terrainOvertakenBuildsShown", 1);
            }
            lastResultToken.put(task.key, task.token);
            distantReadyMaskDirty = true;
            if (result.failure() != null) {
                if (result.prepared() != null) {
                    destroyPreparedSection(result.prepared());
                }
                if (dirtyGroup != NO_DIRTY_GROUP) {
                    cancelDirtyGroup(dirtyGroup);
                }
                throw new RuntimeException("RT terrain section build failed for section "
                        + (task.sox >> 4) + "," + (task.soy >> 4) + "," + (task.soz >> 4),
                        result.failure());
            }
            PreparedSection built = result.prepared();
            if (built != null) {
                try {
                    ctx.gpuExecutor().markPublished(result.build());
                    RtFrameStats.FRAME.count("terrainBuildsCompleted", 1);
                } catch (Throwable t) {
                    RtSectionBuilder.destroy(built);
                    if (dirtyGroup != NO_DIRTY_GROUP) {
                        cancelDirtyGroup(dirtyGroup);
                    }
                    throw new RuntimeException("RT terrain GPU build failed for section "
                            + (task.sox >> 4) + "," + (task.soy >> 4) + "," + (task.soz >> 4), t);
                }
            }
            if (dirtyGroup != NO_DIRTY_GROUP && dirtyGroups.containsKey(dirtyGroup)) {
                DirtyGroup group = dirtyGroups.get(dirtyGroup);
                if (built == null) {
                    group.emptyKeys.add(task.key);
                    group.emptyTokens.add(task.token);
                } else {
                    group.prepared.add(built);
                    group.preparedTokens.add(task.token);
                }
                if (--group.remaining <= 0) {
                    dirtyGroups.remove(group.id);
                    publishFinishedMembers(group, prepared, removed);
                }
                remaining--;
            } else {
                if (built == null) {
                    // Legitimately empty (air or fully-enclosed). If this was an in-place re-extract whose new
                    // state is empty, evict the old geom and retire it in this publish pass.
                    publishEmpty(task.key, resident, empty, prepared, removed, this::destroyPreparedSection);
                    remaining--;
                } else {
                    empty.remove(task.key);
                    prepared.add(built);
                    remaining--;
                }
            }
        }
    }

    /**
     * The newest result says a section has nothing to show: take out what is resident, and what an older
     * result was about to put there in this same pass. A pass removes first and adds second, so that older
     * geometry would otherwise come in after its own removal and stay.
     */
    static void publishEmpty(long key, Long2ObjectOpenHashMap<SectionGeom> resident, LongOpenHashSet empty,
                             List<PreparedSection> prepared, List<SectionGeom> removed,
                             Consumer<PreparedSection> discard) {
        for (int i = prepared.size() - 1; i >= 0; i--) {
            if (prepared.get(i).key() == key) {
                discard.accept(prepared.remove(i));
            }
        }
        SectionGeom current = resident.remove(key);
        if (current != null) {
            removed.add(current);
        }
        empty.add(key);
    }

    private void destroyCompletedResult(RtContext ctx, SectionResult result) {
        if (result.prepared() == null) {
            return;
        }
        destroyPreparedSection(result.prepared());
    }

    private void publishFinishedMembers(DirtyGroup group, List<PreparedSection> prepared, List<SectionGeom> removed) {
        int stale = group.publishFinished(lastResultToken, resident, empty, prepared, removed,
                this::destroyPreparedSection);
        if (stale > 0) {
            RtFrameStats.FRAME.count("terrainStaleGroupResults", stale);
        }
    }

    /**
     * Break a group up: one of its members was edited again, or left, before all were built. The members
     * still queued or in flight carry on alone. Those already built are published in the next streaming
     * pass. They have left every queue, so if their results were thrown away here nothing would build
     * them again and they would go on showing the world as it was before the edit.
     */
    private void cancelDirtyGroup(long groupId) {
        DirtyGroup group = dirtyGroups.remove(groupId);
        if (group == null) {
            return;
        }
        if (group.hasFinishedMembers()) {
            brokenGroups.add(group);
        }
        for (LongIterator it = group.restoreEmptyKeys.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (desired.contains(key) && !resident.containsKey(key) && !inFlight.isCurrent(key) && !isQueuedAnywhere(key)) {
                empty.add(key);
            }
        }
        for (LongIterator it = group.keys.iterator(); it.hasNext(); ) {
            long key = it.nextLong();
            if (queuedDirtyGroup.get(key) == groupId) {
                queuedDirtyGroup.remove(key);
            }
        }
    }

    /** World reset only: nothing the groups built will be wanted again. */
    private void cancelAllDirtyGroups() {
        brokenGroups.addAll(dirtyGroups.values());
        for (DirtyGroup group : brokenGroups) {
            for (PreparedSection ps : group.prepared) {
                destroyPreparedSection(ps);
            }
        }
        brokenGroups.clear();
        dirtyGroups.clear();
        queuedDirtyGroup.clear();
    }

    private void destroyPreparedSection(PreparedSection ps) {
        RtContext ctx = RtContext.currentOrNull();
        if (ctx == null) {
            RtSectionBuilder.destroy(ps);
        } else {
            ctx.gpuExecutor().retireUnpublished(() -> RtSectionBuilder.destroy(ps));
        }
    }

    /** Per-tick render-thread snapshot dependencies shared by reextract + missing dispatch. */
    private record DispatchContext(RtContext ctx, ClientLevel level, BlockStateModelSet modelSet,
                                   FluidStateModelSet fluidModelSet, BlockColors blockColors,
                                   SpriteFinder blockSpriteFinder) {
    }

    private record DirtyEvent(long groupId, LongArrayList keys) {
    }

    /**
     * Sections one edit touched. They are published together, so that a block broken at a section border
     * does not leave a hole for the frames in which only one side has been rebuilt.
     */
    static final class DirtyGroup {
        final long id;
        final LongArrayList keys;
        final ArrayList<PreparedSection> prepared = new ArrayList<>();
        final LongArrayList emptyKeys = new LongArrayList();
        final LongArrayList emptyTokens = new LongArrayList();     // parallel to emptyKeys
        final LongArrayList preparedTokens = new LongArrayList();  // parallel to prepared
        final LongArrayList restoreEmptyKeys = new LongArrayList();
        int remaining;

        DirtyGroup(long id, int remaining, LongArrayList keys) {
            this.id = id;
            this.remaining = remaining;
            this.keys = new LongArrayList(keys);
        }

        boolean hasFinishedMembers() {
            return !prepared.isEmpty() || !emptyKeys.isEmpty();
        }

        /**
         * Hand the finished members on, each only if it is still the newest word on its section. A member
         * that was rebuilt or evicted while the group waited has already been dealt with by that later
         * event: applying the group's stale copy on top used to delete the <em>new</em> section's TLAS
         * instance and free its table slot, after which two sections shared a slot and hits on one were
         * shaded through the other's attribute buffers.
         *
         * @param lastResultToken token of the newest result accepted for each section; evicted ones have none
         * @return how many members were stale
         */
        int publishFinished(Long2LongOpenHashMap lastResultToken, Long2ObjectOpenHashMap<SectionGeom> resident,
                            LongOpenHashSet empty, List<PreparedSection> prepared, List<SectionGeom> removed,
                            Consumer<PreparedSection> discard) {
            int stale = 0;
            for (int i = 0; i < this.prepared.size(); i++) {
                PreparedSection ps = this.prepared.get(i);
                if (lastResultToken.get(ps.key()) == preparedTokens.getLong(i)) {
                    empty.remove(ps.key());
                    prepared.add(ps);
                } else {
                    discard.accept(ps);
                    stale++;
                }
            }
            for (int i = 0; i < emptyKeys.size(); i++) {
                long key = emptyKeys.getLong(i);
                if (lastResultToken.get(key) != emptyTokens.getLong(i)) {
                    stale++;
                    continue;
                }
                publishEmpty(key, resident, empty, prepared, removed, discard);
            }
            return stale;
        }
    }

    /** An outstanding worker/GPU section build; terminal results enter one completion queue. */
    private static final class SectionTask {
        final long key;
        final long token;
        final int sox;
        final int soy;
        final int soz;
        final long dirtyGroup;
        final long terrainEpoch;
        final long materialEpoch;
        SectionTask(long key, long token, int sox, int soy, int soz, long dirtyGroup,
                    long terrainEpoch, long materialEpoch) {
            this.key = key;
            this.token = token;
            this.sox = sox;
            this.soy = soy;
            this.soz = soz;
            this.dirtyGroup = dirtyGroup;
            this.terrainEpoch = terrainEpoch;
            this.materialEpoch = materialEpoch;
        }
    }

    private record SectionResult(SectionTask task, PreparedSection prepared,
                                 RtGpuExecutor.Build build, Throwable failure) {
    }

    private boolean shouldRebase(int rbx, int rby, int rbz) {
        return !ready || table.buffer == null || table.instances == null
                || Math.abs(rbx - blockX) > rebaseDistanceBlocks()
                || Math.abs(rby - blockY) > rebaseDistanceBlocks()
                || Math.abs(rbz - blockZ) > rebaseDistanceBlocks();
    }

    private void applyBuildChanges(RtContext ctx, List<PreparedSection> prepared, List<SectionGeom> removed,
                                   boolean rebase, int rbx, int rby, int rbz) {
        GraphicsUse lastGraphicsUse = ctx.gpuExecutor().latestGraphicsUse();
        int baseX = rebase ? rbx : blockX;
        int baseY = rebase ? rby : blockY;
        int baseZ = rebase ? rbz : blockZ;

        // Geometry extraction is driven by vanilla's block-dirty stream and can run continuously while
        // the world ticks. Rebuilding the global light tables for every geometry publication clears the
        // asynchronously published light grid state even when no emitter changed, making the shader alternate
        // between global-only and cell proposals. Track the actual light-record diff instead.
        boolean lightsChanged = false;
        for (SectionGeom g : removed) {
            int released = table.removePublished(resident, published, g);
            if (released >= 0 && lightSections.remove(released) != null) {
                lightsChanged = true;
            }
        }
        retire(ctx, lastGraphicsUse, removed);

        if (!prepared.isEmpty() || (table.buffer != null && table.hasPendingClears())) {
            Generation oldGeneration = table.beginWriteGeneration(ctx, table.liveSlotCapacity(prepared, resident));
            if (oldGeneration != null) {
                retireGeneration(ctx, lastGraphicsUse, oldGeneration);
            }
            table.clearFreedSlots();
        }

        for (PreparedSection ps : prepared) {
            SectionGeom g = new SectionGeom(ps.key(), ps.uvs(), ps.material(),
                    ps.blas().accel, ps.triBase(), ps.sx(), ps.sy(), ps.sz(), ps.lights());
            if (!desired.contains(ps.key())) {
                // Left the window while its batched BLAS build was in flight (window sync keeps running
                // during builds). Never published — retire the fresh, unreferenced geometry.
                ctx.gpuExecutor().retireUnpublished(g::destroy);
                continue;
            }
            SectionGeom prev = resident.get(ps.key());
            boolean sectionLightsChanged = !sameLightRecords(prev != null ? prev.lights : null, g.lights);
            lightsChanged |= sectionLightsChanged;
            if (prev != null && prev.slot >= 0) {
                g.slot = prev.slot;
                g.instanceIndex = prev.instanceIndex;
                table.slots.set(g.slot, g);
                resident.put(ps.key(), g);
                table.write(g);
                table.instanceList.set(g.instanceIndex, table.instanceFor(g, baseX, baseY, baseZ));
                // The slot and instance now belong to g. A retired section must never be able to take
                // them down with it if some list still names it.
                prev.slot = -1;
                prev.instanceIndex = -1;
                retire(ctx, lastGraphicsUse, List.of(prev));
            } else {
                g.slot = table.allocateSlot();
                g.instanceIndex = table.instanceList.size();
                table.slots.set(g.slot, g);
                resident.put(ps.key(), g);
                table.write(g);
                table.instanceList.add(table.instanceFor(g, baseX, baseY, baseZ));
            }
            if (sectionLightsChanged || prev == null) updateLightSection(g);
            published.add(ps.key());
        }
        table.flushWrites();

        if (resident.isEmpty()) {
            Generation emptyGeneration = table.reset();
            if (emptyGeneration != null) {
                retireGeneration(ctx, lastGraphicsUse, emptyGeneration);
            }
            lightSections.clear();
            published.clear();
            // The instance list + slot registry were just reset, but evicted geometry can still be waiting
            // in the `removed` accumulator (window sync runs while a build is in flight — e.g. a respawn
            // evicts everything at once). Their instanceIndex/slot point
            // into the cleared lists; neutralize them so the eventual removePublishedSection is a no-op
            // (their buffers are still retired normally when the accumulator is consumed).
            for (SectionGeom g : this.removed) {
                g.instanceIndex = -1;
                g.slot = -1;
            }
            // Zero resident sections (e.g. every section just evicted on a respawn) is a transient
            // streaming state, not "no world" — keep tracing (sky/entities only) instead of handing the
            // frame back to vanilla; see ensureEmptyTableReady.
            markLightHierarchyDirty();
            flushLightHierarchyUpdate(ctx);
            ensureEmptyTableReady(ctx);
            return;
        }

        if (rebase) {
            for (int i = 0, n = table.instanceList.size(); i < n; i++) {
                RtAccel.Instance inst = table.instanceList.get(i);
                SectionGeom g = table.slots.get(inst.customIndex());
                table.instanceList.set(i, table.instanceFor(g, baseX, baseY, baseZ));
            }
            blockX = rbx;
            blockY = rby;
            blockZ = rbz;
        }
        table.instances = table.instanceList;
        if (lightsChanged || rebase) {
            markLightHierarchyDirty();
        }
        ready = true;
        String broken = table.integrityFault(resident);
        if (broken != null) {
            RtFrameStats.FRAME.count("terrainTableIntegrityFaults", 1);
            long now = System.nanoTime();
            if (integrityLogNanos == 0L || now - integrityLogNanos >= 5_000_000_000L) {
                integrityLogNanos = now;
                CausticaMod.LOGGER.error("RT terrain table integrity fault: {}. A hit on this section would "
                        + "be shaded through the wrong buffers; please report this line.", broken);
            }
        }
    }

    private static boolean hasLights(float[] lights) {
        return lights != null && lights.length > 0;
    }

    /** Null and an empty collector result both mean that the section contributes no lights. */
    static boolean sameLightRecords(float[] previous, float[] current) {
        if (!hasLights(previous) && !hasLights(current)) return true;
        return Arrays.equals(previous, current);
    }

    private void updateLightSection(SectionGeom g) {
        if (!hasLights(g.lights)) {
            lightSections.remove(g.slot);
            return;
        }
        lightSections.put(g.slot, new RtLightHierarchy.SectionInput(g.slot,
                g.sx >> 4, g.sy >> 4, g.sz >> 4, g.lights));
    }

    private void markLightHierarchyDirty() {
        lightHierarchyDirty = true;
    }

    /** Snapshot only lit sections once the previous complete generation has published. */
    private void flushLightHierarchyUpdate(RtContext ctx) {
        if (!lightHierarchyDirty || !lightGrid.isIdle()) return;
        long now = System.nanoTime();
        if (lastLightHierarchyRequestNanos != 0L
                && now - lastLightHierarchyRequestNanos < LIGHT_HIERARCHY_UPDATE_INTERVAL_NANOS) {
            return;
        }
        // The manager creates one immutable worker snapshot directly from the sorted values view,
        // avoiding the previous ArrayList + defensive-copy pair on the render thread.
        lightGrid.request(ctx, lightSections.values(), blockX, blockY, blockZ);
        lightHierarchyDirty = false;
        lastLightHierarchyRequestNanos = now;
    }

    /** Keep a valid zero-instance table through transient empty-residency windows. */
    private void ensureEmptyTableReady(RtContext ctx) {
        table.ensureEmpty(ctx);
        ready = true;
    }

    /** Queue old GPU resources until the last graphics submission that could reference them completes. */
    private void retire(RtContext ctx, GraphicsUse lastGraphicsUse, List<SectionGeom> removed) {
        for (SectionGeom g : removed) {
            ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse, g::destroy);
        }
    }

    private void retireGeneration(RtContext ctx, GraphicsUse lastGraphicsUse, Generation generation) {
        ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse,
                () -> table.recycleGeneration(generation));
    }

    /** Join outstanding worker/GPU tasks and destroy every unpublished terminal result. */
    private void drainTasksForClear(RtContext ctx) {
        // A dead executor cannot make further task progress. Throw on the render thread before waiting;
        // its failure path has already terminally failed every accepted queued build.
        ctx.gpuExecutor().throwIfFailed();
        awaitActiveTasks();
        lightGrid.awaitIdle();
        Throwable failure = null;
        SectionResult result;
        while ((result = completedBuilds.poll()) != null) {
            if (result.prepared() != null) {
                destroyPreparedSection(result.prepared());
            }
            if (result.failure() != null && failure == null) {
                failure = result.failure();
            }
        }
        inFlight.clear();
        if (failure != null) {
            throw new RuntimeException("RT terrain worker/build failed during teardown", failure);
        }
    }

    /** Full teardown (world exit / shutdown): drain the GPU, then free everything incl. an in-flight build. */
    private void clear(RtContext ctx, boolean shutdown) {
        distantReadyMaskWords = new int[0];
        distantReadyMaskDirty = true;
        damage.clear();
        if (!shutdown) {
            clearAsync(ctx);
            return;
        }

        // Device teardown is the one path that must prove every worker and GPU callback has relinquished
        // its resources before the executor, allocator, and VkDevice disappear.
        terrainEpoch++;
        lightGrid.cancelPending();
        drainTasksForClear(ctx);
        cancelAllDirtyGroups();
        ctx.waitIdle();
        ctx.gpuExecutor().flushDestroysAfterDeviceIdle();
        table.destroyRecycledGenerations();
        snapshots.clear();
        synchronized (dirtyLock) {
            dirtyEvents.clear(); // pending edits refer to the old world — drop them
            replacedColumns.clear();
            dirtyPending = changesPending = false;
        }
        dirtyEventDrain.clear();
        desired.clear();
        desiredColumns.clear();
        loadedColumns.clear();
        missing.clear();
        missingIndex.clear();
        queuedDirtyGroup.clear();
        reextract.clear();
        queuedReextract.clear();
        lastResultToken.clear();
        windowValid = false;
        lightGrid.destroyAfterDeviceIdle();
        lightSections.clear();
        lightHierarchyDirty = false;
        lastLightHierarchyRequestNanos = 0L;
        if (resident.isEmpty() && table.buffer == null && removed.isEmpty() && prepared.isEmpty()) {
            empty.clear();
            table.reset();
            published.clear();
            removed.clear();
            prepared.clear();
            ready = false;
            return;
        }
        Generation currentGeneration = table.reset();
        if (currentGeneration != null) {
            currentGeneration.buffer().destroy();
        }
        lightSections.clear();
        for (SectionGeom g : resident.values()) {
            g.destroy();
        }
        resident.clear();
        empty.clear();
        published.clear();
        // The accumulators can hold evicted-but-not-yet-retired geometry (window sync fills `removed`
        // between streaming passes) and built-but-not-yet-published sections; the GPU is idle here, free them.
        for (SectionGeom g : removed) {
            g.destroy();
        }
        removed.clear();
        for (PreparedSection ps : prepared) {
            RtSectionBuilder.destroy(ps);
        }
        prepared.clear();
        ready = false;
    }

    /**
     * Invalidate a world residency without joining worker/GPU work or waiting for graphics. Render-owned
     * state is detached immediately; its native resources are retired on the executor after the last
     * graphics submission that could still reference them. Results arriving from the old epoch self-retire
     * as unpublished resources in {@link #completeTask(SectionResult)}.
     */
    private void clearAsync(RtContext ctx) {
        distantReadyMaskWords = new int[0];
        distantReadyMaskDirty = true;
        ctx.gpuExecutor().throwIfFailed();
        terrainEpoch++;

        // Token maps are render-thread ownership, so clearing them makes every old completion unpublishable
        // even in the narrow race where it observed the previous epoch immediately before this increment.
        inFlight.clear();
        cancelAllDirtyGroups();

        GraphicsUse lastGraphicsUse = ctx.gpuExecutor().latestGraphicsUse();
        Generation oldGeneration = table.reset();

        Set<SectionGeom> oldGeometry = Collections.newSetFromMap(new IdentityHashMap<>());
        oldGeometry.addAll(resident.values());
        oldGeometry.addAll(removed);
        resident.clear();
        removed.clear();

        ArrayList<PreparedSection> oldPrepared = new ArrayList<>(prepared);
        prepared.clear();
        SectionResult completed;
        while ((completed = completedBuilds.poll()) != null) {
            if (completed.prepared() != null) {
                oldPrepared.add(completed.prepared());
            }
        }

        snapshots.clear();
        synchronized (dirtyLock) {
            dirtyEvents.clear();
            replacedColumns.clear();
            dirtyPending = changesPending = false;
        }
        dirtyEventDrain.clear();
        desired.clear();
        desiredColumns.clear();
        loadedColumns.clear();
        missing.clear();
        missingIndex.clear();
        queuedDirtyGroup.clear();
        reextract.clear();
        queuedReextract.clear();
        lastResultToken.clear();
        empty.clear();
        published.clear();
        windowValid = false;

        lightSections.clear();
        lightHierarchyDirty = false;
        lastLightHierarchyRequestNanos = 0L;

        if (oldGeneration != null) {
            retireGeneration(ctx, lastGraphicsUse, oldGeneration);
        }
        lightGrid.invalidate(ctx, lastGraphicsUse);
        if (!oldGeometry.isEmpty()) {
            ArrayList<SectionGeom> retirement = new ArrayList<>(oldGeometry);
            ctx.gpuExecutor().retireAfterGraphics(lastGraphicsUse,
                    () -> destroyDetachedGeometry(retirement));
        }
        if (!oldPrepared.isEmpty()) {
            ctx.gpuExecutor().retireUnpublished(() -> destroyDetachedPrepared(oldPrepared));
        }

        // Keep the RT seam alive as an empty world while the new desired window begins filling.
        ensureEmptyTableReady(ctx);
    }

    private static void destroyDetachedGeometry(List<SectionGeom> geometry) {
        Throwable failure = null;
        for (SectionGeom geom : geometry) {
            try {
                geom.destroy();
            } catch (Throwable t) {
                if (failure == null) failure = t;
                else failure.addSuppressed(t);
            }
        }
        if (failure != null) {
            throw new RuntimeException("Failed to retire detached RT terrain geometry", failure);
        }
    }

    private static void destroyDetachedPrepared(List<PreparedSection> sections) {
        Throwable failure = null;
        for (PreparedSection section : sections) {
            try {
                RtSectionBuilder.destroy(section);
            } catch (Throwable t) {
                if (failure == null) failure = t;
                else failure.addSuppressed(t);
            }
        }
        if (failure != null) {
            throw new RuntimeException("Failed to retire detached RT terrain builds", failure);
        }
    }

    private static long columnKey(int scx, int scz) {
        return ((long) scx << 32) ^ (scz & 0xFFFFFFFFL);
    }

    private static int columnX(long key) {
        return (int) (key >> 32);
    }

    private static int columnZ(long key) {
        return (int) key;
    }

    /** Pack section coords into a stable map key; ranges fit comfortably in the masks. */
    static long sectionKey(int scx, int scy, int scz) {
        return (scx & 0x3FFFFFFL) | ((scz & 0x3FFFFFFL) << 26) | ((scy & 0xFFFL) << 52);
    }

    static int sectionX(long key) {
        return (int) (key << 38 >> 38);
    }

    static int sectionZ(long key) {
        return (int) (key << 12 >> 38);
    }

    static int sectionY(long key) {
        return (int) (key >> 52);
    }

}
