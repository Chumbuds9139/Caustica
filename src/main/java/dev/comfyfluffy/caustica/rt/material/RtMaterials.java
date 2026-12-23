package dev.comfyfluffy.caustica.rt.material;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.block.sounds.BlockSoundSet;
import net.minecraft.world.level.block.sounds.BlockSoundSets;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Semantic profile classifier used only while resolving a compiled material ID. Physical values are
 * copied into immutable {@link RtMaterialDesc} records at resource load; terrain primitives carry IDs.
 */
public final class RtMaterials {
    private RtMaterials() {}

    public enum Profile {
        // The first four are the sprite-classifiable profiles ({@link #profile} can only return these);
        // RtMaterialRegistry's variant index depends on their ordinals (checked at its class load).
        // WATER/LAVA exist only for the dedicated fluid singleton headers.
        //
        // Roughness is LINEAR (GGX alpha), matching LabPBR's roughness = (1 - perceptualSmoothness)^2 and
        // what DLSS-RR wants in its guide. The comment after each value is the perceptual smoothness it
        // corresponds to, which is the easier number to reason about when re-tuning: alpha = (1 - s)^2.
        DEFAULT(0.81f, 0.0f),    // s = 0.10
        METAL(0.09f, 1.0f),      // s = 0.70
        GLASS(0.01f, 0.0f),      // s = 0.90
        SMOOTH(0.1225f, 0.0f),   // s = 0.65
        WATER(0.0064f, 0.0f),    // s = 0.92
        LAVA(0.49f, 0.0f);       // s = 0.30

        private final float roughness;
        private final float metalness;

        Profile(float roughness, float metalness) {
            this.roughness = roughness;
            this.metalness = metalness;
        }

        public float roughness() {
            return roughness;
        }

        public float metalness() {
            return metalness;
        }
    }

    /** Water roughness; near-smooth so DLSS-RR resolves stable reflections. */
    public static final float WATER_ROUGH = Profile.WATER.roughness();
    /** Lava: opaque emitter, moderately rough. */
    public static final float LAVA_ROUGH = Profile.LAVA.roughness();
    /** Default entity roughness (linear; s = 0.11). */
    public static final float ENTITY_ROUGH = 0.64f;

    // Holder class, so classifying a sound set (and the unit test that does it) never initialises Blocks.
    // Slabs, stairs and walls share their full block's surface, so a polished floor and its steps match.
    // Gems sound like metal: as metal, a block of diamond was as green as the grass it stood on.
    private static final class Smooth {
        static final Set<Block> BLOCKS = Set.of(
                Blocks.DIAMOND_BLOCK, Blocks.EMERALD_BLOCK, Blocks.REDSTONE_BLOCK,
                Blocks.QUARTZ_BLOCK, Blocks.QUARTZ_SLAB, Blocks.QUARTZ_STAIRS,
                Blocks.SMOOTH_QUARTZ, Blocks.SMOOTH_QUARTZ_SLAB, Blocks.SMOOTH_QUARTZ_STAIRS,
                Blocks.QUARTZ_BRICKS, Blocks.QUARTZ_PILLAR,
                Blocks.SMOOTH_STONE, Blocks.SMOOTH_STONE_SLAB, Blocks.OBSIDIAN, Blocks.CRYING_OBSIDIAN,
                Blocks.POLISHED_GRANITE, Blocks.POLISHED_GRANITE_SLAB, Blocks.POLISHED_GRANITE_STAIRS,
                Blocks.POLISHED_DIORITE, Blocks.POLISHED_DIORITE_SLAB, Blocks.POLISHED_DIORITE_STAIRS,
                Blocks.POLISHED_ANDESITE, Blocks.POLISHED_ANDESITE_SLAB, Blocks.POLISHED_ANDESITE_STAIRS,
                Blocks.POLISHED_DEEPSLATE, Blocks.POLISHED_DEEPSLATE_SLAB, Blocks.POLISHED_DEEPSLATE_STAIRS,
                Blocks.POLISHED_DEEPSLATE_WALL,
                Blocks.POLISHED_BLACKSTONE, Blocks.POLISHED_BLACKSTONE_SLAB, Blocks.POLISHED_BLACKSTONE_STAIRS,
                Blocks.POLISHED_BLACKSTONE_WALL,
                Blocks.POLISHED_CALCITE, Blocks.POLISHED_CALCITE_SLAB, Blocks.POLISHED_CALCITE_STAIRS,
                Blocks.POLISHED_CALCITE_WALL,
                Blocks.PRISMARINE, Blocks.PRISMARINE_SLAB, Blocks.PRISMARINE_STAIRS, Blocks.PRISMARINE_WALL,
                Blocks.PRISMARINE_BRICKS, Blocks.PRISMARINE_BRICK_SLAB, Blocks.PRISMARINE_BRICK_STAIRS,
                Blocks.DARK_PRISMARINE, Blocks.DARK_PRISMARINE_SLAB, Blocks.DARK_PRISMARINE_STAIRS);
    }

