package dev.comfyfluffy.caustica.rt.terrain;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.mixin.SpriteContentsAccessor;
import dev.comfyfluffy.caustica.rt.RtComposite;
import dev.comfyfluffy.caustica.rt.RtContext;
import dev.comfyfluffy.caustica.rt.RtCoplanarQuads;
import dev.comfyfluffy.caustica.rt.RtInsideOutBoxes;
import dev.comfyfluffy.caustica.rt.RtDebugLabels;
import dev.comfyfluffy.caustica.rt.RtDeviceBringup;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.RtTint;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import dev.comfyfluffy.caustica.rt.accel.RtBuffer;
import dev.comfyfluffy.caustica.rt.material.RtMaterialAbi;
import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import it.unimi.dsi.fastutil.floats.FloatArrayList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.SpriteFinder;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.BaseFireBlock;
import net.minecraft.world.level.block.BaseRailBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CampfireBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.MangroveRootsBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.WaterloggedTransparentBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

final class RtTerrainMesher {
    /** {@code TerrainPrim.flags} bit 0: this emissive quad is in the RIS light buffer. Mirrored in
     *  {@code world_common.slang} (TERRAIN_PRIM_IN_LIGHT_BUFFER); RtLightCollector ORs it in. */
    static final int TERRAIN_PRIM_IN_LIGHT_BUFFER = 1;
    /** {@code TerrainPrim.flags} bits 1..2: portal surfaces (nether swirl / end night sky). Mirrored in
     *  {@code world_common.slang} (TERRAIN_PRIM_PORTAL_*) and consumed by {@code world.rchit}. */
    static final int TERRAIN_PRIM_PORTAL_NETHER = 2;
    static final int TERRAIN_PRIM_PORTAL_END = 4;
    /** Terrain face belongs to a block exposed at the motion-blocking top of its column. */
    static final int TERRAIN_PRIM_RAIN_EXPOSED = 8;
    /** Rain-wettable alpha-tested surface (e.g. leaves); translucent glass remains excluded. */
    static final int TERRAIN_PRIM_CUTOUT = 16;
    /** Thin/translucent surface (glass, ice, etc.); not treated as a wet film. */
    static final int TERRAIN_PRIM_TRANSLUCENT = 32;
    /**
     * The column's biome receives liquid rain, so this surface may take rain's response.
     *
     * <p>A separate bit from {@link #TERRAIN_PRIM_RAIN_EXPOSED}: that one is the smooth sky-exposure used
     * to fade wetness under cover, while this one is a hard biome answer and must switch exactly at the
     * border. A snow biome next to a rainy one is meshed at the same time and each keeps its own answer.
     */
    static final int TERRAIN_PRIM_RAIN_BIOME = 64;
    /** This face also stands for the one vanilla draws on its back: see {@link RtCoplanarQuads}. */
    static final int TERRAIN_PRIM_TWO_SIDED = 128;
    /** Glow, not matter: flames and the box around a redstone torch's head stop no light. */
    static final int TERRAIN_PRIM_LIGHT_PASSES = 256;
    /** Seen from its front only, as a rasterizer would: see {@link RtInsideOutBoxes}. */
    static final int TERRAIN_PRIM_ONE_SIDED = 512;
    /** Past this border of the picture comes the same block: {@code parallaxTexel} in {@code surface.slang}. */
    static final int TERRAIN_PRIM_GOES_ON_LEFT = 1024;
    static final int TERRAIN_PRIM_GOES_ON_UP = 2048;
    static final int TERRAIN_PRIM_GOES_ON_RIGHT = 4096;
    static final int TERRAIN_PRIM_GOES_ON_DOWN = 8192;
    /** The corners are not meant to fit the normal: {@link RtTerrainDamage#markBent}. */
    static final int TERRAIN_PRIM_BENT = 16384;
    /** A large face of a glass pane: {@link RtGlassJoins#isSideOfPane}. */
    static final int TERRAIN_PRIM_PANE = 32768;

    /** Whether some rays go through this triangle even where its texture is opaque, by its TerrainPrim flags. */
    static boolean someRaysPass(float[] prim, int triangle) {
        int flags = Float.floatToRawIntBits(prim[triangle * RtMaterialAbi.TERRAIN_PRIM_FLOATS + 9]);
        return (flags & (TERRAIN_PRIM_LIGHT_PASSES | TERRAIN_PRIM_ONE_SIDED)) != 0;
    }

    /** Sprite classification for the two portal blocks. */
    private static final int PORTAL_NONE = 0;
    private static final int PORTAL_NETHER = 1;
    private static final int PORTAL_END = 2;
    private static final Identifier NETHER_PORTAL_SPRITE =
            Identifier.withDefaultNamespace("block/nether_portal");
    private static final Identifier END_PORTAL_SPRITE =
            Identifier.withDefaultNamespace("block/end_portal");

    /**
     * Reusable per-worker-thread meshing state. The mesh + captures are reset between tasks so their
     * backing arrays amortize across sections instead of re-growing per task. Everything the result carries out —
     * {@link PackedSection}, OMM data — is copied out of this state before the job returns, so reuse on
     * the next task cannot corrupt a queued result. The Fabric block emitter is also thread-confined and
     * reused; the fluid renderer stays per-task because it captures the dispatch context's model set.
     */
    static final class WorkerTessState {
        final QuadCapture capture = new QuadCapture();
        final QuadEmitter blockEmitter = Renderer.get().quadEmitter(capture::putFabric);
        final RandomSource blockRandom = RandomSource.createThreadLocalInstance(0L);
        final FluidCapture fluidCapture = new FluidCapture();
        final SectionMesh mesh = new SectionMesh();
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

        void reset(BlockColors blockColors, SpriteFinder blockSpriteFinder) {
            capture.blockColors = blockColors;
            capture.spriteFinder = blockSpriteFinder;
            capture.discardBlock(); // defensive: a prior job's throw could leave buffered quads
            fluidCapture.reset();
            mesh.reset();
        }
    }

    static final ThreadLocal<WorkerTessState> WORKER_TESS = ThreadLocal.withInitial(WorkerTessState::new);

