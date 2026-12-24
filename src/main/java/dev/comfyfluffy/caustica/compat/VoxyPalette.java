package dev.comfyfluffy.caustica.compat;

import dev.comfyfluffy.caustica.rt.material.RtMaterialRegistry;
import dev.comfyfluffy.caustica.rt.terrain.RtDistantHorizonsTerrain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CarpetBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.joml.Vector3f;

/**
 * What Voxy's blocks and biomes look like, for {@link VoxyLodMesher}: the sprite each face of a block shows in the
 * terrain nearby, and the colour every biome gives it. Grows as Voxy's mapper learns new block states and biomes.
 *
 * <p>Render thread only; {@link #snapshot} is what the workers get. Good for one epoch of the material registry.
 */
final class VoxyPalette {
    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int FALLBACK_RGB = 0x7D7D7D;

    /** Voxy's names for ids. */
    interface Names {
        BlockState block(int id) throws ReflectiveOperationException;

        /** Null for a biome id without a usable name. */
        String biome(int id) throws ReflectiveOperationException;

        int blockCount() throws ReflectiveOperationException;

        /** Asked before {@link #biome} for the ids below it. */
        int biomeCount() throws ReflectiveOperationException;
    }

    /** One way to colour a face; blocks that get the same colour everywhere share it. */
    private record Tint(BlockTintSource source, List<Object> properties, BlockState state) {
        @Override
        public boolean equals(Object other) {
            return other instanceof Tint tint && source == tint.source && properties.equals(tint.properties);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(source) * 31 + properties.hashCode();
        }
    }

    private final ClientLevel level;
    private final RtMaterialRegistry.Snapshot materials;
    private final RandomSource random = RandomSource.create();

    private int blocks = 1; // id 0 is air
    private byte[] kind = {VoxyLodMesher.KIND_AIR};
    private byte[] material = {0};
    private int[] rgb = {0};
    private int[] look = new int[VoxyLodMesher.FACES];
    private int[] tint = new int[VoxyLodMesher.FACES];
    private int[] cover = {0};
    private int[] coverTint = {0};

    private final List<LodLooks.Look> looks = new ArrayList<>();
    private final Map<LodLooks.Look, Integer> lookIds = new HashMap<>();
    /** The first two are none and water. */
    private final List<Tint> tints = new ArrayList<>(Arrays.asList(null, null));
    private final Map<Tint, Integer> tintIds = new HashMap<>();
    private static final int TINT_WATER = 1;

    private final List<Biome> biomes = new ArrayList<>();
    private VoxyLodMesher.Palette published;
    private LodLooks publishedLooks;

    VoxyPalette(ClientLevel level, RtMaterialRegistry.Snapshot materials) {
        this.level = level;
        this.materials = materials;
        looks.add(null);
    }

    /**
     * Look at the blocks up to {@code count}. A large world has thousands, so this stops when {@code nanos} are over.
     *
     * @return whether all are done; until then there must be no {@link #snapshot}
     */
    boolean addBlocks(int count, Names names, long nanos) {
        if (count <= blocks) return true;
        long start = System.nanoTime();
        if (kind.length != count + 1) {
            // The entry behind the last block stands in for blocks that are not known yet.
            kind = Arrays.copyOf(kind, count + 1);
            material = Arrays.copyOf(material, count + 1);
            rgb = Arrays.copyOf(rgb, count + 1);
            look = Arrays.copyOf(look, (count + 1) * VoxyLodMesher.FACES);
            tint = Arrays.copyOf(tint, (count + 1) * VoxyLodMesher.FACES);
            cover = Arrays.copyOf(cover, count + 1);
            coverTint = Arrays.copyOf(coverTint, count + 1);
        }
        for (int id = blocks; id <= count; id++) {
            if (id < count && System.nanoTime() - start > nanos) {
                blocks = id;
                return false;
            }
            BlockState state;
            try {
                state = id < count ? names.block(id) : Blocks.STONE.defaultBlockState();
            } catch (Throwable t) {
                state = Blocks.STONE.defaultBlockState();
            }
            try {
                classify(id, state);
            } catch (Throwable t) {
                // A modded block that cannot answer without a real world: neutral opaque matter.
                neutral(id);
            }
        }
        blocks = count;
        published = null;
        return true;
    }

