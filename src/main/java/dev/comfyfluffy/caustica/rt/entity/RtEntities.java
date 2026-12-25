package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.compat.CullingMods;
import dev.comfyfluffy.caustica.mixin.ParticleEngineAccessor;
import dev.comfyfluffy.caustica.mixin.ParticleGroupAccessor;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ItemPickupParticleGroup;
import net.minecraft.client.particle.ParticleGroup;
import net.minecraft.client.particle.ParticleRenderType;
import net.minecraft.client.particle.QuadParticleGroup;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.resources.model.ModelBakery;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.lwjgl.system.MemoryUtil;

import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.GraphicsUse;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.GraphicsUseWaiter;
import dev.comfyfluffy.caustica.rt.RtGpuExecutor.TrackedGraphicsUse;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.gen.WorldPushData;
import dev.comfyfluffy.caustica.rt.pipeline.RtPipeline;
import dev.comfyfluffy.caustica.rt.terrain.RtTerrain;

import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Reference2BooleanOpenHashMap;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * Dynamic entities as real ray-traced {@code ModelPart} geometry. Each frame, every model entity is
 * re-posed and captured ({@link RtEntityCollector} + {@link RtEntityCapture}) into a mesh in terrain's
 * vertex layout, uploaded, and given a per-entity BLAS built inline in the composite's frame command
 * buffer. One TLAS instance per entity places entity-local geometry at {@code anchor - rebase} and carries
 * the {@link #ENTITY_BIT} custom-index flag so {@code world.rchit} takes the
 * entity path. A per-frame entity geometry table ({@code {primAddr, idxAddr, uvAddr, disp, triBase[]}})
 * gives the hit shader each entity's per-triangle data, motion-vector displacement, and the base needed
 * to map each BLAS geometry's local primitive index into the packed index/primitive arrays.
 * Non-model entities (items/arrows — geometry via submitItem/submitBlockModel, which the collector
 * ignores) are skipped.
 *
 * <p>Per-frame cost is real (per-entity capture + buffer uploads + a BLAS build); capped by {@code
 * -Dcaustica.rt.maxEntities}. Changed-entity geometry and refit scratch reuse the existing per-entity
 * graphics-timeline-guarded ring; motion uploads suballocate from a guarded per-frame-slot arena. A generic
 * size-bucketed recycling free-list was tried and measured slower per-call than trusting VMA's own allocator.
 */
public final class RtEntities {
    public static final RtEntities INSTANCE = new RtEntities();
    public static boolean enabled() {
        return CausticaConfig.Rt.Entities.ENABLED.value();
    }

    /** Custom-index flag bit (bit 23 of the 24-bit instanceCustomIndex) marking an entity instance. */
    public static final int ENTITY_BIT = 0x800000;
    /** Custom-index flag (bit 22) marking a particle billboard instance (shares the entity geom table). */
    public static final int PARTICLE_BIT = 0x400000;
    // TLAS visibility-mask bits, ANDed against the per-ray cull mask in world.rgen. Bit 0 = secondary rays
    // (shadows / GI / reflections, CULL_SECONDARY); bit 1 = the primary camera ray (CULL_PRIMARY); bit 3 is
    // reserved for the ray-traced first-person viewmodel, which the camera reaches through its own
    // overlay trace (CULL_VIEWMODEL in trace.slang) — see MASK_ALL for why that reservation matters.
    private static final int MASK_SECONDARY = RtAccel.MASK_OWN_BODY;
    private static final int MASK_PRIMARY = 0x02;
    /**
     * Default mask: visible to every ray (terrain and ordinary entities use this).
     *
     * <p>Not 0xFF: bit 3 has to stay clear so a viewmodel-only trace (mask {@code 0x08}) finds the hand and
     * nothing else. Every cull mask the world shaders actually use (0x01 / 0x02 / 0xFC-ish) still matches
     * 0xF7, so this is invisible to everything except the overlay pass it exists for.
     */
    private static final int MASK_ALL = 0xD7; // 0xF7 minus bit 5: see CULL_SECONDARY_FAR in trace.slang
    /**
     * The first-person viewmodel: reachable only by the primary above-blocks overlay trace, so it is lit by
     * and visible to the camera while no shadow, GI, reflection or held-item-light ray can ever hit it.
     */
    private static final int VIEWMODEL_MASK = 0x08;
    /** Particles are primary-ray-only: visible/lit by the camera path, invisible to shadows/GI/reflections. */
    private static final int PARTICLE_MASK = MASK_PRIMARY;
    public static boolean particlesEnabled() {
        return CausticaConfig.Rt.Entities.PARTICLES_ENABLED.value();
    }
    public static boolean glowEnabled() {
        return CausticaConfig.Rt.Entities.GLOW_ENABLED.value();
    }
    public static boolean nameTagsEnabled() {
        return CausticaConfig.Rt.Entities.NAME_TAGS_ENABLED.value();
    }

    private static int maxEntities() {
        return CausticaConfig.Rt.Entities.maxEntities();
    }

    private static int maxOrdinaryEntities() {
        return CausticaConfig.Rt.Entities.MAX_ORDINARY_ENTITIES.value();
    }

    // Capture order for a frame with more entities than the ordinary-entity cap: nearest first, so the
    // entities that fall off the end are the farthest ones rather than whichever the level happens to list
    // last. The level lists recently spawned entities (dropped items, arrows) after long-lived ones, so
    // in a crowded base it was exactly the fresh drops that went missing. Reused every frame.
    private final ArrayList<Entity> entityOrder = new ArrayList<>();
    private final ArrayList<Entity> entityOrderSorted = new ArrayList<>();
    private long[] entityOrderKeys = new long[0];
    private boolean loggedEntityCap;

    private static int maxBlockEntities() {
        return CausticaConfig.Rt.Entities.MAX_BLOCK_ENTITIES.value();
    }

    private static int maxParticles() {
        return CausticaConfig.Rt.Entities.MAX_PARTICLES.value();
    }

    private static int entityListCapacity() {
        return CausticaConfig.Rt.Entities.entityListCapacity();
    }

    private static int entityMapCapacity() {
        return CausticaConfig.Rt.Entities.entityMapCapacity();
    }

    // Chunk radius around the player to scan for block entities (chests/signs/…) each frame. Block entities
    // drawn from further away (beacon beams, end gateways) come from farBeSearch as well.
    private static int beViewChunks() {
        return CausticaConfig.Rt.Entities.BE_VIEW_CHUNKS.value();
    }

    // Block entities keep a cached mesh + BLAS keyed by BlockPos. Each frame the BE is re-meshed (cheap)
    // and its mesh hashed; the expensive BLAS is rebuilt ONLY when the mesh actually changed — so static
    // BEs cost no GPU work while animating ones (chest lid, spawner, …) rebuild every frame. New/changed
    // rebuilds are capped per frame so a burst of newly loaded chunks can't stall (over-budget BEs keep
    // their last geometry / pop in over later frames, like terrain's worker dispatch budget).
    private static int beBuildsPerFrame() {
        return CausticaConfig.Rt.Entities.BE_BUILDS_PER_FRAME.value();
    }

    // EntityGeom: four addresses + rigid displacement + three geometry triangle bases + padding = 64 B.
    private static final int TABLE_ENTRY_BYTES = 64;
    // Fixed-size geometry-table ring. Timeline completion guards host writes; ring depth avoids routine waits.
    private static final int TABLE_RING = 6;
    // Stale-cache eviction horizon and default reusable-resource ring depth.
    // Graphics timeline completion guards GPU reuse and destruction.
    private static final int KEEP_FRAMES = 4;
    private static final int FRAME_LIST_RING = KEEP_FRAMES;
    // Refit (UPDATE-mode) BLAS: persistent per-entity AS, refit in place each frame (cheap) while
    // topology is stable, instead of a full BUILD. Block entities always use the pooled-BUILD path.
    //
    // Rigid reuse: when this frame's capture is a rigid transform (translation and/or yaw) of the mesh the
    // entity's AS was last built from, reference that AS with the fitted TLAS instance transform and skip
    // the mesh upload + refit entirely — still mobs, item frames/armor stands, and spinning/bobbing
    // dropped items become table-entry + instance writes only.

    // Max per-axis residual (blocks) for a capture to count as a rigid transform of the reference mesh.
    // Well below a texel (1/16 block) and DLSS-RR jitter; float pose math noise is ~1e-5.
    private static final float RIGID_FIT_EPS = 2.0e-3f;

    // Each per-entity ring slot owns one persistent AS. Timeline completion guards cursor reuse,
    // mapped writes, refits, rebuilds, and destruction.
    private static final int REFIT_RING = KEEP_FRAMES;
    // Force a periodic full rebuild of a slot's AS to bound BVH-quality degradation from repeated refits
    // (an entity that deforms a lot would otherwise refit the same BVH topology forever). Per-slot count.
    private static final int REFIT_REBUILD_INTERVAL = 120;

    // Treat per-vertex displacements as rigid when every vertex agrees within this tolerance, avoiding a
    // transient disp buffer for plain whole-entity translation.
    private static final float RIGID_DISP_EPS = 1.0e-5f;
    private static final long MOTION_PAGE_BYTES = 1L << 20;
    private static final long MOTION_ALIGNMENT = 16L;
    private static final int MOTION_UNUSED_RETIRE_CYCLES = 16;
    private static final int TRANSIENT_BUFFER_LIST_CAPACITY = 8;
    // Identity 3x4 row-major. Particles are already captured in rebased space; dynamic entities use a
    // translate/yaw instance transform because their geometry is captured around the entity anchor.
    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0};
    private static final Motion NO_MOTION = new Motion(0L, 0f, 0f, 0f);
    // Stand-in for "no ParticleEngine groups this frame", so the capture below can still run for weather
    // (which is not a ParticleEngine effect) without duplicating the loop or nesting it in a branch.
    private static final List<ParticleGroup<?>> NO_PARTICLE_GROUPS = List.of();

    // Reusable capture pipeline (single-threaded on the render thread).
    private final RtEntityCollector collector = new RtEntityCollector();
    private final RtEntityCapture capture = new RtEntityCapture();
    private final PoseStack entityPoseStack = new PoseStack();
    private final PoseStack blockEntityPoseStack = new PoseStack();
    private CameraRenderState cameraState;
    // Particle capture: a VertexConsumer adapter that funnels MC's billboard quads into `capture` (the
    // shared entity mesh). We extract each live particle into `particleScratch`, accumulate per-vertex
    // motion-vector displacements in `particleDisp`, and key the previous-frame center off particle
    // identity in `particlePrev` (rebuilt each frame → prunes dead particles).
    private final RtParticleCapture particleCapture = new RtParticleCapture(capture);
    private final QuadParticleRenderState particleScratch = new QuadParticleRenderState();
    private final FloatArrayList particleDisp = new FloatArrayList();
    private IdentityHashMap<Particle, ParticlePrev> particlePrev = new IdentityHashMap<>();
    private IdentityHashMap<Particle, ParticlePrev> particleCur = new IdentityHashMap<>();
    private final float[] particleCenterScratch = new float[3];

    /** Previous frame's particle center (rebase-space) + that frame's rebase origin, for the MV diff. */
    private static final class ParticlePrev {
        float cx, cy, cz;
        int rbx, rby, rbz;

        void set(float cx, float cy, float cz, int rbx, int rby, int rbz) {
            this.cx = cx;
            this.cy = cy;
            this.cz = cz;
            this.rbx = rbx;
            this.rby = rby;
            this.rbz = rbz;
        }
    }

    private TableSlot[] tableRing;
    private int tableCapacity;
    private int tableSlot;

    private final FrameLists[] frameLists = new FrameLists[FRAME_LIST_RING];

    // Previous frame's captured entity-local vertex positions + its interpolated world anchor, keyed by
    // entity id. Maps are swapped/reused each frame: entries not seen this frame fall out, while visible
    // entities keep their float[] backing to avoid steady-state allocation churn.
    private Int2ObjectOpenHashMap<EntityPrev> prevVerts = new Int2ObjectOpenHashMap<>(entityMapCapacity());
    private Int2ObjectOpenHashMap<EntityPrev> curVerts = new Int2ObjectOpenHashMap<>(entityMapCapacity());

    // What glows this frame + the camera-relative offset (camera pos - rebase
    // origin) their positions are captured against, for RtGlowOutlineFeature's raster pass. Rebuilt every frame.
    private final RtGlowShapes glowShapes = new RtGlowShapes(RtEntityTextures.INSTANCE::viewOfSlot);
    private float glowCamOffsetX, glowCamOffsetY, glowCamOffsetZ;

    /** The shapes of this frame's glowing entities; empty if there are none (or glow is disabled). */
    public RtGlowShapes glowShapes() {
        return glowShapes;
    }

    public float glowCamOffsetX() {
        return glowCamOffsetX;
    }

    public float glowCamOffsetY() {
        return glowCamOffsetY;
    }

    public float glowCamOffsetZ() {
        return glowCamOffsetZ;
    }

    // This frame's visible name tags (see NameTagEntity), captured off the SAME EntityRenderState vanilla's
    // own EntityRenderer.extractNameTags already populates (shouldShowName/crosshair-look/distance rules,
    // computed as a side effect of the dispatcher.extractEntity call captureEntities already makes) — no
    // reimplementation of that logic. Positions are rebase-space (same convention as glowShapes); consumed
    // by RtNameTagFeature's raster pass, which reuses glowCamOffset{X,Y,Z} (same camera, same frame).
    private final List<NameTagEntity> nameTagBatches = new ArrayList<>();
    private static final float NAME_TAG_LINE = 9.0f * 1.15f * 0.025f; // how far a name moves up over the score below it

    /** This frame's visible name tags, or an empty list if none (or name tags are disabled). */
    public List<NameTagEntity> nameTagBatches() {
        return nameTagBatches;
    }

    /** This frame's camera orientation (view-to-world rotation) — the billboard rotation name tags face. */
    public Quaternionf cameraOrientation() {
        return cameraState.orientation;
    }

    public CameraRenderState getCameraStateForCollector() {
        return cameraState;
    }

    public PoseStack getBlockEntityPoseStack() {
        return blockEntityPoseStack;
    }

    /** Last frame's posed mesh for one entity: local vertex positions + its interpolated world anchor. */
    private static final class EntityPrev {
        float[] verts = new float[0];
        int size;
        float anchorX, anchorY, anchorZ;
        RtBoatHull boatHull;
    }

    private long retainedGeometryBytes;

    // Persistent per-entity acceleration structures, keyed by entity id, for refit.
    private final Int2ObjectOpenHashMap<EntityAccel> entityAccels = new Int2ObjectOpenHashMap<>(entityMapCapacity());

    // Persistent per-block-entity geometry, keyed by BlockPos.asLong(). Built once and reused every frame.
    private final Map<Long, BeEntry> beCache = new HashMap<>();
    private final List<BeCandidate> beCandidates = new ArrayList<>();
    private final List<WorldPushData.BoatHull> boatHulls = new ArrayList<>();
    private final ArrayDeque<BeCandidate> beCandidatePool = new ArrayDeque<>();
    // Beacons and end gateways past the per-frame square, which vanilla still draws.
    private final FarBlockEntitySearch<BlockEntity> farBeSearch = new FarBlockEntitySearch<>();
    private final FarBeSource farBeSource = new FarBeSource();
    private final RtSettledBlocks<BlockState> settledBlocks = new RtSettledBlocks<>();
    // (Re)builds recorded so far this frame, reset each beginFrame; gates new BE builds to BE_BUILDS_PER_FRAME.
    private int beBuildsThisFrame;

    private RtEntities() {
        for (int i = 0; i < frameLists.length; i++) {
            frameLists[i] = new FrameLists();
        }
    }

    /**
     * Cached block-entity geometry. The mesh is captured in <b>block-local</b> space (identity submit pose),
     * so it is rebase-independent — only the per-frame TLAS instance transform ({@code blockPos − rebase})
     * changes, exactly like a terrain section. The BLAS + mesh buffers are this entry's own VMA allocations
     * and persist until the BE is evicted (out of window / unloaded) or rebuilt (its mesh changed);
     * {@code idx/uv/prim} are read by the hit shader every frame via the geometry table, so they must stay
     * alive while traced.
     */
    private static final class BeEntry {
        RtAccel accel;
        RtBuffer backing;                        // this entry's own AS backing
        RtBuffer geometry;                       // packed positions / indices / UVs / primitive data
        long indexAddr, uvAddr, primAddr;
        int[] bucketTris;
        int bx, by, bz;                          // block position (drives the per-frame instance transform)
        long meshHash;                           // hash of the captured mesh — rebuild only when it changes
        long lastSeen;                           // last frame this BE was in the scan window — for eviction
        float[] prevVerts;                       // block-local verts at this build, for the per-vertex MV diff
        int staticFrames;                        // consecutive full captures that matched meshHash
        long lastEmitFrame = -1L;                // last frame this entry was emitted into the TLAS
        long lastCapture;                        // frame of the last full capture
        long signature;                          // beSignature() at the last full capture
        BlockEntity owner;                       // the block entity of the last full capture
        int textureGeneration;                   // texture slot generation at the last full capture
        // Animated mode (animId != 0): the mesh changed on several captures in a row, so instead of a fresh
        // BLAS + buffers per frame it is refit in place through the entity ring under this synthetic id;
        // accel/backing/geometry are null meanwhile. changedFrames counts consecutive changed captures,
        // settledFrames consecutive unchanged ones while animated.
        int animId;
        int changedFrames;
        int settledFrames;
        final TrackedGraphicsUse graphicsUse = new TrackedGraphicsUse();
    }

    /** One persistent updatable AS in an entity's ring: its own backing buffer + the topology it
     *  was built for (refit requires identical indices as well as counts) + refit bookkeeping. */
    private static final class EntitySlot {
        EntityAccel owner;
        RtAccel accel;
        RtBuffer backing;
        RtBuffer geometry;
        RtBuffer refitScratch;
        boolean updatable;
        int vertCount = -1;
        int triCount = -1;
        int[] bucketTris;
        int[] indices;
        int indexCount;
        long updateScratchSize;
        int updatesSinceBuild;
        final TrackedGraphicsUse graphicsUse = new TrackedGraphicsUse();
    }

    /** A per-entity ring of {@link EntitySlot}s, cycled one-per-frame so a refit never writes an AS still
     *  in flight, plus the last frame the entity was captured (drives eviction). Also holds the rigid-reuse
     *  reference: the entity-local mesh contents of the most recently written AS and the
     *  cache-owned shading buffers the geometry table points at on reuse frames. */
    private static final class EntityAccel {
        final EntitySlot[] ring = new EntitySlot[REFIT_RING];
        int cursor;
        long lastSeen;
        // Rigid-reuse reference (refAccel == null → no reusable build yet). refVerts are the exact
        // positions the AS was last built/refit from; a frame whose capture is a rigid transform of them
        // reuses the AS through the TLAS instance transform. Reuse frames only READ the AS, so referencing
        // the last-written ring slot while it is in flight is safe.
        RtAccel refAccel;
        EntitySlot refSlot;
        float[] refVerts;
        int refVertCount = -1;
        int refIdxCount = -1;
        long refShadeHash;                      // rotation-invariant uv+prim hash (catches tint/sprite swaps)
        long refIndexAddr, refUvAddr, refPrimAddr;
        int[] refBucketTris;
        long retryYawFitAfter;
        // Static reuse: how many consecutive captures came out identical to the one before (same local
        // mesh, same anchor), the local transform the last emission placed the reference mesh with, and
        // the frame it was emitted in.
        int staticFrames;
        float[] lastLocal = IDENTITY;
        long lastEmitFrame = -1L;
    }

    /** This frame's terrain and dynamic instance segments, entity BLAS builds, and geometry-table address. */
    public record FrameEntities(List<RtAccel.Instance> baseInstances, List<RtAccel.Instance> dynamicInstances,
                                List<RtAccel.PreparedBlas> blas, long geomTableAddr, int geomTableCount,
                                FrameUse use) {
    }

    private record FrameUse(FrameLists lists, TableSlot table) {
    }

    private static final class TableSlot {
        final RtBuffer buffer;
        final TrackedGraphicsUse graphicsUse = new TrackedGraphicsUse();

        TableSlot(RtBuffer buffer) {
            this.buffer = buffer;
        }
    }

    /** One visible name tag: display text + the attachment point's world position (rebase-space, same
     *  convention as entity capture — see {@link RtEntities#glowCamOffsetX()} for the camera-relative
     *  offset needed to finish the transform to camera-relative space). */
    public record NameTagEntity(Component text, float x, float y, float z, boolean bright) {
    }

    private record Motion(long dispAddr, float rigidX, float rigidY, float rigidZ) {
    }

    private static final class MotionSlice {
        long mapped;
        long deviceAddress;

        MotionSlice set(RtBuffer buffer, long offset) {
            this.mapped = buffer.mapped + offset;
            this.deviceAddress = buffer.deviceAddress + offset;
            return this;
        }
    }

    /** Host-visible storage pages owned by one frame-list slot and reused after its graphics token completes. */
    private static final class MotionArena {
        private final ArrayList<RtBuffer> pages = new ArrayList<>();
        private final IntArrayList lastUsedCycles = new IntArrayList();
        private final LongArrayList dirtyEnds = new LongArrayList();
        private final MotionSlice slice = new MotionSlice();
        private int pageIndex;
        private long offset;
        private int cycle;

        void reset() {
            cycle++;
            for (int i = pages.size() - 1; i >= 0; i--) {
                if (cycle - lastUsedCycles.getInt(i) >= MOTION_UNUSED_RETIRE_CYCLES) {
                    pages.remove(i).destroy();
                    lastUsedCycles.removeInt(i);
                    dirtyEnds.removeLong(i);
                }
            }
            pageIndex = 0;
            offset = 0L;
            for (int i = 0; i < dirtyEnds.size(); i++) {
                dirtyEnds.set(i, 0L);
            }
        }

        MotionSlice allocate(RtContext ctx, long bytes) {
            long size = Math.max(bytes, MOTION_ALIGNMENT);
            while (true) {
                if (pageIndex == pages.size()) {
                    long capacity = Math.max(MOTION_PAGE_BYTES, size);
                    pages.add(ctx.createTableBuffer(capacity,
                            org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT, "entity motion arena"));
                    lastUsedCycles.add(cycle);
                    dirtyEnds.add(0L);
                    RtFrameStats.FRAME.count("vmaBufferCreates", 1);
                    RtFrameStats.FRAME.count("entityVmaBufferCreates", 1);
                }
                RtBuffer page = pages.get(pageIndex);
                long aligned = alignUp(offset, MOTION_ALIGNMENT);
                if (size <= page.size - aligned) {
                    lastUsedCycles.set(pageIndex, cycle);
                    offset = Math.addExact(aligned, size);
                    dirtyEnds.set(pageIndex, Math.max(dirtyEnds.getLong(pageIndex), offset));
                    return slice.set(page, aligned);
                }
                pageIndex++;
                offset = 0L;
            }
        }

        /** Publish all sequential displacement writes with one VMA flush per used page. */
        void flushWrites() {
            for (int i = 0; i < dirtyEnds.size(); i++) {
                long bytes = dirtyEnds.getLong(i);
                if (bytes == 0L) {
                    continue;
                }
                pages.get(i).flush(0L, bytes);
                RtFrameStats.FRAME.count("entityMotionFlushes", 1);
            }
        }

        void destroy() {
            for (RtBuffer page : pages) {
                page.destroy();
            }
            pages.clear();
            lastUsedCycles.clear();
            dirtyEnds.clear();
        }
    }

    private static long alignUp(long value, long alignment) {
        return Math.addExact(value, alignment - 1L) & -alignment;
    }

    private record EntityGeometryLayout(long positionOffset, long indexOffset,
                                        long uvOffset, long primOffset,
                                        long logicalBytes, long totalBytes) {
        private static final long REGION_ALIGNMENT = 16L;

        static EntityGeometryLayout create(int positionFloats, int indexInts, int uvFloats, int primFloats) {
            long positionBytes = Math.multiplyExact((long) positionFloats, Float.BYTES);
            long indexBytes = Math.multiplyExact((long) indexInts, Integer.BYTES);
            long uvBytes = Math.multiplyExact((long) uvFloats, Float.BYTES);
            long primBytes = Math.multiplyExact((long) primFloats, Float.BYTES);
            long indexOffset = alignUp(positionBytes);
            long uvOffset = alignUp(Math.addExact(indexOffset, indexBytes));
            long primOffset = alignUp(Math.addExact(uvOffset, uvBytes));
            long totalBytes = alignUp(Math.addExact(primOffset, primBytes));
            long logicalBytes = Math.addExact(Math.addExact(positionBytes, indexBytes),
                    Math.addExact(uvBytes, primBytes));
            return new EntityGeometryLayout(0L, indexOffset, uvOffset, primOffset,
                    logicalBytes, totalBytes);
        }

        private static long alignUp(long value) {
            return Math.addExact(value, REGION_ALIGNMENT - 1L) & -REGION_ALIGNMENT;
        }

        EntityGeometryLayout shifted(long baseOffset) {
            if (baseOffset < 0L || baseOffset >= REGION_ALIGNMENT) {
                throw new IllegalArgumentException("Invalid entity geometry base offset: " + baseOffset);
            }
            return new EntityGeometryLayout(
                    Math.addExact(positionOffset, baseOffset),
                    Math.addExact(indexOffset, baseOffset), Math.addExact(uvOffset, baseOffset),
                    Math.addExact(primOffset, baseOffset), logicalBytes, Math.addExact(totalBytes, baseOffset));
        }
    }

    private static final class BeCandidate {
        BlockEntity be;
        double dist2;
        long posKey;

        void set(BlockEntity be, double dist2, long posKey) {
            this.be = be;
            this.dist2 = dist2;
            this.posKey = posKey;
        }
    }

    /** Reads chunks for {@link #farBeSearch}; the level and dispatcher are set before each frame's share. */
    private static final class FarBeSource implements FarBlockEntitySearch.Source<BlockEntity> {
        ClientLevel level;
        BlockEntityRenderDispatcher dispatcher;
        // Whether each type's renderer reaches past the square. Renderers are rebuilt on a resource
        // reload, so this is worked out again for every search.
        private final Reference2BooleanOpenHashMap<BlockEntityType<?>> reachesByType = new Reference2BooleanOpenHashMap<>();

        @Override
        public void searchStarted() {
            reachesByType.clear();
        }

        @Override
        public void collect(int cx, int cz, List<BlockEntity> out) {
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                return;
            }
            Map<BlockPos, BlockEntity> blockEntities = chunk.getBlockEntities();
            if (blockEntities.isEmpty()) {
                return;
            }
            for (BlockEntity be : blockEntities.values()) {
                BlockEntityType<?> type = be.getType();
                boolean reaches;
                if (reachesByType.containsKey(type)) {
                    reaches = reachesByType.getBoolean(type);
                } else {
                    var renderer = dispatcher.getRenderer(be);
                    reaches = renderer != null && FarBlockEntitySearch.reachesPastSquare(
                            renderer.shouldRenderOffScreen(), renderer.getViewDistance());
                    reachesByType.put(type, reaches);
                }
                if (reaches) {
                    out.add(be);
                }
            }
        }

        void clear() {
            level = null;
            dispatcher = null;
            reachesByType.clear();
        }
    }

    private static final Comparator<BeCandidate> BE_CANDIDATE_ORDER = (a, b) -> {
        int byDistance = Double.compare(a.dist2, b.dist2);
        return byDistance != 0 ? byDistance : Long.compare(a.posKey, b.posKey);
    };

    /** Reused per-frame lists; one slot is retired before it can be selected again. */
    private static final class FrameLists {
        final ArrayList<RtAccel.Instance> instances = new ArrayList<>(entityListCapacity());
        final ArrayList<RtAccel.PreparedBlas> blas = new ArrayList<>(entityListCapacity());
        final ArrayList<RtAccel.PreparedBlas> pooledBlas = new ArrayList<>(entityListCapacity());
        final ArrayList<RtBuffer> refitScratch = new ArrayList<>(entityListCapacity());
        final ArrayList<RtBuffer> buffers = new ArrayList<>(TRANSIENT_BUFFER_LIST_CAPACITY);
        final MotionArena motion = new MotionArena();
        final ArrayList<EntitySlot> usedEntitySlots = new ArrayList<>(entityListCapacity());
        final ArrayList<BeEntry> usedBlockEntities = new ArrayList<>();
        final TrackedGraphicsUse graphicsUse = new TrackedGraphicsUse();

        void reset() {
            instances.clear();
            blas.clear();
            pooledBlas.clear();
            refitScratch.clear();
            buffers.clear();
            usedEntitySlots.clear();
            usedBlockEntities.clear();
            motion.reset();
        }

        void releaseDeferred() {
            for (RtAccel.PreparedBlas b : pooledBlas) {
                RtAccel.releaseEntityBlas(b);
            }
            for (RtBuffer s : refitScratch) {
                s.destroy();
            }
            for (RtBuffer buf : buffers) {
                buf.destroy();
            }
            instances.clear();
            blas.clear();
            pooledBlas.clear();
            refitScratch.clear();
            buffers.clear();
            usedEntitySlots.clear();
            usedBlockEntities.clear();
        }

        void destroyPersistent() {
            motion.destroy();
        }
    }

    /** Triangles of this frame's mobs, block entities, items and particles, and those of them with an alpha test. */
    private int triangles;
    private int testedTriangles;

    public int triangles() {
        return triangles;
    }

    public int testedTriangles() {
        return testedTriangles;
    }

    /** Mutable per-frame build state shared by the entity + block-entity capture passes. */
    private final class FrameBuild {
        final List<RtAccel.Instance> base;
        FrameLists lists;
        List<RtAccel.Instance> instances;
        List<RtAccel.PreparedBlas> blas;        // all BLAS ops to record this frame (BUILD + refit UPDATE)
        List<RtAccel.PreparedBlas> pooledBlas;  // transient one-shot entity BLAS ops → releaseEntityBlas
        List<RtBuffer> refitScratch;            // per-frame scratch from refit ops → destroy() (AS persists)
        List<RtBuffer> buffers;                 // transient motion/particle buffers → destroy()
        MotionArena motion;                     // suballocated entity/BE/particle displacement uploads
        long tableBase;
        long geomTableAddr;
        TableSlot table;
        int count;        // geometry-table entries / TLAS instances
        boolean entryRejected; // the last geometry-table entry named memory that no longer exists
        int logicalCount; // ordinary entities + block entities + individual particles

        final GraphicsUseWaiter graphicsUseWaiter;
        final int logicalLimit;
        final int reservedWeatherSlots;

        FrameBuild(List<RtAccel.Instance> base, RtGpuExecutor gpuExecutor) {
            this.base = base;
            this.graphicsUseWaiter = gpuExecutor.graphicsUseWaiter();
            this.logicalLimit = maxEntities();
            // Rain used to be appended after mobs, block entities and particles. Busy surface scenes
            // could hit the shared logical cap before the weather mesh was reached, so ripples remained
            // visible on the ground while their matching rain columns were absent. Reserve enough slots
            // for vanilla's complete weather grid; ordinary geometry uses the soft cap below.
            this.reservedWeatherSlots = RtWeatherCapture.willRenderWeather()
                    ? Math.min(RtWeatherCapture.MAX_CAPTURE_COLUMNS, Math.max(0, logicalLimit - 16)) : 0;
        }

        /** Soft limit for ordinary entities/particles; reserved weather slots remain available. */
        boolean full() {
            return logicalCount >= Math.max(0, logicalLimit - reservedWeatherSlots);
        }

        boolean hardFull() {
            return logicalCount >= logicalLimit;
        }

        int remainingHardSlots() {
            return Math.max(0, logicalLimit - logicalCount);
        }
    }

    /**
     * Capture this frame's model entities + block entities into per-object meshes/BLAS and merge them
     * with the terrain static instances. The caller (RtComposite) records the returned BLAS builds
     * before the TLAS build and pushes the geometry-table address. Returns terrain-only (no BLAS, addr 0)
     * when disabled or nothing captured. Dynamic entity coordinates are local and placed by TLAS instances;
     * particles remain captured rebase-relative with an identity instance.
     */
    public FrameEntities beginFrame(RtContext ctx, List<RtAccel.Instance> base, int rbx, int rby, int rbz,
                                    double camX, double camY, double camZ, Matrix4f projection, Matrix4f viewRotation) {
        boatHulls.clear();
        if (!enabled()) {
            return new FrameEntities(base, List.of(), List.of(), 0L, 0, null);
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) {
            return new FrameEntities(base, List.of(), List.of(), 0L, 0, null);
        }
        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
        setCamera(camX, camY, camZ, projection, viewRotation);

        FrameBuild build = new FrameBuild(base, ctx.gpuExecutor());
        triangles = testedTriangles = 0;
        CullingMods.pause();
        try {
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.capture")) {
                captureEntities(ctx, build, mc, level, partial, rbx, rby, rbz);
            }
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.blockEntities")) {
                captureBlockEntities(ctx, build, mc, level, partial, rbx, rby, rbz);
                captureSettledBlocks(ctx, build, level, rbx, rby, rbz);
            }
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.particles")) {
                captureModelParticles(ctx, build, mc, partial, rbx, rby, rbz, projection, viewRotation);
                captureParticles(ctx, build, mc, partial, rbx, rby, rbz, projection, viewRotation);
            }
            // Last, so the shared capture accumulator is free and the hand's mesh cannot be mistaken for a
            // refit-eligible entity mesh. Its capture was taken at the before-hand seam this composite runs in.
            try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.viewmodel")) {
                captureViewmodel(ctx, build, rbx, rby, rbz);
            }
        } catch (RuntimeException | Error t) {
            // A partially recorded frame may already have installed unbuilt BLAS into persistent slots.
            // Quiesce old frames and drop the entity cache before propagating the original failure.
            ctx.waitIdle();
            shutdown();
            throw t;
        } finally {
            CullingMods.resume();
        }
        evictStaleAccels(ctx);
        evictStaleBes(ctx);
        RtFrameStats.FRAME.count("entityRetainedGeometryBytes", retainedGeometryBytes);

        if (build.instances == null) {
            return new FrameEntities(base, List.of(), List.of(), 0L, 0, null);
        }
        try (RtFrameStats.Scope ignored = RtFrameStats.FRAME.stage("entity.uploadFlush")) {
            build.motion.flushWrites();
            if (build.count > 0) {
                build.table.buffer.flush(0L, (long) build.count * TABLE_ENTRY_BYTES);
                RtFrameStats.FRAME.count("entityTableFlushes", 1);
            }
        }
        return new FrameEntities(base, build.instances, build.blas, build.geomTableAddr, build.count,
                new FrameUse(build.lists, build.table));
    }

    /** Associate every resource returned for a successfully enqueued frame with its graphics completion. */
    public void markGraphicsUse(FrameEntities frame, GraphicsUse graphicsUse) {
        if (frame == null || frame.use == null) {
            return;
        }
        FrameLists lists = frame.use.lists;
        lists.graphicsUse.mark(graphicsUse);
        frame.use.table.graphicsUse.mark(graphicsUse);
        for (EntitySlot slot : lists.usedEntitySlots) {
            slot.graphicsUse.mark(graphicsUse);
        }
        for (BeEntry entry : lists.usedBlockEntities) {
            entry.graphicsUse.mark(graphicsUse);
        }
    }

    /** Capture animated entities (mobs, items, falling blocks) with per-object motion-vector displacement. */
    private void captureEntities(RtContext ctx, FrameBuild build, Minecraft mc, ClientLevel level, float partial, int rbx, int rby, int rbz) {
        EntityRenderDispatcher dispatcher = mc.getEntityRenderDispatcher();
        Entity cameraEntity = mc.getCameraEntity();
        // In first person the camera owner's own body must not block the primary camera ray, but it should
        // still appear in reflections / shadows / GI (so the player sees themselves in water as others would).
        // In F5 third person it renders fully, like any other entity.
        boolean firstPerson = mc.options.getCameraType().isFirstPerson();
        curVerts.clear();
        glowShapes.clear();
        nameTagBatches.clear();
        boolean glow = glowEnabled();
        boolean nameTags = nameTagsEnabled();
        glowCamOffsetX = (float) (cameraState.pos.x - rbx);
        glowCamOffsetY = (float) (cameraState.pos.y - rby);
        glowCamOffsetZ = (float) (cameraState.pos.z - rbz);
        resetPoseStack(entityPoseStack);
        int capturedThisFrame = 0;
        TickRateManager tickRate = level.tickRateManager();
        // While /tick freeze holds the world, players and what they ride go on moving.
        float movingPartial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(true);
        EntityRenderState seenBody = null;
        Entity seenBodyOf = null;
        for (Entity entity : entitiesNearestFirst(level)) {
            if (build.full() || capturedThisFrame >= maxOrdinaryEntities()) {
                break;
            }
            if (!isShown(mc, level, entity, cameraEntity)) {
                continue;
            }
            boolean firstPersonSelf = entity == cameraEntity && firstPerson
                    && !(entity instanceof LivingEntity living && living.isSleeping()); // lying in bed you see yourself
            // Invisible entities go through their renderer like any other: vanilla hides only what the
            // invisibility hides (the frame of an invisible item frame, an armour stand's or mob's body)
            // and still draws the framed item, worn armour, held items and name tags (server holograms
            // are invisible armour stands). Skipping them here dropped all of that. The one exception is
            // your own invisible body in first person (a spectator, or an invisibility potion), which
            // keeps out of reflections and shadows as before. The camera of a replay is a spectator as well.
            if (firstPersonSelf && (entity.isInvisible() || entity.isSpectator())) {
                continue;
            }
            int mask = firstPersonSelf ? MASK_SECONDARY : MASK_ALL;
            float ix;
            float iy;
            float iz;
            int id = entity.getId();
            EntityPrev prev = prevVerts.get(id);
            if (!firstPersonSelf && prev != null && canReuseStatic(entity, id)) {
                long reuseStart = RtFrameStats.FRAME.startStage();
                try {
                    appendStaticReuse(ctx, build, id, mask, prev.anchorX - rbx, prev.anchorY - rby,
                            prev.anchorZ - rbz);
                } finally {
                    RtFrameStats.FRAME.endStage("entity.capture.rigidReuse", reuseStart);
                }
                addBoatHull(prev, rbx, rby, rbz);
                curVerts.put(id, prev); // unchanged: next frame's motion is measured against the same mesh
                build.logicalCount++;
                RtFrameStats.FRAME.count("entitiesCaptured", 1);
                RtFrameStats.FRAME.count("entityStaticReuse", 1);
                capturedThisFrame++;
                continue;
            }
            capture.reset(prev != null ? prev.size / 3 : 0);
            try {
                EntityRenderState state;
                long extractStart = RtFrameStats.FRAME.startStage();
                float entityPartial = tickRate.isEntityFrozen(entity) ? partial : movingPartial;
                try {
                    state = dispatcher.extractEntity(entity, entityPartial);
                } finally {
                    RtFrameStats.FRAME.endStage("entity.capture.extract", extractStart);
                }
                // Derive placement from the extracted state so the submitted pose and TLAS anchor use the
                // same interpolation result.
                ix = (float) state.x;
                iy = (float) state.y;
                iz = (float) state.z;
                if (firstPersonSelf && (seenBody = drawnPlayer(mc, id)) != null) {
                    seenBodyOf = entity;
                    ix = (float) seenBody.x; // the shadow has to belong to what is seen
                    iy = (float) seenBody.y;
                    iz = (float) seenBody.z;
                }
                // extractEntity already ran EntityRenderer.extractNameTags (shouldShowName, crosshair-look,
                // distance cutoff, the attachment point) as a normal part of building the render state — no
                // need to reimplement any of that here, just read the result. Name tags billboard to face
                // the camera every frame (see RtNameTagFeature), so — unlike glow, whose mesh is captured
                // straight into the SAME rigid entity mesh used for the BLAS — they are never mixed into
                // `capture`: doing so would make every frame's mesh a non-rigid transform of the last
                // whenever the camera turns, defeating rigid-reuse/motion-vector fitting for every
                // name-tagged entity. RtWorldOverlay renders them in a completely separate raster pass.
                if (nameTags && !firstPersonSelf && (state.nameTag != null || state.scoreText != null)) {
                    captureNameTag(level, state, ix, iy, iz, rbx, rby, rbz);
                }
                collector.begin(capture, true);
                collector.glow().entity(entity, dispatcher.getRenderer(entity), state.lightCoords, level, entityPartial);
                resetPoseStack(entityPoseStack);
                // Capture around the entity anchor. Per-frame placement moves into the TLAS instance,
                // so ordinary world translation no longer changes the mesh or its float precision.
                long submitStart = RtFrameStats.FRAME.startStage();
                try {
                    dispatcher.submit(state, cameraState, 0.0, 0.0, 0.0, entityPoseStack, collector);
                    // The dispatcher only submits the flame overlay when its render-state gate fires;
                    // if it didn't for this capture, emit the flame ourselves so burning entities
                    // always get their fire layer (no double geometry when the gate did fire).
                    // Not every burning one shows it: a falling block and a spectator do not.
                    if (entity.displayFireAnimation() && !collector.flameSubmittedThisEntity()) {
                        // Rebase to identity first: the dispatcher may leave the pose translated;
                        // the flame must land in the same entity-local space as the body capture.
                        resetPoseStack(entityPoseStack);
                        collector.submitFlame(entityPoseStack, state, null);
                    }
                } finally {
                    RtFrameStats.FRAME.endStage("entity.capture.submit", submitStart);
                }
            } catch (Throwable t) {
                // Fail loud instead of skip-and-limp: a capture throw here is almost always our bug, and
                // swallowing it leaves the entity invisible every frame plus a per-frame MC CrashReport.
                // Propagate to composite(), which logs the full trace, disables RT, and reverts to vanilla.
                throw new RuntimeException("RT entity capture failed", t);
            } finally {
                collector.begin(null, false);
                resetPoseStack(entityPoseStack);
            }
            if (glow && !firstPersonSelf) {
                // Vanilla never draws the local player's own body in first person (no model to outline —
                // only the held-item hand), so it never shows the Glowing outline on yourself either. Our
                // capture still meshes the first-person self (for reflections/shadows/GI), so the glow mask
                // must explicitly skip it to match — otherwise it'd show an outline vanilla never would.
                collector.addGlow(glowShapes, capture, ix - rbx, iy - rby, iz - rbz);
            }
            if (capture.isEmpty()) {
                continue; // non-model entity (arrow/etc.) — no body geometry captured
            }
            sanitizePositions(capture.verts.elements(), capture.verts.size());
            // Motion vs last frame's posed mesh. New/topology-changed entities get one frame of camera-only
            // MV; rigid translation is packed into the table, deformation gets a disp buffer.
            Motion motion;
            long motionStart = RtFrameStats.FRAME.startStage();
            try {
                motion = uploadVertexMotion(ctx, build, capture.verts, prev, ix, iy, iz);
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.motion", motionStart);
            }
            boolean unchanged = prev != null && prev.size == capture.verts.size()
                    && prev.anchorX == ix && prev.anchorY == iy && prev.anchorZ == iz
                    && positionsBitwiseEqual(prev.verts, capture.verts.elements(), prev.size);
            EntityPrev stored = storeEntityPrev(prev, capture.verts, ix, iy, iz);
            stored.boatHull = collector.boatHull();
            addBoatHull(stored, rbx, rby, rbz);
            curVerts.put(id, stored);
            // Rigid reuse first: a pose that is a rigid transform of the entity's last-built mesh
            // re-references that AS through the instance transform — no upload, no refit.
            boolean reused;
            long reuseStart = RtFrameStats.FRAME.startStage();
            try {
                reused = appendRigidReuse(ctx, build, motion, id, mask, ix - rbx, iy - rby, iz - rbz);
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.rigidReuse", reuseStart);
            }
            if (!reused) {
                appendCapture(ctx, build, motion, id, ENTITY_BIT, mask,
                        translationTransform(ix - rbx, iy - rby, iz - rbz));
            }
            EntityAccel captured = entityAccels.get(id);
            if (captured != null) {
                captured.staticFrames = unchanged ? captured.staticFrames + 1 : 0;
                captured.lastEmitFrame = RtComposite.frameCounter();
            }
            build.logicalCount++;
            RtFrameStats.FRAME.count("entitiesCaptured", 1);
            capturedThisFrame++;
        }
        if (seenBody != null && !build.full()) {
            captureSeenBody(ctx, build, dispatcher, level, seenBodyOf, seenBody, partial, rbx, rby, rbz);
        }
        // Drop the references so an unloaded level's entities are not kept alive between frames.
        entityOrder.clear();
        entityOrderSorted.clear();
        Int2ObjectOpenHashMap<EntityPrev> oldPrev = prevVerts;
        prevVerts = curVerts;
        curVerts = oldPrev;
    }

    /** Near enough for a thrown snowball to be in the thrower's face, far enough for everything else to be itself. */
    private static final double SHOWN_FROM_BLOCKS = 4.0;

    /** Whether vanilla would draw an entity, if it was on screen and not too far away. */
    private boolean isShown(Minecraft mc, ClientLevel level, Entity entity, Entity cameraEntity) {
        if (entity instanceof LocalPlayer) {
            // A spectator who looks through another's eyes is there too, and not to be seen. Mods with a free camera
            // draw the player all the same.
            return entity == cameraEntity || drawnPlayer(mc, entity.getId()) != null;
        }
        if (entity == cameraEntity) {
            // The free camera itself is a player no server knows.
            return !(entity instanceof AbstractClientPlayer) || mc.getConnection() == null
                    || mc.getConnection().getPlayerInfo(entity.getUUID()) != null;
        }
        if (entity instanceof FallingBlockEntity falling) {
            return falling.getBlockState() != level.getBlockState(falling.blockPosition()); // it has landed
        }
        // Many say themselves that they are not to be seen: the rocket that pushes gliding wings, what was thrown a
        // moment ago. Vanilla hides small ones far away by the same question, so it is asked from close by; except for
        // displays, whose range the author of a map sets.
        Vec3 from = cameraState.pos;
        double distance = from.distanceTo(entity.position());
        if (!(entity instanceof Display) && distance > SHOWN_FROM_BLOCKS) {
            from = entity.position().lerp(from, SHOWN_FROM_BLOCKS / distance);
        }
        return entity.shouldRender(from.x, from.y, from.z);
    }

    /** What vanilla's own rendering draws of a player this frame, or null. Mods add to that list. */
    private static EntityRenderState drawnPlayer(Minecraft mc, int id) {
        for (EntityRenderState state : mc.gameRenderer.gameRenderState().levelRenderState.entityRenderStates) {
            if (state instanceof AvatarRenderState player && player.id == id) {
                return state;
            }
        }
        return null;
    }

    /** Not the id of any entity: what is remembered of {@link #captureSeenBody}. */
    private static final int SEEN_BODY = Integer.MIN_VALUE;

    /**
     * The own body as a mod shows it in first person, without head and perhaps without arms. It is for the eyes alone:
     * shadows and mirrors have the whole one.
     */
    private void captureSeenBody(RtContext ctx, FrameBuild build, EntityRenderDispatcher dispatcher, ClientLevel level,
                                 Entity entity, EntityRenderState state, float partial, int rbx, int rby, int rbz) {
        capture.reset();
        collector.begin(capture, false);
        collector.glow().entity(entity, dispatcher.getRenderer(entity), state.lightCoords, level, partial);
        resetPoseStack(entityPoseStack);
        try {
            dispatcher.submit(state, cameraState, 0.0, 0.0, 0.0, entityPoseStack, collector);
        } catch (Throwable t) {
            throw new RuntimeException("RT capture of the own body failed", t);
        } finally {
            collector.begin(null, false);
            resetPoseStack(entityPoseStack);
        }
        float x = (float) state.x;
        float y = (float) state.y;
        float z = (float) state.z;
        if (glowEnabled()) {
            collector.addGlow(glowShapes, capture, x - rbx, y - rby, z - rbz);
        }
        if (capture.isEmpty()) {
            return;
        }
        sanitizePositions(capture.verts.elements(), capture.verts.size());
        EntityPrev prev = prevVerts.get(SEEN_BODY);
        Motion motion = uploadVertexMotion(ctx, build, capture.verts, prev, x, y, z);
        curVerts.put(SEEN_BODY, storeEntityPrev(prev, capture.verts, x, y, z));
        appendCapture(ctx, build, motion, -1, ENTITY_BIT, MASK_PRIMARY, translationTransform(x - rbx, y - rby, z - rbz));
        build.logicalCount++;
    }

    private void addBoatHull(EntityPrev boat, int rbx, int rby, int rbz) {
        if (boat.boatHull != null && boatHulls.size() < WorldPushData.BOATS_CAPACITY) {
            boatHulls.add(boat.boatHull.at(boat.anchorX - rbx, boat.anchorY - rby, boat.anchorZ - rbz));
        }
    }

    /** The rooms inside the boats that are afloat this frame (see {@link RtBoatHull}). */
    public WorldPushData.BoatHull[] boatHulls() {
        return boatHulls.toArray(WorldPushData.BoatHull[]::new);
    }

    /**
     * The level's entities, in the level's own order while they all fit under the cap, otherwise sorted
     * by distance from the camera so the cap drops the farthest ones. Invisible entities are included:
     * their renderers still draw what invisibility leaves visible (see captureEntities).
     */
    private Iterable<Entity> entitiesNearestFirst(ClientLevel level) {
        entityOrder.clear();
        for (Entity entity : level.entitiesForRendering()) {
            entityOrder.add(entity);
        }
        int count = entityOrder.size();
        int cap = maxOrdinaryEntities();
        if (count <= cap) {
            return entityOrder;
        }
        if (!loggedEntityCap) {
            loggedEntityCap = true;
            dev.comfyfluffy.caustica.CausticaMod.LOGGER.info("RT entities: {} entities are loaded, more than the "
                    + "{} ray traced per frame (entities.max-ordinary-entities); the farthest are left out "
                    + "(logged once)", count, cap);
        }
        if (entityOrderKeys.length < count) {
            entityOrderKeys = new long[Math.max(count, entityOrderKeys.length * 2)];
        }
        double cx = cameraState.pos.x, cy = cameraState.pos.y, cz = cameraState.pos.z;
        for (int i = 0; i < count; i++) {
            Entity entity = entityOrder.get(i);
            double dx = entity.getX() - cx, dy = entity.getY() - cy, dz = entity.getZ() - cz;
            // A non-negative float orders the same as its bit pattern, so distance and index pack into
            // one sortable long with no per-frame allocation.
            float distSq = (float) Math.min(dx * dx + dy * dy + dz * dz, Float.MAX_VALUE);
            entityOrderKeys[i] = ((long) Float.floatToRawIntBits(distSq) << 32) | i;
        }
        java.util.Arrays.sort(entityOrderKeys, 0, count);
        entityOrderSorted.clear();
        for (int i = 0; i < count; i++) {
            entityOrderSorted.add(entityOrder.get((int) entityOrderKeys[i]));
        }
        return entityOrderSorted;
    }

    private static void resetPoseStack(PoseStack poseStack) {
        while (!poseStack.isEmpty()) {
            poseStack.popPose();
        }
        poseStack.setIdentity();
    }

    /**
     * Gather one entity's name tag (world position + text) into {@link #nameTagBatches}: bright in the open, pale
     * behind a block or while sneaking, and not at all for both, as in vanilla. Positions are world-space
     * (unrebased) until the very end, matching {@code level.clip}'s coordinate space; the rebase subtraction
     * happens last.
     */
    private void captureNameTag(ClientLevel level, EntityRenderState state, float ix, float iy, float iz,
                                 int rbx, int rby, int rbz) {
        Vec3 attach = state.nameTagAttachment;
        if (attach == null) {
            return;
        }
        double wx = ix + attach.x;
        double wy = iy + attach.y + 0.5;
        double wz = iz + attach.z;
        // The 5-arg (Vec3,Vec3,Block,Fluid,Entity) overload NPEs on a null entity (it unconditionally builds
        // an EntityCollisionContext via CollisionContext.of, which requireNonNulls it) — this raycast isn't
        // for any particular entity's own collision shape, so pass an empty CollisionContext directly.
        HitResult hit = level.clip(new ClipContext(cameraState.pos, new Vec3(wx, wy, wz),
                ClipContext.Block.VISUAL, ClipContext.Fluid.NONE, CollisionContext.empty()));
        boolean hidden = hit.getType() != HitResult.Type.MISS; // a block is between the camera and the tag
        if (hidden && state.isDiscrete) {
            return; // who sneaks is not given away by the name
        }
        boolean bright = !hidden && !state.isDiscrete;
        float x = (float) wx - rbx;
        float y = (float) wy - rby;
        float z = (float) wz - rbz;
        if (state.scoreText != null) {
            nameTagBatches.add(new NameTagEntity(state.scoreText, x, y, z, bright));
            y += NAME_TAG_LINE;
        }
        if (state.nameTag != null) {
            nameTagBatches.add(new NameTagEntity(state.nameTag, x, y, z, bright));
        }
    }

    /**
     * Upload this entity's world-space motion-vector displacement. Captures are entity-local, so the delta
     * is {@code (anchorCur + vertexCur) - (anchorPrev + vertexPrev)}. If every vertex agrees,
     * store it as a rigid vector in the geometry-table entry; otherwise write a per-vertex {@code vec4}
     * buffer directly, avoiding the old intermediate {@code float[]}.
     */
    private Motion uploadVertexMotion(RtContext ctx, FrameBuild build, FloatArrayList cur,
                                      EntityPrev prev, float anchorX, float anchorY, float anchorZ) {
        if (prev == null || prev.size != cur.size()) {
            return NO_MOTION;
        }
        float[] curVerts = cur.elements();
        float[] prevVerts = prev.verts;
        float sx = anchorX - prev.anchorX;
        float sy = anchorY - prev.anchorY;
        float sz = anchorZ - prev.anchorZ;
        int vc = cur.size() / 3;
        if (vc == 0) {
            return NO_MOTION;
        }

        long checkStart = RtFrameStats.FRAME.startStage();
        float dx0 = (curVerts[0] - prevVerts[0]) + sx;
        float dy0 = (curVerts[1] - prevVerts[1]) + sy;
        float dz0 = (curVerts[2] - prevVerts[2]) + sz;
        boolean rigid = true;
        for (int i = 1; i < vc; i++) {
            float dx = (curVerts[i * 3]     - prevVerts[i * 3])     + sx;
            float dy = (curVerts[i * 3 + 1] - prevVerts[i * 3 + 1]) + sy;
            float dz = (curVerts[i * 3 + 2] - prevVerts[i * 3 + 2]) + sz;
            if (Math.abs(dx - dx0) > RIGID_DISP_EPS
                    || Math.abs(dy - dy0) > RIGID_DISP_EPS
                    || Math.abs(dz - dz0) > RIGID_DISP_EPS) {
                rigid = false;
                break;
            }
        }
        RtFrameStats.FRAME.endStage("entity.capture.motion.check", checkStart);
        if (rigid) {
            return new Motion(0L, dx0, dy0, dz0);
        }

        beginBuildIfNeeded(ctx, build);
        long bytes = (long) vc * 4L * Float.BYTES;
        long allocStart = RtFrameStats.FRAME.startStage();
        MotionSlice disp = build.motion.allocate(ctx, bytes);
        RtFrameStats.FRAME.endStage("entity.capture.motion.alloc", allocStart);
        long writeStart = RtFrameStats.FRAME.startStage();
        long out = disp.mapped;
        for (int i = 0; i < vc; i++) {
            MemoryUtil.memPutFloat(out, (curVerts[i * 3] - prevVerts[i * 3]) + sx);
            MemoryUtil.memPutFloat(out + 4, (curVerts[i * 3 + 1] - prevVerts[i * 3 + 1]) + sy);
            MemoryUtil.memPutFloat(out + 8, (curVerts[i * 3 + 2] - prevVerts[i * 3 + 2]) + sz);
            MemoryUtil.memPutFloat(out + 12, 0f);
            out += 16;
        }
        RtFrameStats.FRAME.endStage("entity.capture.motion.write", writeStart);
        RtFrameStats.FRAME.count("entityMotionUploadBytes", bytes);
        return new Motion(disp.deviceAddress, 0f, 0f, 0f);
    }

    private static EntityPrev storeEntityPrev(EntityPrev prev, FloatArrayList cur,
                                              float anchorX, float anchorY, float anchorZ) {
        EntityPrev out = prev != null ? prev : new EntityPrev();
        int size = cur.size();
        if (out.verts.length < size) {
            out.verts = new float[size];
        }
        System.arraycopy(cur.elements(), 0, out.verts, 0, size);
        out.size = size;
        out.anchorX = anchorX;
        out.anchorY = anchorY;
        out.anchorZ = anchorZ;
        return out;
    }

    /** Core per-vertex disp builder: {@code (cur − prev) + rebaseShift}, packed vec4/vertex (w = 0). */
    private static float[] buildDisp(float[] cur, int curSize, float[] prev, float sx, float sy, float sz) {
        int vc = curSize / 3;
        float[] d = new float[vc * 4];
        for (int i = 0; i < vc; i++) {
            d[i * 4]     = (cur[i * 3]     - prev[i * 3])     + sx;
            d[i * 4 + 1] = (cur[i * 3 + 1] - prev[i * 3 + 1]) + sy;
            d[i * 4 + 2] = (cur[i * 3 + 2] - prev[i * 3 + 2]) + sz;
            d[i * 4 + 3] = 0f;
        }
        return d;
    }

    /**
     * Capture this frame's billboard particles as ONE combined mesh + BLAS (cutout, camera-only receiver),
     * with per-particle motion vectors. We iterate the LIVE {@code Particle} objects (via accessor mixins)
     * rather than the public packed render state, because only the live objects carry stable identity —
     * needed to diff each particle's center against last frame for the MV. Each particle is extracted into
     * {@link #particleScratch} (its billboard quad), funneled through {@link #particleCapture} into the
     * shared {@code capture}, and its quad center cached by identity in {@link #particlePrev}. Per-layer
     * texture slot comes from the layer's atlas (block/item/particle) via the bindless registry. One
     * {@code PARTICLE_BIT} instance with mask {@link #PARTICLE_MASK} (primary-ray only).
     */
    /**
     * Instance this frame's ray-traced first-person viewmodel. Deliberately the last capture of the frame:
     * it reuses the entity upload path verbatim (mesh, BLAS, geom-table entry, motion arena) and differs
     * only in where its geometry comes from, in the mask that keeps it out of every ray but the camera's,
     * and in the kind flag that lets the hit shaders treat it as a viewmodel.
     *
     * <p>Never fatal: a missing, empty or over-budget capture just means vanilla keeps drawing the hand.
     */
    private void captureViewmodel(RtContext ctx, FrameBuild build, int rbx, int rby, int rbz) {
        RtViewmodel viewmodel = RtViewmodel.INSTANCE;
        if (!viewmodel.hasPendingCapture()) {
            return;
        }
        // The geometry table is sized to maxEntities() and written by build.count, so one instance beyond it
        // is a wild write. Unlike the entity and particle passes, this one has no logical budget to spend
        // (it is a single instance) — the guard is purely the memory bound, and the hand yields to it.
        if (build.count + 1 > tableCapacity) {
            viewmodel.discardPendingCapture();
            return;
        }
        RtEntityCapture cap = viewmodel.pendingCapture();
        if (cap.isEmpty()) {
            viewmodel.discardPendingCapture();
            return;
        }
        float[] disp = viewmodel.motionDisplacements();
        appendCapture(ctx, build, cap, new Motion(uploadDisp(ctx, build, disp), 0f, 0f, 0f),
                -1, ENTITY_BIT, VIEWMODEL_MASK, viewmodel.instanceTransform(rbx, rby, rbz),
                RtViewmodel.GEOM_FLAG_VIEWMODEL);
        viewmodel.markInstanced();
        RtFrameStats.FRAME.count("viewmodelInstances", 1);
    }

    /**
     * Particles that are no quads but whole models: an item on its way to whoever picks it up, the ghost of an elder
     * guardian, and what a mod draws in a group of its own. Each group submits itself like an entity.
     */
    private void captureModelParticles(RtContext ctx, FrameBuild build, Minecraft mc, float partial,
                                       int rbx, int rby, int rbz, Matrix4f projection, Matrix4f viewRotation) {
        Camera cam = mc.gameRenderer.mainCamera();
        if (!particlesEnabled() || cam == null) {
            return;
        }
        Map<ParticleRenderType, ParticleGroup<?>> groups =
                ((ParticleEngineAccessor) mc.particleEngine).caustica$getParticleGroups();
        if (groups == null) {
            return;
        }
        Vec3 camPos = cam.position();
        Frustum frustum = null;
        for (ParticleGroup<?> group : groups.values()) {
            if (group instanceof QuadParticleGroup || group.isEmpty() || build.full()) {
                continue;
            }
            if (frustum == null) {
                frustum = new Frustum(viewRotation, projection);
                frustum.prepare(camPos.x, camPos.y, camPos.z);
            }
            capture.reset();
            collector.begin(capture, false);
            collector.glow().clear();
            try {
                group.extractRenderState(frustum, cam, partial).submit(collector, cameraState);
            } catch (Throwable t) {
                throw new RuntimeException("RT capture of model particles failed", t);
            } finally {
                collector.begin(null, false);
            }
            if (capture.isEmpty()) {
                continue;
            }
            sanitizePositions(capture.verts.elements(), capture.verts.size());
            // The ghost is an effect in front of the eyes. In mirrors and shadows it would stand in the room.
            int mask = group instanceof ItemPickupParticleGroup ? MASK_ALL : PARTICLE_MASK;
            appendCapture(ctx, build, NO_MOTION, -1, ENTITY_BIT, mask, translationTransform(
                    (float) (camPos.x - rbx), (float) (camPos.y - rby), (float) (camPos.z - rbz)));
            build.logicalCount++;
            RtFrameStats.FRAME.count("modelParticleGroups", 1);
        }
    }

    private void captureParticles(RtContext ctx, FrameBuild build, Minecraft mc, float partial,
                                  int rbx, int rby, int rbz, Matrix4f projection, Matrix4f viewRotation) {
        int particleLimit = maxParticles();
        boolean ordinaryParticlesAllowed = particlesEnabled() && particleLimit > 0 && !build.full();
        boolean weatherActive = RtWeatherCapture.willRenderWeather();
        if (build.hardFull() || (!ordinaryParticlesAllowed && !weatherActive)) {
            particlePrev.clear();
            particleCur.clear();
            return;
        }
        Camera cam = mc.gameRenderer.mainCamera();
        if (cam == null) {
            return;
        }
        Map<ParticleRenderType, ParticleGroup<?>> groups = ordinaryParticlesAllowed
                ? ((ParticleEngineAccessor) mc.particleEngine).caustica$getParticleGroups() : Map.of();
        boolean anyParticles = ordinaryParticlesAllowed && groups != null && !groups.isEmpty();
        // Weather is an independent renderer feature: disabling ordinary ray-traced particles must not
        // remove rain while the ground still responds to precipitation. Capture weather first, before
        // ordinary billboard particles can consume the shared geometry/logical-instance budget.
        int weatherReserve = weatherActive ? Math.min(RtWeatherCapture.MAX_CAPTURE_COLUMNS,
                Math.max(0, particleLimit * 7 / 8)) : 0;
        int ordinaryParticleLimit = ordinaryParticlesAllowed ? Math.max(0, particleLimit - weatherReserve) : 0;
        if (!anyParticles && !weatherActive) {
            particlePrev.clear();
            particleCur.clear();
            return;
        }
        capture.reset();
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_ANY_HIT;
        particleDisp.clear();
        // extract() emits camera-relative positions; shift them into rebased space (identity instance).
        Vec3 camPos = cam.position();
        particleCapture.setOffset((float) (camPos.x - rbx), (float) (camPos.y - rby), (float) (camPos.z - rbz));
        // Capture vanilla weather BEFORE ordinary particles. This guarantees the rain/snow columns
        // are present over the full surface grid even in entity-heavy scenes, and it works when the
        // generic ParticleEngine capture toggle is off. These are real vertical sheets, clipped by
        // vanilla to each column's motion-blocking heightmap, so they stop at leaves and roofs.
        int weatherVertBefore = capture.verts.size() / 3;
        int weatherBudget = weatherActive
                ? Math.min(RtWeatherCapture.MAX_CAPTURE_COLUMNS, build.remainingHardSlots()) : 0;
        int weatherColumns = weatherBudget > 0
                ? RtWeatherCapture.INSTANCE.capture(capture, particleCapture, camPos, weatherBudget) : 0;
        int weatherVertAfter = capture.verts.size() / 3;
        // Weather columns are pinned in world X/Z and animate only through their scrolling UVs.
        // They therefore use zero motion vectors, then ordinary particle MVs append after them.
        for (int i = weatherVertBefore; i < weatherVertAfter; i++) {
            particleDisp.add(0f);
            particleDisp.add(0f);
            particleDisp.add(0f);
            particleDisp.add(0f);
        }
        build.logicalCount += weatherColumns;
        RtFrameStats.FRAME.count("weatherColumnsCaptured", weatherColumns);
        // Reject particles whose world-space bounds are wholly outside before paying extract/build-layer
        // cost. The center test after extraction retains the existing exact inclusion behavior for bounds
        // which intersect the frustum.
        Frustum frustum = new Frustum(viewRotation, projection);
        frustum.prepare(camPos.x, camPos.y, camPos.z);
        IdentityHashMap<Particle, ParticlePrev> cur = particleCur;
        cur.clear();
        int particlesCaptured = 0;
        try {
            particleGroups:
            for (ParticleGroup<?> group : anyParticles ? groups.values() : NO_PARTICLE_GROUPS) {
                Queue<? extends Particle> queue = ((ParticleGroupAccessor) group).caustica$getParticles();
                for (Particle p : queue) {
                    if (build.full() || particlesCaptured >= ordinaryParticleLimit) {
                        break particleGroups;
                    }
                    if (!(p instanceof SingleQuadParticle sq)) {
                        continue; // see captureModelParticles
                    }
                    if (!frustum.isVisible(p.getBoundingBox())) {
                        continue;
                    }
                    int vb = capture.verts.size(), ib = capture.idx.size();
                    int ub = capture.uvList.size(), prb = capture.prim.size(), abb = capture.alphaBuckets.size();
                    int vertBefore = vb / 3;
                    particleScratch.clear();
                    sq.extract(particleScratch, cam, partial);
                    // Vanilla's little rain-impact/splash particles are ordinary ParticleEngine quads,
                    // separate from WeatherEffectRenderer's large rain columns. Tag those too, so both
                    // use the same neutral droplet tint, stochastic alpha and thin-lens refraction.
                    capture.currentPrimFlags = isRainImpactParticle(p)
                            ? RtEntityCapture.PRIM_FLAG_WEATHER : 0;
                    Vec3 particlePos = p.getBoundingBox().getCenter();
                    particleCapture.setGlow(RtParticleGlow.ambientBlockLight(p, mc.level,
                            particlePos.x, particlePos.y, particlePos.z),
                            RtParticleGlow.scale(p), RtParticleGlow.glowsInFullLight(p));
                    try {
                        for (SingleQuadParticle.Layer layer : particleScratch.layers()) {
                            capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(layer.textureAtlasLocation());
                            particleScratch.buildLayer(layer, particleCapture);
                            particleCapture.flush();
                        }
                    } finally {
                        particleCapture.setGlow(-1, 0.0f, false);
                        capture.currentPrimFlags = 0;
                    }
                    int vertAfter = capture.verts.size() / 3;
                    if (vertAfter == vertBefore) {
                        continue; // nothing captured for this particle
                    }
                    particleCenter(vertBefore, vertAfter, particleCenterScratch);
                    // pointInFrustum wants the world position: rebased center + rebase origin.
                    if (!frustum.pointInFrustum(particleCenterScratch[0] + rbx, particleCenterScratch[1] + rby, particleCenterScratch[2] + rbz)) {
                        capture.verts.size(vb); // off-screen → truncate this particle back out (clean quad boundary)
                        capture.idx.size(ib);
                        capture.uvList.size(ub);
                        capture.prim.size(prb);
                        capture.alphaBuckets.size(abb);
                        continue;
                    }
                    appendParticleMv(p, particleCenterScratch, vertBefore, vertAfter, rbx, rby, rbz, cur);
                    build.logicalCount++;
                    particlesCaptured++;
                }
            }

        } catch (Throwable t) {
            capture.reset();
            particleDisp.clear();
            throw new RuntimeException("RT particle capture failed", t); // propagate to composite() (see entity path)
        }
        RtFrameStats.FRAME.count("particlesCaptured", particlesCaptured);
        if (anyParticles) {
            IdentityHashMap<Particle, ParticlePrev> oldPrev = particlePrev;
            particlePrev = cur;
            particleCur = oldPrev;
        } else {
            particlePrev.clear();
            particleCur.clear();
        }
        if (capture.isEmpty()) {
            return;
        }
        long dispAddr = uploadDisp(ctx, build, particleDisp);
        appendCapture(ctx, build, new Motion(dispAddr, 0f, 0f, 0f),
                -1, PARTICLE_BIT, PARTICLE_MASK, IDENTITY); // one combined mesh, per-particle MV
    }

    /**
     * Detect vanilla rain/splash billboards by their class hierarchy, so mappings or loader remapping do
     * not require hard-linking an internal particle class that can be nested or renamed between MC builds.
     * The regular particle path is retained for every unrelated effect (fire, crits, spell particles, etc.).
     */
    private static boolean isRainImpactParticle(Particle particle) {
        return RAIN_IMPACTS.get(particle.getClass());
    }

    private static final ClassValue<Boolean> RAIN_IMPACTS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> particle) {
            for (Class<?> type = particle; type != null && type != Particle.class; type = type.getSuperclass()) {
                if (namesRainImpact(type.getSimpleName())) {
                    return true;
                }
            }
            return false;
        }
    };

    /** From the start of the name: the bits of a broken block are a TerRAINPARTICLE as well. */
    static boolean namesRainImpact(String className) {
        String name = className.toLowerCase(java.util.Locale.ROOT);
        return name.startsWith("rainparticle") || name.startsWith("rainsplash") || name.startsWith("raindrop")
                || name.equals("splashparticle") || name.startsWith("waterdropparticle");
    }

    /** Average (rebase-space) position of a captured particle's verts — approximates the particle center. */
    private void particleCenter(int vertBefore, int vertAfter, float[] out) {
        float[] v = capture.verts.elements();
        float cx = 0f, cy = 0f, cz = 0f;
        for (int i = vertBefore; i < vertAfter; i++) {
            cx += v[i * 3];
            cy += v[i * 3 + 1];
            cz += v[i * 3 + 2];
        }
        int vc = vertAfter - vertBefore;
        out[0] = cx / vc;
        out[1] = cy / vc;
        out[2] = cz / vc;
    }

    /**
     * Compute one particle's motion-vector displacement (its quad center vs. last frame's, keyed by
     * identity) and write it for each of the particle's vertices into {@link #particleDisp}. All four
     * billboard verts share the center displacement (per-particle-rigid MV).
     */
    private void appendParticleMv(Particle p, float[] center, int vertBefore, int vertAfter,
                                  int rbx, int rby, int rbz, IdentityHashMap<Particle, ParticlePrev> cur) {
        ParticlePrev prev = particlePrev.remove(p);
        // World displacement = (curCenter − prevCenter) + (rebaseCur − rebasePrev). New particle ⇒ 0 (no MV).
        float dx = prev == null ? 0f : (center[0] - prev.cx) + (rbx - prev.rbx);
        float dy = prev == null ? 0f : (center[1] - prev.cy) + (rby - prev.rby);
        float dz = prev == null ? 0f : (center[2] - prev.cz) + (rbz - prev.rbz);
        for (int i = vertBefore; i < vertAfter; i++) {
            particleDisp.add(dx);
            particleDisp.add(dy);
            particleDisp.add(dz);
            particleDisp.add(0f);
        }
        if (prev == null) {
            prev = new ParticlePrev();
        }
        prev.set(center[0], center[1], center[2], rbx, rby, rbz);
        cur.put(p, prev);
    }

    /**
     * Capture block entities (chests, signs, …). Each BE keeps a cached mesh + BLAS keyed by BlockPos.
     * Every frame the BE is re-meshed (cheap) and its mesh hashed; the expensive BLAS is rebuilt only when
     * the mesh actually changed — so static BEs cost no GPU work while animating ones (chest lid, spawner,
     * …) rebuild every frame and stay smooth. New/changed rebuilds are capped at {@link
     * #BE_BUILDS_PER_FRAME} per frame so a burst of newly loaded chunks can't stall; over-budget BEs keep
     * their last geometry / pop in over later frames. Captured block-local → placed by a translate-only
     * instance transform; static, so the MV is 0.
     *
     * <p>The chunks within {@link #beViewChunks()} of the player are scanned every frame. That covers
     * vanilla's default 64-block view distance, but a beacon beam is drawn out to the render distance and an
     * end gateway to 256 blocks, so those come from {@link FarBlockEntitySearch} beyond the square.
     */
    private void captureBlockEntities(RtContext ctx, FrameBuild build, Minecraft mc, ClientLevel level, float partial, int rbx, int rby, int rbz) {
        beBuildsThisFrame = 0;
        BlockEntityRenderDispatcher beDispatcher = mc.getBlockEntityRenderDispatcher();
        beDispatcher.prepare(cameraState.pos); // sets the camera for shouldRender / extract
        long now = RtComposite.frameCounter();
        int pcx = rbx >> 4, pcz = rbz >> 4;
        Vec3 cam = cameraState.pos;
        List<BeCandidate> candidates = beCandidates;
        for (int i = 0; i < candidates.size(); i++) {
            BeCandidate candidate = candidates.get(i);
            candidate.be = null;
            beCandidatePool.addLast(candidate);
        }
        candidates.clear();
        int viewChunks = beViewChunks();
        for (int cx = pcx - viewChunks; cx <= pcx + viewChunks; cx++) {
            for (int cz = pcz - viewChunks; cz <= pcz + viewChunks; cz++) {
                if (!level.getChunkSource().hasChunk(cx, cz) || !(level.getChunk(cx, cz) instanceof LevelChunk chunk)) {
                    continue;
                }
                for (BlockEntity be : chunk.getBlockEntities().values()) {
                    BlockPos p = be.getBlockPos();
                    double dx = p.getX() + 0.5 - cam.x;
                    double dy = p.getY() + 0.5 - cam.y;
                    double dz = p.getZ() + 0.5 - cam.z;
                    BeCandidate candidate = beCandidatePool.pollFirst();
                    if (candidate == null) {
                        candidate = new BeCandidate();
                    }
                    candidate.set(be, dx * dx + dy * dy + dz * dz, p.asLong());
                    candidates.add(candidate);
                }
            }
        }
        farBeSource.level = level;
        farBeSource.dispatcher = beDispatcher;
        List<BlockEntity> farBes = farBeSearch.advance(level, now, pcx, pcz,
                mc.options.getEffectiveRenderDistance(), farBeSource);
        for (int i = 0; i < farBes.size(); i++) {
            BlockEntity be = farBes.get(i);
            BlockPos p = be.getBlockPos();
            if (be.isRemoved() || FarBlockEntitySearch.insideSquare(p.getX() >> 4, p.getZ() >> 4, pcx, pcz, viewChunks)) {
                continue; // broken, unloaded, or already listed by the square above
            }
            var renderer = beDispatcher.getRenderer(be);
            if (renderer == null || !renderer.shouldRender(be, cam)) {
                continue; // past its view distance, where vanilla doesn't draw it either
            }
            double dx = p.getX() + 0.5 - cam.x;
            double dy = p.getY() + 0.5 - cam.y;
            double dz = p.getZ() + 0.5 - cam.z;
            BeCandidate candidate = beCandidatePool.pollFirst();
            if (candidate == null) {
                candidate = new BeCandidate();
            }
            candidate.set(be, dx * dx + dy * dy + dz * dz, p.asLong());
            candidates.add(candidate);
        }
        if (candidates.size() > 1) {
            candidates.sort(BE_CANDIDATE_ORDER);
        }
        int firstBlockEntity = build.count;
        beCaptureStart = System.nanoTime();
        boolean reuseEnabled = CausticaConfig.Rt.Entities.STATIC_REUSE.value();
        int textureGeneration = RtEntityTextures.INSTANCE.generation();
        for (BeCandidate candidate : candidates) {
            if (candidate.be instanceof PistonMovingBlockEntity) {
                settledBlocks.moving(candidate.posKey);
            }
        }
        for (BeCandidate candidate : candidates) {
            if (build.full() || build.count - firstBlockEntity >= maxBlockEntities()) {
                break;
            }
            crackSlot = 0;
            if (reuseEnabled && reuseStaticBe(ctx, build, beDispatcher, level, candidate, partial, now,
                    textureGeneration, rbx, rby, rbz)) {
                continue;
            }
            updateBlockEntity(ctx, build, beDispatcher, candidate.be, partial, now, rbx, rby, rbz);
        }
    }

    /** A falling block has landed. Vanilla is told so by the server, to draw it until its terrain is ready. */
    public void blockSettled(BlockPos pos, BlockState state) {
        settledBlocks.settled(pos.asLong(), state, System.nanoTime());
    }

    /** Draw the blocks that have come to rest but are not part of the terrain yet, see {@link RtSettledBlocks}. */
    private void captureSettledBlocks(RtContext ctx, FrameBuild build, ClientLevel level, int rbx, int rby, int rbz) {
        long now = System.nanoTime();
        settledBlocks.in(level);
        settledBlocks.arrived(pos -> {
            BlockState state = level.getBlockState(BlockPos.of(pos));
            if (!state.isAir() && !state.hasBlockEntity()) {
                settledBlocks.settled(pos, state, now);
            }
        });
        if (settledBlocks.isEmpty()) {
            return;
        }
        capture.reset();
        collector.begin(capture, false);
        collector.glow().clear();
        try {
            settledBlocks.draw(now, pos -> RtTerrain.isBehind(BlockPos.of(pos)), (pos, state) -> {
                BlockPos at = BlockPos.of(pos);
                if (build.full() || level.getBlockState(at) != state || state.getRenderShape() != RenderShape.MODEL) {
                    return;
                }
                MovingBlockRenderState block = new MovingBlockRenderState();
                block.randomSeedPos = at;
                block.blockPos = at;
                block.blockState = state;
                block.biome = level.getBiome(at);
                block.cardinalLighting = level.cardinalLighting();
                block.lightEngine = level.getLightEngine();
                resetPoseStack(blockEntityPoseStack);
                blockEntityPoseStack.translate(at.getX() - rbx, at.getY() - rby, at.getZ() - rbz);
                collector.submitMovingBlock(blockEntityPoseStack, block, 0);
                build.logicalCount++;
                RtFrameStats.FRAME.count("settledBlocks", 1);
            });
        } finally {
            resetPoseStack(blockEntityPoseStack);
            collector.begin(null, false);
        }
        if (capture.isEmpty()) {
            return;
        }
        sanitizePositions(capture.verts.elements(), capture.verts.size());
        appendCapture(ctx, build, (float[]) null, -1, ENTITY_BIT, MASK_ALL);
    }

    /** Signature for a block entity type this frame has no cheap, complete signature for. */
    private static final long BE_NO_SIGNATURE = Long.MIN_VALUE;

    /**
     * Re-emit a still block entity's cached geometry without extracting, posing and capturing it again.
     *
     * <p>Only types whose renderer reads nothing but the block state and a few animation values qualify
     * ({@link #beSignature}); the signature covers those values, so a chest lid, a bell or a skull's mouth
     * starts moving on the same frame it would have without this. The entry must also have been captured a
     * second time with the same result, have been emitted last frame, and reference texture slots that still
     * describe the same textures. One frame in {@value #BE_REVALIDATE_FRAMES} captures it in full anyway.
     */
    private boolean reuseStaticBe(RtContext ctx, FrameBuild build, BlockEntityRenderDispatcher beDispatcher,
                                  ClientLevel level, BeCandidate candidate, float partial, long now,
                                  int textureGeneration, int rbx, int rby, int rbz) {
        BeEntry entry = beCache.get(candidate.posKey);
        BlockEntity be = candidate.be;
        if (entry == null || entry.accel == null || entry.owner != be
                || entry.staticFrames < 1
                || entry.lastEmitFrame != now - 1L || entry.textureGeneration != textureGeneration
                || entry.signature == BE_NO_SIGNATURE) {
            return false;
        }
        if (((now + (candidate.posKey ^ (candidate.posKey >>> 32))) % BE_REVALIDATE_FRAMES) == 0L) {
            return false;
        }
        if (be.isRemoved() || !be.hasLevel() || breakingStage(level, candidate.posKey) >= 0) {
            return false;
        }
        try {
            var renderer = beDispatcher.getRenderer(be);
            if (renderer == null || !renderer.shouldRender(be, cameraState.pos)) {
                return false; // let the full path decide (it returns before emitting)
            }
        } catch (RuntimeException e) {
            return false;
        }
        if (beSignature(be, level, partial) != entry.signature) {
            return false;
        }
        long reuseStart = RtFrameStats.FRAME.startStage();
        try {
            entry.lastSeen = now;
            emitBe(ctx, build, entry, null, rbx, rby, rbz);
            entry.lastEmitFrame = now;
        } finally {
            RtFrameStats.FRAME.endStage("entity.blockEntities.reuse", reuseStart);
        }
        RtFrameStats.FRAME.count("blockEntityStaticReuse", 1);
        return true;
    }

    /**
     * Everything the renderer of {@code be} reads that can change without the block state changing,
     * folded into one value; {@link #BE_NO_SIGNATURE} for types where that set is not known to be small
     * and complete (banners wave with game time, campfires and shelves show items whose models can
     * animate, spawners spin, ...). The block state is compared by identity: states are interned.
     */
    static long beSignature(BlockEntity be, ClientLevel level, float partial) {
        try {
            var state = be.getBlockState();
            long h = 0x9E3779B97F4A7C15L ^ System.identityHashCode(state);
            if (be instanceof net.minecraft.world.level.block.entity.LidBlockEntity lid) {
                // Chests, trapped/copper chests and ender chests. A double chest renders the larger openness
                // of its two halves, so the other half's lid belongs in the signature too.
                h = mix(h, Float.floatToRawIntBits(lid.getOpenNess(partial)));
                if (state.hasProperty(net.minecraft.world.level.block.ChestBlock.TYPE)
                        && state.getValue(net.minecraft.world.level.block.ChestBlock.TYPE)
                        != net.minecraft.world.level.block.state.properties.ChestType.SINGLE) {
                    BlockPos other = be.getBlockPos().relative(
                            net.minecraft.world.level.block.ChestBlock.getConnectedDirection(state));
                    if (level.getBlockEntity(other) instanceof net.minecraft.world.level.block.entity.LidBlockEntity o) {
                        h = mix(h, Float.floatToRawIntBits(o.getOpenNess(partial)));
                    } else {
                        h = mix(h, -1L);
                    }
                }
                return h;
            }
            if (be instanceof net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity box) {
                return mix(h, Float.floatToRawIntBits(box.getProgress(partial)));
            }
            if (be instanceof net.minecraft.world.level.block.entity.SkullBlockEntity skull) {
                h = mix(h, Float.floatToRawIntBits(skull.getAnimation(partial)));
                var profile = skull.getOwnerProfile();
                if (profile != null) {
                    // A player head shows the default skin until its owner's skin has downloaded.
                    h = mix(h, System.identityHashCode(profile));
                    h = mix(h, System.identityHashCode(
                            Minecraft.getInstance().playerSkinRenderCache().getOrDefault(profile).renderType()));
                }
                return h;
            }
            if (be instanceof net.minecraft.world.level.block.entity.BellBlockEntity bell) {
                h = mix(h, bell.ticks);
                h = mix(h, bell.shaking ? 1L : 0L);
                return mix(h, bell.clickDirection == null ? -1L : bell.clickDirection.ordinal());
            }
            if (be instanceof net.minecraft.world.level.block.entity.DecoratedPotBlockEntity pot) {
                h = mix(h, pot.wobbleStartedAtTick);
                h = mix(h, System.identityHashCode(pot.lastWobbleStyle));
                return mix(h, System.identityHashCode(pot.getDecorations()));
            }
            if (be instanceof net.minecraft.world.level.block.entity.SignBlockEntity sign) {
                // Glowing text draws an outline only near the camera: leave those to the full path.
                var front = sign.getText(net.minecraft.world.level.block.entity.SignTextSlot.FRONT);
                var back = sign.getText(net.minecraft.world.level.block.entity.SignTextSlot.BACK);
                if (front == null || back == null || front.hasGlowingText() || back.hasGlowingText()) {
                    return BE_NO_SIGNATURE;
                }
                h = mix(h, System.identityHashCode(front));
                h = mix(h, System.identityHashCode(back));
                return mix(h, Minecraft.getInstance().isTextFilteringEnabled() ? 1L : 0L);
            }
            if (be instanceof net.minecraft.world.level.block.entity.LecternBlockEntity
                    || be instanceof net.minecraft.world.level.block.entity.CopperGolemStatueBlockEntity) {
                return h; // rendered from the block state alone
            }
            return BE_NO_SIGNATURE;
        } catch (RuntimeException e) {
            return BE_NO_SIGNATURE;
        }
    }

    /** How far the block there is broken, 0..9, or -1. */
    private static int breakingStage(ClientLevel level, long pos) {
        var progress = level.destructionProgress().isEmpty() ? null : level.destructionProgress().get(pos);
        return progress == null || progress.isEmpty() ? -1 : Math.clamp(progress.last().getProgress(), 0, 9);
    }

    private static long mix(long h, long v) {
        h ^= v;
        h *= 0xBF58476D1CE4E5B9L;
        return h ^ (h >>> 31);
    }

    /**
     * Re-mesh one block entity; rebuild its cached BLAS only if the mesh changed (budgeted); then emit it.
     *
     * <p>Behind a portal, or where a base comes into view, hundreds of signs and chests are new at once, and the text
     * of a sign takes long. So a new one is not even captured before it can be built, and once this frame's captures
     * have taken {@value #BE_CAPTURE_NANOS} ns the rest shows what it showed last, though never for long.
     */
    private void updateBlockEntity(RtContext ctx, FrameBuild build, BlockEntityRenderDispatcher beDispatcher,
                                   BlockEntity be, float partial, long now, int rbx, int rby, int rbz) {
        long key = be.getBlockPos().asLong();
        BeEntry entry = beCache.get(key);
        int breaking = breakingStage(Minecraft.getInstance().level, key);
        boolean late = breaking < 0 && System.nanoTime() - beCaptureStart > BE_CAPTURE_NANOS;
        if (entry == null) {
            if (beBuildsThisFrame >= (late ? Math.min(BE_BUILDS_WHEN_LATE, beBuildsPerFrame()) : beBuildsPerFrame())) {
                return;
            }
        } else if (late && entry.accel != null && entry.owner == be && entry.lastEmitFrame == now - 1L
                && now - entry.lastCapture < BE_CAPTURED_EVERY
                && entry.textureGeneration == RtEntityTextures.INSTANCE.generation()
                && entry.signature == beSignature(be, Minecraft.getInstance().level, partial)) {
            // Not where something is seen to have changed: a lid would take one step, stand still and then jump.
            entry.lastSeen = now;
            emitBe(ctx, build, entry, null, rbx, rby, rbz);
            entry.lastEmitFrame = now;
            return;
        }
        capture.reset();
        try {
            // The flag must equal the renderer's shouldRenderOffScreen() or vanilla returns null. Vanilla
            // splits block entities into per-section and "global" (beacons, end gateways, whose beams reach
            // far outside their section) lists; this path has no such split, so pass it through.
            var renderer = beDispatcher.getRenderer(be);
            boolean globallyRendered = renderer != null && renderer.shouldRenderOffScreen();
            resetPoseStack(blockEntityPoseStack);
            BlockEntityRenderState state = beDispatcher.tryExtractRenderState(be, partial, breaking < 0 ? null
                    : new ModelFeatureRenderer.CrumblingOverlay(breaking, blockEntityPoseStack.last()), globallyRendered);
            if (state == null) {
                return; // distance-culled or no renderer
            }
            collector.begin(capture, false);
            collector.glow().clear();
            // Identity pose ⇒ block-local mesh; world placement is the per-frame instance transform in emitBe.
            beDispatcher.submit(state, blockEntityPoseStack, collector, cameraState);
            if (collector.cracked()) {
                crackSlot = RtEntityTextures.INSTANCE.slotFor(ModelBakery.DESTROY_TYPES.get(breaking));
            }
        } catch (Throwable t) {
            throw new RuntimeException("RT block-entity capture failed", t); // propagate to composite() (see entity path)
        } finally {
            resetPoseStack(blockEntityPoseStack);
            collector.begin(null, false);
        }
        if (capture.isEmpty()) {
            return;
        }
        if (entry != null) {
            entry.lastSeen = now;
            entry.lastCapture = now;
        }
        sanitizePositions(capture.verts.elements(), capture.verts.size());
        long hash = meshHash();
        if (entry != null && entry.animId != 0) {
            entry.settledFrames = entry.meshHash == hash ? entry.settledFrames + 1 : 0;
            if (entry.settledFrames < BE_SETTLE_FRAMES || beBuildsThisFrame >= beBuildsPerFrame()) {
                emitAnimatedBe(ctx, build, entry, hash, now, rbx, rby, rbz);
                return;
            }
            // It stopped moving: cache it as a static mesh again (one build) and leave animated mode. Its
            // entity-ring slots age out like a despawned entity's.
            BeEntry rebuilt = buildBe(ctx, build, be, hash);
            rebuilt.lastSeen = now;
            beCache.put(key, rebuilt);
            entry = rebuilt;
            entry.owner = be;
            entry.signature = beSignature(be, Minecraft.getInstance().level, partial);
            entry.textureGeneration = RtEntityTextures.INSTANCE.generation();
            emitBe(ctx, build, entry, null, rbx, rby, rbz);
            entry.lastEmitFrame = now;
            return;
        }
        if (entry != null && entry.meshHash != hash && entry.owner == be
                && entry.changedFrames + 1 >= BE_ANIMATED_AFTER) {
            // Changed on several captures in a row (a waving banner, an opening lid): stop rebuilding it
            // from scratch every frame and refit it in place instead.
            enterAnimatedMode(ctx, entry);
            emitAnimatedBe(ctx, build, entry, hash, now, rbx, rby, rbz);
            return;
        }
        float[] disp = null; // static unless the mesh changed this frame (chest lid / spawner animation)
        if (entry == null || entry.meshHash != hash) {
            // Geometry changed (or new BE) → rebuild, but only within this frame's budget. Over budget: keep
            // showing the previous geometry; a brand-new BE simply pops in over the next frames.
            if (beBuildsThisFrame >= beBuildsPerFrame()) {
                if (entry != null) {
                    entry.staticFrames = 0; // showing stale geometry: never re-use it
                    entry.changedFrames = entry.owner == be ? entry.changedFrames + 1 : 0;
                    emitBe(ctx, build, entry, null, rbx, rby, rbz); // over budget: keep last geometry, no MV
                    entry.lastEmitFrame = now;
                }
                return;
            }
            // Per-vertex MV from the previous build's block-local mesh (same vertex count ⇒ pairable).
            // The BE itself doesn't move, so the world displacement is the pure local delta.
            if (entry != null && entry.prevVerts != null && entry.prevVerts.length == capture.verts.size()) {
                disp = buildDisp(capture.verts.elements(), capture.verts.size(), entry.prevVerts, 0f, 0f, 0f);
            }
            BeEntry rebuilt = buildBe(ctx, build, be, hash);
            rebuilt.lastSeen = now;
            if (entry != null) {
                rebuilt.changedFrames = entry.owner == be ? entry.changedFrames + 1 : 0;
                retireBe(ctx, entry);
            }
            beCache.put(key, rebuilt);
            entry = rebuilt;
        } else if (entry.owner == be) {
            entry.staticFrames++;
            entry.changedFrames = 0;
        } else {
            entry.staticFrames = 0;
            entry.changedFrames = 0;
        }
        entry.owner = be;
        entry.signature = beSignature(be, Minecraft.getInstance().level, partial);
        entry.textureGeneration = RtEntityTextures.INSTANCE.generation();
        emitBe(ctx, build, entry, disp, rbx, rby, rbz);
        entry.lastEmitFrame = now;
    }

    /** Texture slot of the cracks on the block entity being emitted, 0 for none... */
    private int crackSlot;
    /** ...and where it stands among the flags of the geometry table. Mirrors ENTITY_CRACK_SHIFT. */
    private static final int CRACK_SHIFT = 8;

    /** When this frame began to capture block entities, and how long it may before what can wait has to. */
    private long beCaptureStart;
    private static final long BE_CAPTURE_NANOS = 3_000_000L;
    /** New ones that still get built in a frame whose time for captures is up. */
    private static final int BE_BUILDS_WHEN_LATE = 4;
    /** One that is there gets captured at least once in this many frames, however little time there is. */
    private static final int BE_CAPTURED_EVERY = 8;
    /** One whose signature says that nothing changed is captured in full on one frame in this many all the same. */
    private static final int BE_REVALIDATE_FRAMES = 64;
    /** Consecutive changed captures after which a block entity is refit in place instead of rebuilt. */
    private static final int BE_ANIMATED_AFTER = 2;
    /** Consecutive unchanged captures after which an animated block entity is cached as static again. */
    private static final int BE_SETTLE_FRAMES = 8;
    /**
     * Synthetic entity-ring ids for animated block entities, above any id Minecraft hands out to real
     * entities (a counter from 0), so they never share a ring with one.
     */
    private static final int BE_ANIM_ID_BASE = 0x40000000;
    private int nextBeAnimId = BE_ANIM_ID_BASE;

    /** Hand a cached block entity's static BLAS and buffers back and give it an entity-ring id. */
    private void enterAnimatedMode(RtContext ctx, BeEntry entry) {
        retireBe(ctx, entry);
        entry.accel = null;
        entry.backing = null;
        entry.geometry = null;
        entry.staticFrames = 0;
        entry.settledFrames = 0;
        if (nextBeAnimId == Integer.MAX_VALUE) {
            nextBeAnimId = BE_ANIM_ID_BASE; // ~1e9 entries later; anything that old has long been evicted
        }
        entry.animId = nextBeAnimId++;
        RtFrameStats.FRAME.count("blockEntityAnimatedEnters", 1);
    }

    /**
     * Emit an animated block entity from {@link #capture}: same geometry, motion vectors and instance as the
     * static path, but uploaded into its entity-ring slot and refit rather than built into new buffers.
     */
    private void emitAnimatedBe(RtContext ctx, FrameBuild build, BeEntry entry, long hash, long now,
                                int rbx, int rby, int rbz) {
        if (build.full()) {
            return;
        }
        beginBuildIfNeeded(ctx, build);
        int size = capture.verts.size();
        float[] disp = null;
        if (entry.prevVerts != null && entry.prevVerts.length == size && entry.meshHash != hash) {
            disp = buildDisp(capture.verts.elements(), size, entry.prevVerts, 0f, 0f, 0f);
        }
        appendCapture(ctx, build, capture, new Motion(uploadDisp(ctx, build, disp), 0f, 0f, 0f), entry.animId,
                ENTITY_BIT, MASK_ALL, translationTransform(entry.bx - rbx, entry.by - rby, entry.bz - rbz),
                crackSlot << CRACK_SHIFT);
        if (entry.prevVerts == null || entry.prevVerts.length != size) {
            entry.prevVerts = new float[size];
        }
        System.arraycopy(capture.verts.elements(), 0, entry.prevVerts, 0, size);
        entry.meshHash = hash;
        entry.staticFrames = 0;
        entry.lastSeen = now;
        entry.lastEmitFrame = now;
        build.logicalCount++;
        RtFrameStats.FRAME.count("blockEntitiesCaptured", 1);
        RtFrameStats.FRAME.count("blockEntityAnimatedRefits", 1);
    }

    /** Upload the already-captured BE mesh to fresh buffers and build its BLAS (block-local). */
    private BeEntry buildBe(RtContext ctx, FrameBuild build, BlockEntity be, long hash) {
        beginBuildIfNeeded(ctx, build);
        int asInput = org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        int vertCount = capture.verts.size() / 3;
        RtEntityCapture.PackedGeometry packed = capture.packGeometry();
        int idxCount = packed.indices().size();
        EntityGeometryLayout layout = EntityGeometryLayout.create(capture.verts.size(), idxCount,
                capture.uvList.size(), packed.primitives().size());
        BlockPos p = be.getBlockPos();
        String label = "block entity " + p.getX() + "," + p.getY() + "," + p.getZ();
        long required = Math.addExact(layout.totalBytes, EntityGeometryLayout.REGION_ALIGNMENT - 1L);
        RtBuffer geometry = allocGeometry(ctx, required, asInput | storage, label + " geometry");
        layout = layout.shifted((-geometry.deviceAddress) & (EntityGeometryLayout.REGION_ALIGNMENT - 1L));
        MemoryUtil.memFloatBuffer(geometry.mapped + layout.positionOffset, capture.verts.size())
                .put(capture.verts.elements(), 0, capture.verts.size());
        MemoryUtil.memIntBuffer(geometry.mapped + layout.indexOffset, idxCount)
                .put(packed.indices().elements(), 0, idxCount);
        MemoryUtil.memFloatBuffer(geometry.mapped + layout.uvOffset, capture.uvList.size())
                .put(capture.uvList.elements(), 0, capture.uvList.size());
        MemoryUtil.memFloatBuffer(geometry.mapped + layout.primOffset, packed.primitives().size())
                .put(packed.primitives().elements(), 0, packed.primitives().size());
        geometry.flush(layout.positionOffset, layout.totalBytes - layout.positionOffset);

        long positionAddr = Math.addExact(geometry.deviceAddress, layout.positionOffset);
        long indexAddr = Math.addExact(geometry.deviceAddress, layout.indexOffset);
        long uvAddr = Math.addExact(geometry.deviceAddress, layout.uvOffset);
        long primAddr = Math.addExact(geometry.deviceAddress, layout.primOffset);
        // The cached mesh is replaced rather than updated in place, so build without ALLOW_UPDATE.
        RtAccel.PersistentBuild pb = RtAccel.preparePersistentEntityBlasBuild(ctx, positionAddr, vertCount,
                indexAddr, packed.bucketTris(), label + " BLAS");
        build.blas.add(pb.op());
        build.refitScratch.add(pb.scratch());
        beBuildsThisFrame++;

        BeEntry e = new BeEntry();
        e.lastCapture = RtComposite.frameCounter();
        e.accel = pb.accel();
        e.backing = pb.backing();
        e.geometry = geometry;
        e.indexAddr = indexAddr;
        e.uvAddr = uvAddr;
        e.primAddr = primAddr;
        e.bucketTris = packed.copyBucketTris();
        e.bx = p.getX();
        e.by = p.getY();
        e.bz = p.getZ();
        e.meshHash = hash;
        // Retain this build's block-local verts so the next rebuild can diff against them for the MV.
        e.prevVerts = java.util.Arrays.copyOf(capture.verts.elements(), capture.verts.size());
        return e;
    }

    /** FNV-1a hash of the currently captured mesh (positions + indices + per-prim data) for rebuild detection. */
    private long meshHash() {
        long h = 1469598103934665603L;
        float[] v = capture.verts.elements();
        int vn = capture.verts.size();
        for (int i = 0; i < vn; i++) {
            h = (h ^ (Float.floatToRawIntBits(v[i]) & 0xffffffffL)) * 1099511628211L;
        }
        int[] x = capture.idx.elements();
        int xn = capture.idx.size();
        for (int i = 0; i < xn; i++) {
            h = (h ^ (x[i] & 0xffffffffL)) * 1099511628211L;
        }
        float[] pr = capture.prim.elements();
        int pn = capture.prim.size();
        for (int i = 0; i < pn; i++) {
            h = (h ^ (Float.floatToRawIntBits(pr[i]) & 0xffffffffL)) * 1099511628211L;
        }
        int[] buckets = capture.alphaBuckets.elements();
        for (int i = 0; i < capture.alphaBuckets.size(); i++) {
            h = (h ^ (buckets[i] & 0xffffffffL)) * 1099511628211L;
        }
        return h;
    }

    /** Emit a cached block entity into this frame: its geometry-table entry + a TLAS instance (no GPU build). */
    private void emitBe(RtContext ctx, FrameBuild build, BeEntry e, float[] disp, int rbx, int rby, int rbz) {
        if (build.full()) {
            return;
        }
        beginBuildIfNeeded(ctx, build);
        // disp is non-null only for a BE whose mesh changed this frame (chest lid / spawner); a static BE
        // passes null ⇒ dispAddr 0 ⇒ no MV. The disp buffer is a per-frame transient, so a BE that stops
        // animating reverts to MV 0 next frame.
        long dispAddr = uploadDisp(ctx, build, disp);
        writeTableEntry(build, e.primAddr, e.indexAddr, e.uvAddr, dispAddr, 0f, 0f, 0f, e.bucketTris, crackSlot << CRACK_SHIFT,
                "block entity cache");
        // Block-local mesh placed by a translate-only instance transform (blockPos − rebase), like terrain.
        float[] xform = {1, 0, 0, e.bx - rbx, 0, 1, 0, e.by - rby, 0, 0, 1, e.bz - rbz};
        addEntityInstance(build, new RtAccel.Instance(xform, e.accel.deviceAddress,
                ENTITY_BIT | (build.count & 0x7FFFFF), MASK_ALL, RtAccel.SBT_ENTITY_OFFSET));
        build.count++;
        build.lists.usedBlockEntities.add(e);
        build.logicalCount++;
        RtFrameStats.FRAME.count("blockEntitiesCaptured", 1);
    }

    /** Retire a cached block entity's persistent AS + mesh buffers once its exact last graphics use completes. */
    private static void retireBe(RtContext ctx, BeEntry e) {
        RtAccel accel = e.accel;
        RtBuffer backing = e.backing;
        RtBuffer geometry = e.geometry;
        if (accel == null && geometry == null) {
            return; // animated mode: nothing of its own to free, its entity-ring slots age out
        }
        ctx.gpuExecutor().retireAfterGraphics(e.graphicsUse, () -> {
            RtAccel.destroyEntityAccel(accel, backing);
            geometry.destroy();
        });
        RtFrameStats.FRAME.count("entityBlockEntityRetirements", 1);
    }

    /** Drop cached block entities not seen (in window) within the last KEEP_FRAMES frames — unloaded/out of view. */
    private void evictStaleBes(RtContext ctx) {
        if (beCache.isEmpty()) {
            return;
        }
        long now = RtComposite.frameCounter();
        Iterator<Map.Entry<Long, BeEntry>> it = beCache.entrySet().iterator();
        while (it.hasNext()) {
            BeEntry e = it.next().getValue();
            if (now - e.lastSeen < KEEP_FRAMES) {
                continue;
            }
            retireBe(ctx, e);
            it.remove();
        }
    }

    // Vulkan requires buffer size > 0; a few zero-length captures (empty entity mesh, etc.) can otherwise
    // reach allocGeometry() with minSize == 0.
    private static final long MIN_BUFFER_SIZE = 256;

    /**
     * Allocate a mesh the CPU writes once, front to back, and every hit on it reads. The mapping must not be
     * read (see {@link RtContext#createTableBuffer}); what a later frame compares with is kept on the CPU.
     */
    private RtBuffer allocGeometry(RtContext ctx, long minSize, int usage, String label) {
        RtFrameStats.FRAME.count("vmaBufferCreates", 1);
        return ctx.createTableBuffer(Math.max(minSize, MIN_BUFFER_SIZE), usage, label);
    }

    private RtBuffer allocAlignedBuffer(RtContext ctx, long minSize, int usage, boolean hostVisible,
                                        String label, long addressAlignment) {
        RtFrameStats.FRAME.count("vmaBufferCreates", 1);
        return ctx.createAlignedBuffer(Math.max(minSize, MIN_BUFFER_SIZE), usage, hostVisible, label,
                addressAlignment);
    }

    /** Lazily initialise this frame's build (instance list seeded with terrain, fresh free-lists, table ring slot). */
    private void beginBuildIfNeeded(RtContext ctx, FrameBuild build) {
        if (build.instances != null) {
            return;
        }
        long beginStart = RtFrameStats.FRAME.startStage();
        try {
            beginBuild(ctx, build);
        } finally {
            RtFrameStats.FRAME.endStage("entity.beginBuild", beginStart);
        }
    }

    private void beginBuild(RtContext ctx, FrameBuild build) {
        FrameLists lists = frameLists[(int) (RtComposite.frameCounter() % frameLists.length)];
        awaitGraphicsUse(build, lists.graphicsUse, "entityFrameListsWaits");
        lists.releaseDeferred();
        lists.reset();
        build.lists = lists;
        build.instances = lists.instances;
        build.blas = lists.blas;
        build.pooledBlas = lists.pooledBlas;
        build.refitScratch = lists.refitScratch;
        build.buffers = lists.buffers;
        build.motion = lists.motion;
        ensureResources(ctx);
        tableSlot = (tableSlot + 1) % TABLE_RING;
        build.table = tableRing[tableSlot];
        awaitGraphicsUse(build, build.table.graphicsUse, "entityTableWaits");
        build.tableBase = build.table.buffer.mapped;
        build.geomTableAddr = build.table.buffer.deviceAddress;
    }

    private static void awaitGraphicsUse(FrameBuild build, TrackedGraphicsUse graphicsUse, String counter) {
        long started = System.nanoTime();
        if (!build.graphicsUseWaiter.await(graphicsUse)) {
            return;
        }
        RtFrameStats.FRAME.count(counter, 1);
        RtFrameStats.FRAME.count("entityGraphicsWaitNanos", System.nanoTime() - started);
    }

    /**
     * Rigid-reuse fast path: if the current local-space {@link #capture} is identical to, or a rigid yaw
     * transform of, the mesh this entity's AS was last built from, emit a geometry-table entry pointing at
     * the cached shading buffers and a TLAS instance carrying the fitted transform over the cached AS —
     * skipping the 4 mesh uploads and the BLAS refit. Covers still mobs, item frames, armor stands, and
     * spinning/bobbing dropped items. The hit shader rotates prim normals / TBN by the instance transform,
     * so rotated instances shade correctly. Motion vectors are untouched: {@code motion} was already
     * computed against last frame's capture (a rotating pose gets its per-vertex disp buffer as usual).
     * Returns false (caller takes the full path) when there is no reusable AS, the topology changed, the
     * pose is non-rigid (animation), or the shading data changed under identical topology.
     */
    private boolean appendRigidReuse(RtContext ctx, FrameBuild build, Motion motion, int entityId, int mask,
                                     float placeX, float placeY, float placeZ) {
        EntityAccel ea = entityAccels.get(entityId);
        if (ea == null || ea.refAccel == null
                || ea.refVertCount != capture.verts.size() / 3 || ea.refIdxCount != capture.idx.size()) {
            return false;
        }
        long equalStart = RtFrameStats.FRAME.startStage();
        boolean equal;
        try {
            equal = positionsBitwiseEqual(ea.refVerts, capture.verts.elements(), ea.refVertCount * 3);
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.rigidReuse.equal", equalStart);
        }
        float[] localTransform = IDENTITY;
        if (!equal) {
            long now = RtComposite.frameCounter();
            if (now < ea.retryYawFitAfter) {
                return false;
            }
            long yawStart = RtFrameStats.FRAME.startStage();
            try {
                localTransform = fitYawTransform(ea.refVerts, capture.verts.elements(), ea.refVertCount);
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.rigidReuse.yaw", yawStart);
            }
            if (localTransform == null) {
                RtFrameStats.FRAME.count("entityRigidFitFailures", 1);
                ea.retryYawFitAfter = now + 8L;
                return false;
            }
            RtFrameStats.FRAME.count("entityRigidFitSuccesses", 1);
            ea.retryYawFitAfter = 0L;
        }
        // Same topology + rigid pose, but tint/sprite/material lanes may still have changed (dyed sheep,
        // item frame content swap that kept counts). Compare the rotation-invariant shading hash.
        long shadeStart = RtFrameStats.FRAME.startStage();
        try {
            if (shadeHash() != ea.refShadeHash) {
                return false;
            }
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.rigidReuse.shade", shadeStart);
        }
        beginBuildIfNeeded(ctx, build);
        ea.lastSeen = RtComposite.frameCounter();
        if (ea.refSlot == null) {
            throw new IllegalStateException("Rigid entity reuse lost its owning slot");
        }
        build.lists.usedEntitySlots.add(ea.refSlot);
        writeTableEntry(build, ea.refPrimAddr, ea.refIndexAddr, ea.refUvAddr,
                motion.dispAddr, motion.rigidX, motion.rigidY, motion.rigidZ, ea.refBucketTris, 0,
                "entity rigid reuse");
        ea.lastLocal = localTransform;
        addEntityInstance(build, new RtAccel.Instance(placeTransform(localTransform, placeX, placeY, placeZ),
                ea.refAccel.deviceAddress,
                ENTITY_BIT | (build.count & 0x3FFFFF), mask, RtAccel.SBT_ENTITY_OFFSET));
        build.count++;
        RtFrameStats.FRAME.count("entityReuse", 1);
        return true;
    }

    /**
     * Fit {@code cur ≈ R_yaw·ref + t} in entity-local space. Exact local equality is handled before this
     * method; this slower centroid/yaw fit covers dropped-item spin and minecarts. Pitch/roll and skeletal
     * deformation take the full path.
     */
    private static float[] fitYawTransform(float[] ref, float[] cur, int vc) {
        // Centroid-align, then the least-squares rotation angle about Y for
        // x' = x·cos + z·sin, z' = −x·sin + z·cos is atan2(Σ(cx·rz − cz·rx), Σ(cx·rx + cz·rz)).
        float crx = 0f, cry = 0f, crz = 0f, ccx = 0f, ccy = 0f, ccz = 0f;
        for (int i = 0; i < vc; i++) {
            crx += ref[i * 3];
            cry += ref[i * 3 + 1];
            crz += ref[i * 3 + 2];
            ccx += cur[i * 3];
            ccy += cur[i * 3 + 1];
            ccz += cur[i * 3 + 2];
        }
        float inv = 1f / vc;
        crx *= inv; cry *= inv; crz *= inv;
        ccx *= inv; ccy *= inv; ccz *= inv;
        double a = 0.0, b = 0.0;
        for (int i = 0; i < vc; i++) {
            float rx = ref[i * 3] - crx, rz = ref[i * 3 + 2] - crz;
            float cx = cur[i * 3] - ccx, cz = cur[i * 3 + 2] - ccz;
            a += (double) cx * rx + (double) cz * rz;
            b += (double) cx * rz - (double) cz * rx;
        }
        float cos = (float) Math.cos(Math.atan2(b, a));
        float sin = (float) Math.sin(Math.atan2(b, a));
        for (int i = 0; i < vc; i++) {
            float rx = ref[i * 3] - crx, ry = ref[i * 3 + 1] - cry, rz = ref[i * 3 + 2] - crz;
            float ex = (rx * cos + rz * sin) - (cur[i * 3] - ccx);
            float ey = ry - (cur[i * 3 + 1] - ccy);
            float ez = (-rx * sin + rz * cos) - (cur[i * 3 + 2] - ccz);
            if (Math.abs(ex) > RIGID_FIT_EPS || Math.abs(ey) > RIGID_FIT_EPS || Math.abs(ez) > RIGID_FIT_EPS) {
                return null;
            }
        }
        // p_out = R·(p − cr) + cc  ⇒  t = cc − R·cr.
        float rcx = crx * cos + crz * sin;
        float rcz = -crx * sin + crz * cos;
        return new float[] {
                cos, 0, sin, ccx - rcx,
                0,   1, 0,   ccy - cry,
                -sin, 0, cos, ccz - rcz};
    }

    private static boolean positionsBitwiseEqual(float[] a, float[] b, int size) {
        for (int i = 0; i < size; i++) {
            if (Float.floatToRawIntBits(a[i]) != Float.floatToRawIntBits(b[i])) {
                return false;
            }
        }
        return true;
    }

    private static float[] translationTransform(float x, float y, float z) {
        return new float[] {1, 0, 0, x, 0, 1, 0, y, 0, 0, 1, z};
    }

    private static float[] placeTransform(float[] local, float x, float y, float z) {
        if (local == IDENTITY) {
            return translationTransform(x, y, z);
        }
        return new float[] {
                local[0], local[1], local[2], local[3] + x,
                local[4], local[5], local[6], local[7] + y,
                local[8], local[9], local[10], local[11] + z};
    }

    /**
     * FNV-1a over the capture's shading data that must match for AS reuse: UVs plus each prim record's
     * emission/tint/material lanes. Prim NORMALS are deliberately excluded — they rotate with the pose,
     * and the hit shader re-rotates the cached ones via the instance transform.
     */
    private long shadeHash() {
        long h = 1469598103934665603L;
        float[] uv = capture.uvList.elements();
        int un = capture.uvList.size();
        for (int i = 0; i < un; i++) {
            h = (h ^ (Float.floatToRawIntBits(uv[i]) & 0xffffffffL)) * 1099511628211L;
        }
        float[] pr = capture.prim.elements();
        int pn = capture.prim.size();
        for (int base = 0; base < pn; base += 12) {
            for (int k = 3; k < 12; k++) { // skip normal.xyz (0..2); keep emission(3), tint(4..7), mat(8..11)
                h = (h ^ (Float.floatToRawIntBits(pr[base + k]) & 0xffffffffL)) * 1099511628211L;
            }
        }
        int[] buckets = capture.alphaBuckets.elements();
        for (int i = 0; i < capture.alphaBuckets.size(); i++) {
            h = (h ^ (buckets[i] & 0xffffffffL)) * 1099511628211L;
        }
        return h;
    }

    /**
     * Upload the current {@link #capture} as a per-object mesh + BLAS, add its instance + geom-table entry.
     * {@code entityId} ≥ 0 → refit path (persistent updatable AS keyed by id); {@code < 0} (refit disabled)
     * → transient one-shot full BUILD. Used by the animated-entity pass; block entities use {@link #buildBe}.
     */
    private void appendCapture(RtContext ctx, FrameBuild build, float[] disp, int entityId, int instanceBit, int mask) {
        beginBuildIfNeeded(ctx, build);
        appendCapture(ctx, build, capture, new Motion(uploadDisp(ctx, build, disp), 0f, 0f, 0f),
                entityId, instanceBit, mask, IDENTITY, 0);
    }

    private void appendCapture(RtContext ctx, FrameBuild build, Motion motion, int entityId, int instanceBit, int mask,
                               float[] instanceTransform) {
        appendCapture(ctx, build, capture, motion, entityId, instanceBit, mask, instanceTransform, 0);
    }

    /**
     * Upload {@code cap} as a per-object mesh + BLAS and instance it. The refit branch is keyed to the
     * shared {@link #capture} accumulator (persistent slots diff against it), so only the transient path
     * accepts another capture — that is the path the viewmodel uses, since its mesh changes every frame.
     * {@code geomFlags} lands in the geometry-table entry's kind lane, where the hit shaders read it as
     * {@code EntityGeom.flags}.
     */
    private void appendCapture(RtContext ctx, FrameBuild build, RtEntityCapture cap, Motion motion, int entityId,
                               int instanceBit, int mask, float[] instanceTransform, int geomFlags) {
        beginBuildIfNeeded(ctx, build);
        if (entityId >= 0) {
            if (cap != capture) {
                throw new IllegalStateException("Entity refit only accepts the shared capture");
            }
            appendPackedEntity(ctx, build, motion, entityId, instanceBit, mask, instanceTransform, geomFlags);
            return;
        }
        int asInput = org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        int vertCount = cap.verts.size() / 3;
        RtEntityCapture.PackedGeometry packed = cap.packGeometry();
        int idxCount = packed.indices().size();
        EntityGeometryLayout layout = EntityGeometryLayout.create(cap.verts.size(), idxCount,
                cap.uvList.size(), packed.primitives().size());
        long required = Math.addExact(layout.totalBytes, EntityGeometryLayout.REGION_ALIGNMENT - 1L);
        RtBuffer geometry = allocGeometry(ctx, required, asInput | storage, "particle geometry");
        layout = layout.shifted((-geometry.deviceAddress) & (EntityGeometryLayout.REGION_ALIGNMENT - 1L));
        MemoryUtil.memFloatBuffer(geometry.mapped + layout.positionOffset, cap.verts.size())
                .put(cap.verts.elements(), 0, cap.verts.size());
        MemoryUtil.memIntBuffer(geometry.mapped + layout.indexOffset, idxCount)
                .put(packed.indices().elements(), 0, idxCount);
        MemoryUtil.memFloatBuffer(geometry.mapped + layout.uvOffset, cap.uvList.size())
                .put(cap.uvList.elements(), 0, cap.uvList.size());
        MemoryUtil.memFloatBuffer(geometry.mapped + layout.primOffset, packed.primitives().size())
                .put(packed.primitives().elements(), 0, packed.primitives().size());
        geometry.flush(layout.positionOffset, layout.totalBytes - layout.positionOffset);

        long positionAddr = Math.addExact(geometry.deviceAddress, layout.positionOffset);
        long indexAddr = Math.addExact(geometry.deviceAddress, layout.indexOffset);
        long uvAddr = Math.addExact(geometry.deviceAddress, layout.uvOffset);
        long primAddr = Math.addExact(geometry.deviceAddress, layout.primOffset);

        RtAccel.PreparedBlas blas = RtAccel.prepareEntityBlas(ctx, positionAddr, vertCount, indexAddr, packed.bucketTris(),
                "particle BLAS");
        build.blas.add(blas);
        build.pooledBlas.add(blas);

        writeTableEntry(build, primAddr, indexAddr, uvAddr, motion.dispAddr,
                motion.rigidX, motion.rigidY, motion.rigidZ, packed.bucketTris(), geomFlags, "particles");

        addEntityInstance(build, new RtAccel.Instance(instanceTransform, blas.accel.deviceAddress,
                instanceBit | (build.count & 0x3FFFFF), mask, RtAccel.SBT_ENTITY_OFFSET));
        build.buffers.add(geometry);
        build.count++;
    }

    /** Pack one changed entity's four logical geometry regions into its retired ring slot's backing. */
    private void appendPackedEntity(RtContext ctx, FrameBuild build, Motion motion, int entityId,
                                    int instanceBit, int mask, float[] instanceTransform, int geomFlags) {
        sanitizePositions(capture.verts.elements(), capture.verts.size());
        int asInput = org.lwjgl.vulkan.KHRAccelerationStructure.VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        int vertCount = capture.verts.size() / 3;
        RtEntityCapture.PackedGeometry packed = capture.packGeometry();
        int idxCount = packed.indices().size();
        EntityGeometryLayout layout = EntityGeometryLayout.create(capture.verts.size(), idxCount,
                capture.uvList.size(), packed.primitives().size());

        EntitySlot slot;
        RtBuffer geometry;
        long allocStart = RtFrameStats.FRAME.startStage();
        try {
            slot = selectEntityBuildSlot(ctx, build, entityId);
            build.lists.usedEntitySlots.add(slot);
            long required = Math.addExact(layout.totalBytes, EntityGeometryLayout.REGION_ALIGNMENT - 1L);
            geometry = slot.geometry;
            if (geometry == null || geometry.size < required) {
                RtBuffer old = geometry;
                long capacity = old == null ? required : growCapacity(old.size, required);
                geometry = allocGeometry(ctx, capacity, asInput | storage, "entity geometry");
                slot.geometry = geometry;
                retainedGeometryBytes = Math.addExact(retainedGeometryBytes, geometry.size);
                RtFrameStats.FRAME.count("entityVmaBufferCreates", 1);
                if (old != null) {
                    retainedGeometryBytes = Math.subtractExact(retainedGeometryBytes, old.size);
                    old.destroy();
                }
            } else {
                RtFrameStats.FRAME.count("entityGeometryBufferReuses", 1);
            }
            layout = layout.shifted((-geometry.deviceAddress) & (EntityGeometryLayout.REGION_ALIGNMENT - 1L));
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.append.alloc", allocStart);
        }

        long copyStart = RtFrameStats.FRAME.startStage();
        try {
            MemoryUtil.memFloatBuffer(geometry.mapped + layout.positionOffset, capture.verts.size())
                    .put(capture.verts.elements(), 0, capture.verts.size());
            MemoryUtil.memIntBuffer(geometry.mapped + layout.indexOffset, idxCount)
                    .put(packed.indices().elements(), 0, idxCount);
            MemoryUtil.memFloatBuffer(geometry.mapped + layout.uvOffset, capture.uvList.size())
                    .put(capture.uvList.elements(), 0, capture.uvList.size());
            MemoryUtil.memFloatBuffer(geometry.mapped + layout.primOffset, packed.primitives().size())
                    .put(packed.primitives().elements(), 0, packed.primitives().size());
            geometry.flush(layout.positionOffset, layout.totalBytes - layout.positionOffset);
            RtFrameStats.FRAME.count("entityUploadBytes", layout.logicalBytes);
            RtFrameStats.FRAME.count("entityPackedBytes", layout.totalBytes);
            RtFrameStats.FRAME.count("entityPackedPaddingBytes", layout.totalBytes - layout.logicalBytes);
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.append.copy", copyStart);
        }

        long positionAddr = Math.addExact(geometry.deviceAddress, layout.positionOffset);
        long indexAddr = Math.addExact(geometry.deviceAddress, layout.indexOffset);
        long uvAddr = Math.addExact(geometry.deviceAddress, layout.uvOffset);
        long primAddr = Math.addExact(geometry.deviceAddress, layout.primOffset);
        RtAccel accel;
        long blasStart = RtFrameStats.FRAME.startStage();
        try {
            accel = refitOrBuild(ctx, build, slot, positionAddr, indexAddr, vertCount,
                    packed.indices(), packed.bucketTris());
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.append.blas", blasStart);
        }

        writeTableEntry(build, primAddr, indexAddr, uvAddr, motion.dispAddr,
                motion.rigidX, motion.rigidY, motion.rigidZ, packed.bucketTris(), geomFlags, "entity mesh");
        addEntityInstance(build, new RtAccel.Instance(instanceTransform, accel.deviceAddress,
                instanceBit | (build.count & 0x3FFFFF), mask, RtAccel.SBT_ENTITY_OFFSET));

        EntityAccel ea = slot.owner;
        clearRefGeometry(ea);
        ea.refAccel = accel;
        ea.refSlot = slot;
        ea.refIndexAddr = indexAddr;
        ea.refUvAddr = uvAddr;
        ea.refPrimAddr = primAddr;
        ea.refBucketTris = packed.copyBucketTris();
        int size = capture.verts.size();
        if (ea.refVerts == null || ea.refVerts.length < size) {
            ea.refVerts = new float[size];
        }
        System.arraycopy(capture.verts.elements(), 0, ea.refVerts, 0, size);
        ea.refVertCount = vertCount;
        ea.refIdxCount = idxCount;
        ea.refShadeHash = shadeHash();
        ea.lastLocal = IDENTITY; // a fresh build places the captured local mesh as is
        build.count++;
    }

    /** Positions further than this from the rebased origin are a broken pose, not geometry. */
    private static final float MAX_POSITION = 1.0e6f;
    private static long lastSanitizeLogNanos;

    /**
     * Replace non-finite or absurd vertex positions with the origin.
     *
     * <p>Vulkan treats a triangle whose first vertex has a NaN X as <em>inactive</em>, and forbids an
     * acceleration-structure UPDATE from changing which triangles are active. Entity structures are
     * refit every frame, so a single NaN from a broken animation (a zero-length bone, a divide by a
     * zero tick delta in some mod's model) turns a legal refit into undefined behaviour inside the
     * driver, which surfaces as a lost device rather than as an error. A collapsed triangle is still
     * active and merely invisible.
     */
    static int sanitizePositions(float[] positions, int count) {
        int fixed = 0;
        for (int i = 0; i < count; i++) {
            float v = positions[i];
            // Written so NaN fails the comparison too.
            if (!(v >= -MAX_POSITION && v <= MAX_POSITION)) {
                positions[i] = 0.0f;
                fixed++;
            }
        }
        if (fixed != 0) {
            noteSanitized(fixed);
        }
        return fixed;
    }

    private static void noteSanitized(int fixed) {
        RtFrameStats.FRAME.count("entitySanitizedPositions", fixed);
        long now = System.nanoTime();
        if (lastSanitizeLogNanos == 0L || now - lastSanitizeLogNanos >= 5_000_000_000L) {
            lastSanitizeLogNanos = now;
            dev.comfyfluffy.caustica.CausticaMod.LOGGER.warn(
                    "RT entities: replaced {} non-finite vertex coordinate(s) in a captured mesh; "
                            + "left alone these corrupt the acceleration-structure refit", fixed);
        }
    }

    /** Identical captures in a row before an entity is treated as standing still. */
    private static final int STATIC_FRAMES_BEFORE_REUSE = 8;
    /** A still entity is captured in full on one frame in this many (staggered by id) to catch changes. */
    private static final int STATIC_REVALIDATE_FRAMES = 16;

    /**
     * Whether {@code entity} can skip capture this frame and re-emit last frame's result.
     *
     * <p>Capture (extract, pose, submit, compare) is most of the CPU cost of ray tracing in crowded places,
     * and on a busy server most entities are decorations or idle: armour stands, item frames, displays,
     * resting mobs. One that came out identical {@value #STATIC_FRAMES_BEFORE_REUSE} captures in a row,
     * and whose position, rotations and damage state have not changed since, re-emits its previous mesh.
     * It is still captured in full on one frame in {@value #STATIC_REVALIDATE_FRAMES}, so a change that
     * leaves all of those alone (an item placed in a frame, a profession texture) appears within that
     * many frames. Excluded outright: anything named, glowing, burning, leashed, or a player, because
     * name tags, outlines, flames and leash ropes are produced by the capture itself.
     */
    private boolean canReuseStatic(Entity entity, int id) {
        if (!CausticaConfig.Rt.Entities.STATIC_REUSE.value()) {
            return false;
        }
        EntityAccel ea = entityAccels.get(id);
        long frame = RtComposite.frameCounter();
        if (ea == null || ea.refAccel == null || ea.refSlot == null || ea.refBucketTris == null
                || ea.staticFrames < STATIC_FRAMES_BEFORE_REUSE || ea.lastEmitFrame != frame - 1L) {
            return false;
        }
        if (((frame + id) % STATIC_REVALIDATE_FRAMES) == 0L) {
            return false;
        }
        if (entity.getX() != entity.xo || entity.getY() != entity.yo || entity.getZ() != entity.zo
                || entity.getYRot() != entity.yRotO || entity.getXRot() != entity.xRotO) {
            return false;
        }
        if (entity instanceof net.minecraft.world.entity.player.Player || entity.hasCustomName()
                || entity.isCurrentlyGlowing() || entity.isOnFire()) {
            return false;
        }
        if (entity instanceof net.minecraft.world.entity.Leashable leashable && leashable.isLeashed()) {
            return false;
        }
        if (entity instanceof net.minecraft.world.entity.LivingEntity living
                && (living.yBodyRot != living.yBodyRotO || living.yHeadRot != living.yHeadRotO
                || living.hurtTime > 0 || living.deathTime > 0)) {
            return false;
        }
        return true;
    }

    /** Re-emit a still entity's last result: its reference mesh and AS, at the same local transform. */
    private void appendStaticReuse(RtContext ctx, FrameBuild build, int id, int mask,
                                   float placeX, float placeY, float placeZ) {
        EntityAccel ea = entityAccels.get(id);
        beginBuildIfNeeded(ctx, build);
        long frame = RtComposite.frameCounter();
        ea.lastSeen = frame;
        ea.lastEmitFrame = frame;
        build.lists.usedEntitySlots.add(ea.refSlot);
        writeTableEntry(build, ea.refPrimAddr, ea.refIndexAddr, ea.refUvAddr, 0L, 0f, 0f, 0f,
                ea.refBucketTris, 0, "entity static reuse");
        addEntityInstance(build, new RtAccel.Instance(placeTransform(ea.lastLocal, placeX, placeY, placeZ),
                ea.refAccel.deviceAddress, ENTITY_BIT | (build.count & 0x3FFFFF), mask,
                RtAccel.SBT_ENTITY_OFFSET));
        build.count++;
    }

    /** Clear the latest rigid-reuse view; the backing remains owned by its retired ring slot. */
    private void clearRefGeometry(EntityAccel ea) {
        ea.refAccel = null;
        ea.refSlot = null;
        ea.refIndexAddr = 0L;
        ea.refUvAddr = 0L;
        ea.refPrimAddr = 0L;
        ea.refBucketTris = null;
    }

    private static long growCapacity(long current, long required) {
        long grown = current <= Long.MAX_VALUE - current / 2L ? current + current / 2L : Long.MAX_VALUE;
        return Math.max(required, grown);
    }

    /** Upload a per-vertex displacement array into this frame slot's motion arena; returns 0 if null. */
    private long uploadDisp(RtContext ctx, FrameBuild build, float[] disp) {
        if (disp == null) {
            return 0L;
        }
        beginBuildIfNeeded(ctx, build);
        MotionSlice slice = build.motion.allocate(ctx, (long) disp.length * Float.BYTES);
        MemoryUtil.memFloatBuffer(slice.mapped, disp.length).put(disp, 0, disp.length);
        return slice.deviceAddress;
    }

    /** Upload a reusable primitive list without first copying its backing into a right-sized array. */
    private long uploadDisp(RtContext ctx, FrameBuild build, FloatArrayList disp) {
        int size = disp.size();
        if (size == 0) {
            return 0L;
        }
        beginBuildIfNeeded(ctx, build);
        MotionSlice slice = build.motion.allocate(ctx, (long) size * Float.BYTES);
        MemoryUtil.memFloatBuffer(slice.mapped, size).put(disp.elements(), 0, size);
        return slice.deviceAddress;
    }

    /** Write one std430 EntityGeom entry, including bases for the two packed BLAS geometries. */
    private void writeTableEntry(FrameBuild build, long primAddr, long idxAddr, long uvAddr, long dispAddr,
                                 float rigidX, float rigidY, float rigidZ, int[] bucketTris, int geomFlags,
                                 String path) {
        if (bucketTris == null || bucketTris.length != RtAccel.ENTITY_BUCKETS) {
            throw new IllegalArgumentException("Missing entity BLAS bucket counts");
        }
        build.entryRejected = auditTableAddresses(path, primAddr, idxAddr, uvAddr, dispAddr);
        triangles += bucketTris[RtAccel.ENTITY_BUCKET_OPAQUE] + bucketTris[RtAccel.ENTITY_BUCKET_ANY_HIT];
        testedTriangles += bucketTris[RtAccel.ENTITY_BUCKET_ANY_HIT];
        long entry = build.tableBase + (long) build.count * TABLE_ENTRY_BYTES;
        MemoryUtil.memPutLong(entry, primAddr);
        MemoryUtil.memPutLong(entry + 8, idxAddr);
        MemoryUtil.memPutLong(entry + 16, uvAddr);
        MemoryUtil.memPutLong(entry + 24, dispAddr);
        MemoryUtil.memPutFloat(entry + 32, rigidX);
        MemoryUtil.memPutFloat(entry + 36, rigidY);
        MemoryUtil.memPutFloat(entry + 40, rigidZ);
        MemoryUtil.memPutFloat(entry + 44, 0f);
        MemoryUtil.memPutInt(entry + 48, 0);
        MemoryUtil.memPutInt(entry + 52, bucketTris[RtAccel.ENTITY_BUCKET_OPAQUE]);
        // +56 is EntityGeom.flags (the geometry kind lane; ENTITY_GEOM_VIEWMODEL today), +60 is
        // EntityGeom.triCount: the bound the hit shaders hold a triangle index to.
        MemoryUtil.memPutInt(entry + 56, geomFlags);
        MemoryUtil.memPutInt(entry + 60, bucketTris[RtAccel.ENTITY_BUCKET_OPAQUE]
                + bucketTris[RtAccel.ENTITY_BUCKET_ANY_HIT]);
    }

    /**
     * Add the TLAS instance for the geometry-table entry just written, unless that entry names memory that
     * no longer exists. Every address in the entry is dereferenced by the hit shaders, and a dangling one
     * is a lost device; dropping the instance for one frame is invisible. The table slot stays consumed so
     * custom indices remain the table index.
     */
    private static void addEntityInstance(FrameBuild build, RtAccel.Instance instance) {
        if (build.entryRejected) {
            build.entryRejected = false;
            return;
        }
        build.instances.add(instance);
    }

    private static long lastTableAuditLogNanos;

    /** @return true if any non-zero address is outside every live Caustica buffer */
    private static boolean auditTableAddresses(String path, long primAddr, long idxAddr, long uvAddr, long dispAddr) {
        if (!dev.comfyfluffy.caustica.CausticaConfig.Rt.Stability.VALIDATE_TLAS.value()) {
            return false;
        }
        String bad = null;
        if (!liveOrZero(primAddr)) bad = "prim";
        else if (!liveOrZero(idxAddr)) bad = "index";
        else if (!liveOrZero(uvAddr)) bad = "uv";
        else if (!liveOrZero(dispAddr)) bad = "motion";
        if (bad == null) {
            return false;
        }
        RtFrameStats.FRAME.count("entityTableRejected", 1);
        long now = System.nanoTime();
        if (lastTableAuditLogNanos == 0L || now - lastTableAuditLogNanos >= 5_000_000_000L) {
            lastTableAuditLogNanos = now;
            long address = switch (bad) {
                case "prim" -> primAddr;
                case "index" -> idxAddr;
                case "uv" -> uvAddr;
                default -> dispAddr;
            };
            dev.comfyfluffy.caustica.CausticaMod.LOGGER.error(
                    "Entity table audit: dropped an instance from the '{}' path whose {} address 0x{} is not in "
                            + "any live buffer ({}). This would have been a lost device; please report this line.",
                    path, bad, Long.toUnsignedString(address, 16),
                    dev.comfyfluffy.caustica.rt.VulkanDiagnostics.describeAddress(address));
        }
        return true;
    }

    private static boolean liveOrZero(long address) {
        return address == 0L || dev.comfyfluffy.caustica.rt.VulkanDiagnostics.isLiveBufferAddress(address);
    }

    /** Select the next per-entity slot, waiting on its exact last graphics use before mutable reuse. */
    private EntitySlot selectEntityBuildSlot(RtContext ctx, FrameBuild build, int entityId) {
        EntityAccel ea = entityAccels.get(entityId);
        if (ea == null) {
            ea = new EntityAccel();
            entityAccels.put(entityId, ea);
        }
        ea.lastSeen = RtComposite.frameCounter();
        int s = ea.cursor;
        ea.cursor = (ea.cursor + 1) % REFIT_RING;
        EntitySlot slot = ea.ring[s];
        if (slot == null) {
            slot = new EntitySlot();
            slot.owner = ea;
            ea.ring[s] = slot;
        } else {
            awaitGraphicsUse(build, slot.graphicsUse, "entitySlotWaits");
        }
        return slot;
    }

    /**
     * Refit-or-build this entity's persistent acceleration structure in an already-selected retired slot.
     * Records an in-place UPDATE (cheap refit) when the slot already holds an
     * AS of the same topology when refit is enabled. Otherwise it records a full BUILD; BLAS built while
     * refit is disabled omit ALLOW_UPDATE. Refit scratch and packed geometry persist per ring slot.
     */
    private RtAccel refitOrBuild(RtContext ctx, FrameBuild build, EntitySlot slot,
                                 long positionAddr, long indexAddr,
                                 int vertCount, IntArrayList indices, int[] bucketTris) {
        int triCount = 0;
        for (int bucketTriCount : bucketTris) {
            triCount += bucketTriCount;
        }
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        boolean refitEnabled = CausticaConfig.Rt.Entities.REFIT_ENABLED.value();
        boolean canUpdate = refitEnabled && slot.accel != null && slot.updatable
                && slot.vertCount == vertCount && slot.triCount == triCount
                && java.util.Arrays.equals(slot.bucketTris, bucketTris)
                // VUID-03768: indexed BLAS UPDATE requires every referenced index to match the BUILD.
                && sameIndexTopology(slot, indices)
                && slot.updatesSinceBuild < REFIT_REBUILD_INTERVAL;
        if (canUpdate) {
            RtFrameStats.FRAME.count("refits", 1);
            long required = slot.updateScratchSize;
            if (slot.refitScratch == null || slot.refitScratch.size < required) {
                if (slot.refitScratch != null) {
                    slot.refitScratch.destroy();
                }
                slot.refitScratch = allocAlignedBuffer(ctx, required, storage, false, "entity refit scratch",
                        ctx.accelerationStructureScratchAlignment());
                RtFrameStats.FRAME.count("entityVmaBufferCreates", 1);
            } else {
                RtFrameStats.FRAME.count("entityScratchBufferReuses", 1);
            }
            build.blas.add(RtAccel.refitEntityUpdate(slot.accel, slot.refitScratch,
                    positionAddr, indexAddr, vertCount, bucketTris,
                    "entity BLAS refit"));
            slot.updatesSinceBuild++;
            return slot.accel;
        }
        // (Re)build: the selected ring slot's exact prior graphics use has completed, so replace its old AS.
        if (slot.accel != null) {
            RtAccel.destroyEntityAccel(slot.accel, slot.backing);
            slot.accel = null;
            slot.backing = null;
        }
        if (!refitEnabled && slot.refitScratch != null) {
            slot.refitScratch.destroy();
            slot.refitScratch = null;
        }
        RtFrameStats.FRAME.count("entityVmaBufferCreates", 2); // persistent AS backing + transient build scratch
        if (refitEnabled) {
            RtAccel.UpdatableBuild ub = RtAccel.prepareUpdatableEntityBlasBuild(ctx, positionAddr, vertCount,
                    indexAddr, bucketTris, "entity BLAS");
            slot.accel = ub.accel();
            slot.backing = ub.backing();
            slot.updateScratchSize = ub.updateScratchSize();
            build.blas.add(ub.op());
            build.refitScratch.add(ub.scratch());
        } else {
            RtAccel.PersistentBuild pb = RtAccel.preparePersistentEntityBlasBuild(ctx, positionAddr, vertCount,
                    indexAddr, bucketTris, "entity BLAS");
            slot.accel = pb.accel();
            slot.backing = pb.backing();
            slot.updateScratchSize = 0L;
            build.blas.add(pb.op());
            build.refitScratch.add(pb.scratch());
        }
        slot.updatable = refitEnabled;
        slot.vertCount = vertCount;
        slot.triCount = triCount;
        slot.bucketTris = bucketTris.clone();
        rememberIndexTopology(slot, indices);
        slot.updatesSinceBuild = 0;
        return slot.accel;
    }

    private static boolean sameIndexTopology(EntitySlot slot, IntArrayList indices) {
        int count = indices.size();
        if (slot.indices == null || slot.indexCount != count) {
            return false;
        }
        int[] current = indices.elements();
        for (int i = 0; i < count; i++) {
            if (slot.indices[i] != current[i]) {
                return false;
            }
        }
        return true;
    }

    private static void rememberIndexTopology(EntitySlot slot, IntArrayList indices) {
        int count = indices.size();
        if (slot.indices == null || slot.indices.length < count) {
            slot.indices = new int[count];
        }
        System.arraycopy(indices.elements(), 0, slot.indices, 0, count);
        slot.indexCount = count;
    }

    /** Retire persistent AS for entities not captured within the last KEEP_FRAMES frames. */
    private void evictStaleAccels(RtContext ctx) {
        if (entityAccels.isEmpty()) {
            return;
        }
        long now = RtComposite.frameCounter();
        var it = entityAccels.values().iterator();
        while (it.hasNext()) {
            EntityAccel ea = it.next();
            if (now - ea.lastSeen < KEEP_FRAMES) {
                continue;
            }
            for (EntitySlot slot : ea.ring) {
                if (slot != null) {
                    retireEntitySlot(ctx, slot);
                }
            }
            clearRefGeometry(ea);
            it.remove();
        }
    }

    private void destroyEntitySlot(EntitySlot slot) {
        if (slot.accel != null) {
            RtAccel.destroyEntityAccel(slot.accel, slot.backing);
            slot.accel = null;
            slot.backing = null;
        }
        if (slot.geometry != null) {
            retainedGeometryBytes = Math.subtractExact(retainedGeometryBytes, slot.geometry.size);
            slot.geometry.destroy();
            slot.geometry = null;
        }
        if (slot.refitScratch != null) {
            slot.refitScratch.destroy();
            slot.refitScratch = null;
        }
        slot.indices = null;
        slot.indexCount = 0;
    }

    /** Detach a stale slot immediately and destroy its GPU owners after their exact last use completes. */
    private void retireEntitySlot(RtContext ctx, EntitySlot slot) {
        RtAccel accel = slot.accel;
        RtBuffer backing = slot.backing;
        RtBuffer geometry = slot.geometry;
        RtBuffer scratch = slot.refitScratch;
        long geometryBytes = geometry == null ? 0L : geometry.size;
        retainedGeometryBytes = Math.subtractExact(retainedGeometryBytes, geometryBytes);
        slot.accel = null;
        slot.backing = null;
        slot.geometry = null;
        slot.refitScratch = null;
        slot.indices = null;
        slot.indexCount = 0;
        ctx.gpuExecutor().retireAfterGraphics(slot.graphicsUse, () -> {
            if (accel != null) RtAccel.destroyEntityAccel(accel, backing);
            if (geometry != null) geometry.destroy();
            if (scratch != null) scratch.destroy();
        });
        RtFrameStats.FRAME.count("entitySlotRetirements", 1);
    }

    private void setCamera(double camX, double camY, double camZ, Matrix4f projection, Matrix4f viewRotation) {
        if (cameraState == null) {
            cameraState = new CameraRenderState();
        }
        cameraState.pos = new Vec3(camX, camY, camZ);
        cameraState.projectionMatrix.set(projection);
        cameraState.viewRotationMatrix.set(viewRotation);
        // viewRotation is the world->view rotation (mvCurProjView = frameProjection * frameViewRotation);
        // vanilla's Camera.rotation() (what CameraRenderState.orientation actually holds, per Camera.java
        // "cameraState.orientation.set(this.rotation())") is the INVERSE of that — view->world, i.e. the
        // camera's own facing direction, used to billboard world-space quads (name tags) to face the
        // camera. A pure rotation's inverse is its conjugate. Nothing consumed this field before
        // RtNameTagFeature; a plain setFromUnnormalized(viewRotation) here would billboard backwards.
        cameraState.orientation.setFromUnnormalized(viewRotation).conjugate();
        cameraState.initialized = true;
    }

    private void ensureResources(RtContext ctx) {
        int requiredCapacity = maxEntities();
        if (tableRing != null && tableCapacity >= requiredCapacity) {
            return;
        }
        if (tableRing != null) {
            for (TableSlot old : tableRing) {
                ctx.gpuExecutor().retireAfterGraphics(old.graphicsUse, old.buffer::destroy);
                RtFrameStats.FRAME.count("entityTableRetirements", 1);
            }
            tableRing = null;
            tableCapacity = 0;
        }
        int storage = org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        tableRing = new TableSlot[TABLE_RING];
        for (int i = 0; i < TABLE_RING; i++) {
            tableRing[i] = new TableSlot(ctx.createTableBuffer((long) requiredCapacity * TABLE_ENTRY_BYTES,
                    storage, "entity geometry table ring " + i));
        }
        tableCapacity = requiredCapacity;
    }

    /** Drop CPU templates that retain resource-pack-owned model trees. */
    public void onResourceReload() {
        collector.clearCaches();
    }

    /** Free the geometry-table ring and entity resources (teardown; caller has idled the device). */
    public void shutdown() {
        for (FrameLists lists : frameLists) {
            lists.releaseDeferred();
            lists.destroyPersistent();
            lists.graphicsUse.clear();
        }
        for (EntityAccel ea : entityAccels.values()) {
            for (EntitySlot slot : ea.ring) {
                if (slot != null) {
                    destroyEntitySlot(slot);
                }
            }
            clearRefGeometry(ea);
        }
        entityAccels.clear();
        for (BeEntry e : beCache.values()) {
            if (e.accel != null) {
                RtAccel.destroyEntityAccel(e.accel, e.backing);
            }
            if (e.geometry != null) {
                e.geometry.destroy();
            }
        }
        beCache.clear();
        if (tableRing != null) {
            for (TableSlot slot : tableRing) {
                slot.buffer.destroy();
            }
            tableRing = null;
            tableCapacity = 0;
        }
        prevVerts.clear();
        curVerts.clear();
        particlePrev.clear();
        particleCur.clear();
        particleDisp.clear();
        glowShapes.clear();
        nameTagBatches.clear();
        resetPoseStack(blockEntityPoseStack);
        beCandidates.clear();
        beCandidatePool.clear();
        farBeSearch.clear();
        settledBlocks.clear();
        farBeSource.clear();
        retainedGeometryBytes = 0L;
        collector.clearCaches();
    }
}
