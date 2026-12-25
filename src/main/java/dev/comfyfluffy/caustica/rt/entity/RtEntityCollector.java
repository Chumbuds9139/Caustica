package dev.comfyfluffy.caustica.rt.entity;

import com.mojang.renderpearl.api.pipeline.BlendFactor;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import dev.comfyfluffy.caustica.compat.GlowingTextures;
import dev.comfyfluffy.caustica.compat.ModelPartMods;
import dev.comfyfluffy.caustica.mixin.ModelPartAccessor;
import dev.comfyfluffy.caustica.mixin.RenderSetupAccessor;
import dev.comfyfluffy.caustica.mixin.RenderTypeAccessor;
import dev.comfyfluffy.caustica.rt.RtFrameStats;
import dev.comfyfluffy.caustica.rt.accel.RtAccel;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.fabricmc.fabric.api.client.renderer.v1.Renderer;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MeshView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadView;
import net.fabricmc.fabric.api.client.renderer.v1.sprite.FabricTextureAtlas;
import net.fabricmc.fabric.api.client.rendering.v1.SubmitRenderPhase;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.model.Model;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.OrderedSubmitNodeCollector;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.MovingBlockRenderState;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.data.AtlasIds;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.submit.SubmitNode;
import net.minecraft.client.renderer.gizmos.DrawableGizmoPrimitives;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.rendertype.TextureTransform;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.ItemQuads;
import net.minecraft.core.Direction;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.util.ARGB;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraft.util.RandomSource;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import dev.comfyfluffy.caustica.rt.material.RtMaterials;
import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A {@link SubmitNodeCollector} that intercepts supported entity submissions and renders them straight
 * into an {@link RtEntityCapture}, reusing vanilla's posing and animation. Models, items, blocks, text,
 * custom quads, and line primitives are captured; screen-space effects and debug geometry are ignored.
 *
 * <p>Driven once per entity per frame: {@link #begin} sets the capture, then {@code
 * EntityRenderDispatcher.submit} fans out into {@code submitModel} here. Reused across entities.
 */
public final class RtEntityCollector implements SubmitNodeCollector {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final Predicate<Direction> NEVER_CULL = direction -> false;
    // Vanilla leash constants (LeashFeatureRenderer.LEASH_RENDER_STEPS / LEASH_WIDTH).
    private static final int LEASH_STEPS = 24;
    private static final float LEASH_WIDTH = 0.05f;
    // Shared all-zero UV quad for untextured geometry (leash/line ribbons on the white slot).
    private static final float[] ZERO_UV = new float[4];
    // A burning entity's flames, as vanilla's FlameFeatureRenderer measures them: how much wider than the entity, and
    // in terms of that width their height, how far above and behind the last one each layer stands, and how far
    // from the entity's middle they start.
    private static final float FLAME_WIDTH = 1.4f;
    private static final float FLAME_HEIGHT = 1.4f;
    private static final float FLAME_STEP = 0.45f;
    private static final float FLAME_SETBACK = 0.03f;
    private static final float FLAME_DISTANCE = 0.3f;
    private static final float FLAME_TAPER = 0.9f;
    private static final int FLAME_MAX_LAYERS = 16; // something of nearly no width would never have enough
    // A quad's corners: across, and up the sprite, whose flames point to v = 0.
    private static final float[] FLAME_ACROSS = {-1f, 1f, 1f, -1f};
    private static final float[] FLAME_V = {1f, 1f, 0f, 0f};
    private static final int[] FLAME_SIDE_X = {0, 1, 0, -1};
    private static final int[] FLAME_SIDE_Z = {-1, 0, 1, 0};
    // Vanilla renders the entity flame with LightTexture.FULL_BRIGHT; the RT equivalent is a strong
    // per-prim self-emission (radiance = albedo * emission * the dynamic light scale).
    private static final float FLAME_EMISSION = 1.5f;
    // Vanilla draws beacon (and end gateway) beams unlit at full brightness: block light 15.
    private static final float BEACON_BEAM_EMISSION = 1.0f;
    // Layers vanilla draws unlit over a mob: enderman, spider and copper golem eyes, a warden's heart.
    static final float UNLIT_LAYER_EMISSION = 1.0f;
    private static final float ENERGY_SWIRL_EMISSION = 0.5f; // covers a whole creeper, blended in vanilla
    private static final float LIGHTNING_EMISSION = 2.0f;
    // The flames of a burning entity are the block atlas's animated fire, its two sprites by turns.
    private static final Identifier[] FIRE_SPRITES = {
            Identifier.withDefaultNamespace("block/fire_0"), Identifier.withDefaultNamespace("block/fire_1")};
    // Portal sprites that may reach the entity path (block entities, held/displayed blocks).
    private static final Identifier NETHER_PORTAL_SPRITE =
            Identifier.withDefaultNamespace("block/nether_portal");
    private static final Identifier END_PORTAL_SPRITE =
            Identifier.withDefaultNamespace("block/end_portal");
    // TerrainPrim.flags values (mirror world_common.slang / RtTerrainMesher).
    private static final int TERRAIN_PRIM_PORTAL_NETHER = 2;
    private static final int TERRAIN_PRIM_PORTAL_END = 4;
    // Identity pose fallback for submitFlame when the caller hands over an empty PoseStack
    // (read-only; transformPosition never mutates it).
    private static final Matrix4f IDENTITY_POSE = new Matrix4f();

    // The triangles of the model submitted last, layer by layer (from, to): what a glint that vanilla draws as a
    // pass of its own shines on. A new piece of armour starts at a lower order again, even on the same model.
    private final IntArrayList layerTriangles = new IntArrayList();
    private Model<?> layeredModel;
    private int layeredOrder;
    private boolean onlyGlowing; // what a resource pack lets glow is under way

    private RtEntityCapture capture;
    private RtBoatHull boatHull; // of the entity being captured; null for all but boats afloat
    private boolean cracked;     // the block entity being captured shows the cracks of a block being broken
    private boolean profileDynamicEntity;
    private final RtEntityCapture parityCapture = new RtEntityCapture();
    private final RtCuboidEmitter cuboidEmitter = new RtCuboidEmitter();
    // Lazy FRAPI emitter used for contained and moving block models. Its callback reads the synchronous
    // context fields below; the entity collector itself is render-thread confined.
    private QuadEmitter blockQuadEmitter;
    private Matrix4f emittedBlockPose;
    private BlockAndTintGetter emittedBlockView;
    private BlockState emittedBlockState;
    private BlockPos emittedBlockPos;
    private float emittedBlockOffsetX, emittedBlockOffsetY, emittedBlockOffsetZ;
    private final RandomSource emittedBlockRandom = RandomSource.create();
    // Set by order(int) for the very next submitModel call (banner/shield pattern-layer stacking), then
    // consumed. Baked-quad paths (addQuad) don't use ordering and always reset the capture's order to 0.
    private int pendingOrder;
    private final RtTextVertexConsumer textVertexConsumer = new RtTextVertexConsumer();
    private final TextGlyphVisitor textGlyphVisitor = new TextGlyphVisitor();
    private final RtCustomQuadVertexConsumer customQuadVertexConsumer = new RtCustomQuadVertexConsumer();
    private final RtLineVertexConsumer lineVertexConsumer = new RtLineVertexConsumer();
    // Staging for Fabric Renderer API mesh quads (addMeshQuad); reused across quads, single-threaded.
    private final float[] meshX = new float[4], meshY = new float[4], meshZ = new float[4];
    private final float[] meshU = new float[4], meshV = new float[4];
    private final Vector3f meshPos = new Vector3f();
    // The fire sprites for burning entities, cached per resource epoch (cleared by clearCaches).
    private TextureAtlasSprite[] fireSprites;
    private boolean loggedFlameSpriteFailure;
    // Whether vanilla's dispatcher submitted the flame overlay for the entity currently being
    // captured (set by submitFlame, reset per entity in begin). RtEntities uses this to emit the
    // flame itself when the dispatcher's gate didn't fire for the RT capture.
    private boolean flameSubmittedThisEntity;
    private final RtEntityGlow glow = new RtEntityGlow();
    private float customGeometryEmission;
    /** What glows of this entity: index range (from, to) and colour of every part submitted with an outline colour. */
    private final IntArrayList outlined = new IntArrayList();
    /** Bodies that show nothing but their outline (invisible and glowing): no part of the world, so not captured there. */
    private final RtEntityCapture outlineOnly = new RtEntityCapture();
    private int outlineOnlyColor;

    /**
     * Point the collector at the capture buffer for the next {@code dispatcher.submit}, and forget what glowed of the
     * last entity. The end-of-entity {@code begin(null)} detach call must NOT do that — {@link RtEntities} asks for
     * it with {@link #addGlow} after that detach.
     */
    public void begin(RtEntityCapture capture, boolean profileDynamicEntity) {
        this.capture = capture;
        this.profileDynamicEntity = capture != null && profileDynamicEntity;
        if (capture != null) {
            this.outlined.clear();
            if (!outlineOnly.isEmpty()) {
                outlineOnly.reset();
            }
            this.pendingOrder = 0;
            this.flameSubmittedThisEntity = false;
            this.layeredModel = null;
            this.boatHull = null;
            this.cracked = false;
            capture.currentGlint = 0;
            this.discardedSubmissions = 0;
            capture.currentEmission = 0.0f;
        }
        this.glow.clear();
    }

    /** The room inside the boat captured last, or null; cleared by the next {@link #begin}. */
    RtBoatHull boatHull() {
        return boatHull;
    }

    /** Whether what was captured last shows cracks; cleared by the next {@link #begin}. */
    boolean cracked() {
        return cracked;
    }

    /** What the entity about to be captured claims to shine with; cleared by the next {@link #begin}. */
    RtEntityGlow glow() {
        return glow;
    }

    /**
     * How many submissions since {@link #begin} this collector deliberately cannot reproduce — the phases
     * whose geometry is built elsewhere (a live map's drawn contents, a mod's custom submit node, particle
     * groups). The world entity pass ignores them; the ray-traced viewmodel does not, because a hand missing
     * half of what it holds is worse than a hand drawn the vanilla way. See
     * {@link RtViewmodel#capture}.
     */
    private int discardedSubmissions;

    /** Submissions the collector skipped because their drawing has no RT equivalent. */
    public int discardedSubmissions() {
        return discardedSubmissions;
    }

    /** Hand on what of this entity, which stands at {@code x, y, z}, vanilla draws into its outline buffer. */
    void addGlow(RtGlowShapes shapes, RtEntityCapture captured, float x, float y, float z) {
        for (int i = 0; i < outlined.size(); i += 3) {
            shapes.add(captured, outlined.getInt(i), outlined.getInt(i + 1), outlined.getInt(i + 2), x, y, z);
        }
        if (!outlineOnly.isEmpty()) {
            shapes.add(outlineOnly, 0, outlineOnly.idx.size(), outlineOnlyColor, x, y, z);
        }
    }

    /** What was captured since the index {@code from} glows in {@code outlineColor}, 0 for not at all. */
    private void outline(int from, int outlineColor) {
        int to = capture.idx.size();
        if (outlineColor != 0 && to > from) {
            outlined.add(from);
            outlined.add(to);
            outlined.add(outlineColor);
        }
    }

    /** Release model/resource-pack-owned CPU caches after reload or RT shutdown. */
    public void clearCaches() {
        cuboidEmitter.clear();
        blockQuadEmitter = null;
        fireSprites = null;
        loggedFlameSpriteFailure = false;
    }