    void addBiomes(int count, Names names) throws ReflectiveOperationException {
        if (count <= biomes.size()) return;
        Registry<Biome> registry = level.registryAccess().lookupOrThrow(Registries.BIOME);
        while (biomes.size() < count) {
            Biome biome = null;
            try {
                String name = names.biome(biomes.size());
                biome = name == null ? null : registry.getOptional(Identifier.parse(name)).orElse(null);
            } catch (RuntimeException ignored) {
                // Malformed biome id: the colours of plains.
            }
            biomes.add(biome);
        }
        published = null;
    }

    LodLooks looks() {
        snapshot();
        return publishedLooks;
    }

    VoxyLodMesher.Palette snapshot() {
        if (published == null) {
            // One entry more than there are biomes, for those that are not known yet.
            Biome plains = level.registryAccess().lookupOrThrow(Registries.BIOME).getValue(Biomes.PLAINS);
            int[][] colours = new int[tints.size()][biomes.size() + 1];
            boolean[] rain = new boolean[biomes.size()];
            for (int b = 0; b <= biomes.size(); b++) {
                Biome biome = b < biomes.size() && biomes.get(b) != null ? biomes.get(b) : plains;
                BlockAndTintGetter there = new InBiome(biome);
                for (int t = 1; t < tints.size(); t++) {
                    colours[t][b] = colour(tints.get(t), biome, there);
                }
                if (b < rain.length) {
                    rain[b] = biome != null && biome.getPrecipitationAt(BlockPos.ZERO.atY(level.getSeaLevel()),
                            level.getSeaLevel()) == Biome.Precipitation.RAIN;
                }
            }
            published = new VoxyLodMesher.Palette(kind.clone(), material.clone(), rgb.clone(), look.clone(),
                    tint.clone(), cover.clone(), coverTint.clone(), colours, rain);
            publishedLooks = new LodLooks(java.util.Collections.unmodifiableList(new ArrayList<>(looks)));
        }
        return published;
    }

    private static int colour(Tint tint, Biome biome, BlockAndTintGetter there) {
        try {
            if (tint == null) return biome == null ? 0x3F76E4 : biome.getWaterColor() & 0xFFFFFF;
            return tint.source.colorInWorld(tint.state, there, BlockPos.ZERO) & 0xFFFFFF;
        } catch (Throwable t) {
            return 0xFFFFFF;
        }
    }

    private void neutral(int id) {
        kind[id] = VoxyLodMesher.KIND_OPAQUE;
        material[id] = VoxyLodMesher.MATERIAL_STONE;
        rgb[id] = FALLBACK_RGB;
        Arrays.fill(look, id * VoxyLodMesher.FACES, (id + 1) * VoxyLodMesher.FACES, 0);
        Arrays.fill(tint, id * VoxyLodMesher.FACES, (id + 1) * VoxyLodMesher.FACES, 0);
        cover[id] = coverTint[id] = 0;
    }