    private static final Set<ResourceKey<BlockSoundSet>> METAL_SOUNDS = Set.of(
            BlockSoundSets.METAL, BlockSoundSets.IRON, BlockSoundSets.COPPER, BlockSoundSets.COPPER_GRATE,
            BlockSoundSets.COPPER_BULB, BlockSoundSets.NETHERITE_BLOCK, BlockSoundSets.ANVIL, BlockSoundSets.CHAIN);

    /**
     * Glass, plus the ice family. Up to 26.3 every ice block used the glass sound and so got this profile;
     * 26.4 gives each ice block its own sound set, and adds brittle ice, ice crystals, icicles and the
     * packed ice bricks (which use the packed ice set).
     */
    private static final Set<ResourceKey<BlockSoundSet>> GLASS_SOUNDS = Set.of(
            BlockSoundSets.GLASS, BlockSoundSets.ICE, BlockSoundSets.PACKED_ICE, BlockSoundSets.BLUE_ICE,
            BlockSoundSets.FROSTED_ICE, BlockSoundSets.BRITTLE_ICE, BlockSoundSets.ICE_CRYSTAL,
            BlockSoundSets.ICICLE);

    /**
     * Blocks that sound like metal or glass but do not look it. One profile covers a whole block, and of these the
     * greater part is something else: wooden sleepers under the rails, the posts of a bell, eggs, end stone, and
     * verdigris on old copper.
     */
    private static final class Matt {
        static final Set<Block> BLOCKS = Stream.concat(
                Stream.of(Blocks.RAIL, Blocks.POWERED_RAIL, Blocks.DETECTOR_RAIL, Blocks.ACTIVATOR_RAIL,
                        Blocks.BELL, Blocks.TURTLE_EGG, Blocks.SNIFFER_EGG, Blocks.END_PORTAL_FRAME),
                BuiltInRegistries.BLOCK.stream().filter(Matt::isGreenCopper)).collect(Collectors.toUnmodifiableSet());

        private static boolean isGreenCopper(Block block) {
            String name = BuiltInRegistries.BLOCK.getKey(block).getPath();
            return name.contains("weathered_") || name.contains("oxidized_");
        }
    }

    /** Linear roughness (GGX alpha) for this block's surface. */
    public static float roughness(BlockState state) {
        return profile(state).roughness();
    }

    /** Stable, finite heuristic profile used as part of a compiled material key. */
    public static Profile profile(BlockState state) {
        if (state == null || Matt.BLOCKS.contains(state.getBlock())) return Profile.DEFAULT;
        if (Smooth.BLOCKS.contains(state.getBlock())) return Profile.SMOOTH;
        // 26.4 made block sounds data-driven: a state names its sound set by key, which is enough here.
        return profileForSound(state.getSounds().orElse(null));
    }

    /** METAL or GLASS for the sound sets that imply them, DEFAULT otherwise (including null). */
    static Profile profileForSound(ResourceKey<BlockSoundSet> sound) {
        if (sound == null) return Profile.DEFAULT;
        if (METAL_SOUNDS.contains(sound)) return Profile.METAL;
        if (GLASS_SOUNDS.contains(sound)) return Profile.GLASS;
        return Profile.DEFAULT;
    }

    /** Metalness (1 = conductor: F0 tinted by albedo, no diffuse; 0 = dielectric). */
    public static float metalness(BlockState state) {
        return profile(state).metalness();
    }
}