    /**
     * Tessellate one section to a section-local CPU mesh and precompute pure-CPU sidecar data such as
     * the terrain opacity micromap. <b>Pure CPU + snapshot reads only</b> — no Vulkan, no shared mutable
     * state — so this is the unit a worker thread runs. The task captures one immutable material snapshot
     * and writes its IDs directly; publication performs no resource lookup or primitive-buffer patch.
     * Returns the mesh (possibly empty — caller checks {@code idx}).
     */
    static CpuSection buildCpuSection(BlockAndTintGetter region, BlockStateModelSet modelSet,
                                              QuadEmitter blockEmitter, RandomSource blockRandom,
                                              QuadCapture capture,
                                              FluidStateModelSet fluidModels, FluidCapture fluidCapture,
                                              SectionMesh mesh, BlockPos.MutableBlockPos m,
                                              RtMaterialRegistry.Snapshot materials,
                                              int scx, int scy, int scz) {
        capture.materials = materials;
        fluidCapture.materials = materials;
        tessellate(region, modelSet, blockEmitter, blockRandom, capture,
                fluidModels, fluidCapture, mesh, m, scx, scy, scz);
        if (mesh.isEmpty()) {
            return new CpuSection(null, null);
        }
        // RIS emitter-NEE light collection — BEFORE packing: it also stamps NEE membership into the prim
        // records, which packSection then copies out. Only opaque + cutout can emit (glass is shaded
        // emission-free, water never emits; lava lives in the opaque bucket).
        float[] lights = EMPTY_LIGHTS;
        if (CausticaConfig.Rt.Lights.RIS_CANDIDATES.value() > 0) {
            FloatArrayList collected = new FloatArrayList();
            float minFill = CausticaConfig.Rt.Lights.MIN_FILL_RATIO.value();
            collectLights(collected, mesh.opaque, materials, minFill);
            collectLights(collected, mesh.cutout, materials, minFill);
            collectLights(collected, mesh.backs, materials, minFill);
            RtLightCollector.appendInvisibleLights(collected, mesh.invisibleLights);
            if (!collected.isEmpty()) {
                lights = collected.toFloatArray();
            }
        }
        Geom cutout = mesh.cutoutOrEmpty();
        RtAccel.OpacityMicromapInput ommInput =
                RtTerrainOmm.buildInput(cutout.triCount(), cutout.cornerUv.elements(),
                        cutout.ommSprites.elements(), cutout.ommSprites.size(), cutout.prim.elements());
        return new CpuSection(packSection(mesh, lights), ommInput);
    }

    private static final float[] EMPTY_LIGHTS = new float[0];

    private static void collectLights(FloatArrayList out, Geom geom,
                                      RtMaterialRegistry.Snapshot materials, float minFillRatio) {
        if (geom != null && !geom.idx.isEmpty()) {
            RtLightCollector.collectBucket(out, geom.verts, geom.prim, geom.cornerUv,
                    geom.ommSprites.elements(), materials, minFillRatio);
        }
    }

    private static PackedSection packSection(SectionMesh mesh, float[] lights) {
        Geom[] buckets = mesh.buckets(); // { solid, cutout, translucent, water }, indexed by RtAccel.BUCKET_*
        int vertFloats = 0, idxCount = 0, uvFloats = 0, primFloats = 0, triCount = 0;
        int[] bucketTris = new int[buckets.length];
        for (int b = 0; b < buckets.length; b++) {
            vertFloats += buckets[b].verts.size();
            idxCount += buckets[b].idx.size();
            uvFloats += buckets[b].cornerUv.size();
            primFloats += buckets[b].prim.size();
            bucketTris[b] = buckets[b].triCount();
            triCount += bucketTris[b];
        }
        RtMaterialAbi.requireTriangleParity(primFloats, idxCount);

        float[] positions = new float[vertFloats];
        int[] indices = new int[idxCount];
        float[] uvs = new float[uvFloats];
        float[] material = new float[primFloats];
        int[] triBase = new int[buckets.length];
        int posOff = 0, idxOff = 0, uvOff = 0, matOff = 0, vertBase = 0, triAcc = 0;
        for (int b = 0; b < buckets.length; b++) {
            Geom geom = buckets[b];
            triBase[b] = triAcc;
            int vertSize = geom.verts.size();
            System.arraycopy(geom.verts.elements(), 0, positions, posOff, vertSize);
            int idxSize = geom.idx.size();
            int[] gi = geom.idx.elements();
            if (vertBase == 0) {
                System.arraycopy(gi, 0, indices, idxOff, idxSize);
            } else {
                for (int i = 0; i < idxSize; i++) {
                    indices[idxOff + i] = gi[i] + vertBase;
                }
            }
            int uvSize = geom.cornerUv.size();
            System.arraycopy(geom.cornerUv.elements(), 0, uvs, uvOff, uvSize);
            int matSize = geom.prim.size();
            System.arraycopy(geom.prim.elements(), 0, material, matOff, matSize);
            posOff += vertSize;
            idxOff += idxSize;
            uvOff += uvSize;
            matOff += matSize;
            vertBase += vertSize / 3;
            triAcc += bucketTris[b];
        }
        RtTerrainDamage.markBent(positions, indices, material);
        return new PackedSection(positions, indices, uvs, material, bucketTris, triBase, lights);
    }