    private void classify(int id, BlockState state) {
        neutral(id);
        // Barriers are as solid as stone, but nobody sees them.
        if (state == null || state.isAir()
                || state.getRenderShape() == RenderShape.INVISIBLE && state.getFluidState().isEmpty()) {
            kind[id] = VoxyLodMesher.KIND_AIR;
            return;
        }
        MapColor mapColor = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (mapColor != null && mapColor != MapColor.NONE) rgb[id] = mapColor.col & 0xFFFFFF;
        boolean solid = solidFootprint(state);
        FluidState fluid = state.getFluidState();
        if (!fluid.isEmpty() && !solid) {
            fluid(id, fluid);
            return;
        }
        BlockStateModel model = Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(state);
        List<BlockStateModelPart> parts = new ArrayList<>();
        random.setSeed(42L);
        model.collectParts(random, parts);
        if (!solid && !(state.getBlock() instanceof LeavesBlock)) {
            // Plants, torches, rails, fences, panes...: far too small to be a whole voxel.
            kind[id] = VoxyLodMesher.KIND_AIR;
            if (state.getBlock() instanceof SnowLayerBlock || state.getBlock() instanceof CarpetBlock) {
                BakedQuad top = face(parts, Direction.UP);
                if (top != null) {
                    cover[id] = look(top.materialInfo().sprite(), top, state, false);
                    coverTint[id] = tint(top, state);
                }
            }
            return;
        }
        boolean leaves = state.getBlock() instanceof LeavesBlock || state.typeHolder().is(BlockTags.LEAVES);
        // Full size but looked through: glass, ice, slime. Not a grate or a spawner, whose texture has holes.
        boolean glass = !leaves && !state.canOcclude() && (model.hasMaterialFlag(BakedQuad.FLAG_TRANSLUCENT)
                || mapColor == null || mapColor == MapColor.NONE);
        kind[id] = glass ? VoxyLodMesher.KIND_TRANSLUCENT : VoxyLodMesher.KIND_OPAQUE;
        material[id] = glass ? VoxyLodMesher.MATERIAL_UNKNOWN : VoxyLodMesher.MATERIAL_STONE;
        for (Direction direction : DIRECTIONS) {
            int slot = id * VoxyLodMesher.FACES + direction.ordinal();
            BakedQuad quad = face(parts, direction);
            // Without a face in the model (a block entity draws the block): what it crumbles into.
            TextureAtlasSprite sprite = quad != null ? quad.materialInfo().sprite() : model.particleMaterial().sprite();
            look[slot] = look(sprite, quad, state, glass);
            tint[slot] = quad == null ? 0 : tint(quad, state);
        }
        if (state.getValueOrElse(BlockStateProperties.SNOWY, false)) {
            // The snow on it is a block of its own, and only the finest cells still have it.
            BlockState snow = Blocks.SNOW_BLOCK.defaultBlockState();
            List<BlockStateModelPart> snowParts = new ArrayList<>();
            Minecraft.getInstance().getModelManager().getBlockStateModelSet().get(snow).collectParts(random, snowParts);
            BakedQuad top = face(snowParts, Direction.UP);
            if (top != null) {
                int slot = id * VoxyLodMesher.FACES + Direction.UP.ordinal();
                look[slot] = look(top.materialInfo().sprite(), top, snow, false);
                tint[slot] = 0;
            }
        }
    }

    private void fluid(int id, FluidState fluid) {
        // Identity first, tag second: tags are bound late (and not at all for some modded fluids).
        boolean lava = fluid.getType().isSame(Fluids.LAVA) || fluid.typeHolder().is(FluidTags.LAVA);
        LodLooks.Look shared;
        if (lava) {
            TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(fluid)
                    .stillMaterial().sprite();
            shared = new LodLooks.Look(materials.lavaId(), sprite.getU0(), sprite.getV0(),
                    sprite.getU1() - sprite.getU0(), sprite.getV1() - sprite.getV0(), 1.0f, 0, false);
        } else {
            shared = new LodLooks.Look(materials.waterId(), 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0, true);
        }
        kind[id] = lava ? VoxyLodMesher.KIND_OPAQUE : VoxyLodMesher.KIND_TRANSLUCENT;
        material[id] = lava ? VoxyLodMesher.MATERIAL_LAVA : VoxyLodMesher.MATERIAL_WATER;
        Arrays.fill(look, id * VoxyLodMesher.FACES, (id + 1) * VoxyLodMesher.FACES, intern(shared));
        Arrays.fill(tint, id * VoxyLodMesher.FACES, (id + 1) * VoxyLodMesher.FACES, lava ? 0 : TINT_WATER);
    }