    /**
     * The block atlas's animated fire sprites (null until the atlas is loaded, or on failure).
     * Uses {@link AtlasIds#BLOCKS} — the same key RtTerrain's working sprite-finder uses — because
     * {@code getAtlasOrThrow(TextureAtlas.LOCATION_BLOCKS)} (the legacy identifier) can throw on
     * 26.x, which silently killed the whole flame overlay: submitFlame bailed out with no geometry
     * and the fallback saw the "already submitted" flag.
     */
    private TextureAtlasSprite[] fireSprites() {
        if (fireSprites == null) {
            try {
                TextureAtlas atlas = Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS);
                fireSprites = new TextureAtlasSprite[]{
                        atlas.getSprite(FIRE_SPRITES[0]), atlas.getSprite(FIRE_SPRITES[1])};
            } catch (Throwable t) {
                fireSprites = null; // atlas not ready yet — retry next submission
                if (!loggedFlameSpriteFailure) {
                    loggedFlameSpriteFailure = true;
                    CausticaMod.LOGGER.warn("RT flame sprite resolution failed (fire overlay disabled)", t);
                }
            }
        }
        return fireSprites;
    }

    @Override
    public <S> void submitModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                int lightCoords, int overlayCoords, int tintedColor, UvMapping uvMapping,
                                int outlineColor) {
        if (capture == null) {
            return;
        }
        int order = pendingOrder;
        pendingOrder = 0;
        if (renderType != null && renderType.isOutline()) {
            // Vanilla draws an invisible but glowing body into the outline buffer alone. So it is captured apart.
            captureOutlineOnly(model, state, poseStack, renderType, lightCoords, overlayCoords, uvMapping,
                    outlineColor);
            return;
        }
        if (isSeparateGlint(renderType)) {
            if (model == layeredModel) {
                int glint = RtEntityTextures.INSTANCE.separateGlintOf(renderType);
                for (int i = 0; glint != 0 && i < layerTriangles.size(); i += 2) {
                    capture.addGlint(layerTriangles.getInt(i), layerTriangles.getInt(i + 1), glint);
                }
            }
            return;
        }
        // A layer drawn unlit (glowing eyes) or a body brighter than its surroundings (a blaze) shines.
        capture.currentEmission = Math.max(unlitLayerGlow(renderType), glow.of(lightCoords));
        capture.currentGlint = RtEntityTextures.INSTANCE.glintOf(renderType);
        capture.currentDissolve = RtEntityTextures.INSTANCE.dissolveMaskOf(renderType);
        int from = capture.idx.size();
        try {
            captureModel(model, state, poseStack, renderType, lightCoords, overlayCoords, tintedColor, uvMapping,
                    order);
            captureGlowingTexture(model, state, poseStack, renderType, lightCoords, overlayCoords, tintedColor,
                    uvMapping, order);
        } finally {
            capture.currentEmission = 0.0f;
            capture.currentGlint = 0;
            capture.currentDissolve = 0;
        }
        // Glowing eyes and the like have no outline of their own.
        outline(from, renderType != null && renderType.outline().isPresent() ? outlineColor : 0);
    }

    /** What a resource pack lets glow on this model: a layer over it, like the eyes of a spider. */
    private <S> void captureGlowingTexture(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                           int lightCoords, int overlayCoords, int tintedColor, UvMapping uvMapping,
                                           int order) {
        if (uvMapping instanceof TextureAtlasSprite) {
            return; // the whole atlas is its texture
        }
        Identifier glowing = GlowingTextures.glowOf(RtEntityTextures.INSTANCE.textureLocation(renderType));
        if (glowing == null) {
            return;
        }
        int layers = layerTriangles.size();
        int below = layeredOrder;
        capture.currentEmission = UNLIT_LAYER_EMISSION;
        capture.currentGlint = 0;
        capture.currentDissolve = 0;
        onlyGlowing = true;
        try {
            captureModel(model, state, poseStack, RenderTypes.eyes(glowing), lightCoords, overlayCoords, tintedColor,
                    uvMapping, order + 1);
        } finally {
            onlyGlowing = false;
        }
        if (model == layeredModel && layers <= layerTriangles.size()) {
            layerTriangles.size(layers);
            layeredOrder = below;
        }
    }

    private <S> void captureOutlineOnly(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                        int lightCoords, int overlayCoords, UvMapping uvMapping, int outlineColor) {
        if (outlineColor == 0) {
            return;
        }
        outlineOnlyColor = outlineColor;
        capture(outlineOnly, () -> captureModel(model, state, poseStack, renderType, lightCoords, overlayCoords, -1,
                uvMapping, 0));
    }

    /** Run {@code draw} with what it captures going {@code into} something else, and leave the capture under way as it was. */
    private void capture(RtEntityCapture into, Runnable draw) {
        RtEntityCapture world = capture;
        Model<?> worldLayers = layeredModel;
        IntArrayList worldTriangles = layerTriangles.clone();
        int worldOrder = layeredOrder;
        capture = into;
        try {
            draw.run();
        } finally {
            capture = world;
            layeredModel = worldLayers;
            layerTriangles.clear();
            layerTriangles.addAll(worldTriangles);
            layeredOrder = worldOrder;
        }
    }

    private void captureOutlineGeometry(PoseStack poseStack, RenderType renderType,
                                        SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
        capture.clearUvRemap();
        capture.currentOrder = 0;
        capture.currentPortalFlags = 0;
        capture.currentPrimFlags = 0;
        capture.currentGlint = 0;
        capture.currentOpacity = 1.0f;
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_ANY_HIT;
        capture.currentTexSlot = RtEntityTextures.INSTANCE.slotFor(renderType);
        capture.currentMaterialId = RtEntityTextures.INSTANCE.materialIdFor(renderType, false);
        customGeometryEmission = 0.0f;
        customQuadVertexConsumer.begin(false);
        customGeometryRenderer.render(poseStack.last(), customQuadVertexConsumer);
        customQuadVertexConsumer.finish();
        capture.requireCompleteQuads("custom outline " + renderType);
        outlineOnlyColor = customQuadVertexConsumer.color;
    }

    private <S> void captureModel(Model<? super S> model, S state, PoseStack poseStack, RenderType renderType,
                                  int lightCoords, int overlayCoords, int tintedColor, UvMapping uvMapping,
                                  int order) {
        // Vanilla gives the base-colour banner pass order 0 even though it is drawn after an uncoloured,
        // exactly coplanar cloth pass. Move every banner-pattern pass out one rank: base colour becomes 1,
        // and the explicitly ordered emblem layers become 2+. Otherwise the BVH can select white cloth.
        capture.currentOrder = order + (isBannerPattern(renderType) ? 1 : 0);
        capture.currentOpacity = 1.0f;
        // Reset the per-submission tags (portal + weather): they are set only by the paths that own them, so an
        // ordinary model after a tagged layer in the same capture cannot inherit them.
        capture.currentPortalFlags = 0;
        capture.currentPrimFlags = overlayFlags(renderType, overlayCoords);
        if (profileDynamicEntity) {
            RtFrameStats.FRAME.count("entityModelSubmissions", 1);
        }
        long materialStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        boolean stochasticAlpha = isTranslucent(renderType);
        capture.currentAlphaBucket = alphaBucket(renderType);
        boolean added = stochasticAlpha && isAdded(renderType);
        if (added) {
            capture.currentPrimFlags |= RtEntityCapture.PRIM_FLAG_ADDED | RtEntityCapture.PRIM_FLAG_LIGHT_PASSES
                    | RtEntityCapture.PRIM_FLAG_FULL_BRIGHT;
        }
        // End-portal block entities draw their night-sky quad through this path; tag it so
        // world.rchit shades it procedurally instead of sampling the flat end_portal texture.
        if (isEndPortal(renderType)) {
            tagPortalSubmission(capture, TERRAIN_PRIM_PORTAL_END);
        }
        // Resolve this submission's texture to a bindless slot; the capture stamps it on every prim.
        // Block-entity models (chests/signs/beds) texture from an atlas SPRITE: use that atlas + remap
        // the ModelPart 0..1 UVs into the sprite's region. Mobs use a full texture (sprite == null).
        // 26.3 passes the sprite's UV mapping instead of the sprite itself; the mapping still IS the
        // atlas sprite for block-entity models (TextureAtlasSprite implements UvMapping).
        TextureAtlasSprite sprite = uvMapping instanceof TextureAtlasSprite tas ? tas : null;
        boolean packedLayer = false;
        try {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
            if (sprite != null) {
                capture.setUvRemap(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
                if (TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
                    // A block entity drawing from the block atlas (rare) → reuse the terrain _s/_n atlases.
                    capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
                    setSpriteMaterial(sprite, stochasticAlpha);
                } else {
                    // Dedicated block-entity atlas: albedo remains atlas-bound, while the immutable
                    // canonical texels were pack-compiled. Appending the first-seen sprite header only
                    // records this atlas's UV rectangle; it never mutates an existing material ID.
                    capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation());
                    capture.currentMaterialId = RtEntityTextures.entityPbr()
                            ? RtMaterialRegistry.INSTANCE.resolveEntitySprite(sprite, stochasticAlpha)
                            : RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
                }
            } else {
                // Mobs use full per-type textures. Their authored _s/_n maps were decoded into canonical
                // pages during resource-pack load, so capture stores only the stable material ID.
                capture.currentTexSlot = RtEntityTextures.INSTANCE.slotFor(renderType);
                capture.currentMaterialId = RtEntityTextures.INSTANCE.materialIdFor(renderType, stochasticAlpha);
                // A full-texture model normally carries the identity mapping, but not always: armour trims
                // are packed into a shared paletted texture (PalettedTextureManager) and arrive with the
                // rectangle of their own slot. Ignoring it stretched the whole trim page over the armour
                // piece. Every UvMapping is a linear map of the 0..1 square, so its corners describe it.
                if (uvMapping != null) {
                    float u0 = uvMapping.getU(0f), v0 = uvMapping.getV(0f);
                    float u1 = uvMapping.getU(1f), v1 = uvMapping.getV(1f);
                    packedLayer = u0 != 0f || v0 != 0f || u1 != 1f || v1 != 1f;
                    if (packedLayer) {
                        capture.setUvRemap(u0, v0, u1, v1);
                    } else {
                        scrollTexture(renderType);
                    }
                } else {
                    scrollTexture(renderType);
                }
            }
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.material", materialStart);
        }
        // Pose the model from its render state (idempotent re-pose; mirrors what the renderer does for
        // its feature layers), then render the posed parts into the capture. renderToBuffer applies the
        // PoseStack to every vertex/normal, so the capture receives world-/camera-relative geometry.
        long setupStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            model.setupAnim(state);
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.setupAnim", setupStart);
        }
        if (profileDynamicEntity && RtFrameStats.enabled()) {
            long metricsStart = RtFrameStats.FRAME.startStage();
            try {
                RtFrameStats.FRAME.count("entityCuboids", countVisibleCuboids(model.root()));
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.metrics", metricsStart);
            }
        }
        int color = tintedColor == 0 ? -1 : tintedColor; // vanilla uses 0 as the no-tint sentinel in some submit paths
        if (added) {
            // How dark the colour is says how little light the layer adds: how seldom a ray stops there.
            int brightest = Math.max(1, Math.max(ARGB.red(color), Math.max(ARGB.green(color), ARGB.blue(color))));
            capture.currentOpacity = brightest / 255.0f;
            color = ARGB.color(ARGB.alpha(color), ARGB.red(color) * 255 / brightest,
                    ARGB.green(color) * 255 / brightest, ARGB.blue(color) * 255 / brightest);
        }
        int vertStart = capture.verts.size();
        int idxStart = capture.idx.size();
        int uvStart = capture.uvList.size();
        int primStart = capture.prim.size();

        // The lid that keeps the water out of a boat in the game's own rendering. It has no colour and would lie on the
        // planks as a black rectangle; the shaders only need to know the room under it.
        if (isWaterMask(renderType)) {
            boatHull = RtBoatHull.under(model.root(), poseStack);
            return;
        }

        RtCuboidEmitter.ModelTemplate directTemplate = CausticaConfig.Rt.Entities.DIRECT_MODEL_CAPTURE.value()
                ? cuboidEmitter.prepare(model) : null;
        // Boat fix: boat models (BoatModel, ChestBoatModel, RaftModel) have interior faces that the cuboid
        // emitter does not capture with correct UVs / normals (interior bottom becomes black). Force fallback
        // path (renderToBuffer) which uses the actual ModelPart vertex data with proper UVs and normals.
        // Also hide water_patch sub-mesh that is the water mask cutout (black rectangle).
        // By type, not by class name: every vanilla class name contains "minecraft", and so "raft", which
        // once sent every entity in the game down the slow path below with a full part-tree search each.
        boolean isBoatModel = model instanceof net.minecraft.client.model.object.boat.AbstractBoatModel;
        java.util.ArrayList<ModelPart> hiddenWaterParts = null;
        java.util.ArrayList<Boolean> hiddenWaterPrevSkip = null;
        if (isBoatModel) {
            directTemplate = null;
            // Collect water_patch parts (name contains "water") and hide them for this capture
            java.util.ArrayList<ModelPart> waterParts = new java.util.ArrayList<>();
            collectWaterPatchParts(model.root(), waterParts);
            if (!waterParts.isEmpty()) {
                hiddenWaterParts = waterParts;
                hiddenWaterPrevSkip = new java.util.ArrayList<>(waterParts.size());
                for (ModelPart wp : waterParts) {
                    hiddenWaterPrevSkip.add(wp.skipDraw);
                    wp.skipDraw = true;
                }
            }
        }
        long directCubeCounts = 0L;
        long drawStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            if (directTemplate != null) {
                directCubeCounts = cuboidEmitter.emit(directTemplate, poseStack, capture, color);
            } else if (ModelPartMods.mayHaveOwnTextures(model.root())) {
                captureOwnTextured(model, poseStack, lightCoords, overlayCoords, color, stochasticAlpha);
            } else {
                model.renderToBuffer(poseStack, capture, lightCoords, overlayCoords, color);
            }
        } finally {
            RtFrameStats.FRAME.endStage(directTemplate != null
                    ? "entity.capture.submit.modelDraw.direct"
                    : "entity.capture.submit.modelDraw.fallback", drawStart);
            RtFrameStats.FRAME.endStage("entity.capture.submit.modelDraw", drawStart);
            // Restore water mask parts that were hidden to avoid black rectangle
            if (hiddenWaterParts != null) {
                for (int i = 0; i < hiddenWaterParts.size(); i++) {
                    hiddenWaterParts.get(i).skipDraw = hiddenWaterPrevSkip.get(i);
                }
            }
        }
        if (model != layeredModel || order < layeredOrder) {
            layeredModel = model;
            layerTriangles.clear();
        }
        layeredOrder = order;
        // A trim's texture coordinates are those of a shared page, not the armour's that the glint follows.
        if (!packedLayer) {
            layerTriangles.add(idxStart / 3);
            layerTriangles.add(capture.idx.size() / 3);
        }
        int addedVertices = (capture.verts.size() - vertStart) / 3;
        int addedQuads = (capture.idx.size() - idxStart) / 6;
        if (profileDynamicEntity) {
            RtFrameStats.FRAME.count("entityModelVertices", addedVertices);
            RtFrameStats.FRAME.count("entityModelQuads", addedQuads);
            RtFrameStats.FRAME.count(directTemplate != null ? "entityDirectSubmissions" : "entityDirectFallbacks", 1);
            if (directTemplate != null) {
                RtFrameStats.FRAME.count("entityDirectVertices", addedVertices);
                RtFrameStats.FRAME.count("entityDirectQuads", addedQuads);
                RtFrameStats.FRAME.count("entitySpecializedCuboids", directCubeCounts >>> 32);
                RtFrameStats.FRAME.count("entityGenericCuboids", directCubeCounts & 0xffffffffL);
            }
        }

        if (CausticaConfig.Rt.Entities.CAPTURE_PARITY.value()) {
            parityCapture.reset(addedVertices);
            capture.copySubmissionStateTo(parityCapture);
            long parityStart = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
            try {
                model.renderToBuffer(poseStack, parityCapture, lightCoords, overlayCoords, color);
                capture.assertSubmissionBitwiseIdentical(vertStart, idxStart, uvStart, primStart,
                        parityCapture, "model " + model.getClass().getName());
                if (profileDynamicEntity) {
                    RtFrameStats.FRAME.count("entityParityChecks", 1);
                }
            } finally {
                RtFrameStats.FRAME.endStage("entity.capture.submit.parity", parityStart);
            }
        }
    }

    /** Capture a model of a resource pack, whose parts may have textures of their own. */
    private void captureOwnTextured(Model<?> model, PoseStack poseStack, int lightCoords, int overlayCoords, int color,
                                    boolean stochasticAlpha) {
        List<ModelPart> ownTextured = new ArrayList<>();
        cuboidEmitter.ownTextured(model.root(), ownTextured);
        // The model draws the others. That also moves its parts, so it comes first.
        for (ModelPart part : ownTextured) {
            part.skipDraw = true;
        }
        try {
            model.renderToBuffer(poseStack, capture, lightCoords, overlayCoords, color);
        } finally {
            for (ModelPart part : ownTextured) {
                part.skipDraw = false;
            }
        }
        if (!ownTextured.isEmpty()) {
            cuboidEmitter.emitOwnTextured(model.root(), poseStack, capture, color, stochasticAlpha, onlyGlowing);
        }
    }

    private static int countVisibleCuboids(ModelPart part) {
        if (!part.visible) {
            return 0;
        }
        ModelPartAccessor access = (ModelPartAccessor) (Object) part;
        int count = part.skipDraw ? 0 : access.caustica$cubes().size();
        for (ModelPart child : access.caustica$children().values()) {
            count += countVisibleCuboids(child);
        }
        return count;
    }

    @Override
    public OrderedSubmitNodeCollector order(int order) {
        // Single un-ordered capture sink reused synchronously (no queuing): the caller always issues the
        // very next submission immediately after requesting an order, so stashing it for that one
        // submitModel call (see there) is enough to recover banner/shield pattern-layer stacking.
        pendingOrder = order;
        return this;
    }

    @Override
    public <S> void submitCrumblingOverlay(Model<? super S> model, S state, PoseStack poseStack,
                                           RenderType renderType, int lightCoords, int overlayCoords,
                                           int tintedColor, ModelFeatureRenderer.CrumblingOverlay crumblingOverlay) {
        // The cracks are not geometry of their own: the shader draws them on the model (RtEntities.crackSlot).
        cracked = true;
    }

    /** Capture a list of baked quads (items / block models), each textured from its sprite's atlas. */
    private void addQuads(Matrix4f pose, List<BakedQuad> quads, int[] tintLayers) {
        int idxStart = capture.idx.size();
        int firstVertex = capture.verts.size() / 3;
        long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            for (BakedQuad q : quads) {
                addQuad(pose, q, tintLayers);
            }
            capture.resolveCoplanar(firstVertex, quads.isEmpty() ? null : quads.getFirst());
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
            countBakedOutput(idxStart);
        }
    }

    private void countBakedOutput(int idxStart) {
        if (!profileDynamicEntity) {
            return;
        }
        int quads = (capture.idx.size() - idxStart) / 6;
        RtFrameStats.FRAME.count("entityBakedQuads", quads);
        RtFrameStats.FRAME.count("entityBakedVertices", (long) quads * 4L);
    }

    /** Capture one baked quad, resolving its atlas (block vs item) to a bindless slot stamped per-prim. */
    private void addQuad(Matrix4f pose, BakedQuad q, int[] tintLayers) {
        TextureAtlasSprite sprite = q.materialInfo().sprite();
        capture.currentTexSlot = sprite != null
                ? RtEntityTextures.INSTANCE.slotForAtlas(sprite.atlasLocation())
                : 0;
        // Baked item quads retain the block model's material layer. Mirror terrain's classification so
        // dropped and held translucent block items (glass, ice, etc.) use the thin-dielectric variant
        // instead of the opaque DEFAULT variant. No BlockState reaches submitItem, so the layer is the
        // authoritative semantic available here; glass-model roughness/IOR are profile-independent.
        boolean transmissive = q.materialInfo().layer() == ChunkSectionLayer.TRANSLUCENT;
        float emission = itemSpriteEmission(sprite);
        capture.currentAlphaBucket = alphaBucket(q.materialInfo().layer(), false, sprite);
        setSpriteMaterial(sprite, transmissive ? RtMaterials.Profile.GLASS : RtMaterials.Profile.DEFAULT,
                transmissive, false, emission > 0.0f);
        capture.currentOpacity = 1.0f;
        capture.currentOrder = 0; // baked models: resolveCoplanar sorts their layers out
        capture.currentPortalFlags = 0; // per-submission; the tag below applies only to this quad
        capture.currentPrimFlags = 0;
        // Held/displayed portal blocks (endermen, block displays in 26.1+) render as baked quads with
        // the portal sprite; tag them for the procedural portal branches.
        tagPortalSubmission(capture, portalFlagsForSprite(sprite));
        // What the model itself lets glow, glows all over; with Continuity, that is what a pack's _e textures show.
        capture.addBakedQuad(pose, q, tintColor(q.materialInfo().tintIndex(), tintLayers),
                Math.max(emission, q.materialInfo().lightEmission() / 15.0f));
    }

    /** Resolve block-atlas geometry through the same immutable material snapshot as terrain. */
    private void setSpriteMaterial(TextureAtlasSprite sprite, boolean stochasticAlpha) {
        setSpriteMaterial(sprite, RtMaterials.Profile.DEFAULT, false, stochasticAlpha);
    }

    private void setSpriteMaterial(TextureAtlasSprite sprite, RtMaterials.Profile profile,
                                   boolean transmissive, boolean stochasticAlpha) {
        setSpriteMaterial(sprite, profile, transmissive, stochasticAlpha, false);
    }

    private void setSpriteMaterial(TextureAtlasSprite sprite, RtMaterials.Profile profile,
                                   boolean transmissive, boolean stochasticAlpha, boolean emitting) {
        if (sprite != null && TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            int materialId = RtMaterialRegistry.INSTANCE.requireSnapshot()
                    .resolve(sprite, profile, transmissive, emitting);
            capture.currentMaterialId = stochasticAlpha
                    ? RtMaterialRegistry.INSTANCE.withStochasticAlpha(materialId) : materialId;
        } else if (sprite != null && RtEntityTextures.entityPbr()) {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.resolveEntitySprite(sprite, stochasticAlpha);
        } else {
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
        }
    }

    /**
     * Prim flags for vanilla's overlay texture (OverlayTexture): the red flash of a hurt or dying mob and
     * the white flash of a swelling creeper. Vanilla's entity shader mixes the overlay into the surface
     * colour before lighting; world.rchit applies the same mix to the albedo, so the flash is lit by the
     * scene like the rest of the mob. Render types whose pipeline defines NO_OVERLAY (armour) ignore it,
     * as vanilla does; NO_OVERLAY coordinates encode no flash at all.
     */
    private static int overlayFlags(RenderType renderType, int overlayCoords) {
        int u = overlayCoords & 0xFFFF;
        int v = overlayCoords >>> 16;
        boolean red = v < 8; // OverlayTexture rows 0-7 are the red flash, rows 8-15 the white ramp
        if (!red && u == 0) {
            return 0;
        }
        if (renderType != null) {
            Object setup = ((RenderTypeAccessor) renderType).caustica$state();
            RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
            if (pipeline.getShaderDefines().flags().contains("NO_OVERLAY")
                    || pipeline.getShaderDefines().values().containsKey("NO_OVERLAY")) {
                return 0;
            }
        }
        return red ? RtEntityCapture.PRIM_FLAG_OVERLAY_RED
                : Math.min(u, 15) << RtEntityCapture.PRIM_OVERLAY_WHITE_SHIFT;
    }

    /** Whether a render type is alpha-blended (translucent) — its pipeline's color target has a blend
     *  function. Cutout/solid have none. Drives stochastic entity transparency in world.rahit. */
    private static boolean isTranslucent(RenderType renderType) {
        return renderType != null && renderType.hasBlending();
    }

    /** Is it added to what is behind, as light is? The charge of a creeper or wither. */
    private static boolean isAdded(RenderType renderType) {
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        for (ColorTargetState target : ((RenderSetupAccessor) setup).caustica$pipeline().getColorTargetStates()) {
            if (target != null && target.blendFunction().isPresent()) {
                return target.blendFunction().get().color().destFactor() == BlendFactor.ONE;
            }
        }
        return false;
    }

    /** The texture of a charge and of a breeze's wind runs over the model. */
    private void scrollTexture(RenderType renderType) {
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        TextureTransform transform = ((RenderSetupAccessor) setup).caustica$textureTransform();
        if (transform instanceof TextureTransform.OffsetTextureTransform) {
            Matrix4f offset = transform.createMatrix();
            capture.setUvRemap(offset.m30(), offset.m31(), offset.m30() + 1.0f, offset.m31() + 1.0f);
        } else {
            capture.clearUvRemap();
        }
    }

    /** Classify one vanilla submission for the entity BLAS geometry split. */
    private static int alphaBucket(RenderType renderType) {
        if (renderType == null) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        if (renderType.hasBlending()) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        // Vanilla's cutout pipelines carry the exact ALPHA_CUTOUT shader define. This is more robust
        // than matching pipeline names and also works for mod-provided RenderPipelines.
        if (pipeline.getShaderDefines().values().containsKey("ALPHA_CUTOUT")
                || pipeline.getShaderDefines().flags().contains("ALPHA_CUTOUT")) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        return RtAccel.ENTITY_BUCKET_OPAQUE;
    }

    /**
     * @param item the texture of an item's quad, or null. Vanilla leaves out what is transparent on every item, also
     *             where the layer says that nothing is: Continuity puts glowing parts on a block with the block's layer.
     */
    private static int alphaBucket(ChunkSectionLayer layer, boolean stochasticAlpha, TextureAtlasSprite item) {
        if (stochasticAlpha || layer != ChunkSectionLayer.SOLID) {
            return RtAccel.ENTITY_BUCKET_ANY_HIT;
        }
        return item == null || item.contents().transparency().isOpaque()
                ? RtAccel.ENTITY_BUCKET_OPAQUE : RtAccel.ENTITY_BUCKET_ANY_HIT;
    }

    /** Read the draw topology so custom triangle effects are never mis-grouped as RT quads. */
    private static PrimitiveTopology primitiveTopology(RenderType renderType) {
        if (renderType == null) {
            return null;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        return ((RenderSetupAccessor) setup).caustica$pipeline().getPrimitiveTopology();
    }

    private static boolean isBannerPattern(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        return "minecraft:pipeline/banner_pattern".equals(pipeline.getLocation().toString());
    }

    /**
     * A pass that draws the enchantment glint and nothing else, over what is there already (pipeline/glint). The
     * other pipelines with a glint draw it together with the surface itself.
     */
    private static boolean isSeparateGlint(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        return pipeline.getLocation().toString().contains("glint")
                && !RtEntityTextures.INSTANCE.hasGlintSampler(renderType);
    }

    /**
     * Vanilla's end-portal render type (EndPortalRenderer, and the portal quad of the end gateway)
     * draws the starfield with a special shader over the flat purple end_portal texture. In the RT
     * path that quad is plain captured geometry, so it must be tagged for world.rchit's procedural
     * night-sky branch instead. Detected by pipeline location, mirroring {@link #isBannerPattern}.
     */
    private static boolean isEndPortal(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        try {
            Object setup = ((RenderTypeAccessor) renderType).caustica$state();
            RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
            // The end gateway's cube uses the same starfield shader under its own pipeline name.
            String location = pipeline.getLocation().toString();
            return location.contains("end_portal") || location.contains("end_gateway");
        } catch (Throwable t) {
            return false;
        }
    }

    /** Portal flags for an atlas sprite (held/displayed portal blocks), or 0 for ordinary sprites. */
    private static int portalFlagsForSprite(TextureAtlasSprite sprite) {
        if (sprite == null) {
            return 0;
        }
        Identifier name = sprite.contents().name();
        if (NETHER_PORTAL_SPRITE.equals(name)) {
            return TERRAIN_PRIM_PORTAL_NETHER;
        }
        if (END_PORTAL_SPRITE.equals(name)) {
            return TERRAIN_PRIM_PORTAL_END;
        }
        return 0;
    }

    /** Tag a portal submission (render-type or sprite detected) for world.rchit's portal branches. */
    private static void tagPortalSubmission(RtEntityCapture capture, int portalFlags) {
        if (portalFlags == 0) {
            return;
        }
        capture.currentPortalFlags = portalFlags;
        // Portal surfaces are opaque self-lit shader surfaces; never alpha-test or glass them.
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_OPAQUE;
        capture.currentOpacity = 1.0f;
    }

    private static boolean isWaterMask(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        try {
            Object setup = ((RenderTypeAccessor) renderType).caustica$state();
            RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
            String loc = pipeline.getLocation().toString().toLowerCase();
            return loc.contains("water_mask") || loc.contains("watermask") || loc.contains("watermask") || loc.contains("boat_water") || RenderTypes.waterMask().equals(renderType);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void collectWaterPatchParts(ModelPart root, List<ModelPart> out) {
        if (root == null) return;
        ModelPartAccessor access = (ModelPartAccessor) (Object) root;
        var children = access.caustica$children();
        if (children == null) return;
        for (var entry : children.entrySet()) {
            String name = entry.getKey().toLowerCase();
            ModelPart child = entry.getValue();
            if (name.contains("water") || name.contains("mask") || name.contains("patch")) {
                out.add(child);
            }
            // Recurse
            collectWaterPatchParts(child, out);
        }
    }

    /** Resolve a quad's tint colour from its tint index + the submission's tint layers (white if untinted). */
    private static int tintColor(int tintIndex, int[] tintLayers) {
        if (tintIndex < 0 || tintLayers == null || tintIndex >= tintLayers.length) {
            return -1; // white
        }
        return tintLayers[tintIndex] | 0xFF000000; // force opaque; capture uses only the rgb
    }

    /** Re-mesh a contained block-model display through FRAPI so model wrappers remain effective.
     *  For block-entity blocks (chest, trapped chest, ender chest, shulker, etc.) that have no baked
     *  model, capture the actual BlockEntity model via BlockEntityRenderDispatcher so the minecart
     *  with chest geometry is correctly sent to Vulkan.
     */
    public void captureBlockState(BlockState blockState, Matrix4fc transform, PoseStack poseStack) {
        if (capture == null || blockState.isAir()) {
            return;
        }

        // First try to capture as a real BlockEntity (chest in minecart) via dispatcher
        if (blockState.hasBlockEntity()) {
            try {
                var mc = Minecraft.getInstance();
                var level = mc.level;
                var dispatcher = mc.getBlockEntityRenderDispatcher();
                var camState = RtEntities.INSTANCE.getCameraStateForCollector();
                // Only attempt if we have a camera state (i.e. we are inside beginFrame)
                if (camState != null && dispatcher != null) {
                    net.minecraft.world.level.block.entity.BlockEntity be = null;
                    // A contained chest is synthetic: it is not a world BE and used to be created at the
                    // origin. BlockEntityRenderDispatcher#tryExtractRenderState applies its normal
                    // 64-block cull to that position, so a ChestMinecartEntity outside that small area
                    // never reached ChestRenderer and fell through to the beige proxy box. Keep the
                    // synthetic BE near the camera solely for extraction/culling; its actual placement
                    // still comes exclusively from the minecart's active pose below.
                    boolean chestRendererOwnsTransform = blockState.getBlock()
                            instanceof net.minecraft.world.level.block.ChestBlock;
                    BlockPos syntheticPos = chestRendererOwnsTransform
                            ? BlockPos.containing(camState.pos) : BlockPos.ZERO;
                    // Chest cases: normal, trapped, ender
                    if (blockState.is(net.minecraft.world.level.block.Blocks.CHEST)) {
                        be = new net.minecraft.world.level.block.entity.ChestBlockEntity(syntheticPos, blockState);
                        be.setLevel(level);
                    } else if (blockState.is(net.minecraft.world.level.block.Blocks.TRAPPED_CHEST)) {
                        be = new net.minecraft.world.level.block.entity.TrappedChestBlockEntity(syntheticPos, blockState);
                        be.setLevel(level);
                    } else if (blockState.is(net.minecraft.world.level.block.Blocks.ENDER_CHEST)) {
                        be = new net.minecraft.world.level.block.entity.EnderChestBlockEntity(BlockPos.ZERO, blockState);
                        be.setLevel(level);
                    } else if (chestRendererOwnsTransform) {
                        be = new net.minecraft.world.level.block.entity.ChestBlockEntity(syntheticPos, blockState);
                        be.setLevel(level);
                    } else {
                        // Generic: try to create via Block's EntityBlock path if possible
                        // For blocks like barrel, hopper, etc., create minimal BE via type
                        // Use BlockEntityType to create - best effort, skip if fails
                        // This fallback prevents invisible chest and also handles other BE minecart displays
                        try {
                            String bName = blockState.getBlock().toString().toLowerCase();
                            if (bName.contains("chest")) {
                                be = new net.minecraft.world.level.block.entity.ChestBlockEntity(BlockPos.ZERO, blockState);
                                be.setLevel(level);
                            }
                        } catch (Throwable ignored) {}
                    }

                    if (be != null) {
                        dispatcher.prepare(camState.pos);
                        float partial = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);
                        var berState = dispatcher.tryExtractRenderState(be, partial, null, false);
                        if (berState != null) {
                            int idxBeforeBE = capture.idx.size();
                            poseStack.pushPose();
                            // The intercepted display state already carries ChestRenderer's facing
                            // transform. ChestRenderer.submit applies that exact transform from the
                            // synthetic chest state, so applying it here as well would rotate the model
                            // twice. Other block-entity paths retain their display transform unchanged.
                            if (transform != null && !chestRendererOwnsTransform) {
                                poseStack.mulPose(transform);
                            }
                            try {
                                dispatcher.submit(berState, poseStack, this, camState);
                            } finally {
                                poseStack.popPose();
                            }
                            // If we got new geometry from the BE, we're done (chest now visible)
                            if (capture.idx.size() > idxBeforeBE) {
                                return;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                // Fall through to block model path
                // System.out.println(\"RT chest BE capture failed: \" + t);
            }
        }

        BlockStateModel model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(blockState);
        int idxBeforeModel = capture.idx.size();
        if (model != null) {
            poseStack.pushPose();
            if (transform != null) {
                poseStack.mulPose(transform);
            }
            try {
                // Display models are isolated from the world and do not apply random block offsets, matching
                // Fabric's BlockStateModelWrapper path.
                emitBlockModel(poseStack.last().pose(), model, BlockAndTintGetter.EMPTY, BlockPos.ZERO,
                        blockState, 42L, false);
            } finally {
                poseStack.popPose();
            }
            if (capture.idx.size() > idxBeforeModel) {
                return; // block model gave geometry (stone, etc.)
            }
        }

        // Final safe fallback: for any remaining BE block without model and without successful BE capture
        // (should not happen for chest if BE path worked), emit a solid-color box using white slot to
        // guarantee visibility without corrupted atlas UVs.
        if (blockState.hasBlockEntity()) {
            // Recompute final pose (stack may have been popped, so use identity + transform)
            Matrix4f fallbackPose = new Matrix4f();
            if (transform != null) {
                fallbackPose.set(transform);
            }
            emitChestFallbackSafe(fallbackPose, blockState);
        }
    }

    private void emitChestFallbackSafe(Matrix4f pose, BlockState state) {
        // Use white slot (untextured) and solid tint to avoid Vulkan atlas corruption
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_OPAQUE;
        capture.currentOpacity = 1.0f;
        capture.currentOrder = 0;
        capture.currentPortalFlags = 0;
        capture.currentPrimFlags = 0;
        capture.clearUvRemap();
        capture.currentTexSlot = RtEntityTextures.INSTANCE.whiteSlot();
        capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(false);

        boolean isChest = state.getBlock().toString().toLowerCase().contains("chest");
        int chestTint = 0xFF8B5A2B;
        int tint = isChest ? chestTint : -1;

        float min = 0.0625f, max = 0.9375f, minY = 0.0f, maxY = 0.875f;
        if (state.toString().toLowerCase().contains("hopper")) {
            min = 0.0f; max = 1.0f; minY = 0.0f; maxY = 0.625f;
        }

        float[][] corners = {
                {min, minY, min}, {max, minY, min}, {max, minY, max}, {min, minY, max},
                {min, maxY, min}, {max, maxY, min}, {max, maxY, max}, {min, maxY, max},
        };
        int[][] faces = {{0,1,2,3},{4,7,6,5},{0,4,5,1},{2,6,7,3},{0,3,7,4},{1,5,6,2}};
        float[] nx = {0,0,0,0,-1,1}, ny = {-1,1,0,0,0,0}, nz = {0,0,-1,1,0,0};

        for (int f = 0; f < faces.length; f++) {
            int[] face = faces[f];
            for (int i = 0; i < 4; i++) {
                float[] c = corners[face[i]];
                meshPos.set(c[0], c[1], c[2]);
                pose.transformPosition(meshPos);
                meshX[i] = meshPos.x; meshY[i] = meshPos.y; meshZ[i] = meshPos.z;
                meshU[i] = 0f; meshV[i] = 0f; // zero UV to sample white slot uniformly
            }
            capture.addDirectQuad(meshX, meshY, meshZ, ZERO_UV, ZERO_UV, nx[f], ny[f], nz[f], tint);
        }
    }

    @Override
    public void submitShadow(PoseStack poseStack, float radius, List<EntityRenderState.ShadowPiece> pieces) {
    }

    @Override
    public void submitNameTag(PoseStack poseStack, Vec3 nameTagAttachment, int offset, Component name,
                              boolean seeThrough, int lightCoords, CameraRenderState camera) {
    }


    // Sign text (AbstractSignRenderer) and any other in-world text (maps, …) land here. Mirrors
    // TextFeatureRenderer.buildGroup's own flush path exactly (same Font.prepareText/prepare8xTextOutline
    // + GlyphVisitor calls) but visits glyphs straight into the capture instead of a real vertex buffer,
    // so sign text gets real ray-traced geometry instead of being dropped.
    @Override
    public void submitText(PoseStack poseStack, float x, float y, FormattedCharSequence string, boolean dropShadow,
                           Font.DisplayMode displayMode, int lightCoords, int color, int backgroundColor, int outlineColor) {
        if (capture == null) {
            return;
        }
        Matrix4f pose = poseStack.last().pose();
        Font font = Minecraft.getInstance().font;
        textGlyphVisitor.pose = pose;
        textGlyphVisitor.lightCoords = lightCoords;
        if (outlineColor == 0) {
            textGlyphVisitor.displayMode = displayMode;
            font.prepareText(string, x, y, color, dropShadow, false, backgroundColor).visit(textGlyphVisitor);
        } else {
            // Same two-pass outline technique as vanilla: eight copies around the text, then the text. Both lie in
            // one plane. Vanilla's polygon offset puts the text in front; here it has to stand there, or the
            // outline covers it.
            Font.PreparedText outline = font.prepare8xTextOutline(string, x, y, outlineColor);
            Font.PreparedText text = font.prepareText(string, x, y, color, false, false, 0);
            textGlyphVisitor.displayMode = Font.DisplayMode.NORMAL;
            outline.visit(textGlyphVisitor);
            textGlyphVisitor.displayMode = Font.DisplayMode.POLYGON_OFFSET;
            textGlyphVisitor.order = 1;
            try {
                text.visit(textGlyphVisitor);
            } finally {
                textGlyphVisitor.order = 0;
            }
        }
    }

    @Override
    public void submitTextBackground(PoseStack poseStack, float x0, float y0, float x1, float y1, int color,
                                     Font.DisplayMode displayMode, int lightCoords) {
        if (capture == null) {
            return;
        }
        // The plate behind a text display. It is a glyph like the others, a little behind the text.
        textGlyphVisitor.pose = poseStack.last().pose();
        textGlyphVisitor.lightCoords = lightCoords;
        textGlyphVisitor.displayMode = displayMode;
        textGlyphVisitor.acceptRenderable(Minecraft.getInstance().font.prepareBackground(x0, y0, x1, y1, color));
    }

    /** Resolves each glyph's render type to a bindless slot and renders it into {@link #textVertexConsumer}. */
    private final class TextGlyphVisitor implements Font.GlyphVisitor {
        Matrix4f pose;
        int lightCoords;
        Font.DisplayMode displayMode;
        /** How many layers the text stands in front of its own plane, see {@link RtEntityCapture#currentOrder}. */
        int order;

        @Override
        public void acceptRenderable(TextRenderable renderable) {
            RenderType renderType = renderable.renderType(displayMode);
            boolean stochasticAlpha = isTranslucent(renderType);
            capture.currentAlphaBucket = alphaBucket(renderType);
            // Resolve the glyph's atlas page from the renderable's LIVE texture view, not from the
            // RenderType. Font pages are destroyed and re-created when the font is re-selected (toggling
            // Force Unicode Font) while the RenderType identity is memoized per texture name and survives,
            // so the RenderType-keyed cache would pin a handle to the destroyed image and every glyph
            // would sample garbage. See RtEntityTextures.slotForTextureView.
            capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForTextureView(renderable.textureView());
            capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(stochasticAlpha);
            capture.currentOpacity = 1.0f;
            capture.currentOrder = order;
            capture.currentPortalFlags = 0;
            // Glow ink is drawn at full light, plain ink at the light of its place.
            capture.currentPrimFlags = lightCoords == LightCoordsUtil.FULL_BRIGHT ? RtEntityCapture.PRIM_FLAG_FULL_BRIGHT : 0;
            capture.clearUvRemap(); // glyph U/V are already atlas-space
            renderable.render(pose, textVertexConsumer, lightCoords, false);
        }
    }

    /**
     * Adapts the builder-style {@link VertexConsumer} calls glyph rendering makes ({@code
     * addVertex(pose,x,y,z).setColor(c).setUv(u,v).setLight(light)}) into {@link RtEntityCapture}'s bulk
     * {@code addVertex}. {@code setUv2} (light, via the default {@code setLight}) is always the last call
     * per vertex in {@code BakedSheetGlyph}, so committing there is safe — no vertex is ever left pending.
     */
    private final class RtTextVertexConsumer implements VertexConsumer {
        private float vx, vy, vz;
        private int vColor = -1;
        private float vu, vv;

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            vx = x;
            vy = y;
            vz = z;
            vColor = -1;
            vu = 0f;
            vv = 0f;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            vColor = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            vColor = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            vu = u;
            vv = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this; // overlay unused by the capture
        }

        @Override
        public VertexConsumer setUv2(int lightU, int lightV) {
            // Inverts VertexConsumer#setLight's default packing; light itself is unused by the capture
            // (entities are fully path-traced), so any value round-trips fine.
            int light = (lightU & 0xFFFF) | (lightV << 16);
            capture.addVertex(vx, vy, vz, vColor, vu, vv, 0, light, 0f, 0f, 0f);
            return this;
        }

        @Override
        public VertexConsumer setUv3(float u, float v) {
            return this; // entity text has no third UV layer
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this; // planar glyph quad → emitQuad's geometric fallback is exact
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }

    /**
     * The flames of a burning entity, with the size and the layers vanilla gives them. Vanilla turns them to the
     * camera. Rays come from everywhere, so here they face all four ways, as far from the middle as in vanilla:
     * what sticks out of the body further than that shows in front of them. There is no lid, which would show the
     * sprite lying flat. They shine by themselves and let other light through.
     */
    @Override
    public void submitFlame(PoseStack poseStack, EntityRenderState renderState, Quaternionf rotation) {
        if (capture == null) {
            return;
        }
        flameSubmittedThisEntity = true; // vanilla's dispatcher asked for the flame this entity
        // Never inherit a portal or weather tag from an earlier submission in the same capture
        // (e.g. an enderman holding a portal block that is also on fire).
        capture.currentPortalFlags = 0;
        capture.currentPrimFlags = RtEntityCapture.PRIM_FLAG_LIGHT_PASSES;
        TextureAtlasSprite[] fire = fireSprites();
        float width = renderState.boundingBoxWidth * FLAME_WIDTH;
        if (fire == null || !(width > 0.0f)) {
            return;
        }
        // The block atlas is pre-seeded as bindless slot 0 (RtEntityTextures.atlasSlotCache), and the
        // fire sprites live in it — no atlas-key lookup needed for the flame's sampler.
        capture.currentTexSlot = 0;
        capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(false);
        // The fire sprite's transparent gaps must not block the ray: alpha-test like any cutout layer.
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_ANY_HIT;
        capture.currentOpacity = 1.0f;
        capture.currentOrder = 0;
        // The dispatcher normally passes the entity's pushed pose; some callers pass an empty stack
        // (our own fallback guarantees identity). An empty stack has no "last" pose — fall back to
        // identity so the flame lands in the same entity-local space as the body capture.
        Matrix4f pose = poseStack.isEmpty() ? IDENTITY_POSE : poseStack.last().pose();
        float half = 0.5f * width;
        float distance = (FLAME_DISTANCE - 0.02f * (int) (renderState.boundingBoxHeight / width)) * width;
        float covered = 0.0f;
        for (int layer = 0; covered < renderState.boundingBoxHeight && layer < FLAME_MAX_LAYERS; layer++) {
            TextureAtlasSprite sprite = fire[layer & 1];
            capture.setUvRemap(sprite.getU0(), sprite.getV0(), sprite.getU1(), sprite.getV1());
            boolean mirrored = (layer & 2) != 0;
            for (int side = 0; side < 4; side++) {
                emitFlame(pose, FLAME_SIDE_X[side], FLAME_SIDE_Z[side], distance, half, covered,
                        covered + FLAME_HEIGHT * width, mirrored);
            }
            covered += FLAME_STEP * width;
            distance -= FLAME_SETBACK * width;
            half *= FLAME_TAPER;
        }
        // The flame's sprite-rect remap is only for its own quads; leave the capture clean so a
        // later submission (held item / armour layer) cannot sample through the fire sprite region.
        capture.clearUvRemap();
    }

    /** One layer of flames that faces one way ({@code sideX, sideZ}). */
    private void emitFlame(Matrix4f pose, int sideX, int sideZ, float distance, float half, float bottom, float top,
                           boolean mirrored) {
        for (int i = 0; i < 4; i++) {
            float across = half * FLAME_ACROSS[i];
            pose.transformPosition(distance * sideX - across * sideZ, FLAME_V[i] > 0.5f ? bottom : top,
                    distance * sideZ + across * sideX, meshPos);
            meshX[i] = meshPos.x;
            meshY[i] = meshPos.y;
            meshZ[i] = meshPos.z;
            meshU[i] = across > 0.0f == mirrored ? 0f : 1f;
            meshV[i] = FLAME_V[i];
        }
        capture.addDirectQuad(meshX, meshY, meshZ, meshU, meshV, sideX, 0f, sideZ, -1, FLAME_EMISSION);
    }

    /** Whether vanilla's dispatcher submitted the flame overlay during this entity's capture (set in
     *  {@link #submitFlame}, cleared per entity by {@link #begin}). Lets {@code RtEntities} emit the
     *  flame itself when the dispatcher's gate didn't fire for the RT capture. */
    public boolean flameSubmittedThisEntity() {
        return flameSubmittedThisEntity;
    }

    // Leashes/leads: replicate LeashFeatureRenderer's geometry — a 24-segment curve with two crossed
    // diagonal ribbons across the 0.05-wide cross-section (the crossing keeps the leash visible from
    // every view direction), checkered per segment by darkening alternate ranks. Vanilla draws it as an
    // untextured triangle strip (POSITION_COLOR_LIGHTMAP); here each strip step becomes one RT quad on
    // the white bindless slot with the leash colour as per-prim tint. Light coords are path-traced away.
    @Override
    public void submitLeash(PoseStack poseStack, EntityRenderState.LeashState leashState) {
        if (capture == null) {
            return;
        }
        capture.clearUvRemap();
        capture.currentOrder = 0;
        capture.currentTexSlot = RtEntityTextures.INSTANCE.whiteSlot();
        capture.currentMaterialId = RtMaterialRegistry.INSTANCE.entityFallbackId(false);
        capture.currentAlphaBucket = RtAccel.ENTITY_BUCKET_OPAQUE;
        capture.currentOpacity = 1.0f;
        capture.currentPortalFlags = 0;
        capture.currentPrimFlags = 0;
        Matrix4f pose = poseStack.last().pose();
        // Same derivation as LeashFeatureRenderer.prepare: the ribbon's horizontal half-extent is the
        // curve's ground-plane perpendicular, and the attachment offset shifts the whole curve in the
        // pose's local space (translate-then-transform == transform(v + offset)).
        float dx = (float) (leashState.end.x - leashState.start.x);
        float dy = (float) (leashState.end.y - leashState.start.y);
        float dz = (float) (leashState.end.z - leashState.start.z);
        float offsetFactor = Mth.invSqrt(dx * dx + dz * dz) * LEASH_WIDTH / 2.0f;
        float dxOff = dz * offsetFactor;
        float dzOff = dx * offsetFactor;
        if (!Float.isFinite(dxOff) || !Float.isFinite(dzOff)) {
            // Perfectly vertical leash: the ground-plane perpendicular degenerates (vanilla emits NaN
            // vertices and draws nothing). Pick an arbitrary horizontal extent instead — NaN positions
            // must never reach the capture, where they'd poison the motion/hash passes.
            dxOff = LEASH_WIDTH / 2.0f;
            dzOff = 0f;
        }
        emitLeashRibbon(pose, leashState, dx, dy, dz, dxOff, dzOff, LEASH_WIDTH, false);
        emitLeashRibbon(pose, leashState, dx, dy, dz, dxOff, dzOff, 0f, true);
    }

    /** One diagonal leash ribbon: 25 vertex pairs along the curve, quadified pairwise. */
    private void emitLeashRibbon(Matrix4f pose, EntityRenderState.LeashState state,
                                 float dx, float dy, float dz, float dxOff, float dzOff,
                                 float fudge, boolean altParity) {
        float ox = (float) state.offset.x;
        float oy = (float) state.offset.y;
        float oz = (float) state.offset.z;
        float prevAx = 0f, prevAy = 0f, prevAz = 0f, prevBx = 0f, prevBy = 0f, prevBz = 0f;
        int prevColor = 0;
        for (int k = 0; k <= LEASH_STEPS; k++) {
            float progress = (float) k / LEASH_STEPS;
            float x = dx * progress;
            float y;
            if (state.slack) {
                y = dy > 0.0f ? dy * progress * progress : dy - dy * (1.0f - progress) * (1.0f - progress);
            } else {
                y = dy * progress;
            }
            float z = dz * progress;
            // Vanilla's per-pair checker: the two crossed ribbons darken opposite ranks (backwards pass).
            float m = k % 2 == (altParity ? 1 : 0) ? 0.7f : 1.0f;
            int color = 0xFF000000
                    | ((int) (0.5f * m * 255.0f) << 16)
                    | ((int) (0.4f * m * 255.0f) << 8)
                    | (int) (0.3f * m * 255.0f);
            pose.transformPosition(ox + x - dxOff, oy + y + fudge, oz + z + dzOff, meshPos);
            float ax = meshPos.x, ay = meshPos.y, az = meshPos.z;
            pose.transformPosition(ox + x + dxOff, oy + y + LEASH_WIDTH - fudge, oz + z - dzOff, meshPos);
            float bx = meshPos.x, by = meshPos.y, bz = meshPos.z;
            if (k > 0) {
                meshX[0] = prevAx; meshY[0] = prevAy; meshZ[0] = prevAz;
                meshX[1] = prevBx; meshY[1] = prevBy; meshZ[1] = prevBz;
                meshX[2] = bx; meshY[2] = by; meshZ[2] = bz;
                meshX[3] = ax; meshY[3] = ay; meshZ[3] = az;
                capture.addDirectQuad(meshX, meshY, meshZ, ZERO_UV, ZERO_UV, 0f, 0f, 0f, prevColor);
            }
            prevAx = ax; prevAy = ay; prevAz = az;
            prevBx = bx; prevBy = by; prevBz = bz;
            prevColor = color;
        }
    }

    // Falling blocks and moving piston blocks render here. Emit through FRAPI so connected textures,
    // emissive overlays, and custom model geometry survive outside the ordinary chunk renderer.
    @Override
    public void submitMovingBlock(PoseStack poseStack, MovingBlockRenderState state, int outlineColor) {
        if (capture == null) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        BlockState bs = state.blockState;
        BlockStateModel model = mc.getModelManager().getBlockStateModelSet().get(bs);
        if (model == null) {
            return;
        }
        // No local catch: failures propagate through the entity-capture handler like other entities.
        int from = capture.idx.size();
        emitBlockModel(poseStack.last().pose(), model, state, state.blockPos, bs,
                bs.getSeed(state.randomSeedPos), true);
        outline(from, outlineColor);
    }

    /** Synchronously emit one block model into the active entity capture through Fabric Renderer API. */
    private void emitBlockModel(Matrix4f pose, BlockStateModel model, BlockAndTintGetter view, BlockPos pos,
                                BlockState state, long seed, boolean applyBlockOffset) {
        if (blockQuadEmitter == null) {
            blockQuadEmitter = Renderer.get().quadEmitter(this::addEmittedBlockQuad);
        }
        Vec3 offset = applyBlockOffset ? state.getOffset(pos) : Vec3.ZERO;
        emittedBlockPose = pose;
        emittedBlockView = view;
        emittedBlockState = state;
        emittedBlockPos = pos;
        emittedBlockOffsetX = (float) offset.x;
        emittedBlockOffsetY = (float) offset.y;
        emittedBlockOffsetZ = (float) offset.z;
        int idxStart = capture.idx.size();
        int firstVertex = capture.verts.size() / 3;
        long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            capture.clearUvRemap();
            emittedBlockRandom.setSeed(seed);
            model.emitQuads(blockQuadEmitter, view, pos, state, emittedBlockRandom, NEVER_CULL);
            capture.resolveCoplanar(firstVertex, model);
        } finally {
            emittedBlockPose = null;
            emittedBlockView = null;
            emittedBlockState = null;
            emittedBlockPos = null;
            RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
            countBakedOutput(idxStart);
        }
    }

    /** Resolve a dynamic block quad with its state-dependent profile, overrides, and emission variant. */
    private void setBlockSpriteMaterial(TextureAtlasSprite sprite, BlockState state,
                                        boolean transmissive, boolean stochasticAlpha) {
        if (sprite != null && TextureAtlas.LOCATION_BLOCKS.equals(sprite.atlasLocation())) {
            int materialId = RtMaterialRegistry.INSTANCE.requireSnapshot().resolve(sprite, state, transmissive);
            capture.currentMaterialId = stochasticAlpha
                    ? RtMaterialRegistry.INSTANCE.withStochasticAlpha(materialId) : materialId;
        } else {
            setSpriteMaterial(sprite, RtMaterials.profile(state), transmissive, stochasticAlpha);
        }
    }

    private void addEmittedBlockQuad(MutableQuadView quad) {
        addMeshQuad(emittedBlockPose, quad, null, false, emittedBlockView, emittedBlockPos,
                emittedBlockState, emittedBlockOffsetX, emittedBlockOffsetY, emittedBlockOffsetZ);
    }

    // FallingBlockEntity renders its block model here. Capture every part's quads (direction-independent
    // + all six cullface lists), block-atlas textured (slot 0).
    @Override
    public void submitBlockModel(PoseStack poseStack, RenderType renderType, List<BlockStateModelPart> parts,
                                 int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
        if (capture == null) {
            return;
        }
        Matrix4f pose = poseStack.last().pose();
        int from = capture.idx.size();
        for (BlockStateModelPart part : parts) {
            addQuads(pose, part.getQuads(null), tintLayers);
            for (Direction d : DIRECTIONS) {
                addQuads(pose, part.getQuads(d), tintLayers);
            }
        }
        outline(from, outlineColor);
    }

    /**
     * FRAPI (fabric-renderer-api) reroutes every block-display model — the item-frame frame model
     * included — through a Fabric mesh: {@code BlockStateModelWrapper.update} is overwritten to emit
     * into the render state's {@code MutableMesh}, vanilla {@code modelParts} stays empty, and submit
     * calls this interface-injected overload instead of the vanilla one. Fabric's default forwards
     * only the (empty) parts list and silently drops the mesh, so without this override such models
     * capture zero quads in RT.
     */
    @Override
    public void submitBlockModel(PoseStack poseStack, Function<ChunkSectionLayer, RenderType> renderTypeByLayer,
                                 boolean hasTranslucency, List<BlockStateModelPart> parts, Mesh mesh,
                                 int[] tintLayers, int lightCoords, int overlayCoords, int outlineColor) {
        if (capture == null) {
            return;
        }
        if (!parts.isEmpty()) {
            submitBlockModel(poseStack, renderTypeByLayer.apply(ChunkSectionLayer.SOLID), parts, tintLayers,
                    lightCoords, overlayCoords, outlineColor);
        }
        int from = capture.idx.size();
        addMeshQuads(poseStack, mesh, tintLayers, false);
        outline(from, outlineColor);
    }

    /** Fabric item models can carry a mesh besides (or instead of) vanilla baked quads; the injected
     *  default drops it the same way the block-model overload does. */
    @Override
    public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords,
                           int overlayCoords, int outlineColor, int[] tintLayers, ItemQuads quads,
                           MeshView mesh, ItemStackRenderState.FoilType foilType) {
        if (capture == null) {
            return;
        }
        capture.currentEmission = glow.of(lightCoords);
        capture.currentGlint = glintOf(foilType);
        int from = capture.idx.size();
        try {
            addQuads(poseStack.last().pose(), quads.all(), tintLayers);
            addMeshQuads(poseStack, mesh, tintLayers, true);
        } finally {
            capture.currentEmission = 0.0f;
            capture.currentGlint = 0;
        }
        outline(from, outlineColor);
    }

    /** Capture a Fabric Renderer API mesh; each quad already carries final atlas UVs. */
    private void addMeshQuads(PoseStack poseStack, MeshView mesh, int[] tintLayers, boolean itemMesh) {
        if (mesh == null || mesh.size() == 0) {
            return;
        }
        Matrix4f pose = poseStack.last().pose();
        int idxStart = capture.idx.size();
        int firstVertex = capture.verts.size() / 3;
        long started = profileDynamicEntity ? RtFrameStats.FRAME.startStage() : 0L;
        try {
            capture.clearUvRemap();
            mesh.forEach(quad -> addMeshQuad(pose, quad, tintLayers, itemMesh,
                    null, null, null, 0f, 0f, 0f));
            capture.resolveCoplanar(firstVertex, null);
        } finally {
            RtFrameStats.FRAME.endStage("entity.capture.submit.bakedQuads", started);
            countBakedOutput(idxStart);
        }
    }

    private void addMeshQuad(Matrix4f pose, QuadView quad, int[] tintLayers, boolean itemMesh,
                             BlockAndTintGetter view, BlockPos pos, BlockState state,
                             float offsetX, float offsetY, float offsetZ) {
        TextureAtlasSprite sprite = ((FabricTextureAtlas) Minecraft.getInstance().getAtlasManager()
                .getAtlasOrThrow(quad.atlas().getId())).spriteFinder().find(quad);
        capture.currentTexSlot = RtEntityTextures.INSTANCE.slotForAtlas(quad.atlas().getTextureLocation());
        // Chunk-layer translucency denotes a block-derived dielectric; a blended item render type denotes
        // ordinary stochastic alpha when the quad did not come from such a layer.
        boolean transmissive = quad.chunkLayer() == ChunkSectionLayer.TRANSLUCENT;
        boolean stochasticAlpha = itemMesh && !transmissive && quad.itemRenderType() != null
                && quad.itemRenderType().hasBlending();
        capture.currentAlphaBucket = alphaBucket(quad.chunkLayer(), stochasticAlpha, itemMesh ? sprite : null);
        float emission = state == null && itemMesh ? itemSpriteEmission(sprite) : 0.0f;
        if (state != null) {
            setBlockSpriteMaterial(sprite, state, transmissive, stochasticAlpha);
        } else {
            setSpriteMaterial(sprite, transmissive ? RtMaterials.Profile.GLASS : RtMaterials.Profile.DEFAULT,
                    transmissive, stochasticAlpha, emission > 0.0f);
        }
        capture.currentOpacity = 1.0f;
        capture.currentOrder = 0; // baked models: resolveCoplanar sorts their layers out
        capture.currentPortalFlags = 0; // per-submission; the tag below applies only to this quad
        capture.currentPrimFlags = 0;
        // Held/displayed portal blocks through FRAPI meshes (endermen, block displays): tag them for
        // the procedural portal branches, mirroring addQuad.
        tagPortalSubmission(capture, portalFlagsForSprite(sprite));
        for (int i = 0; i < 4; i++) {
            pose.transformPosition(quad.x(i) + offsetX, quad.y(i) + offsetY, quad.z(i) + offsetZ, meshPos);
            meshX[i] = meshPos.x;
            meshY[i] = meshPos.y;
            meshZ[i] = meshPos.z;
            meshU[i] = quad.u(i);
            meshV[i] = quad.v(i);
        }
        int tint = tintColor(quad.tintIndex(), tintLayers);
        if (quad.tintIndex() >= 0 && tintLayers == null && state != null && view != null && pos != null) {
            BlockTintSource source = Minecraft.getInstance().getBlockColors()
                    .getTintSource(state, quad.tintIndex());
            if (source != null) {
                tint = source.colorInWorld(state, view, pos) | 0xFF000000;
            }
        }
        int color = ARGB.multiply(averageQuadColor(quad), tint);
        if (quad.emissive() || state != null) {
            emission = RtMaterialRegistry.INSTANCE.requireSnapshot()
                    .faceLight(capture.currentMaterialId, sprite, state, quad.emissive());
        }
        int glint = capture.currentGlint;
        if (itemMesh && quad.foilType() != null) {
            capture.currentGlint = glintOf(quad.foilType()); // the quad's own choice comes before the item's
        }
        capture.addDirectQuad(meshX, meshY, meshZ, meshU, meshV, 0f, 0f, 0f, color, emission);
        capture.currentGlint = glint;
    }


    /**
     * Item submissions do not expose the original ItemStack in Minecraft's submit API, so dynamic item
     * emission is inferred from well-known luminous sprite names. Block items that texture from block
     * sprites still resolve through the emitting material variant above; item-atlas sprites use the
     * explicit per-primitive emission value and the shader's fallback dynamic emission strength.
     */
    private static float itemSpriteEmission(TextureAtlasSprite sprite) {
        return sprite == null ? 0.0f
                : ITEM_SPRITE_LEVELS.computeIfAbsent(sprite.contents().name(), RtEntityCollector::itemSpriteLevel) / 15.0f;
    }

    private static final java.util.Map<Identifier, Integer> ITEM_SPRITE_LEVELS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Package-private for the test. */
    static int itemSpriteLevel(Identifier name) {
        String path = name.getPath();
        if (path.contains("torchflower") || path.contains("spawn_egg")) return 0;
        int level = 0;
        if (path.contains("lava")) level = 15;
        else if (path.contains("soul_torch") || path.contains("soul_lantern")) level = 10;
        else if (path.contains("torch")) level = 14;
        else if (path.contains("lantern")) level = 15;
        else if (path.contains("glowstone") || path.contains("sea_lantern")
                || path.contains("shroomlight") || path.contains("froglight")
                || path.contains("jack_o_lantern") || path.contains("redstone_lamp")
                || path.contains("beacon")) level = 15;
        else if (path.contains("end_rod") || path.contains("glow_berries")) level = 14;
        else if (path.contains("sea_pickle")) level = 6;
        else if (path.contains("magma")) level = 3;
        else if (path.contains("blaze_rod")) level = 10;
        if (level > 0) {
            // A sprite named after a block follows that block: a torchflower is no torch, a redstone lamp in the
            // hand is off, and a redstone torch gives 7, not 14.
            Identifier block = name.withPath(path.substring(path.lastIndexOf('/') + 1));
            level = BuiltInRegistries.BLOCK.getOptional(block)
                    .map(found -> found.defaultBlockState().getLightEmission()).orElse(level);
        }
        return level;
    }

    /** Collapse Fabric's per-vertex colour into the flat per-primitive tint stored by the RT layout. */
    private static int averageQuadColor(QuadView quad) {
        int a = 0, r = 0, g = 0, b = 0;
        for (int i = 0; i < 4; i++) {
            int color = quad.color(i);
            a += color >>> 24;
            r += (color >>> 16) & 0xFF;
            g += (color >>> 8) & 0xFF;
            b += color & 0xFF;
        }
        return ((a + 2) / 4 << 24) | ((r + 2) / 4 << 16) | ((g + 2) / 4 << 8) | (b + 2) / 4;
    }

    @Override
    public void submitBreakingBlockModel(PoseStack poseStack, List<BlockStateModelPart> parts, int progress,
                                           boolean isBlockTranslucent) {
    }

    @Override
    public void submitShapeOutline(PoseStack poseStack, VoxelShape shape, RenderType renderType, int color,
                                   float width, boolean afterTerrain) {
    }

    // Held weapons/tools (via the in-hand layer) + dropped items (ItemEntity) render here as baked
    // quads on the block atlas. Capture them block-atlas textured (slot 0).
    @Override
    public void submitItem(PoseStack poseStack, ItemDisplayContext displayContext, int lightCoords, int overlayCoords,
                           int outlineColor, int[] tintLayers, ItemQuads quads, ItemStackRenderState.FoilType foilType) {
        if (capture == null) {
            return;
        }
        capture.currentEmission = glow.of(lightCoords);
        capture.currentGlint = glintOf(foilType);
        int from = capture.idx.size();
        try {
            addQuads(poseStack.last().pose(), quads.all(), tintLayers);
        } finally {
            capture.currentEmission = 0.0f;
            capture.currentGlint = 0;
        }
        outline(from, outlineColor);
    }

    /** Compasses and clocks (SPECIAL) only differ in where on them the pattern starts. */
    private static int glintOf(ItemStackRenderState.FoilType foilType) {
        return foilType == null || foilType == ItemStackRenderState.FoilType.NONE
                ? 0 : RtEntityTextures.INSTANCE.itemGlint();
    }

    @Override
    public void submitCustomGeometry(PoseStack poseStack, RenderType renderType,
                                     SubmitNodeCollector.CustomGeometryRenderer customGeometryRenderer) {
        if (capture == null) {
            return;
        }
        if (renderType != null && renderType.isOutline()) {
            pendingOrder = 0;
            // A glowing dragon fireball: its shape once more, in the colour of the outline and for the outline alone.
            capture(outlineOnly, () -> captureOutlineGeometry(poseStack, renderType, customGeometryRenderer));
            return;
        }
        PrimitiveTopology topology = primitiveTopology(renderType);
        boolean lines = topology == PrimitiveTopology.LINES || topology == PrimitiveTopology.DEBUG_LINES
                || renderType == RenderTypes.lines() || renderType == RenderTypes.linesTranslucent();
        boolean triangles = topology == PrimitiveTopology.TRIANGLES; // the light a dying dragon breaks up in
        if (!lines && !triangles && topology != PrimitiveTopology.QUADS) {
            return;
        }
        boolean beaconBeam = !lines && isBeaconBeam(renderType);
        // Vanilla draws a beam as an opaque core plus a blended shell 0.05 blocks further out at 1/8 alpha.
        // Coverage is stochastic here, so one ray in eight would hit the shell at the beam's full brightness:
        // single bright dots over whatever stands behind it, not a soft halo. Only the core is captured.
        if (beaconBeam && isTranslucent(renderType)) {
            pendingOrder = 0;
            return;
        }

        capture.currentOrder = pendingOrder;
        pendingOrder = 0;
        if (isSeparateGlint(renderType)) {
            return; // nothing says what it is meant to shine on
        }
        capture.clearUvRemap(); // custom callbacks already emit final texture/atlas UV coordinates
        capture.currentPortalFlags = 0; // per-submission; tagPortalSubmission below may set it
        capture.currentPrimFlags = 0;
        boolean stochasticAlpha = isTranslucent(renderType);
        capture.currentOpacity = 1.0f;
        // Lines are untextured: bind the white slot so albedo is exactly the vertex colour (slot 0 is
        // the block atlas, whose (0,0) texel would tint the ribbon arbitrarily).
        capture.currentTexSlot = lines ? RtEntityTextures.INSTANCE.whiteSlot()
                : RtEntityTextures.INSTANCE.slotFor(renderType);
        capture.currentMaterialId = lines
                ? RtMaterialRegistry.INSTANCE.entityFallbackId(false)
                : RtEntityTextures.INSTANCE.materialIdFor(renderType, stochasticAlpha);
        // A beam is opaque in vanilla. Here its triangles are asked, because light has to get through.
        capture.currentAlphaBucket = lines ? RtAccel.ENTITY_BUCKET_OPAQUE
                : beaconBeam ? RtAccel.ENTITY_BUCKET_ANY_HIT : alphaBucket(renderType);
        // End-portal block entities may submit their night-sky quad as custom geometry
        // (EndPortalRenderer renders a single textured quad); tag it for the procedural night-sky
        // branch.
        if (!lines && isEndPortal(renderType)) {
            tagPortalSubmission(capture, TERRAIN_PRIM_PORTAL_END);
        }
        // Beacon and end gateway beams are full-bright in vanilla; without self-emission the beam would
        // only show where something else lights it.
        // A lightning bolt is drawn unlit and without a texture, and so are a dying dragon's rays; the guardian's beam asks for full light per
        // vertex (see RtCustomQuadVertexConsumer).
        boolean lightning = !lines && isLightning(renderType);
        if (lightning) {
            capture.currentTexSlot = RtEntityTextures.INSTANCE.whiteSlot();
        }
        customGeometryEmission = beaconBeam ? BEACON_BEAM_EMISSION
                : lightning ? LIGHTNING_EMISSION : lines ? 0.0f : unlitLayerGlow(renderType);
        capture.currentEmission = customGeometryEmission;
        capture.currentGlint = lines ? 0 : RtEntityTextures.INSTANCE.glintOf(renderType);

        try {
            if (lines) {
                lineVertexConsumer.begin();
                customGeometryRenderer.render(poseStack.last(), lineVertexConsumer);
                lineVertexConsumer.finish();
            } else {
                customQuadVertexConsumer.begin(triangles);
                customGeometryRenderer.render(poseStack.last(), customQuadVertexConsumer);
                customQuadVertexConsumer.finish();
                capture.requireCompleteQuads("custom geometry " + renderType);
            }
        } finally {
            capture.currentEmission = 0.0f;
            capture.currentGlint = 0;
        }
    }

    /** Emission of a layer whose pipeline ignores the lightmap: eyes, a warden's spots, the charged swirl. */
    private static float unlitLayerGlow(RenderType renderType) {
        if (renderType == null) {
            return 0.0f;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        if (!pipeline.getShaderDefines().flags().contains("EMISSIVE")) {
            return 0.0f;
        }
        return pipeline == RenderPipelines.ENERGY_SWIRL ? ENERGY_SWIRL_EMISSION : UNLIT_LAYER_EMISSION;
    }

    private static boolean isLightning(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        Object setup = ((RenderTypeAccessor) renderType).caustica$state();
        RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
        return pipeline == RenderPipelines.LIGHTNING || pipeline == RenderPipelines.DRAGON_RAYS;
    }

    private static boolean isBeaconBeam(RenderType renderType) {
        if (renderType == null) {
            return false;
        }
        try {
            Object setup = ((RenderTypeAccessor) renderType).caustica$state();
            RenderPipeline pipeline = ((RenderSetupAccessor) setup).caustica$pipeline();
            return pipeline.getLocation().toString().contains("beacon_beam");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Converts builder-style custom quad vertices into the bulk vertex form consumed by
     * {@link RtEntityCapture}. A new vertex commits the previous one because vanilla does not expose an
     * explicit endVertex call; {@link #finish()} commits the final vertex after the callback returns.
     */
    private final class RtCustomQuadVertexConsumer implements VertexConsumer {
        private float x, y, z, u, v, nx, ny, nz;
        private int color;
        private int light;
        private boolean pending;
        private boolean triangles;
        private int corner;
        private float firstX, firstY, firstZ, firstU, firstV;
        private int firstColor;

        void begin(boolean triangles) {
            pending = false;
            this.triangles = triangles;
            corner = 0;
        }

        void finish() {
            commit();
        }

        private void commit() {
            if (!pending) {
                return;
            }
            capture.currentEmission = Math.max(customGeometryEmission, glow.of(light));
            // Beams, lightning and fireballs are nothing but light.
            capture.currentPrimFlags = capture.currentEmission > 0.0f
                    ? RtEntityCapture.PRIM_FLAG_LIGHT_PASSES : 0;
            capture.addVertex(x, y, z, color, u, v, 0, 0, nx, ny, nz);
            pending = false;
            if (!triangles) {
                return;
            }
            // A triangle is a quad that ends where it began.
            if (corner == 0) {
                firstX = x;
                firstY = y;
                firstZ = z;
                firstU = u;
                firstV = v;
                firstColor = color;
            }
            if (++corner == 3) {
                capture.addVertex(firstX, firstY, firstZ, firstColor, firstU, firstV, 0, 0, nx, ny, nz);
                corner = 0;
            }
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            this.x = x;
            this.y = y;
            this.z = z;
            this.u = 0f;
            this.v = 0f;
            this.nx = 0f;
            this.ny = 0f;
            this.nz = 0f;
            this.color = -1;
            this.light = 0;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            color = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override
        public VertexConsumer setColor(int color) {
            this.color = color;
            return this;
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u = u;
            this.v = v;
            return this;
        }

        @Override public VertexConsumer setUv1(int u, int v) { return this; }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            light = (u & 0xFFFF) | (v << 16);
            return this;
        }

        @Override public VertexConsumer setUv3(float u, float v) { return this; }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            this.nx = x;
            this.ny = y;
            this.nz = z;
            return this;
        }

        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }

    /** Expands each raster line segment into two crossed, camera-independent RT ribbons. */
    private final class RtLineVertexConsumer implements VertexConsumer {
        private static final float WORLD_UNITS_PER_PIXEL = 0.0025f;
        private final float[] ax = new float[4], ay = new float[4], az = new float[4];
        private float x, y, z, width;
        private int color;
        private boolean pending;
        private boolean haveFirst;
        private float firstX, firstY, firstZ, firstWidth;
        private int firstColor;

        void begin() {
            pending = false;
            haveFirst = false;
        }

        void finish() {
            commit();
            if (haveFirst) {
                haveFirst = false;
                throw new IllegalStateException("custom line geometry left an unmatched vertex");
            }
        }

        private void commit() {
            if (!pending) {
                return;
            }
            if (!haveFirst) {
                firstX = x;
                firstY = y;
                firstZ = z;
                firstWidth = width;
                firstColor = color;
                haveFirst = true;
            } else {
                emitSegment(firstX, firstY, firstZ, x, y, z,
                        Math.max(firstWidth, width), firstColor);
                haveFirst = false;
            }
            pending = false;
        }

        private void emitSegment(float x0, float y0, float z0, float x1, float y1, float z1,
                                 float pixelWidth, int color) {
            float dx = x1 - x0, dy = y1 - y0, dz = z1 - z0;
            float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (length <= 1.0e-6f) {
                return;
            }
            dx /= length;
            dy /= length;
            dz /= length;
            float halfWidth = Math.max(0.0015f, pixelWidth * WORLD_UNITS_PER_PIXEL * 0.5f);

            // Cross the segment with the least-parallel cardinal axis for a stable perpendicular.
            float px, py, pz;
            float adx = Math.abs(dx), ady = Math.abs(dy), adz = Math.abs(dz);
            if (adx <= ady && adx <= adz) {
                px = 0f;
                py = dz;
                pz = -dy;
            } else if (ady <= adz) {
                px = -dz;
                py = 0f;
                pz = dx;
            } else {
                px = dy;
                py = -dx;
                pz = 0f;
            }
            float plen = (float) Math.sqrt(px * px + py * py + pz * pz);
            px = px / plen * halfWidth;
            py = py / plen * halfWidth;
            pz = pz / plen * halfWidth;
            emitRibbon(x0, y0, z0, x1, y1, z1, px, py, pz, color);

            float qx = (dy * pz - dz * py);
            float qy = (dz * px - dx * pz);
            float qz = (dx * py - dy * px);
            emitRibbon(x0, y0, z0, x1, y1, z1, qx, qy, qz, color);
        }

        private void emitRibbon(float x0, float y0, float z0, float x1, float y1, float z1,
                                float px, float py, float pz, int color) {
            ax[0] = x0 - px; ay[0] = y0 - py; az[0] = z0 - pz;
            ax[1] = x1 - px; ay[1] = y1 - py; az[1] = z1 - pz;
            ax[2] = x1 + px; ay[2] = y1 + py; az[2] = z1 + pz;
            ax[3] = x0 + px; ay[3] = y0 + py; az[3] = z0 + pz;
            capture.addDirectQuad(ax, ay, az, ZERO_UV, ZERO_UV, 0f, 0f, 0f, color);
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            commit();
            this.x = x;
            this.y = y;
            this.z = z;
            this.width = 1f;
            this.color = -1;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            color = ((a & 0xFF) << 24) | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
            return this;
        }

        @Override public VertexConsumer setColor(int color) { this.color = color; return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { this.width = width; return this; }
    }

    @Override
    public void submitQuadParticleGroup(QuadParticleRenderState particles) {
        if (capture != null) {
            discardedSubmissions++;
        }
    }

    @Override
    public void submitGizmoPrimitives(DrawableGizmoPrimitives.Group group, CameraRenderState camera, boolean onTop) {
        if (capture != null) {
            discardedSubmissions++;
        }
    }

    // The one real escape hatch: whoever calls this owns its own vertex emission (MapRenderer for a held
    // map, a mod for a custom viewmodel), so nothing reaches the capture buffers and there is nothing to
    // trace. Counted so the viewmodel path can hand the whole hand back to vanilla instead of showing a
    // half-drawn one; the entity pass ignores the count, where such a submission is rare and harmless.
    @Override
    public <T extends SubmitNode> void submitCustom(SubmitRenderPhase<T> phase, T node) {
        if (capture != null) {
            discardedSubmissions++;
        }
    }
}