    private static void tessellate(BlockAndTintGetter region, BlockStateModelSet modelSet,
                                   QuadEmitter blockEmitter, RandomSource blockRandom, QuadCapture capture,
                                   FluidStateModelSet fluidModels, FluidCapture fluidCapture,
                                   SectionMesh mesh, BlockPos.MutableBlockPos m, int scx, int scy, int scz) {
        int sox = scx << 4, soy = scy << 4, soz = scz << 4;
        capture.cur = mesh;
        capture.view = region;
        fluidCapture.cur = mesh;
        boolean boostLamps = CausticaConfig.Rt.Lights.BOOST_WEAK_LAMPS.value();
        capture.glassFrames = CausticaConfig.Rt.Terrain.GLASS_FRAMES.get();
        capture.thickRails = CausticaConfig.Rt.Terrain.THICK_RAILS.value();
        Predicate<BlockState> seeThrough = s -> {
            BlockStateModel model = modelSet.get(s);
            return model != null && model.hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT);
        };
        for (int lx = 0; lx < 16; lx++) {
            for (int ly = 0; ly < 16; ly++) {
                for (int lz = 0; lz < 16; lz++) {
                    int wx = sox + lx, wy = soy + ly, wz = soz + lz;
                    m.set(wx, wy, wz);
                    BlockState state = region.getBlockState(m);
                    if (state.isAir()) {
                        continue;
                    }
                    // Fluids (water/lava, incl. waterlogged blocks): separate mesher, INVISIBLE render
                    // shape, so handled independently of the block model below. Emits section-local
                    // coords + atlas sprite UVs straight into the capturing consumer. Lava's block light
                    // (15) rides the emission channel (water emits 0).
                    FluidState fluid = state.getFluidState();
                    if (!fluid.isEmpty()) {
                        fluidCapture.emission = state.getLightEmission() / 15f;
                        // Water is the dielectric fluid; lava stays an opaque emitter. Tagged per-prim
                        // so the path tracer can branch (see emitQuad).
                        fluidCapture.water = fluid.is(FluidTags.WATER);
                        if (fluidCapture.water && region instanceof RtSectionSnapshots.Region snapshot) {
                            // The heightmap includes the fluid surface: open rivers/oceans get rain
                            // impacts, while water beneath a cave ceiling/roof is not rain-exposed. The
                            // biome answer keeps a lake in a snow or desert biome glassy while the lake
                            // in the rainy valley beside it ripples.
                            fluidCapture.rainExposed = snapshot.isRainExposed(m)
                                    && snapshot.isLiquidRainColumn(m);
                        } else {
                            fluidCapture.rainExposed = false;
                        }
                        RtFluidMesher.tesselate(region, m, fluidCapture, fluidModels, state, fluid,
                                fluidCapture.water, seeThrough);
                    }
                    if (state.getRenderShape() != RenderShape.MODEL) {
                        // Light blocks have no model but do give light: record them for the light list
                        // (RtLightCollector.appendInvisibleLights). By block, not by "invisible and
                        // emissive": lava is INVISIBLE with emission 15 and already emits from its surface.
                        if (state.is(Blocks.LIGHT)) {
                            mesh.invisibleLights.add(RtLightCollector.packInvisibleLight(lx, ly, lz,
                                    state.getLightEmission(), RtLightCollector.GLOW_LIGHT_BLOCK));
                        } else if (boostLamps && state.is(Blocks.END_GATEWAY)) {
                            mesh.invisibleLights.add(RtLightCollector.packInvisibleLight(lx, ly, lz,
                                    state.getLightEmission(), RtLightCollector.GLOW_END));
                        } else if (boostLamps && state.is(Blocks.END_PORTAL)) {
                            // The nine blocks of a portal share its light: level 2 each.
                            mesh.invisibleLights.add(RtLightCollector.packInvisibleLight(lx, ly, lz,
                                    2, RtLightCollector.GLOW_END));
                        }
                        // The end portal block has no render model in vanilla (the starfield is a
                        // special shader over an invisible block); emit a night-sky-shaded proxy plane
                        // at the block's base so the ray tracer does not just see through the portal
                        // hole.
                        if (state.is(Blocks.END_PORTAL)) {
                            capture.emitEndPortalProxy(state, lx, ly, lz);
                        }
                        continue;
                    }
                    BlockStateModel model = modelSet.get(state);
                    if (model == null) {
                        continue;
                    }
                    capture.state = state;
                    capture.pos = m;
                    capture.holedKind = QuadCapture.holedKind(state.getBlock());
                    capture.flatPictures = model.hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT)
                            && flatPictures(model, blockEmitter, region, m, state, blockRandom, capture);
                    if (region instanceof RtSectionSnapshots.Region snapshot) {
                        capture.rainExposed = snapshot.isRainExposed(m);
                        capture.rainBiome = snapshot.isLiquidRainColumn(m);
                        capture.rainShelterDistance = snapshot.rainShelterDistance(m);
                    } else {
                        capture.rainExposed = false;
                        capture.rainBiome = false;
                        capture.rainShelterDistance = RtSectionSnapshots.RAIN_SHELTER_FALLBACK;
                    }
                    Vec3 offset = state.getOffset(m);
                    capture.originX = lx + (float) offset.x;
                    capture.originY = ly + (float) offset.y;
                    capture.originZ = lz + (float) offset.z;
                    capture.lampGain = boostLamps && state.getLightEmission() > 0
                            ? lampGain(model, blockEmitter, region, m, state, blockRandom, capture) : 0.0f;
                    if (boostLamps && state.getLightEmission() > 0 && capture.lampGain == 0.0f) {
                        mesh.invisibleLights.add(RtLightCollector.packInvisibleLight(lx, ly, lz,
                                state.getLightEmission(), state.is(Blocks.ENDER_CHEST) ? RtLightCollector.GLOW_ENDER
                                        : state.is(Blocks.CONDUIT) ? RtLightCollector.GLOW_CONDUIT
                                        : RtLightCollector.GLOW_OTHER));
                    }
                    blockRandom.setSeed(state.getSeed(m));
                    model.emitQuads(blockEmitter, region, m, state, blockRandom, capture.cullTest);
                    capture.flushBlock(); // resolve coplanar ties (grass overlay / cross faces), then emit
                }
            }
        }
    }


    /**
     * What is measured once per block state from its whole model, under one material snapshot: its
     * {@link RtLightCollector#lampGain} and {@link RtFlatPictures#only}. Filled as states turn up. And what the textures
     * of glass blocks look like.
     */
    private record ModelNotes(RtMaterialRegistry.Snapshot materials, ConcurrentHashMap<BlockState, Float> gains,
                              ConcurrentHashMap<BlockState, Boolean> pictures,
                              ConcurrentHashMap<TextureAtlasSprite, Optional<RtGlassLook>> glass,
                              ConcurrentHashMap<TextureAtlasSprite, Optional<RtRailShape>> rails) {
    }

    private static volatile ModelNotes modelNotes;

    private static ModelNotes modelNotes(RtMaterialRegistry.Snapshot materials) {
        ModelNotes notes = modelNotes;
        if (notes == null || notes.materials != materials) {
            modelNotes = notes = new ModelNotes(materials, new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
        }
        return notes;
    }

    private static RtGlassLook glassLook(RtMaterialRegistry.Snapshot materials, TextureAtlasSprite sprite) {
        return modelNotes(materials).glass.computeIfAbsent(sprite, key -> {
            SpriteContents contents = key.contents();
            NativeImage image = ((SpriteContentsAccessor) contents).caustica$originalImage();
            return image == null || contents.isAnimated() ? Optional.empty()
                    : Optional.ofNullable(RtGlassLook.of(image::getPixel, contents.width(), contents.height()));
        }).orElse(null);
    }

    private static RtRailShape railShape(RtMaterialRegistry.Snapshot materials, TextureAtlasSprite sprite) {
        return modelNotes(materials).rails.computeIfAbsent(sprite, key -> {
            SpriteContents contents = key.contents();
            NativeImage image = ((SpriteContentsAccessor) contents).caustica$originalImage();
            return image == null || contents.isAnimated() ? Optional.empty()
                    : Optional.ofNullable(RtRailShape.of(image::getPixel, contents.width(), contents.height()));
        }).orElse(null);
    }

    /** Whether the see-through faces of this model, redstone dust for one, are not to be taken for glass. */
    private static boolean flatPictures(BlockStateModel model, QuadEmitter blockEmitter, BlockAndTintGetter region,
                                        BlockPos pos, BlockState state, RandomSource blockRandom, QuadCapture capture) {
        ModelNotes notes = modelNotes(capture.materials);
        Boolean known = notes.pictures.get(state);
        if (known == null) {
            capture.flatPictures = false;
            blockRandom.setSeed(state.getSeed(pos));
            model.emitQuads(blockEmitter, region, pos, state, blockRandom, direction -> false);
            known = RtFlatPictures.only(capture.pending, capture.pendingCount,
                    q -> q.sprite != null && RtTerrainOmm.hasClearTexel(q.sprite, q.uv));
            capture.discardBlock();
            notes.pictures.put(state, known);
        }
        return known;
    }

    /** The smallest nether portal is six blocks and counts as one lamp of its level. */
    private static final int PORTAL_SHARE = 6;

    /**
     * The gain of a lamp's cast light, measured once per state from the whole model, hidden faces included.
     * 0 when the model has no glowing face at all.
     */
    private static float lampGain(BlockStateModel model, QuadEmitter blockEmitter, BlockAndTintGetter region,
                                  BlockPos pos, BlockState state, RandomSource blockRandom, QuadCapture capture) {
        ModelNotes notes = modelNotes(capture.materials);
        Float known = notes.gains.get(state);
        if (known == null) {
            blockRandom.setSeed(state.getSeed(pos));
            model.emitQuads(blockEmitter, region, pos, state, blockRandom, direction -> false);
            RtInsideOutBoxes.mark(capture.pending, capture.pendingCount);
            float power = capture.pendingPower() * (state.is(Blocks.NETHER_PORTAL) ? PORTAL_SHARE : 1);
            known = power > 0.0f ? RtLightCollector.lampGain(power, state.getLightEmission()) : 0.0f;
            capture.discardBlock();
            notes.gains.put(state, known);
        }
        return known;
    }

    /** Pure-CPU worker result: tessellated mesh plus optional opacity micromap input for its cutout bucket. */
    record CpuSection(PackedSection packed, RtAccel.OpacityMicromapInput opacityMicromap) {
    }

    /** Worker-packed terrain payload; native preparation allocates buffers and bulk-copies these arrays.
     *  {@code lights} = packed section-local RIS light records (possibly empty), CPU-side only. */
    record PackedSection(float[] positions, int[] indices, float[] uvs, float[] material,
                         int[] bucketTris, int[] triBase, float[] lights) {
    }


    /**
     * Transient CPU accumulator for one section's quads while tessellating. Split into per-material geometry
     * buckets so the BLAS can flag solid blocks {@code VK_GEOMETRY_OPAQUE_BIT}, keep true alpha cutout in
     * an any-hit bucket, and route translucent/water through closest-hit-only records for radiance but
     * any-hit records for shadow tint/pass-through. The buckets are concatenated in {@code BUCKET_*} order
     * into the packed section buffers during preparation, so each geometry's triangles occupy a contiguous range.
     */
    private static final class SectionMesh {
        // Conservative worker-side starting capacities. These trade a little transient RAM for avoiding the
        // repeated grow/copy ladder on normal terrain sections.
        private static final int OPAQUE_TRI_CAP = 768;
        private static final int CUTOUT_TRI_CAP = 256;
        private static final int TRANSLUCENT_TRI_CAP = 64;
        private static final int WATER_TRI_CAP = 128;
        // One bucket per fixed RtAccel terrain geometry: solid, cutout, translucent, water.
        private static final Geom EMPTY_GEOM = new Geom(0);
        Geom opaque;
        Geom cutout;
        Geom translucent;
        Geom water;
        /** Glowing faces left out of the geometry (RtCoplanarQuads): the lamp list still needs their side. */
        Geom backs;
        private final Geom[] buckets = new Geom[RtAccel.TERRAIN_BUCKETS];
        // Light blocks in this section (RtLightCollector.packInvisibleLight). They add lights, not
        // geometry, so isEmpty ignores them: a section with nothing else to draw is still skipped.
        final IntArrayList invisibleLights = new IntArrayList();

        Geom[] buckets() {
            buckets[RtAccel.BUCKET_SOLID] = geomOrEmpty(opaque);
            buckets[RtAccel.BUCKET_CUTOUT] = geomOrEmpty(cutout);
            buckets[RtAccel.BUCKET_TRANSLUCENT] = geomOrEmpty(translucent);
            buckets[RtAccel.BUCKET_WATER] = geomOrEmpty(water);
            return buckets;
        }

        Geom cutoutOrEmpty() {
            return geomOrEmpty(cutout);
        }

        Geom opaque() {
            return opaque != null ? opaque : (opaque = new Geom(OPAQUE_TRI_CAP));
        }

        Geom cutout() {
            return cutout != null ? cutout : (cutout = new Geom(CUTOUT_TRI_CAP));
        }

        Geom translucent() {
            return translucent != null ? translucent : (translucent = new Geom(TRANSLUCENT_TRI_CAP));
        }

        Geom water() {
            return water != null ? water : (water = new Geom(WATER_TRI_CAP));
        }

        Geom backs() {
            return backs != null ? backs : (backs = new Geom(0));
        }

        private static Geom geomOrEmpty(Geom geom) {
            return geom != null ? geom : EMPTY_GEOM;
        }

        boolean isEmpty() {
            return (opaque == null || opaque.idx.isEmpty())
                    && (cutout == null || cutout.idx.isEmpty())
                    && (translucent == null || translucent.idx.isEmpty())
                    && (water == null || water.idx.isEmpty());
        }

        /** Empty the buckets keeping their backing arrays — the mesh is reused across jobs per worker thread. */
        void reset() {
            resetGeom(opaque);
            resetGeom(cutout);
            resetGeom(translucent);
            resetGeom(water);
            resetGeom(backs);
            invisibleLights.clear();
        }

        private static void resetGeom(Geom geom) {
            if (geom != null) {
                geom.reset();
            }
        }
    }

    /** One geometry bucket's packed, section-local mesh data. */
    private static final class Geom {
        final FloatArrayList verts;
        final IntArrayList idx;
        // Lever B: per-triangle corner UVs in primitive order — 6 floats/triangle (3 corners x u,v),
        // aligned with `idx`'s triangle order so the hit shader reads cornerUv[3*pid + k] directly with no
        // index->vertex-UV gather. The index buffer is still emitted (above) for the BLAS build.
        final FloatArrayList cornerUv;
        // 12 lanes/triangle: normal float4, tint float4, then TerrainPrim's uint material metadata.
        final FloatArrayList prim;
        // One sprite per triangle for opacity micromap classification.
        final SpriteList ommSprites;

        Geom(int triCapacity) {
            int cap = Math.max(2, triCapacity);
            int quadCapacity = (cap + 1) >>> 1;
            verts = new FloatArrayList(quadCapacity * 12); // 4 xyz vertices per quad
            idx = new IntArrayList(cap * 3);
            cornerUv = new FloatArrayList(cap * 6);
            prim = new FloatArrayList(cap * 12);
            ommSprites = new SpriteList(cap);
        }

        int triCount() {
            return idx.size() / 3;
        }

        void reset() {
            verts.clear();       // fastutil clear() keeps the backing array
            idx.clear();
            cornerUv.clear();
            prim.clear();
            ommSprites.clear();
        }
    }

    /** Minimal growable sprite array for the worker path; avoids ArrayList object churn and per-copy gets. */
    private static final class SpriteList {
        private TextureAtlasSprite[] elements;
        private int size;

        SpriteList(int capacity) {
            elements = new TextureAtlasSprite[Math.max(2, capacity)];
        }

        void add(TextureAtlasSprite sprite) {
            if (size == elements.length) {
                TextureAtlasSprite[] grown = new TextureAtlasSprite[elements.length + (elements.length >>> 1)];
                System.arraycopy(elements, 0, grown, 0, elements.length);
                elements = grown;
            }
            elements[size++] = sprite;
        }

        TextureAtlasSprite[] elements() {
            return elements;
        }

        int size() {
            return size;
        }

        void copyInto(TextureAtlasSprite[] dst, int offset) {
            System.arraycopy(elements, 0, dst, offset, size);
        }

        void clear() {
            java.util.Arrays.fill(elements, 0, size, null); // don't retain sprites across atlas reloads
            size = 0;
        }
    }

    /** Captures final Fabric model quads into the current section's mesh. */
    private static final class QuadCapture {
        SectionMesh cur; // set before each block model emission
        RtMaterialRegistry.Snapshot materials;
        SpriteFinder spriteFinder;

        // Per-block context for biome tint, set before each model emission. We resolve it straight from
        // BlockColors and combine it with the Fabric quad's authored color before raster lighting, so the
        // path tracer receives unlit albedo rather than vanilla AO + directional shading.
        BlockColors blockColors;
        BlockAndTintGetter view;
        BlockState state;
        BlockPos pos;
        boolean rainExposed;
        boolean rainBiome;
        float rainShelterDistance;
        float originX, originY, originZ;
        private final BlockPos.MutableBlockPos cullPos = new BlockPos.MutableBlockPos();
        private final java.util.function.Predicate<Direction> cullTest = this::isCulled;

        /** What {@link #holedKind} says about the current block. */
        Class<?> holedKind;
        /** The see-through faces of the current block are cut-outs ({@link RtFlatPictures}). */
        boolean flatPictures;
        /** {@link CausticaConfig.Rt.Terrain#GLASS_FRAMES}. */
        String glassFrames;
        /** {@link CausticaConfig.Rt.Terrain#THICK_RAILS}. */
        boolean thickRails;
        private final RtGlassJoins glassJoins = new RtGlassJoins();
        private final RtConnectedGlass glassCutter = new RtConnectedGlass();

        // Coplanar resolution: putFabric() buffers a block's quads here, flushBlock() (called per block)
        // sorts out the ones that share a place (RtCoplanarQuads) and emits them. Pooled — reset each
        // block, never reallocated steady-state.
        private static final float TRANSLUCENT_INSET = 2.0e-4f; // inward recess (blocks) for glass/ice vs coplanar neighbours
        private static final int RESOLVE_CAP = 128;          // skip the O(n^2) resolve for pathological blocks
        private final List<PendingQuad> pending = new ArrayList<>(8);
        private int pendingCount;
        float lampGain; // RtLightCollector.lampGain of the current block, 0 when it is not a lamp

        /** Light that leaves the current block, over its buffered quads (RtLightCollector.quadPower). */
        float pendingPower() {
            List<PendingQuad> solid = new ArrayList<>(pendingCount);
            for (int i = 0; i < pendingCount; i++) {
                PendingQuad q = pending.get(i);
                if (!q.translucent && !q.insideOut && !q.flame) {
                    solid.add(q);
                }
            }
            float power = 0.0f;
            float[] u = new float[4];
            float[] v = new float[4];
            float[] place = new float[4];
            for (int i = 0; i < pendingCount; i++) {
                PendingQuad q = pending.get(i);
                if (q.translucent || q.insideOut) { // neither is ever a lamp
                    continue;
                }
                for (int k = 0; k < 4; k++) {
                    u[k] = UVPair.unpackU(q.uv[k]);
                    v[k] = UVPair.unpackV(q.uv[k]);
                }
                float own = RtLightCollector.quadPower(q.x, q.y, q.z, u, v, q.sprite, q.materialId, q.emission,
                        q.tr, q.tg, q.tb, materials, place);
                if (own > 0.0f) {
                    power += own * RtLampShade.share(q, place, solid);
                }
            }
            return power;
        }

        /** Capture a final Fabric Renderer API quad before raster AO/directional lighting is applied. */
        private void putFabric(MutableQuadView quad) {
            PendingQuad q = acquire();
            for (int i = 0; i < 4; i++) {
                q.x[i] = quad.x(i) + originX;
                q.y[i] = quad.y(i) + originY;
                q.z[i] = quad.z(i) + originZ;
                q.uv[i] = UVPair.pack(quad.u(i), quad.v(i));
            }

            float ex1 = q.x[1] - q.x[0], ey1 = q.y[1] - q.y[0], ez1 = q.z[1] - q.z[0];
            float ex2 = q.x[2] - q.x[0], ey2 = q.y[2] - q.y[0], ez2 = q.z[2] - q.z[0];
            float nx = ey1 * ez2 - ez1 * ey2, ny = ez1 * ex2 - ex1 * ez2, nz = ex1 * ey2 - ey1 * ex2;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (len > 1.0e-6f) { nx /= len; ny /= len; nz /= len; }
            q.nx = nx; q.ny = ny; q.nz = nz;
            q.rainExposed = rainExposed;
            q.rainBiome = rainBiome;
            q.rainShelterDistance = rainShelterDistance;
            q.twoSided = holedKind != null;
            q.lightOnly = false;
            q.insideOut = false;

            ChunkSectionLayer layer = quad.chunkLayer();
            q.cutout = layer != ChunkSectionLayer.SOLID;
            q.translucent = layer == ChunkSectionLayer.TRANSLUCENT && !flatPictures;

            // Fabric colors are authored albedo. Continuity uses them for already-resolved overlay tint;
            // ordinary biome-tinted quads retain tintIndex and are multiplied by the world tint below.
            int sr = 0, sg = 0, sb = 0;
            for (int i = 0; i < 4; i++) {
                int color = quad.color(i);
                sr += (color >> 16) & 0xFF;
                sg += (color >> 8) & 0xFF;
                sb += color & 0xFF;
            }
            float tr = sr / 1020f;
            float tg = sg / 1020f;
            float tb = sb / 1020f;
            int tintIndex = quad.tintIndex();
            q.tinted = tintIndex >= 0;
            if (tintIndex >= 0 && blockColors != null && state != null) {
                BlockTintSource src = blockColors.getTintSource(state, tintIndex);
                if (src != null) {
                    int rgb = src.colorInWorld(state, view, pos);
                    tr *= ((rgb >> 16) & 0xFF) * (1f / 255f);
                    tg *= ((rgb >> 8) & 0xFF) * (1f / 255f);
                    tb *= (rgb & 0xFF) * (1f / 255f);
                }
            }
            q.tr = RtTint.linear(tr);
            q.tg = RtTint.linear(tg);
            q.tb = RtTint.linear(tb);

            TextureAtlasSprite sprite = spriteFinder.find(quad);
            q.sprite = sprite;
            q.texture = sprite;
            q.flame = isFlame(state, sprite);
            q.materialId = materials.resolve(sprite, state, q.translucent);
            q.emission = materials.faceLight(q.materialId, sprite, state, quad.emissive());
            // Portal blocks never take the translucent/glass path: the nether portal is a self-lit
            // animated swirl and the end portal shows the overworld's starfield over a black void,
            // both shaded by dedicated branches in world.rchit. Force them into the SOLID bucket
            // and tag their prims; the nether portal resolves through the emitting variant so it
            // also becomes a RIS light.
            q.kind = portalKind(sprite);
            // Belt-and-braces: tag by the block state too, so a resource pack that retextures the
            // portal blocks (or a version whose end-portal model uses a different sprite) still gets
            // the dedicated portal shading instead of a flat texture.
            if (q.kind == PORTAL_NONE && state != null) {
                if (state.is(Blocks.END_PORTAL)) {
                    q.kind = PORTAL_END;
                } else if (state.is(Blocks.NETHER_PORTAL)) {
                    q.kind = PORTAL_NETHER;
                }
            }
            if (q.kind != PORTAL_NONE) {
                q.translucent = false;
                q.cutout = false;
                // Vanilla's portal block emits light level 11; that rides the normal.w lane into the
                // RIS light collection (the portal's own shading ignores it and emits from the swirl).
                q.emission = q.kind == PORTAL_NETHER ? 11f / 15f : 0.0f;
                q.materialId = q.kind == PORTAL_NETHER
                        ? materials.resolve(sprite, RtMaterials.Profile.DEFAULT, false, true)
                        : materials.resolve(sprite, RtMaterials.Profile.DEFAULT, false, false);
            }
        }

        /** The flames of a fire or campfire. They kept half of their own light in, and cast shadows. */
        private static boolean isFlame(BlockState state, TextureAtlasSprite sprite) {
            return state != null && (state.getBlock() instanceof BaseFireBlock
                    || state.getBlock() instanceof CampfireBlock && sprite != null
                            && sprite.contents().name().getPath().endsWith("_fire")); // not the logs
        }

        /** Classify a block sprite as a portal surface (nether swirl / end night sky), or PORTAL_NONE. */
        private static int portalKind(TextureAtlasSprite sprite) {
            if (sprite == null) {
                return PORTAL_NONE;
            }
            Identifier name = sprite.contents().name();
            if (NETHER_PORTAL_SPRITE.equals(name)) {
                return PORTAL_NETHER;
            }
            if (END_PORTAL_SPRITE.equals(name)) {
                return PORTAL_END;
            }
            return PORTAL_NONE;
        }

        /** The kind of full block with holes whose faces vanilla keeps where two of them touch, or null. */
        static Class<?> holedKind(Block block) {
            return block instanceof LeavesBlock ? LeavesBlock.class
                    : block instanceof MangroveRootsBlock ? MangroveRootsBlock.class
                    // Copper grates: vanilla drops the faces between two alike, not between two stages of rust.
                    : block instanceof WaterloggedTransparentBlock ? WaterloggedTransparentBlock.class : null;
        }

        /**
         * Fabric's cull predicate returns true when the nominal face should be discarded.
         *
         * <p>Between two blocks of leaves vanilla keeps both faces, each seen from its own side only. A ray
         * meets both: it saw one picture through the holes of the other (a mirror image, so a crown came
         * out a third denser than it is drawn) and which of two texels in the same place it stopped at was
         * up to the traversal, as between the plain and the flowering leaves of an azalea tree. One face is
         * enough for both sides; the block on the far side of a west, down or north face draws it.
         */
        private boolean isCulled(Direction direction) {
            if (direction == null) {
                return false;
            }
            BlockState neighbor = view.getBlockState(cullPos.setWithOffset(pos, direction));
            return !Block.shouldRenderFace(state, neighbor, direction)
                    || holedKind != null && direction.getAxisDirection() == Direction.AxisDirection.NEGATIVE
                            && holedKind.isInstance(neighbor.getBlock());
        }

        /** Acquire a pooled PendingQuad for the current block (grown on demand, count reset by flushBlock). */
        private PendingQuad acquire() {
            if (pendingCount == pending.size()) {
                pending.add(new PendingQuad());
            }
            return pending.get(pendingCount++);
        }

        /** Drop the current block's buffered quads without emitting (a meshing throw left them partial). */
        void discardBlock() {
            pendingCount = 0;
        }

        /** Resolve coplanar ties among the current block's quads, then emit them into the section buckets. */
        void flushBlock() {
            int n = pendingCount;
            if (n == 0) {
                return;
            }
            if (thickRails && n <= 2 && state.getBlock() instanceof BaseRailBlock && thickRail(n)) {
                pendingCount = 0;
                return;
            }
            if (n >= 2 && n <= RESOLVE_CAP) {
                RtCoplanarQuads.resolve(pending, n);
                RtInsideOutBoxes.mark(pending, n);
            }
            for (int i = 0; i < n; i++) {
                PendingQuad q = pending.get(i);
                if (!q.lightOnly || q.emission > 0.0f) {
                    emit(q);
                }
            }
            pendingCount = 0;
        }

        /**
         * Emit the current block, a rail, with some thickness ({@link RtRailShape}). False, with nothing emitted, if its
         * model is more than a picture on the ground or a slope, or the picture has no rails that could be cut out.
         */
        private boolean thickRail(int n) {
            PendingQuad q = pending.get(0);
            PendingQuad back = pending.get(n - 1);
            if (q.sprite == null || back.sprite != q.sprite || n == 2 && Math.abs(q.y[0] + q.y[1] + q.y[2] + q.y[3]
                    - back.y[0] - back.y[1] - back.y[2] - back.y[3]) > 1.0e-3f || q.emission > 0.0f || q.translucent) {
                return false;
            }
            RtRailShape shape = railShape(materials, q.sprite);
            TextureAtlasSprite sprite = q.sprite;
            q.solidPiece = true;
            boolean raised = shape != null
                    && shape.raise(q, sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1(), () -> write(q, 0.0f));
            q.solidPiece = false;
            if (raised && !view.getBlockState(cullPos.setWithOffset(pos, Direction.DOWN)).isSolidRender()
                    | Math.abs(q.ny) < 0.99f) {
                // Seen from below, through a glass floor or from beside a slope: the picture, on the ground.
                for (int k = 0; k < 4; k++) {
                    q.y[k] -= RtRailShape.BELOW_PICTURE;
                }
                q.twoSided = true;
                write(q, 0.0f);
            }
            return raised;
        }

        /** At which borders of its picture a face with relief meets the same block (TERRAIN_PRIM_GOES_ON_*). */
        private int goesOn(PendingQuad q) {
            if ((materials.material(q.materialId).features() & RtMaterialRegistry.FEATURE_NORMAL) == 0) {
                return 0;
            }
            RtPictureAxes axes = RtPictureAxes.of(q);
            return axes == null ? 0 : (sameNext(axes.right().getOpposite()) ? TERRAIN_PRIM_GOES_ON_LEFT : 0)
                    | (sameNext(axes.down().getOpposite()) ? TERRAIN_PRIM_GOES_ON_UP : 0)
                    | (sameNext(axes.right()) ? TERRAIN_PRIM_GOES_ON_RIGHT : 0)
                    | (sameNext(axes.down()) ? TERRAIN_PRIM_GOES_ON_DOWN : 0);
        }

        private boolean sameNext(Direction direction) {
            return view.getBlockState(cullPos.setWithOffset(pos, direction)) == state;
        }

        /** Emit one resolved quad, a face of glass without the frames it is not to have. */
        private void emit(PendingQuad q) {
            q.sideOfPane = q.translucent && RtGlassJoins.isSideOfPane(state, q, originX, originZ);
            if (!q.translucent) {
                write(q, 0.0f);
                return;
            }
            boolean glass = !"vanilla".equals(glassFrames) && RtGlassJoins.isGlass(state.getBlock());
            if (glass) {
                glassJoins.look(view, pos, state, q, originX, originZ);
                if (glassJoins.betweenPanes(q, originY)) {
                    return;
                }
            }
            // Recess translucent (glass / ice) faces slightly into their own block. Vanilla culls a glass
            // face that touches a full solid block, but KEEPS the one touching a non-occluding neighbour
            // (slabs / stairs) — which lands exactly coplanar with that neighbour's face and z-fights. A tiny
            // inward inset makes the glass resolve consistently behind the neighbour's surface.
            q.push(-TRANSLUCENT_INSET);
            if (!glass || !cutGlass(q)) {
                write(q, 0.0f);
            }
        }

        private boolean cutGlass(PendingQuad q) {
            RtGlassLook look = glassLook(materials, q.sprite);
            RtPictureAxes axes = look != null ? RtPictureAxes.of(q) : null;
            return axes != null && glassCutter.cut(q, axes, look, "connected".equals(glassFrames) ? glassJoins : null,
                    q.sprite.getU0(), q.sprite.getV0(), q.sprite.getU1(), q.sprite.getV1(), filter -> write(q, filter));
        }

        /**
         * Write one quad into its section bucket (2 triangles, corner UVs, per-prim records).
         *
         * @param filter what a part of a glass block does to light that passes, or 0 to leave that to its material
         */
        private void write(PendingQuad q, float filter) {
            // Rays only ask about triangles of the cutout bucket, so what they may pass goes there.
            Geom g = q.lightOnly ? cur.backs()
                    : q.solidPiece ? cur.opaque() // nothing left in it to look through
                    : q.translucent ? cur.translucent()
                    : q.cutout || q.flame || q.insideOut ? cur.cutout() : cur.opaque();
            int base = g.verts.size() / 3;
            for (int k = 0; k < 4; k++) {
                g.verts.add(q.x[k]);
                g.verts.add(q.y[k]);
                g.verts.add(q.z[k]);
            }
            IntArrayList idx = g.idx;
            idx.add(base);
            idx.add(base + 1);
            idx.add(base + 2);
            idx.add(base);
            idx.add(base + 2);
            idx.add(base + 3);
            // Per-triangle corner UVs (primitive order matching the two triangles: 0,1,2 then 0,2,3).
            addTriUv(g, q.uv[0], q.uv[1], q.uv[2]);
            addTriUv(g, q.uv[0], q.uv[2], q.uv[3]);
            FloatArrayList prim = g.prim;
            int goesOn = g == cur.opaque && !q.solidPiece ? goesOn(q) : 0;
            for (int t = 0; t < 2; t++) {
                prim.add(q.nx);
                prim.add(q.ny);
                prim.add(q.nz);
                // normal.w = block-light emission (0..1) + a +2 flag for non-SOLID layers, so the closest
                // hit can opt SOLID terrain out of SSS (leaves/foliage keep it). See world.rchit.
                prim.add(q.cutout ? q.emission + 2f : q.emission);
                prim.add(q.tr);
                prim.add(q.tg);
                prim.add(q.tb);
                prim.add(filter);
                prim.add(Float.intBitsToFloat(q.materialId)); // TerrainPrim.materialId uint bits
                int flags = goesOn | (q.kind == PORTAL_NETHER ? TERRAIN_PRIM_PORTAL_NETHER
                        : q.kind == PORTAL_END ? TERRAIN_PRIM_PORTAL_END : 0);
                if (q.rainExposed) {
                    flags |= TERRAIN_PRIM_RAIN_EXPOSED;
                }
                if (q.rainBiome) {
                    flags |= TERRAIN_PRIM_RAIN_BIOME;
                }
                if (q.cutout && !q.translucent) {
                    flags |= TERRAIN_PRIM_CUTOUT;
                }
                if (q.translucent) {
                    flags |= TERRAIN_PRIM_TRANSLUCENT;
                }
                if (q.sideOfPane) {
                    flags |= TERRAIN_PRIM_PANE;
                }
                if (q.twoSided) {
                    flags |= TERRAIN_PRIM_TWO_SIDED;
                }
                if (q.flame) {
                    flags |= TERRAIN_PRIM_LIGHT_PASSES;
                }
                if (q.insideOut) {
                    flags |= TERRAIN_PRIM_LIGHT_PASSES | TERRAIN_PRIM_ONE_SIDED;
                }
                prim.add(Float.intBitsToFloat(flags)); // flags: portals, rain exposure, and surface class
                prim.add(q.rainShelterDistance); // aux0: block-space distance to a rain-exposed surface
                // aux1: read and cleared by RtLightCollector
                prim.add(q.insideOut ? RtLightCollector.GAIN_SEEN_ONLY : lampGain);
                g.ommSprites.add(q.sprite);
            }
        }

        /**
         * Emit the invisible end portal block as one double-sided proxy plane at the base of the block
         * (the placement vanilla's end-portal shader uses), tagged TERRAIN_PRIM_PORTAL_END so
         * world.rchit shades it with the procedural night sky (endPortalNightSky) instead of
         * sampling any texture. The block has no model, so this path is model-free: the quad is
         * written straight into the solid bucket with white tint, an up-facing normal (the
         * closest-hit orients it toward the viewer) and well-formed corner UVs for the ray-cone
         * footprint math (unused by the portal shading).
         */
        void emitEndPortalProxy(BlockState state, int lx, int ly, int lz) {
            Geom g = cur.opaque();
            int base = g.verts.size() / 3;
            float x0 = lx, x1 = lx + 1.0f, z0 = lz, z1 = lz + 1.0f, y = ly;
            FloatArrayList verts = g.verts;
            verts.add(x0); verts.add(y); verts.add(z0);
            verts.add(x1); verts.add(y); verts.add(z0);
            verts.add(x1); verts.add(y); verts.add(z1);
            verts.add(x0); verts.add(y); verts.add(z1);
            IntArrayList idx = g.idx;
            idx.add(base); idx.add(base + 1); idx.add(base + 2);
            idx.add(base); idx.add(base + 2); idx.add(base + 3);
            addTriUv(g, 0f, 0f, 1f, 0f, 1f, 1f);
            addTriUv(g, 0f, 0f, 1f, 1f, 0f, 1f);
            // The night sky carries its own light, so resolve the plain opaque fallback (no
            // emission source: the portal must not become a RIS emitter outside the light
            // semantics).
            int materialId = materials.resolve(null, state, false);
            FloatArrayList prim = g.prim;
            for (int t = 0; t < 2; t++) {
                prim.add(0f);  // nx
                prim.add(1f);  // ny
                prim.add(0f);  // nz
                prim.add(0f);  // normal.w = no block-light emission
                prim.add(1f);  // tr
                prim.add(1f);  // tg
                prim.add(1f);  // tb
                prim.add(0f);  // tint.w = 0 (not water)
                prim.add(Float.intBitsToFloat(materialId));
                prim.add(Float.intBitsToFloat(TERRAIN_PRIM_PORTAL_END));
                prim.add(0f);  // aux0
                prim.add(0f);  // aux1
                g.ommSprites.add(null);
            }
        }
    }

    /** One block's buffered quad, awaiting coplanar resolution before it is emitted into a section bucket. */
    private static final class PendingQuad extends RtCoplanarQuads.Quad {
        boolean rainExposed;
        boolean rainBiome;
        float rainShelterDistance;
        TextureAtlasSprite sprite;
        boolean flame;
        boolean sideOfPane;
        /** A piece of a picture with holes that has none itself ({@link RtRailShape}). */
        boolean solidPiece;
    }

    /** Append one triangle's 3 corner UVs (6 floats) from packed UVPairs (atlas-space, no sprite remap
     *  needed). Which half is u depends on the version of the game, so only UVPair takes them apart. */
    private static void addTriUv(Geom g, long pa, long pb, long pc) {
        FloatArrayList c = g.cornerUv;
        c.add(UVPair.unpackU(pa));
        c.add(UVPair.unpackV(pa));
        c.add(UVPair.unpackU(pb));
        c.add(UVPair.unpackV(pb));
        c.add(UVPair.unpackU(pc));
        c.add(UVPair.unpackV(pc));
    }

    /** Append one triangle's 3 corner UVs (6 floats) from float u,v pairs (fluid path). */
    private static void addTriUv(Geom g, float ua, float va, float ub, float vb, float uc, float vc) {
        FloatArrayList c = g.cornerUv;
        c.add(ua);
        c.add(va);
        c.add(ub);
        c.add(vb);
        c.add(uc);
        c.add(vc);
    }

    /**
     * Captures the quads {@link FluidRenderer} emits (water/lava) into the current section's mesh. It
     * is both the {@link FluidRenderer.Output} and the {@link VertexConsumer} it hands back. Vertices
     * arrive in groups of 4 (one quad) via the bulk {@code addVertex}; we keep position + atlas UV,
     * compute a geometric normal (sign is irrelevant — the closest-hit flips it toward the viewer), and
     * emit two triangles like {@link QuadCapture}. Coords are already section-local (FluidRenderer uses
     * {@code pos & 15}). The cardinal-lit vertex colour is dropped — albedo comes from the atlas in the
     * hit shader, same as blocks. Tint is left white (biome water tint is a deferred item).
     *
     * <p>Water faces are tagged in the per-prim {@code tint.w} slot ({@code 1.0} = water) so the path
     * tracer treats them as a smooth dielectric (Fresnel reflection + refraction + Beer–Lambert
     * absorption). Lava keeps {@code tint.w == 0.0} and stays an opaque emitter.
     */
    private static final class FluidCapture implements VertexConsumer, FluidRenderer.Output {
        SectionMesh cur;     // set before each section
        RtMaterialRegistry.Snapshot materials;
        float emission;      // set per fluid block (lava = 1, water = 0)
        boolean water;       // set per fluid block: true for water (dielectric), false for lava
        boolean rainExposed; // top surface can receive real rain from the sky
        private int n;
        private final float[] qx = new float[4], qy = new float[4], qz = new float[4], qu = new float[4], qv = new float[4];
        private final int[] qc = new int[4]; // per-vertex packed ARGB (vanilla bakes the biome water tint here)

        /** Reset per-job assembly state (a mid-quad meshing throw could leave a partial quad buffered). */
        void reset() {
            n = 0;
        }

        @Override
        public VertexConsumer getBuilder(ChunkSectionLayer layer) {
            return this; // one capturing builder regardless of the fluid's render layer
        }

        @Override
        public void addVertex(float x, float y, float z, int color, float u, float v,
                              int overlay, int light, float nx, float ny, float nz) {
            qx[n] = x; qy[n] = y; qz[n] = z; qu[n] = u; qv[n] = v; qc[n] = color;
            if (++n == 4) {
                emitQuad();
                n = 0;
            }
        }

        private void emitQuad() {
            // Water gets its own geometry → water bucket: its any-hit only passes shadow rays through (the
            // closest-hit does the dielectric), classified by geometry index with no memory load. Lava is an
            // opaque emitter → opaque bucket (no any-hit at all).
            Geom g = water ? cur.water() : cur.opaque();
            FloatArrayList verts = g.verts;
            IntArrayList idx = g.idx;
            int base = verts.size() / 3;
            for (int i = 0; i < 4; i++) {
                verts.add(qx[i]);
                verts.add(qy[i]);
                verts.add(qz[i]);
            }
            idx.add(base);
            idx.add(base + 1);
            idx.add(base + 2);
            idx.add(base);
            idx.add(base + 2);
            idx.add(base + 3);
            // Per-triangle corner UVs (primitive order: 0,1,2 then 0,2,3), matching the two triangles above.
            addTriUv(g, qu[0], qv[0], qu[1], qv[1], qu[2], qv[2]);
            addTriUv(g, qu[0], qv[0], qu[2], qv[2], qu[3], qv[3]);

            int materialId = water ? materials.waterId() : materials.lavaId();
            // Biome water tint: vanilla's FluidRenderer bakes BiomeColors.getAverageWaterColor into the
            // per-vertex colour, so the average of the quad's four colours is this water body's tint. The
            // path tracer turns it into a per-channel Beer–Lambert extinction (ocean blue vs swamp green).
            // Lava keeps a white tint (its colour rides the emission channel, not absorption).
            float tr = 1f, tg = 1f, tb = 1f;
            if (water) {
                int sr = 0, sg = 0, sb = 0;
                for (int i = 0; i < 4; i++) {
                    sr += (qc[i] >> 16) & 0xFF;
                    sg += (qc[i] >> 8) & 0xFF;
                    sb += qc[i] & 0xFF;
                }
                tr = sr / 1020f; // 4 vertices * 255
                tg = sg / 1020f;
                tb = sb / 1020f;
            }
            FloatArrayList prim = g.prim;
            for (int t = 0; t < 2; t++) { // one {normal+emission, tint, mat} record per triangle
                addNormal(prim, t + 1, t + 2);
                prim.add(emission);
                prim.add(tr);
                prim.add(tg);
                prim.add(tb);
                prim.add(0f);
                prim.add(Float.intBitsToFloat(materialId));
                // The only terrain-prim bit water carries: rain exposure, for rain-impact ripple gating.
                prim.add(Float.intBitsToFloat(
                        water && rainExposed ? TERRAIN_PRIM_RAIN_EXPOSED : 0));
                prim.add(0f);
                prim.add(0f);
                g.ommSprites.add(null);
            }
        }

        /**
         * The normal of the triangle between the corners 0, {@code i} and {@code j}. Where water runs downhill the
         * four corners are not in one plane. With one normal for both triangles, light that met the other one could
         * be taken for coming from the wrong side, and never got through: a black patch at the foot of a waterfall.
         */
        private void addNormal(FloatArrayList prim, int i, int j) {
            float ex1 = qx[i] - qx[0], ey1 = qy[i] - qy[0], ez1 = qz[i] - qz[0];
            float ex2 = qx[j] - qx[0], ey2 = qy[j] - qy[0], ez2 = qz[j] - qz[0];
            float nx = ey1 * ez2 - ez1 * ey2;
            float ny = ez1 * ex2 - ex1 * ez2;
            float nz = ex1 * ey2 - ey1 * ex2;
            float len = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            float scale = len > 1.0e-6f ? 1f / len : 1f;
            prim.add(nx * scale);
            prim.add(ny * scale);
            prim.add(nz * scale);
        }

        // Unused VertexConsumer surface — FluidRenderer only calls the bulk addVertex above.
        @Override public VertexConsumer addVertex(float x, float y, float z) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

}