    private int look(TextureAtlasSprite sprite, BakedQuad quad, BlockState state, boolean glass) {
        if (sprite == null) return 0;
        boolean cutout = glass || quad != null && quad.materialInfo().layer() != ChunkSectionLayer.SOLID;
        int materialId = materials.resolve(sprite, state, glass);
        float light = materials.faceLight(materialId, sprite, state, quad != null && quad.materialInfo().lightEmission() > 0);
        int flags = glass ? RtDistantHorizonsTerrain.LOOK_GLASS : cutout ? RtDistantHorizonsTerrain.LOOK_CUTOUT : 0;
        return intern(new LodLooks.Look(materialId, sprite.getU0(), sprite.getV0(), sprite.getU1() - sprite.getU0(),
                sprite.getV1() - sprite.getV0(), cutout ? light + 2.0f : light, flags, false));
    }

    private int intern(LodLooks.Look value) {
        Integer known = lookIds.putIfAbsent(value, looks.size());
        if (known != null) return known;
        looks.add(value);
        return looks.size() - 1;
    }

    private int tint(BakedQuad quad, BlockState state) {
        int index = quad.materialInfo().tintIndex();
        BlockTintSource source = index < 0 ? null : Minecraft.getInstance().getBlockColors().getTintSource(state, index);
        if (source == null) return 0;
        List<Object> properties = source.relevantProperties().stream().filter(state::hasProperty)
                .map(property -> (Object) state.getValue(property)).collect(Collectors.toList());
        Tint value = new Tint(source, properties, state);
        Integer known = tintIds.putIfAbsent(value, tints.size());
        if (known != null) return known;
        tints.add(value);
        return tints.size() - 1;
    }

    /** The largest quad of a block that looks in a direction. Of several alike, the one under the overlays. */
    private static BakedQuad face(List<BlockStateModelPart> parts, Direction direction) {
        BakedQuad best = null;
        float bestArea = 0.0f;
        for (Direction cull : new Direction[]{direction, null}) {
            for (BlockStateModelPart part : parts) {
                for (BakedQuad quad : part.getQuads(cull)) {
                    if (quad.direction() != direction) continue;
                    Vector3f a = new Vector3f(quad.position(2)).sub(quad.position(0));
                    Vector3f b = new Vector3f(quad.position(3)).sub(quad.position(1));
                    float area = a.cross(b).length();
                    if (area > bestArea * 1.001f) {
                        best = quad;
                        bestArea = area;
                    }
                }
            }
        }
        return best;
    }

    /** Whether the block fills most of its cell: full footprint and at least roughly half height. */
    private static boolean solidFootprint(BlockState state) {
        // One sinks into powder snow, but it looks like a full block.
        VoxelShape shape = state.is(Blocks.POWDER_SNOW) ? Shapes.block()
                : state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        if (shape.isEmpty()) return false;
        double width = shape.max(Direction.Axis.X) - shape.min(Direction.Axis.X);
        double depth = shape.max(Direction.Axis.Z) - shape.min(Direction.Axis.Z);
        double height = shape.max(Direction.Axis.Y) - shape.min(Direction.Axis.Y);
        return width * depth >= 0.9 && height >= 0.45;
    }

    /** An empty world that is all one biome. */
    private record InBiome(Biome biome) implements BlockAndTintGetter {
        @Override
        public CardinalLighting cardinalLighting() {
            return CardinalLighting.DEFAULT;
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver color) {
            return biome == null ? -1 : color.getColor(biome, pos.getX(), pos.getZ());
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return LevelLightEngine.EMPTY;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return Blocks.AIR.defaultBlockState();
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return Fluids.EMPTY.defaultFluidState();
        }

        @Override
        public int getHeight() {
            return 0;
        }

        @Override
        public int getMinY() {
            return 0;
        }
    }
}
